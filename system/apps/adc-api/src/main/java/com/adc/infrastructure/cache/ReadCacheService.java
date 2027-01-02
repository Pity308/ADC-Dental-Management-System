package com.adc.infrastructure.cache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnectionCommands;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 轻量 Redis Cache-Aside 读缓存服务（带三大缓存防护 + 事务提交后精准失效 + 无 Redis 优雅降级）。
 *
 * <ul>
 *   <li><b>防缓存穿透</b>：空集合（如当天无排班/无空档）同样缓存为 {@code []}，配短 TTL（默认 20s）；</li>
 *   <li><b>防缓存雪崩</b>：正常数据 TTL 叠加 0~25% 随机抖动，打散过期峰值；</li>
 *   <li><b>防缓存击穿</b>：基于分段锁（64 桶 ReentrantLock）做单机 singleflight，回源后双检 Redis；</li>
 *   <li><b>防脏读覆盖</b>：在 {@code @Transactional} 写事务中注册 {@code afterCommit} 回调删缓存，
 *       避免事务未提交前删缓存被并发读把旧值重新灌回；</li>
 *   <li><b>非阻塞前缀清理</b>：使用 {@code SCAN} 游标删除前缀，绝不执行阻塞单线程的 {@code KEYS *}；</li>
 *   <li><b>优雅降级</b>：Redis 未启用或临时不可达时自动回源 PostgreSQL，业务接口零报错。</li>
 * </ul>
 */
@Service
public class ReadCacheService {

    private static final Logger log = LoggerFactory.getLogger(ReadCacheService.class);
    private static final int LOCK_STRIPES = 64;

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final long emptyTtlSeconds;

    private final ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong evictions = new AtomicLong();
    private final AtomicLong fallbackErrors = new AtomicLong();

