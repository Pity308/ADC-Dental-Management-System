package com.adc.web;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.adc.common.ApiException;
import com.adc.config.PublicApi;
import com.adc.domain.model.Clinic;
import com.adc.infrastructure.cache.ReadCacheService;
import com.adc.infrastructure.persistence.ClinicMapper;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 诊所查询（只读部分，接入 Redis Cache-Aside，诊所档案变更后事务提交自动失效）。
 */
@PublicApi
@RestController
@RequestMapping("/api/clinics")
public class ClinicController {

    private static final TypeReference<List<Clinic>> CLINIC_LIST_TYPE = new TypeReference<>() {};

    private final ClinicMapper clinics;
    private final ReadCacheService cache;
    private final long referenceTtlSeconds;

    public ClinicController(ClinicMapper clinics,
                            ReadCacheService cache,
                            @Value("${adc.cache.reference-ttl-seconds:300}") long referenceTtlSeconds) {
        this.clinics = clinics;
        this.cache = cache;
        this.referenceTtlSeconds = referenceTtlSeconds;
    }

    @GetMapping
    public List<Clinic> list() {
        return cache.getOrLoad("adc:cache:clinics:all", CLINIC_LIST_TYPE, referenceTtlSeconds, clinics::findAll);
    }

    @GetMapping("/{id}")
    public Clinic one(@PathVariable Integer id) {
        Clinic clinic = clinics.findById(id);
        if (clinic == null) {
            throw ApiException.notFound("诊所不存在");
        }
        return clinic;
    }
}
