package com.mall.module.seckill.mq;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.mall.common.utils.SnowflakeIdUtil;
import com.mall.module.order.entity.po.Order;
import com.mall.module.order.entity.po.OrderItem;
import com.mall.module.order.mapper.OrderItemMapper;
import com.mall.module.order.mapper.OrderMapper;
import com.mall.module.product.mapper.ProductSkuMapper;
import com.mall.module.seckill.entity.po.SeckillOrder;
import com.mall.module.seckill.mapper.SeckillItemMapper;
import com.mall.module.seckill.mapper.SeckillOrderMapper;
import com.mall.module.seckill.redis.SeckillRedisStateService;
import com.mall.module.user.mapper.AddressMapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.Mockito.mock;

/** Deliberately contains no Boot application, listener, scheduler, Redis or MQ configuration. */
@TestConfiguration(proxyBeanMethods = false)
@Import({SeckillConsumer.class, SeckillOrderLock.class, SeckillCompensationTask.class})
class SeckillConsumerDatabaseTestConfig {

    @Bean
    DataSource dataSource() {
        SnowflakeIdUtil.configure(Long.parseLong(requiredEnvironment("MALL_WORKER_ID")),
                Long.parseLong(requiredEnvironment("MALL_DATACENTER_ID")));
        return new DriverManagerDataSource(requiredEnvironment("SPRING_DATASOURCE_URL"),
                requiredEnvironment("SPRING_DATASOURCE_USERNAME"),
                requiredEnvironment("SPRING_DATASOURCE_PASSWORD"));
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Database IT requires environment variable " + name);
        }
        return value;
    }

    @Bean
    SqlSessionFactory sqlSessionFactory(DataSource dataSource) throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(OrderMapper.class);
        configuration.addMapper(OrderItemMapper.class);
        configuration.addMapper(SeckillOrderMapper.class);
        configuration.addMapper(SeckillItemMapper.class);
        configuration.addMapper(ProductSkuMapper.class);
        configuration.addMapper(AddressMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        return factory.getObject();
    }

    @Bean
    SqlSessionTemplate sqlSessionTemplate(SqlSessionFactory factory) {
        return new SqlSessionTemplate(factory);
    }

    @Bean
    DataSourceTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    ProbeControl probeControl() {
        return new ProbeControl();
    }

    @Bean
    OrderMapper orderMapper(SqlSessionTemplate session, ProbeControl control) {
        return delegate(OrderMapper.class, session, control);
    }

    @Bean
    OrderItemMapper orderItemMapper(SqlSessionTemplate session, ProbeControl control) {
        return delegate(OrderItemMapper.class, session, control);
    }

    @Bean
    SeckillOrderMapper seckillOrderMapper(SqlSessionTemplate session, ProbeControl control) {
        return delegate(SeckillOrderMapper.class, session, control);
    }

    @Bean
    SeckillItemMapper seckillItemMapper(SqlSessionTemplate session, ProbeControl control) {
        return delegate(SeckillItemMapper.class, session, control);
    }

    @Bean
    ProductSkuMapper productSkuMapper(SqlSessionTemplate session) {
        return session.getMapper(ProductSkuMapper.class);
    }

    @Bean
    AddressMapper addressMapper(SqlSessionTemplate session) {
        return session.getMapper(AddressMapper.class);
    }

    @Bean
    SeckillRedisStateService redisStateService() {
        return mock(SeckillRedisStateService.class);
    }

    private static <T> T delegate(Class<T> type, SqlSessionTemplate session, ProbeControl control) {
        T realMapper = session.getMapper(type);
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, arguments) -> {
                    Object entity = arguments == null || arguments.length == 0 ? null : arguments[0];
                    boolean insert = "insert".equals(method.getName()) && arguments.length == 1;
                    if (insert && entity instanceof Order order && control.ownsUser(order.getUserId())) {
                        control.orderInsertAttempts.incrementAndGet();
                        if (order.getUserId().equals(control.pausedUser)) {
                            if (!TransactionSynchronizationManager.isActualTransactionActive()) {
                                throw new IllegalStateException("Pause must be inside the real transaction");
                            }
                            control.orderInsertPaused.countDown();
                            if (!control.releaseOrderInsert.await(20, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Order insert pause was not released");
                            }
                        }
                    }
                    if ("decrementStock".equals(method.getName()) && control.itemId != null
                            && control.itemId.equals(entity)) {
                        control.stockUpdateAttempts.incrementAndGet();
                    }
                    Object result;
                    try {
                        result = method.invoke(realMapper, arguments);
                    } catch (InvocationTargetException error) {
                        throw error.getCause();
                    }
                    boolean ownOrderItem = insert && entity instanceof OrderItem item
                            && control.skuId != null && control.skuId.equals(item.getSkuId());
                    boolean ownSeckillOrder = insert && entity instanceof SeckillOrder order
                            && control.itemId != null && control.itemId.equals(order.getSeckillItemId());
                    if (ownOrderItem || ownSeckillOrder) {
                        if (!(result instanceof Integer count) || count != 1
                                || !TransactionSynchronizationManager.isActualTransactionActive()) {
                            throw new IllegalStateException("Probe requires a successful real transactional insert");
                        }
                        if (ownOrderItem) {
                            control.realOrderItemInserts.incrementAndGet();
                        } else {
                            control.realSeckillOrderInserts.incrementAndGet();
                        }
                        if ((ownOrderItem && control.failAfterInsert == 2)
                                || (ownSeckillOrder && control.failAfterInsert == 3)) {
                            throw new InjectedInsertFailure();
                        }
                    }
                    return result;
                }));
    }

    static final class ProbeControl {
        volatile Long itemId;
        volatile Long skuId;
        volatile Long firstUser;
        volatile Long secondUser;
        volatile Long pausedUser;
        volatile int failAfterInsert;
        CountDownLatch orderInsertPaused = new CountDownLatch(1);
        CountDownLatch releaseOrderInsert = new CountDownLatch(1);
        final AtomicInteger orderInsertAttempts = new AtomicInteger();
        final AtomicInteger realOrderItemInserts = new AtomicInteger();
        final AtomicInteger realSeckillOrderInserts = new AtomicInteger();
        final AtomicInteger stockUpdateAttempts = new AtomicInteger();

        boolean ownsUser(Long userId) {
            return userId.equals(firstUser) || userId.equals(secondUser);
        }

        void use(SeckillDatabaseFixture fixture) {
            itemId = fixture.itemId;
            skuId = fixture.skuId;
            firstUser = fixture.firstUser;
            secondUser = fixture.secondUser;
            pausedUser = null;
            failAfterInsert = 0;
            orderInsertPaused = new CountDownLatch(1);
            releaseOrderInsert = new CountDownLatch(1);
            orderInsertAttempts.set(0);
            realOrderItemInserts.set(0);
            realSeckillOrderInserts.set(0);
            stockUpdateAttempts.set(0);
        }
    }

    static final class InjectedInsertFailure extends RuntimeException { }
}
