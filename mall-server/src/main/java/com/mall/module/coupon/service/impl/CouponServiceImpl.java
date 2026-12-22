package com.mall.module.coupon.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.mall.common.enums.ResultStatus;
import com.mall.common.exception.BusinessException;
import com.mall.common.utils.SnowflakeIdUtil;
import com.mall.infra.redis.CouponStockRedisService;
import com.mall.infra.redis.RedisLock;
import com.mall.module.coupon.entity.po.Coupon;
import com.mall.module.coupon.entity.po.UserCoupon;
import com.mall.module.coupon.entity.vo.CouponApplyResult;
import com.mall.module.coupon.entity.vo.CouponVO;
import com.mall.module.coupon.entity.vo.UserCouponVO;
import com.mall.module.coupon.mapper.CouponMapper;
import com.mall.module.coupon.mapper.UserCouponMapper;
import com.mall.module.coupon.service.CouponService;
import com.mall.security.utils.UserContext;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

@Service
public class CouponServiceImpl implements CouponService {

    private static final String FULL_REDUCTION = "FULL_REDUCTION";
    private static final String DISCOUNT = "DISCOUNT";
    private static final String UNUSED = "UNUSED";
    private static final String USED = "USED";
    private static final String EXPIRED = "EXPIRED";
    private static final String EXPIRE_LOCK_KEY = "mall:lock:coupon:expire";
    private static final long EXPIRE_LOCK_TTL_SECONDS = 55L;
    private static final int EXPIRE_BATCH_SIZE = 500;
    private static final int EXPIRE_MAX_BATCHES = 20;

    private final CouponMapper couponMapper;
    private final UserCouponMapper userCouponMapper;
    private final CouponStockRedisService couponStockRedisService;

    @Autowired(required = false)
    private RedisLock redisLock;

    public CouponServiceImpl(CouponMapper couponMapper,
                             UserCouponMapper userCouponMapper,
                             CouponStockRedisService couponStockRedisService) {
        this.couponMapper = couponMapper;
        this.userCouponMapper = userCouponMapper;
        this.couponStockRedisService = couponStockRedisService;
    }

    void setRedisLock(RedisLock redisLock) {
        this.redisLock = redisLock;
    }

    @Override
    public List<CouponVO> listCoupons() {
        List<Coupon> coupons = couponMapper.selectList(
                new LambdaQueryWrapper<Coupon>().orderByDesc(Coupon::getCreatedAt)
        );
        if (coupons.isEmpty()) {
            return List.of();
        }
        List<Long> couponIds = coupons.stream().map(Coupon::getId).toList();
        Map<Long, Long> stockMap = Collections.emptyMap();
        try {
            Map<Long, Long> fetched = couponStockRedisService.getStocks(couponIds);
            if (fetched != null) {
                stockMap = fetched;
            }
        } catch (RuntimeException ignored) {
            // Listing coupons remains available when Redis is temporarily
            // unavailable; the claim path still fails closed.
        }
        List<CouponVO> result = new ArrayList<>(coupons.size());
        for (Coupon coupon : coupons) {
            Long stock = stockMap.get(coupon.getId());
            long remaining;
            if (stock != null) {
                remaining = Math.max(0L, stock);
            } else {
                Long claimed = userCouponMapper.selectCount(
                        new LambdaQueryWrapper<UserCoupon>().eq(UserCoupon::getCouponId, coupon.getId())
                );
                remaining = Math.max(0L, (long) coupon.getTotal() - (claimed == null ? 0L : claimed));
            }
            result.add(toCouponVO(coupon, remaining));
        }
        return result;
    }