    @Autowired
    public ReadCacheService(@Autowired(required = false) StringRedisTemplate redis,
                            ObjectMapper objectMapper,
                            @Value("${adc.redis.enabled:true}") boolean enabled,
                            @Value("${adc.cache.empty-ttl-seconds:20}") long emptyTtlSeconds) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
        this.emptyTtlSeconds = Math.max(emptyTtlSeconds, 5);
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new ReentrantLock();
        }
    }

    /** 构造一个显式关闭缓存的空实现，供纯单元测试使用。 */
    public static ReadCacheService disabled() {
        return new ReadCacheService(null, new ObjectMapper(), false, 20);
    }

    public boolean isActive() {
        return enabled && redis != null;
    }

    /**
     * Cache-Aside 读取：先查 Redis，未命中则按 key 分段加锁回源并写回。
     */
    public <T> T getOrLoad(String key, TypeReference<T> typeRef, long ttlSeconds, Supplier<T> loader) {
        if (!isActive()) {
            return loader.get();
        }
        T cached = tryGet(key, typeRef);
        if (cached != null) {
            hits.incrementAndGet();
            return cached;
        }

        ReentrantLock lock = locks[Math.floorMod(key.hashCode(), LOCK_STRIPES)];
        lock.lock();
        try {
            // Double-Check：等待锁期间可能已被前一个线程回源写入
            T again = tryGet(key, typeRef);
            if (again != null) {
                hits.incrementAndGet();
                return again;
            }
            misses.incrementAndGet();
            T fresh = loader.get();
            if (fresh != null) {
                trySet(key, fresh, ttlSeconds);
            }
            return fresh;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 事务提交后按精确 key 删缓存；不在事务中则立即删除。
     */
    public void evictAfterCommit(String... keys) {
        if (!isActive() || keys == null || keys.length == 0) {
            return;
        }
        Runnable action = () -> evictKeysNow(List.of(keys));
        runAfterCommitOrNow(action);
    }

    /**
     * 事务提交后按前缀通过 SCAN 删除匹配缓存；不在事务中则立即执行。
     */
    public void evictByPrefixAfterCommit(String... prefixes) {
        if (!isActive() || prefixes == null || prefixes.length == 0) {
            return;
        }
        Runnable action = () -> {
            for (String prefix : prefixes) {
                if (prefix != null && !prefix.isBlank()) {
                    evictPrefixNow(prefix);
                }
            }
        };
        runAfterCommitOrNow(action);
    }

    /** 立即按前缀删除（用于手工清理或测试验证）。 */
    public void evictPrefixNow(String prefix) {
        if (!isActive()) {
            return;
        }
        try {
            ScanOptions opts = ScanOptions.scanOptions().match(prefix + "*").count(100).build();
            List<String> batch = new ArrayList<>();
            try (Cursor<String> cursor = redis.scan(opts)) {
                while (cursor.hasNext()) {
                    batch.add(cursor.next());
                    if (batch.size() >= 100) {
                        redis.delete(batch);
                        evictions.addAndGet(batch.size());
                        batch.clear();
                    }
                }
            }
            if (!batch.isEmpty()) {
                redis.delete(batch);
                evictions.addAndGet(batch.size());
            }
        } catch (RuntimeException ex) {
            fallbackErrors.incrementAndGet();
            log.warn("Redis 按前缀删缓存失败（{}），已忽略：{}", prefix, ex.getMessage());
        }
    }

    public void evictKeysNow(Collection<String> keys) {
        if (!isActive() || keys == null || keys.isEmpty()) {
            return;
        }
        try {
            Long deleted = redis.delete(keys);
            if (deleted != null) {
                evictions.addAndGet(deleted);
            }
        } catch (RuntimeException ex) {
            fallbackErrors.incrementAndGet();
            log.warn("Redis 删缓存失败，已忽略：{}", ex.getMessage());
        }
    }

    /** 清零内存统计指标（便于压测前归零观测）。 */
    public void resetStats() {
        hits.set(0);
        misses.set(0);
        evictions.set(0);
        fallbackErrors.set(0);
    }

    /** 暴露给健康检查与压测脚本的实时缓存指标。 */
    public Map<String, Object> stats() {
        long h = hits.get();
        long m = misses.get();
        long total = h + m;
        double rate = total == 0 ? 0.0 : Math.round((h * 1000.0) / total) / 10.0;

        boolean redisUp = false;
        if (isActive()) {
            try {
                String pong = redis.execute((RedisCallback<String>) RedisConnectionCommands::ping);
                redisUp = "PONG".equalsIgnoreCase(pong);
            } catch (RuntimeException ex) {
                redisUp = false;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("redisUp", redisUp);
        out.put("hits", h);
        out.put("misses", m);
        out.put("hitRatePct", rate);
        out.put("evictions", evictions.get());
        out.put("fallbackErrors", fallbackErrors.get());
        return out;
    }

    // ------------------------------------------------------------------

    private void runAfterCommitOrNow(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private <T> T tryGet(String key, TypeReference<T> typeRef) {
        try {
            String raw = redis.opsForValue().get(key);
            if (raw == null) {
                return null;
            }
            return objectMapper.readValue(raw, typeRef);
        } catch (Exception ex) {
            fallbackErrors.incrementAndGet();
            log.debug("Redis 读缓存失败（{}），降级直查 DB：{}", key, ex.getMessage());
            return null;
        }
    }

    private void trySet(String key, Object value, long ttlSeconds) {
        try {
            String json = objectMapper.writeValueAsString(value);
            long effectiveTtl;
            if (value instanceof Collection<?> c && c.isEmpty()) {
                effectiveTtl = emptyTtlSeconds;
            } else {
                long base = Math.max(ttlSeconds, 5);
                long jitter = ThreadLocalRandom.current().nextLong(0, Math.max(2, base / 4));
                effectiveTtl = base + jitter;
            }
            redis.opsForValue().set(key, json, Duration.ofSeconds(effectiveTtl));
        } catch (Exception ex) {
            fallbackErrors.incrementAndGet();
            log.debug("Redis 写缓存失败（{}），已降级忽略：{}", key, ex.getMessage());
        }
    }
}
