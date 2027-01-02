package com.adc.web;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.adc.application.StatementService;
import com.adc.common.ApiException;
import com.adc.config.RequireRole;
import com.adc.domain.model.Payment;
import com.adc.domain.model.Statement;
import com.adc.domain.model.UserAccount;
import com.adc.web.dto.PaymentCreateRequest;

import jakarta.validation.Valid;

/**
 * 结算单的边界类（前台收银台）。
 * <p>
 * 权限：只有前台与总部。牙医看不到任何金额与收款动作——
 * 收费发生在收银台，牙医只产出治疗清单。
 */
@RequireRole({UserAccount.ROLE_RECEPTIONIST, UserAccount.ROLE_ADMIN})
@RestController
@RequestMapping("/api")
public class StatementController {

    private final StatementService statements;

    public StatementController(StatementService statements) {
        this.statements = statements;
    }

    /** 生成结算单：按就诊记录自动带出逐行明细与总价。 */
    @PostMapping("/statements")
    public ResponseEntity<Statement> generate(@RequestBody Map<String, Integer> body) {
        Integer visitId = body == null ? null : body.get("visitId");
        if (visitId == null) {
            throw ApiException.badRequest("visitId 不能为空");
        }
        Statement st = statements.generate(visitId);
        return ResponseEntity.ok(st);
    }

    @GetMapping("/statements/{id}")
    public Statement one(@PathVariable Integer id) {
        return statements.load(id);
    }

    @GetMapping("/statements/by-no/{no}")
    public Statement byNo(@PathVariable String no) {
        return statements.loadByNo(no);
    }

    @GetMapping("/patients/{patientId}/statements")
    public List<Statement> ofPatient(@PathVariable Integer patientId) {
        return statements.ofPatient(patientId);
    }

    /** 红冲：原单置为已红冲，另开一张负额红字单。 */
    @PostMapping("/statements/{id}/reverse")
    public Statement reverse(@PathVariable Integer id, @RequestBody(required = false) Map<String, String> body) {
        String reason = body == null ? null : body.get("reason");
        return statements.reverse(id, reason);
    }

    /**
     * 到店收款：一张单可分多笔，支持在请求体传 {@code gatewayTxnNo} 或请求头传 {@code Idempotency-Key}
     * 作为幂等键，防止弱网重试或双击重复入账。本系统不接在线支付。
     */
    @PostMapping("/statements/{id}/payments")
    public Statement pay(@PathVariable Integer id,
                         @Valid @RequestBody PaymentCreateRequest req,
                         @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        String method = (req.method() == null || req.method().isBlank()) ? "现金" : req.method().trim();
        String txnNo = (req.gatewayTxnNo() != null && !req.gatewayTxnNo().isBlank())
                ? req.gatewayTxnNo().trim()
                : idempotencyKey;
        return statements.recordPayment(id, req.amount(), method, txnNo);
    }

    @GetMapping("/statements/{id}/payments")
    public List<Payment> payments(@PathVariable Integer id) {
        return statements.paymentsOf(id);
    }
}