    @Override
    public UserCouponVO receiveCoupon(Long couponId) {
        Long userId = currentUserId();
        Coupon coupon = getCoupon(couponId);

        UserCoupon existing = findUserCoupon(userId, couponId);
        if (existing != null) {
            expireIfNecessary(existing, coupon, LocalDateTime.now());
            return toUserCouponVO(existing, coupon);
        }

        Long fast = couponStockRedisService.tryReserveIfPresent(couponId);
        boolean reserved = false;
        try {
            if (Long.valueOf(1L).equals(fast)) {
                reserved = true;
            } else if (Long.valueOf(0L).equals(fast)) {
                throw new BusinessException(ResultStatus.COUPON_STOCK_EMPTY);
            } else {
                long claimed = userCouponMapper.selectCount(
                        new LambdaQueryWrapper<UserCoupon>().eq(UserCoupon::getCouponId, couponId)
                );
                if (!couponStockRedisService.reserve(couponId, coupon.getTotal(), claimed)) {
                    throw new BusinessException(ResultStatus.COUPON_STOCK_EMPTY);
                }
                reserved = true;
            }

            UserCoupon userCoupon = new UserCoupon()
                    .setId(SnowflakeIdUtil.nextId())
                    .setUserId(userId)
                    .setCouponId(couponId)
                    .setStatus(UNUSED)
                    .setCreatedAt(LocalDateTime.now());
            userCouponMapper.insert(userCoupon);
            return toUserCouponVO(userCoupon, coupon);
        } catch (DataIntegrityViolationException exception) {
            if (reserved) {
                couponStockRedisService.rollback(couponId, coupon.getTotal());
            }
            // A concurrent request may have won the unique key.  Returning
            // the persisted row makes retries idempotent.
            UserCoupon concurrent = findUserCoupon(userId, couponId);
            if (concurrent != null) {
                return toUserCouponVO(concurrent, coupon);
            }
            throw exception;
        } catch (RuntimeException exception) {
            if (reserved) {
                couponStockRedisService.rollback(couponId, coupon.getTotal());
            }
            throw exception;
        }
    }

    @Override
    public List<UserCouponVO> listUserCoupons(String status) {
        Long userId = currentUserId();
        String normalizedStatus = null;
        if (status != null && !status.isBlank()) {
            normalizedStatus = status.toUpperCase();
            if (!UNUSED.equals(normalizedStatus)
                    && !USED.equals(normalizedStatus)
                    && !EXPIRED.equals(normalizedStatus)) {
                throw new BusinessException(ResultStatus.PARAM_ERROR);
            }
        }

        List<UserCoupon> userCoupons = userCouponMapper.selectList(
                new LambdaQueryWrapper<UserCoupon>()
                        .eq(UserCoupon::getUserId, userId)
                        .orderByDesc(UserCoupon::getCreatedAt)
        );
        if (userCoupons.isEmpty()) {
            return List.of();
        }

        Map<Long, Coupon> couponMap = loadCoupons(userCoupons);
        markExpiredBatch(userCoupons, couponMap, LocalDateTime.now());
        String statusFilter = normalizedStatus;
        return userCoupons.stream()
                .filter(userCoupon -> couponMap.containsKey(userCoupon.getCouponId()))
                .filter(userCoupon -> statusFilter == null || statusFilter.equals(userCoupon.getStatus()))
                .map(userCoupon -> toUserCouponVO(userCoupon, couponMap.get(userCoupon.getCouponId())))
                .toList();
    }

    @Override
    @Transactional
    public CouponApplyResult useCoupon(Long couponId, BigDecimal orderAmount) {
        if (orderAmount == null || orderAmount.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ResultStatus.PARAM_ERROR);
        }

        Long userId = currentUserId();
        Coupon coupon = getCoupon(couponId);
        UserCoupon userCoupon = findUserCoupon(userId, couponId);
        if (userCoupon == null) {
            throw new BusinessException(ResultStatus.COUPON_NOT_OWNED);
        }
        if (USED.equals(userCoupon.getStatus())) {
            throw new BusinessException(ResultStatus.COUPON_ALREADY_USED);
        }
        if (!UNUSED.equals(userCoupon.getStatus())) {
            throw new BusinessException(ResultStatus.COUPON_STATUS_ERROR);
        }
        if (isExpired(userCoupon, coupon, LocalDateTime.now())) {
            // 本方法带 @Transactional，此处抛出的异常会回滚事务，标记 EXPIRED 的写入无法提交。
            // 过期状态由 listUserCoupons 与 @Scheduled expireCoupons 负责落库。
            throw new BusinessException(ResultStatus.COUPON_EXPIRED);
        }
        if (coupon.getMinAmount() != null && orderAmount.compareTo(coupon.getMinAmount()) < 0) {
            throw new BusinessException(ResultStatus.COUPON_NOT_APPLICABLE);
        }

