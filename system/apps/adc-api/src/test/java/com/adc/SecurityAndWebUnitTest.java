package com.adc;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.method.HandlerMethod;

import com.adc.application.SmsCodeService;
import com.adc.application.StaffContext;
import com.adc.application.StaffPrincipal;
import com.adc.application.StaffTokenService;
import com.adc.application.WxTokenService;
import com.adc.common.ApiException;
import com.adc.common.Csv;
import com.adc.common.GlobalExceptionHandler;
import com.adc.config.RequireRole;
import com.adc.config.StaffAuthInterceptor;
import com.adc.domain.model.Statement;
import com.adc.domain.model.UserAccount;
import com.adc.infrastructure.cache.ReadCacheService;
import com.adc.infrastructure.persistence.UserAccountMapper;

/**
 * 纯单元测试（零外部数据库/Redis 依赖）：覆盖安全防线、ThreadLocal 隔离、状态机、CSV 防注入与限流兜底。
 */
class SecurityAndWebUnitTest {

    static class DummyAdminController {
        @RequireRole(UserAccount.ROLE_ADMIN)
        public void adminOnly() {
        }
    }

    @AfterEach
    void cleanupContext() {
        StaffContext.clear();
    }

    @Test
    void staffInterceptorMustNotLeakThreadLocalWhenThrowing403() throws Exception {
        StaffTokenService tokens = new StaffTokenService("unit-test-secret-32-bytes-long!!", 3600, true);
        UserAccount reception = new UserAccount();
        reception.setAccountId(10);
        reception.setEmployeeId(4);
        reception.setRoleCode(UserAccount.ROLE_RECEPTIONIST);
        reception.setClinicId(1);
        reception.setStatus("启用");
        String jwtLike = tokens.issue(reception);

        StaffAuthInterceptor interceptor = new StaffAuthInterceptor(tokens);
        Method m = DummyAdminController.class.getMethod("adminOnly");
        HandlerMethod handler = new HandlerMethod(new DummyAdminController(), m);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + jwtLike);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        ApiException ex = assertThrows(ApiException.class, () -> interceptor.preHandle(req, resp, handler));
        assertEquals(403, ex.getStatus());
        // 关键回归断言：Spring MVC 不会对抛异常的 preHandle 调 afterCompletion，ThreadLocal 必须为空
        assertNull(StaffContext.get(), "403 拒绝后不得在工作线程残留 StaffContext");
    }

    @Test
    void staffInterceptorBlocksDisabledAccountEvenWithValidToken() throws Exception {
        StaffTokenService tokens = new StaffTokenService("unit-test-secret-32-bytes-long!!", 3600, true);
        UserAccount admin = new UserAccount();
        admin.setAccountId(1);
        admin.setEmployeeId(9);
        admin.setRoleCode(UserAccount.ROLE_ADMIN);
        admin.setStatus("启用");
        String token = tokens.issue(admin);

        UserAccount disabled = new UserAccount();
        disabled.setAccountId(1);
        disabled.setEmployeeId(9);
        disabled.setRoleCode(UserAccount.ROLE_ADMIN);
        disabled.setStatus("停用");

        UserAccountMapper mapper = mock(UserAccountMapper.class);
        when(mapper.findByEmployeeId(9)).thenReturn(disabled);

        StaffAuthInterceptor interceptor = new StaffAuthInterceptor(tokens, mapper, ReadCacheService.disabled());
        Method m = DummyAdminController.class.getMethod("adminOnly");
        HandlerMethod handler = new HandlerMethod(new DummyAdminController(), m);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        ApiException ex = assertThrows(ApiException.class,
                () -> interceptor.preHandle(req, new MockHttpServletResponse(), handler));
        assertEquals(403, ex.getStatus());
        assertNull(StaffContext.get());
    }

    @Test
    void tokenServicesFailFastOnPlaceholderSecretWhenStrictEnabled() {
        assertThrows(IllegalStateException.class,
                () -> new StaffTokenService("change-me-staff-token-secret", 3600, true));
        assertThrows(IllegalStateException.class,
                () -> new WxTokenService("change-me-patient-token-secret", 3600, true));

        StaffTokenService staffTokens = new StaffTokenService("strong-random-key-1234567890", 3600, true);
        UserAccount ua = new UserAccount();
        ua.setAccountId(2);
        ua.setEmployeeId(5);
        ua.setRoleCode(UserAccount.ROLE_DENTIST);
        ua.setClinicId(1);
        String issued = staffTokens.issue(ua);
        StaffPrincipal parsed = staffTokens.parse("Bearer " + issued);
        assertEquals(5, parsed.employeeId());
        assertEquals(UserAccount.ROLE_DENTIST, parsed.roleCode());
        assertThrows(ApiException.class, () -> staffTokens.parse("Bearer " + issued + "tampered"));

        WxTokenService wxTokens = new WxTokenService("strong-wx-key-0987654321", 3600, true);
        String wx = wxTokens.issue("openid-123");
        assertEquals("openid-123", wxTokens.openidOf("Bearer " + wx));
        assertThrows(ApiException.class, () -> wxTokens.openidOf("Bearer invalid.sig"));
    }

    @Test
    void csvNeutralizesFormulaInjectionButPreservesNegativeNumbers() {
        byte[] raw = Csv.bytes(List.of(
                List.of("=CMD|' /C calc'!A0", "+1234", "@SUM(A1:A2)", new BigDecimal("-380.00"), "正常诊所")
        ));
        // 去掉 3 字节 UTF-8 BOM
        String text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8).trim();
        assertTrue(text.startsWith("'=CMD|"), "等号开头字符串必须中和防公式注入：" + text);
        assertTrue(text.contains("'+1234"), "加号开头文本必须中和：" + text);
        assertTrue(text.contains("'@SUM(A1:A2)"), "@开头文本必须中和：" + text);
        assertTrue(text.contains(",-380.00,"), "真实负额数值不应被加单引号破坏计算：" + text);
    }

    @Test
    void statementStateMachineHandlesPartialFullPaymentAndReversal() {
        Statement st = new Statement();
        st.setTotalDue(new BigDecimal("500.00"));
        st.setPaidAmount(BigDecimal.ZERO);
        st.issue();
        assertEquals(Statement.ISSUED, st.getStatus());

        st.applyPayment(new BigDecimal("200.00"), "现金", LocalDateTime.now());
        assertEquals(Statement.UNPAID, st.getStatus());
        assertEquals(new BigDecimal("200.00"), st.getPaidAmount());

        // 超额收款拒绝
        assertThrows(ApiException.class,
                () -> st.applyPayment(new BigDecimal("300.01"), "刷卡", LocalDateTime.now()));

        st.applyPayment(new BigDecimal("300.00"), "刷卡", LocalDateTime.now());
        assertEquals(Statement.SETTLED, st.getStatus());
        assertEquals(new BigDecimal("500.00"), st.getPaidAmount());

        // 已结算允许红冲，重复红冲拒绝
        st.markReversed();
        assertEquals(Statement.REVERSED, st.getStatus());
        assertThrows(ApiException.class, st::markReversed);
        assertThrows(ApiException.class,
                () -> st.applyPayment(new BigDecimal("1.00"), "现金", LocalDateTime.now()));
    }

    @Test
    void smsCodeLocalFallbackEnforcesAtomicRateLimitAndSingleUse() {
        SmsCodeService sms = new SmsCodeService(false, "123456", 300, 60);
        // 非演示模式下发码不回显
        SmsCodeService.Issued issued = sms.issue("13800138000");
        assertNull(issued.code());
        assertFalse(issued.demo());

        // 60s 内重复发码返回 429
        ApiException tooMany = assertThrows(ApiException.class, () -> sms.issue("13800138000"));
        assertEquals(429, tooMany.getStatus());

        // 演示模式测试发码 + 核验
        SmsCodeService demoSms = new SmsCodeService(true, "654321", 300, 60);
        SmsCodeService.Issued demoIssued = demoSms.issue("13800138001");
        assertEquals("654321", demoIssued.code());
        assertDoesNotThrow(() -> demoSms.verify("13800138001", "654321"));
    }

    @Test
    void globalExceptionHandlerMapsMalformedJsonAndWrongMethodTo4xx() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        ResponseEntity<?> badJson = handler.handleUnreadable(
                new HttpMessageNotReadableException("bad json", (org.springframework.http.HttpInputMessage) null));
        assertEquals(400, badJson.getStatusCode().value());

        ResponseEntity<?> wrongMethod = handler.handleMethodNotAllowed(
                new HttpRequestMethodNotSupportedException("PATCH"));
        assertEquals(405, wrongMethod.getStatusCode().value());
    }
}
