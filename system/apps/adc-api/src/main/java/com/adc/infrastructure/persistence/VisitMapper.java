package com.adc.infrastructure.persistence;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.adc.application.dto.VisitLedgerRow;
import com.adc.domain.model.Visit;
import com.adc.domain.model.VisitTreatment;

/**
 * 就诊数据映射器。
 */
@Mapper
public interface VisitMapper {

    Visit findById(@Param("visitId") Integer visitId);

    /** 行级排他锁（FOR UPDATE OF v）：用于追加治疗与确认冻结并发串行化。 */
    Visit findByIdForUpdate(@Param("visitId") Integer visitId);

    Visit findByAppointment(@Param("appointmentId") Integer appointmentId);

    /** 牙医工作台的当日就诊列表。 */
    List<Visit> findByDentistAndDate(@Param("employeeId") Integer employeeId,
                                     @Param("dayStart") LocalDateTime dayStart,
                                     @Param("dayEnd") LocalDateTime dayEnd);

    /** 某天某诊所的就诊列表（前台开单入口），带是否已开单。 */
    List<Visit> findByDay(@Param("dayStart") LocalDateTime dayStart,
                          @Param("dayEnd") LocalDateTime dayEnd,
                          @Param("clinicId") Integer clinicId);

    List<VisitTreatment> findTreatments(@Param("visitId") Integer visitId);

    /** 批量取多条就诊记录的治疗明细，消除列表页 N+1 查询。 */
    List<VisitTreatment> findTreatmentsByVisitIds(@Param("visitIds") List<Integer> visitIds);

    /** 某患者的全部就诊，按到诊时间倒序；患者端与牙医端共用。 */
    List<Visit> findByPatient(@Param("patientId") Integer patientId);

    /** 某牙医一段时间内的就诊（牙医端"我接诊过的患者"聚合用）。 */
    List<Visit> findByDentistRange(@Param("employeeId") Integer employeeId,
                                   @Param("from") LocalDateTime from,
                                   @Param("to") LocalDateTime to);

    /** 前台就诊流水：一天（可限诊所）的金额汇总，不含诊断与明细。 */
    List<VisitLedgerRow> findLedger(@Param("dayStart") LocalDateTime dayStart,
                                    @Param("dayEnd") LocalDateTime dayEnd,
                                    @Param("clinicId") Integer clinicId);

    int insert(Visit visit);

    int insertTreatment(VisitTreatment t);

    int complete(@Param("visitId") Integer visitId, @Param("endTime") LocalDateTime endTime);

    int updateComplaint(@Param("visitId") Integer visitId,
                        @Param("chiefComplaint") String chiefComplaint,
                        @Param("diagnosis") String diagnosis);

    /** 患者是否还有未结清的结算单（未结清单提示依据）。 */
    int countUnsettledStatements(@Param("patientId") Integer patientId);

    LocalDate findArrivalDate(@Param("visitId") Integer visitId);
}
