package com.adc.web;

import java.time.LocalDate;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.adc.application.StaffPrincipal;
import com.adc.application.VisitService;
import com.adc.application.dto.DentistPatientRow;
import com.adc.application.dto.VisitLedgerRow;
import com.adc.common.ApiException;
import com.adc.config.RequireRole;
import com.adc.config.StaffAuthInterceptor;
import com.adc.domain.model.UserAccount;
import com.adc.domain.model.Visit;
import com.adc.web.dto.TreatmentAddRequest;
import com.adc.web.dto.VisitStartRequest;

/**
 * 就诊与治疗的边界类（牙医工作台）。
 * <p>
 * 权限边界（含横向越权防护）：
 * <ul>
 *   <li>读就诊列表前台也要（结算开单入口），但前台自动脱敏主诉与诊断字段；</li>
 *   <li>牙医只能查看和操作<b>本人接诊</b>的就诊记录，传同事 ID 一律 403；</li>
 *   <li>写治疗与确认冻结仅限接诊牙医本人与总部管理员。</li>
 * </ul>
 */
@RequireRole({UserAccount.ROLE_DENTIST, UserAccount.ROLE_RECEPTIONIST, UserAccount.ROLE_ADMIN})
@RestController
@RequestMapping("/api")
public class VisitController {

    private final VisitService visits;

    public VisitController(VisitService visits) {
        this.visits = visits;
    }

    /**
     * 前台「就诊流水」：时间、患者、诊所、金额。
     * <p>前台能看金额是为了对账与催缴；诊断与治疗明细不在这里，
     * 那是病史，只有接诊牙医与患者本人能看。
     */
    @RequireRole({UserAccount.ROLE_RECEPTIONIST, UserAccount.ROLE_ADMIN})
    @GetMapping("/visits/ledger")
    public List<VisitLedgerRow> ledger(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) Integer clinicId) {
        return visits.ledger(date, clinicId);
    }

    /**
     * 我接诊过的患者（牙医端「患者就诊记录」左栏）。
     * <p>牙医一律用票里的员工编号；总部可显式指定，便于演示时切换。
     */
    @RequireRole({UserAccount.ROLE_DENTIST, UserAccount.ROLE_ADMIN})
    @GetMapping("/dentist/patients")
    public List<DentistPatientRow> dentistPatients(
            @RequestParam(defaultValue = "90") int days,
            @RequestParam(required = false) Integer employeeId,
            @RequestAttribute(StaffAuthInterceptor.PRINCIPAL_ATTR) StaffPrincipal principal) {
        Integer target = principal.isDentist() ? principal.employeeId() : employeeId;
        if (target == null) {
            return List.of();
        }
        return visits.dentistPatients(target, days);
    }

    @RequireRole({UserAccount.ROLE_DENTIST, UserAccount.ROLE_ADMIN})
    @PostMapping("/visits")
    public ResponseEntity<Visit> start(
            @RequestBody VisitStartRequest req,
            @RequestAttribute(StaffAuthInterceptor.PRINCIPAL_ATTR) StaffPrincipal principal) {
        Visit v = visits.start(req, principal);
        return ResponseEntity.ok(v);
    }

    /**
     * 当日就诊列表（前台开单入口）：带 statementNo，未开单为 null。
     * 牙医视角仅返回本人接诊记录；前台视角脱敏主诉与诊断。
     */
    @GetMapping("/visits")
    public List<Visit> byDay(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) Integer clinicId,
            @RequestAttribute(StaffAuthInterceptor.PRINCIPAL_ATTR) StaffPrincipal principal) {
        List<Visit> list = visits.findByDay(date, clinicId);
        if (principal.isDentist()) {
            return list.stream()
                    .filter(v -> principal.employeeId().equals(v.getEmployeeId()))
                    .toList();
        }
        if (principal.isReceptionist()) {
            list.forEach(v -> VisitService.redactClinicalFieldsIfReception(v, principal));
        }
        return list;
    }

    @GetMapping("/visits/{id}")
    public Visit one(
            @PathVariable Integer id,
            @RequestAttribute(StaffAuthInterceptor.PRINCIPAL_ATTR) StaffPrincipal principal) {
        Visit v = visits.load(id);
        if (principal.isDentist() && !principal.employeeId().equals(v.getEmployeeId())) {
            throw ApiException.forbidden("只能查看本人接诊的就诊记录");
        }
        VisitService.redactClinicalFieldsIfReception(v, principal);
        return v;
    }

    /** 追加治疗行（扩展路径 5a：就诊期间追加 x 光、洗牙、抛光等）。 */
    @RequireRole({UserAccount.ROLE_DENTIST, UserAccount.ROLE_ADMIN})
    @PostMapping("/visits/{id}/treatments")
    public Visit addTreatment(
            @PathVariable Integer id,
            @RequestBody TreatmentAddRequest req,
            @RequestAttribute(StaffAuthInterceptor.PRINCIPAL_ATTR) StaffPrincipal principal) {
        return visits.addTreatment(id, req, principal);
    }

    /** 确认就诊：治疗行冻结（基本路径 7~8）。 */
    @RequireRole({UserAccount.ROLE_DENTIST, UserAccount.ROLE_ADMIN})
    @PostMapping("/visits/{id}/confirm")
    public Visit confirm(
            @PathVariable Integer id,
            @RequestAttribute(StaffAuthInterceptor.PRINCIPAL_ATTR) StaffPrincipal principal) {
        return visits.confirm(id, principal);
    }

    /** 牙医当日就诊列表（基本路径 1）：仅允许牙医本人或总部查询，禁止横向查看同事患者。 */
    @RequireRole({UserAccount.ROLE_DENTIST, UserAccount.ROLE_ADMIN})
    @GetMapping("/dentists/{employeeId}/visits/today")
    public List<Visit> today(
            @PathVariable Integer employeeId,
            @RequestAttribute(StaffAuthInterceptor.PRINCIPAL_ATTR) StaffPrincipal principal) {
        if (principal.isDentist() && !principal.employeeId().equals(employeeId)) {
            throw ApiException.forbidden("只能查看本人的当日就诊列表");
        }
        return visits.todayOfDentist(employeeId);
    }
}
