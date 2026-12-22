package com.mall.module.product.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mall.infra.redis.ProductKey;
import com.mall.infra.redis.RedisService;
import com.mall.module.product.entity.po.Category;
import com.mall.module.product.entity.vo.CategoryVO;
import com.mall.module.product.mapper.CategoryMapper;
import com.mall.module.product.service.CategoryService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class CategoryServiceImpl implements CategoryService {

    private static final String TREE_CACHE_KEY = "all";

    @Autowired
    private CategoryMapper categoryMapper;

    @Autowired(required = false)
    private RedisService redisService;

    @Override
    public List<CategoryVO> getCategories() {
        if (redisService != null) {
            try {
                String cached = redisService.get(ProductKey.categoryTree.getPrefix() + TREE_CACHE_KEY);
                if (StrUtil.isNotBlank(cached)) {
                    return JSONUtil.toList(cached, CategoryVO.class);
                }
            } catch (RuntimeException ignored) {
                // Fail open when Redis is unavailable.
            }
        }

        // 1. 一次查出全表，按 sort 升序
        List<Category> all = categoryMapper.selectList(
                new LambdaQueryWrapper<Category>().orderByAsc(Category::getSort)
        );

        // 2. 按 parentId 分组：key=父ID, value=子分类列表
        Map<Long, List<Category>> childrenMap = all.stream()
                .collect(Collectors.groupingBy(Category::getParentId));

        // 3. 从顶级（parentId=0）开始递归
        List<CategoryVO> tree = buildTree(0L, childrenMap);

        if (redisService != null) {
            try {
                redisService.set(ProductKey.categoryTree, TREE_CACHE_KEY, tree);
            } catch (RuntimeException ignored) {
                // Fail open when Redis is unavailable.
            }
        }
        return tree;
    }

    /**
     * 递归构造分类树。
     *
     * @param parentId    当前层级的父 ID
     * @param childrenMap 所有数据按 parentId 分组
     * @return 该父节点下的子分类列表，叶子节点返空列表
     */
    private List<CategoryVO> buildTree(Long parentId, Map<Long, List<Category>> childrenMap) {
        List<Category> children = childrenMap.getOrDefault(parentId, Collections.emptyList());

        return children.stream().map(cat -> {
            CategoryVO vo = new CategoryVO();
            vo.setId(cat.getId());
            vo.setName(cat.getName());
            vo.setLevel(cat.getLevel());
            vo.setSort(cat.getSort());
            vo.setChildren(buildTree(cat.getId(), childrenMap));
            return vo;
        }).collect(Collectors.toList());
    }
}
