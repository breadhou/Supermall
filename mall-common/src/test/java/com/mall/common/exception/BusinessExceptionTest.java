package com.mall.common.exception;

import com.mall.common.enums.ResultStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class BusinessExceptionTest {

    @Test
    void shouldSkipStackTraceCaptureAndPreserveStatus() {
        BusinessException exception = new BusinessException(ResultStatus.SECKILL_RATE_LIMITED);

        assertEquals(0, exception.getStackTrace().length);
        assertSame(exception, exception.fillInStackTrace());
        assertEquals(ResultStatus.SECKILL_RATE_LIMITED, exception.getStatus());
        assertEquals(ResultStatus.SECKILL_RATE_LIMITED.getCode(), exception.getStatus().getCode());
        assertEquals(ResultStatus.SECKILL_RATE_LIMITED.getMessage(), exception.getStatus().getMessage());
    }
}
