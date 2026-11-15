package com.mall.module.merchant.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.mall.module.merchant.entity.dto.MerchantProductDTO;
import com.mall.module.merchant.entity.dto.MerchantProductPageDTO;
import com.mall.module.merchant.entity.vo.MerchantProductVO;

public interface MerchantProductService {

    Page<MerchantProductVO> listProducts(MerchantProductPageDTO dto);

    MerchantProductVO create(MerchantProductDTO dto);

    MerchantProductVO update(Long productId, MerchantProductDTO dto);

    void offShelf(Long productId);

}
