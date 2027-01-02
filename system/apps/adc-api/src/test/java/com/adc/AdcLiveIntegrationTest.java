package com.adc;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import com.adc.application.AppointmentService;
import com.adc.application.PatientRegistrationService;
import com.adc.application.ReportService;
import com.adc.application.SmsCodeService;
import com.adc.application.StaffPrincipal;
import com.adc.application.StatementService;
import com.adc.application.VisitService;
import com.adc.application.dto.AppointmentResult;
import com.adc.application.dto.AvailabilitySlot;
import com.adc.application.dto.SweepResult;
import com.adc.common.ApiException;
import com.adc.domain.model.Appointment;
import com.adc.domain.model.Patient;
import com.adc.domain.model.Payment;
import com.adc.domain.model.Statement;
import com.adc.domain.model.UserAccount;
import com.adc.domain.model.Visit;
import com.adc.infrastructure.cache.ReadCacheService;
import com.adc.web.VisitController;
import com.adc.web.dto.AppointmentCreateRequest;
import com.adc.web.dto.PatientCreateRequest;
import com.adc.web.dto.TreatmentAddRequest;
import com.adc.web.dto.VisitStartRequest;

/**
 * 真实 PostgreSQL 16 + Redis 7 集成与并发验收测试（通过 ADC_LIVE_TEST=true 触发）：
 * <ol>
 *   <li>50 并发抢同一牙医时段：GiST 排他约束保证 1 胜 49 个 409、0 撞车；</li>
 *   <li>财务红冲回归：原单(+金额, 已红冲) + 红字单(-金额) 在经营/季度报表中严格抵销为 0.00；</li>
 *   <li>收款幂等与并发行锁：同一 gatewayTxnNo 重复提交只入账一次；多笔并发收款零丢更新；</li>
 *   <li>逾期未到诊批处理：已有 visit 记录的预约绝不被误判为未到诊；</li>
 *   <li>横向越权（IDOR）与前台病史脱敏校验；</li>
 *   <li>Redis Cache-Aside 命中 + 事务提交后失效 + Lua 原子限流校验。</li>
 * </ol>
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "ADC_LIVE_TEST", matches = "true")
class AdcLiveIntegrationTest {

    @Autowired private AppointmentService appointments;
    @Autowired private VisitService visits;
    @Autowired private VisitController visitController;
    @Autowired private StatementService statements;
    @Autowired private ReportService reports;
    @Autowired private PatientRegistrationService patients;
    @Autowired private SmsCodeService smsCodes;
    @Autowired private ReadCacheService cache;
    @Autowired private JdbcTemplate jdbc;

    private Patient createTempPatient(String prefix) {
        String suffix = String.valueOf(Math.abs(UUID.randomUUID().hashCode()) % 100_000_000);
        String phone = "138" + String.format("%08d", Long.parseLong(suffix));
        return patients.register(new PatientCreateRequest(
                prefix, "女", LocalDate.of(1996, 6, 15), phone,
                null, null, null, null, "integration-test", List.of(), true));
    }

    @Test
    void concurrent50BookingOnSameSlotAllowsExactlyOne() throws Exception {
        LocalDate targetDate = LocalDate.now().plusDays(12);
        List<AvailabilitySlot> slots = appointments.findSlots(targetDate, 1, List.of(1), 30);
        assertFalse(slots.isEmpty(), "种子排班应在未来 12 天存在可约时段");
        AvailabilitySlot target = slots.get(slots.size() - 1);
        Patient p = createTempPatient("并发压测患者");

        int threads = 50;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger success = new AtomicInteger();
        AtomicInteger conflict409 = new AtomicInteger();
        AtomicInteger otherErr = new AtomicInteger();
        List<Integer> createdIds = java.util.Collections.synchronizedList(new ArrayList<>());

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        AppointmentResult r = appointments.create(new AppointmentCreateRequest(
                                p.getPatientId(), target.employeeId(), target.clinicId(),
                                target.start(), 30, "电话", List.of(1), "50并发抢号测试"));
                        success.incrementAndGet();
                        createdIds.add(r.appointment().getAppointmentId());
                    } catch (ApiException ex) {
                        if (ex.getStatus() == 409) {
                            conflict409.incrementAndGet();
                        } else {
                            otherErr.incrementAndGet();
                        }
                    } catch (Exception ex) {
                        otherErr.incrementAndGet();
                    }
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, success.get(), "50 并发抢同一时段必须恰好 1 个成功");
        assertEquals(49, conflict409.get(), "其余 49 个必须被 GiST 排他约束拦为 409");
        assertEquals(0, otherErr.get(), "不允许出现 500 或其他未预期异常");

        // 清理：取消刚才抢到的测试预约，保证可重复执行
        appointments.changeStatus(createdIds.get(0), Appointment.CANCELLED, "集成测试自动清理");
    }

    @Test
    void reversedStatementNetsToExactZeroInReportsAndPersistsRefundMetadata() {
        LocalDate today = LocalDate.now();
        int year = today.getYear();
        int quarter = (today.getMonthValue() - 1) / 3 + 1;

        BigDecimal revBefore = clinicRevenue(today, 1);
        BigDecimal dentistRevBefore = dentistQuarterRevenue(year, quarter, 1);

        Patient p = createTempPatient("红冲对账患者");
        Visit v = visits.start(new VisitStartRequest(null, p.getPatientId(), 1, 1, "洁牙复诊", "牙结石", null));
        visits.addTreatment(v.getVisitId(), new TreatmentAddRequest(
                1, "46", BigDecimal.ONE, BigDecimal.ONE, null, null, true));
        visits.confirm(v.getVisitId());

        Statement st = statements.generate(v.getVisitId());
        BigDecimal bill = st.getTotalDue();
        assertTrue(bill.signum() > 0);

        // 收足款后收入应精确增加 +bill
        statements.recordPayment(st.getStatementId(), bill, "刷卡", "TXN-" + UUID.randomUUID().toString().substring(0, 12));
        assertEquals(0, revBefore.add(bill).compareTo(clinicRevenue(today, 1)));
        assertEquals(0, dentistRevBefore.add(bill).compareTo(dentistQuarterRevenue(year, quarter, 1)));

        // 红冲后：经营报表与季度业绩均应精确抵销回到基线（修复前的 Bug 会多扣一次变成 revBefore - bill）
        Statement red = statements.reverse(st.getStatementId(), "集成测试：核验红冲抵销归零");
        assertEquals("刷卡", red.getPaymentMethod(), "红字单必须持久化退款方式");
        assertNotNull(red.getPaymentTime(), "红字单必须持久化退款时间");
        assertEquals(0, revBefore.compareTo(clinicRevenue(today, 1)),
                "红冲后诊所经营报表收入必须精确归零抵销");
        assertEquals(0, dentistRevBefore.compareTo(dentistQuarterRevenue(year, quarter, 1)),
                "红冲后牙医季度业绩收入必须精确归零抵销");
    }

    @Test
    void paymentIdempotencyAndConcurrentRowLockPreventLostUpdate() throws Exception {
        Patient p = createTempPatient("幂等并发收款患者");
        Visit v = visits.start(new VisitStartRequest(null, p.getPatientId(), 1, 1, "多项目治疗", "龋齿", null));
        visits.addTreatment(v.getVisitId(), new TreatmentAddRequest(
                1, "16", BigDecimal.ONE, new BigDecimal("5"), null, null, true));
        visits.confirm(v.getVisitId());

        Statement st = statements.generate(v.getVisitId());
        BigDecimal unit = st.getTotalDue().divide(new BigDecimal("5"));
        String txnKey = "IDEM-" + UUID.randomUUID().toString().substring(0, 12);

        // 1. 同一 gatewayTxnNo 重放两次：只记一条流水、不重复扣款
        Statement first = statements.recordPayment(st.getStatementId(), unit, "现金", txnKey);
        Statement replay = statements.recordPayment(st.getStatementId(), unit, "现金", txnKey);
        assertEquals(0, first.getPaidAmount().compareTo(replay.getPaidAmount()));
        assertEquals(1, statements.paymentsOf(st.getStatementId()).size());

        // 2. 其余 4 笔并发同时提交不同凭据号：FOR UPDATE OF s 串行化后累计已收 == 总额，0 丢更新
        int workers = 4;
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            List<Future<Statement>> fs = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                final int idx = i;
                fs.add(pool.submit((Callable<Statement>) () -> {
                    ready.countDown();
                    go.await();
                    return statements.recordPayment(
                            st.getStatementId(), unit, "转账", "CONC-" + st.getStatementId() + "-" + idx);
                }));
            }
            ready.await();
            go.countDown();
            for (Future<Statement> f : fs) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        Statement finalSt = statements.load(st.getStatementId());
        List<Payment> pays = statements.paymentsOf(st.getStatementId());
        BigDecimal sumPayments = pays.stream().map(Payment::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(Statement.SETTLED, finalSt.getStatus());
        assertEquals(0, finalSt.getTotalDue().compareTo(finalSt.getPaidAmount()), "并发收款后已收必须严格等于应付总额");
        assertEquals(0, finalSt.getPaidAmount().compareTo(sumPayments), "statement.paid_amount 必须严格等于 payment 流水汇总");
        assertEquals(5, pays.size());
    }

    @Test
    void overdueSweepSkipsAppointmentsThatAlreadyHaveVisits() {
        Patient p = createTempPatient("逾期保护测试患者");
        String noWithVisit = "OVRVIS" + Math.abs(UUID.randomUUID().hashCode() % 100000);
        String noWithoutVisit = "OVRNOV" + Math.abs(UUID.randomUUID().hashCode() % 100000);

        jdbc.update("""
                INSERT INTO appointment (appointment_no, patient_id, employee_id, clinic_id,
                                         appointment_time, expected_minutes, channel, status, created_time, note)
                VALUES (?, ?, 1, 1, now() - interval '6 hours', 30, '电话', '待就诊', now() - interval '1 day', 'has-visit')
                """, noWithVisit, p.getPatientId());
        Integer apWithVisit = jdbc.queryForObject(
                "SELECT appointment_id FROM appointment WHERE appointment_no = ?", Integer.class, noWithVisit);
        visits.start(new VisitStartRequest(apWithVisit, null, null, null, "已看诊但前台忘点到诊", "牙周炎", null));

        jdbc.update("""
                INSERT INTO appointment (appointment_no, patient_id, employee_id, clinic_id,
                                         appointment_time, expected_minutes, channel, status, created_time, note)
                VALUES (?, ?, 2, 1, now() - interval '5 hours', 30, '电话', '待就诊', now() - interval '1 day', 'no-visit')
                """, noWithoutVisit, p.getPatientId());
        Integer apWithoutVisit = jdbc.queryForObject(
                "SELECT appointment_id FROM appointment WHERE appointment_no = ?", Integer.class, noWithoutVisit);

        SweepResult sweep = appointments.markOverdueAsNoShow(1, 15);
        assertTrue(sweep.affected() >= 1);
        assertEquals(Appointment.PENDING, appointments.load(apWithVisit).getStatus(),
                "已有就诊记录的预约绝不可被定时任务误判为未到诊");
        assertEquals(Appointment.NO_SHOW, appointments.load(apWithoutVisit).getStatus(),
                "无就诊记录的逾期预约应正常判为未到诊");
    }

    @Test
    void horizontalIdorBlockedAndReceptionClinicalFieldsRedacted() {
        Patient p = createTempPatient("越权与脱敏测试");
        Visit v = visits.start(new VisitStartRequest(null, p.getPatientId(), 1, 1, "右下磨牙疼痛", "深龋", null));

        StaffPrincipal dentist2 = new StaffPrincipal(2, 20, UserAccount.ROLE_DENTIST, 1);
        StaffPrincipal reception = new StaffPrincipal(4, 40, UserAccount.ROLE_RECEPTIONIST, 1);

        // 牙医 2 试图查看或修改牙医 1 的就诊记录 -> 403
        ApiException readEx = assertThrows(ApiException.class, () -> visitController.one(v.getVisitId(), dentist2));
        assertEquals(403, readEx.getStatus());

        ApiException writeEx = assertThrows(ApiException.class,
                () -> visitController.addTreatment(v.getVisitId(),
                        new TreatmentAddRequest(1, "46", BigDecimal.ONE, BigDecimal.ONE, null, null, true), dentist2));
        assertEquals(403, writeEx.getStatus());

        ApiException todayEx = assertThrows(ApiException.class, () -> visitController.today(1, dentist2));
        assertEquals(403, todayEx.getStatus());

        // 前台查看就诊记录（用于核对开单）：可访问但主诉与诊断已脱敏为 null
        Visit receptionView = visitController.one(v.getVisitId(), reception);
        assertNull(receptionView.getChiefComplaint(), "前台不可见患者主诉");
        assertNull(receptionView.getDiagnosis(), "前台不可见临床诊断");
    }

    @Test
    void redisCacheAsideHitsInvalidatesAfterCommitAndLuaLimitsSms() {
        if (!cache.isActive()) {
            return;
        }
        cache.evictPrefixNow("adc:cache:");
        cache.resetStats();

        LocalDate targetDate = LocalDate.now().plusDays(15);
        List<AvailabilitySlot> first = appointments.findSlots(targetDate, 1, List.of(1), 30);
        long missesAfterFirst = ((Number) cache.stats().get("misses")).longValue();
        long hitsAfterFirst = ((Number) cache.stats().get("hits")).longValue();
        assertEquals(1L, missesAfterFirst);
        assertEquals(0L, hitsAfterFirst);

        List<AvailabilitySlot> second = appointments.findSlots(targetDate, 1, List.of(1), 30);
        long hitsAfterSecond = ((Number) cache.stats().get("hits")).longValue();
        assertEquals(1L, hitsAfterSecond, "第二次查询相同可约时段应直接命中 Redis Cache-Aside");
        assertEquals(first.size(), second.size());

        // 写入预约后，事务提交应触发对应日期缓存失效
        if (!first.isEmpty()) {
            Patient p = createTempPatient("缓存失效验证");
            AvailabilitySlot s = first.get(0);
            AppointmentResult created = appointments.create(new AppointmentCreateRequest(
                    p.getPatientId(), s.employeeId(), s.clinicId(), s.start(), 30, "电话", List.of(1), "cache-test"));
            List<AvailabilitySlot> third = appointments.findSlots(targetDate, 1, List.of(1), 30);
            assertEquals(first.size() - 1, third.size(), "新建预约提交后应精准失效当日缓存，立刻少 1 个时段");
            appointments.changeStatus(created.appointment().getAppointmentId(), Appointment.CANCELLED, "测试清理");
        }

        // Redis Lua 原子限流：同一手机号连续两次发码，第二次必 429
        String phone = "137" + String.format("%08d", Math.abs(UUID.randomUUID().hashCode()) % 100_000_000);
        smsCodes.issue(phone);
        ApiException ex = assertThrows(ApiException.class, () -> smsCodes.issue(phone));
        assertEquals(429, ex.getStatus());
    }

    @SuppressWarnings("unchecked")
    private BigDecimal clinicRevenue(LocalDate day, int clinicId) {
        Map<String, Object> rep = reports.cancellation(day, day, clinicId);
        List<Map<String, Object>> byClinic = (List<Map<String, Object>>) rep.get("byClinic");
        return byClinic.stream()
                .filter(r -> ((Number) r.get("clinicId")).intValue() == clinicId)
                .map(r -> (BigDecimal) r.get("revenue"))
                .findFirst()
                .orElse(BigDecimal.ZERO);
    }

    private BigDecimal dentistQuarterRevenue(int year, int quarter, int employeeId) {
        return reports.quarter(year, quarter).stream()
                .filter(r -> ((Number) r.get("employeeId")).intValue() == employeeId)
                .map(r -> (BigDecimal) r.get("revenue"))
                .findFirst()
                .orElse(BigDecimal.ZERO);
    }
}