        BigDecimal discountAmount = calculateDiscount(coupon, orderAmount);
        BigDecimal finalAmount = orderAmount.subtract(discountAmount)
                .setScale(2, RoundingMode.HALF_UP);

        UpdateWrapper<UserCoupon> updateWrapper = new UpdateWrapper<UserCoupon>()
                .eq("id", userCoupon.getId())
                .eq("user_id", userId)
                .eq("status", UNUSED)
                .set("status", USED)
                .set("used_at", LocalDateTime.now());
        if (userCouponMapper.update(null, updateWrapper) != 1) {
            throw new BusinessException(ResultStatus.COUPON_STATUS_ERROR);
        }

        userCoupon.setStatus(USED).setUsedAt(LocalDateTime.now());
        return new CouponApplyResult(orderAmount, discountAmount, finalAmount);
    }

    @Override
    @Transactional
    public void restoreCoupon(Long couponId) {
        if (couponId == null) {
            return;
        }
        Long userId = currentUserId();
        Coupon coupon = couponMapper.selectById(couponId);
        UserCoupon userCoupon = findUserCoupon(userId, couponId);
        if (coupon == null || userCoupon == null || !USED.equals(userCoupon.getStatus())) {
            return;
        }
        if (isExpired(userCoupon, coupon, LocalDateTime.now())) {
            markExpired(userCoupon);
            return;
        }

        UpdateWrapper<UserCoupon> updateWrapper = new UpdateWrapper<UserCoupon>()
                .eq("id", userCoupon.getId())
                .eq("user_id", userId)
                .eq("status", USED)
                .set("status", UNUSED)
                .set("used_at", null);
        userCouponMapper.update(null, updateWrapper);
    }

    @Override
    @Scheduled(fixedDelayString = "${mall.coupon.expiration-fixed-delay-ms:60000}")
    public void expireCoupons() {
        String lockValue = null;
        if (redisLock != null) {
            lockValue = redisLock.lock(EXPIRE_LOCK_KEY, EXPIRE_LOCK_TTL_SECONDS, TimeUnit.SECONDS);
            if (lockValue == null) {
                return;
            }
        }
        try {
            LocalDateTime now = LocalDateTime.now();
            Long lastId = 0L;
            for (int i = 0; i < EXPIRE_MAX_BATCHES; i++) {
                List<UserCoupon> batch = userCouponMapper.selectList(
                        new LambdaQueryWrapper<UserCoupon>()
                                .eq(UserCoupon::getStatus, UNUSED)
                                .gt(UserCoupon::getId, lastId)
                                .orderByAsc(UserCoupon::getId)
                                .last("LIMIT " + EXPIRE_BATCH_SIZE)
                );
                if (batch == null || batch.isEmpty()) {
                    break;
                }
                Map<Long, Coupon> couponMap = loadCoupons(batch);
                markExpiredBatch(batch, couponMap, now);
                lastId = batch.get(batch.size() - 1).getId();
                if (lastId == null || batch.size() < EXPIRE_BATCH_SIZE) {
                    break;
                }
            }
        } finally {
            if (redisLock != null && lockValue != null) {
                redisLock.unlock(EXPIRE_LOCK_KEY, lockValue);
            }
        }
    }

    private void markExpiredBatch(List<UserCoupon> userCoupons,
                                  Map<Long, Coupon> couponMap,
                                  LocalDateTime now) {
        List<Long> expiredIds = new ArrayList<>();
        List<UserCoupon> expiredEntities = new ArrayList<>();
        for (UserCoupon userCoupon : userCoupons) {
            if (!UNUSED.equals(userCoupon.getStatus())) {
                continue;
            }
            Coupon coupon = couponMap.get(userCoupon.getCouponId());
            if (coupon != null && isExpired(userCoupon, coupon, now)) {
                expiredIds.add(userCoupon.getId());
                expiredEntities.add(userCoupon);
            }
        }
        if (expiredIds.isEmpty()) {
            return;
        }
        UpdateWrapper<UserCoupon> updateWrapper = new UpdateWrapper<UserCoupon>()
                .in("id", expiredIds)
                .eq("status", UNUSED)
                .set("status", EXPIRED);
        userCouponMapper.update(null, updateWrapper);
        for (UserCoupon userCoupon : expiredEntities) {
            userCoupon.setStatus(EXPIRED);
        }
    }

    private BigDecimal calculateDiscount(Coupon coupon, BigDecimal orderAmount) {
        if (FULL_REDUCTION.equalsIgnoreCase(coupon.getType())) {
            if (coupon.getDiscount() == null || coupon.getDiscount().compareTo(BigDecimal.ZERO) < 0) {
                throw new BusinessException(ResultStatus.COUPON_STATUS_ERROR);
            }
            return coupon.getDiscount().min(orderAmount).setScale(2, RoundingMode.HALF_UP);
        }
        if (DISCOUNT.equalsIgnoreCase(coupon.getType())) {
            BigDecimal factor = coupon.getDiscount();
            if (factor == null || factor.compareTo(BigDecimal.ZERO) < 0
                    || factor.compareTo(BigDecimal.ONE) > 0) {
                throw new BusinessException(ResultStatus.COUPON_STATUS_ERROR);
            }
            return orderAmount.multiply(BigDecimal.ONE.subtract(factor))
                    .setScale(2, RoundingMode.HALF_UP);
        }
        throw new BusinessException(ResultStatus.COUPON_STATUS_ERROR);
    }

    private Coupon getCoupon(Long couponId) {
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon == null) {
            throw new BusinessException(ResultStatus.COUPON_NOT_EXIST);
        }
        return coupon;
    }

    private UserCoupon findUserCoupon(Long userId, Long couponId) {
        return userCouponMapper.selectOne(
                new LambdaQueryWrapper<UserCoupon>()
                        .eq(UserCoupon::getUserId, userId)
                        .eq(UserCoupon::getCouponId, couponId)
        );
    }

    private Map<Long, Coupon> loadCoupons(List<UserCoupon> userCoupons) {
        List<Long> distinctIds = userCoupons.stream()
                .map(UserCoupon::getCouponId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (distinctIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<Coupon> coupons = couponMapper.selectByIds(distinctIds);
        if (coupons == null || coupons.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, Coupon> result = new HashMap<>(coupons.size());
        for (Coupon coupon : coupons) {
            if (coupon != null) {
                result.put(coupon.getId(), coupon);
            }
        }
        return result;
    }

    private boolean isExpired(UserCoupon userCoupon, Coupon coupon, LocalDateTime now) {
        if (userCoupon.getCreatedAt() == null || coupon.getExpireDay() == null) {
            return false;
        }
        return !now.isBefore(userCoupon.getCreatedAt().plusDays(coupon.getExpireDay()));
    }

    private void expireIfNecessary(UserCoupon userCoupon, Coupon coupon, LocalDateTime now) {
        if (UNUSED.equals(userCoupon.getStatus()) && isExpired(userCoupon, coupon, now)) {
            markExpired(userCoupon);
        }
    }

    private void markExpired(UserCoupon userCoupon) {
        UpdateWrapper<UserCoupon> updateWrapper = new UpdateWrapper<UserCoupon>()
                .eq("id", userCoupon.getId())
                .eq("status", UNUSED)
                .set("status", EXPIRED);
        userCouponMapper.update(null, updateWrapper);
        userCoupon.setStatus(EXPIRED);
    }

    private CouponVO toCouponVO(Coupon coupon, long remaining) {
        CouponVO vo = new CouponVO();
        BeanUtils.copyProperties(coupon, vo);
        vo.setRemaining(remaining);
        return vo;
    }

    private UserCouponVO toUserCouponVO(UserCoupon userCoupon, Coupon coupon) {
        UserCouponVO vo = new UserCouponVO();
        BeanUtils.copyProperties(userCoupon, vo);
        if (coupon != null) {
            vo.setName(coupon.getName());
            vo.setType(coupon.getType());
            vo.setDiscount(coupon.getDiscount());
            vo.setMinAmount(coupon.getMinAmount());
            if (userCoupon.getCreatedAt() != null && coupon.getExpireDay() != null) {
                vo.setExpiresAt(userCoupon.getCreatedAt().plusDays(coupon.getExpireDay()));
            }
        }
        return vo;
    }

    private Long currentUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new BusinessException(ResultStatus.USER_NOT_EXIST);
        }
        return userId;
    }
}
