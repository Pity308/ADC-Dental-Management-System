package com.adc.application.dto;

/**
 * 预约-治疗项目关联行（用于批量回填预约列表，消除 N+1 查询）。
 */
public record AppointmentTreatmentRow(Integer appointmentId, Integer itemId) {
}
