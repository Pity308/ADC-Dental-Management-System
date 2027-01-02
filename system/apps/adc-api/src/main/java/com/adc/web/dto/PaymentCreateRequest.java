package com.adc.web.dto;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 到店收款入参（支持可选的收款凭据号 gatewayTxnNo 作为幂等键）。
 */
public record PaymentCreateRequest(
        @NotNull(message = "收款金额不能为空")
        @DecimalMin(value = "0.01", message = "收款金额必须大于 0")
        BigDecimal amount,

        @Size(max = 20, message = "收款方式不能超过 20 个字符")
        String method,

        @Size(max = 40, message = "收款凭据号不能超过 40 个字符")
        String gatewayTxnNo
) {
}
