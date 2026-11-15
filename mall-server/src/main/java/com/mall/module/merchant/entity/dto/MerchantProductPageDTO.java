package com.mall.module.merchant.entity.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
public class MerchantProductPageDTO {
    @NotNull
    @Min(1)
    private Integer pageNum = 1;
    @NotNull
    @Min(1)
    @Max(100)
    private Integer pageSize = 20;
    private String status;
}
