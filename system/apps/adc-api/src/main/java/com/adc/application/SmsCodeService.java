package com.adc.application;

import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import com.adc.common.ApiException;

/**
 * 手机验证码与防刷限流服务。
 *
 * <p>双层实现：
 * <ol>
 *   <li><b>主路径（Redis + Lua 原子脚本）</b>：在一个 Lua 脚本里原子完成
 *       「ZSET 滑动窗口清理 → 60s 冷却校验 → 1 小时次数上限校验 → 写入新时间戳与 TTL 验证码」，
 *       多实例部署下零并发竞态、自动过期无内存泄漏；校验通过时用 Lua 比对并删除（防并发重放）；</li>
 *   <li><b>兜底路径（有界 TTL 内存表）</b>：Redis 未开启或临时不可达时自动降级，
 *       采用 {@code ConcurrentHashMap.compute} 原子限流 + 定期清理过期条目 + 10,000 条硬上限，
 *       彻底杜绝无限增长引发 OOM。</li>
 * </ol>
 */
@Service
public class SmsCodeService {

    private static final Logger log = LoggerFactory.getLogger(SmsCodeService.class);

    private static final int LOCAL_MAX_ENTRIES = 10_000;
    private static final long HOUR_MILLIS = 3_600_000L;

    /**
     * Redis 原子发码 Lua 脚本：
     * KEYS[1] = adc:sms:rl:{phone} (ZSET, score=nowMs, member=nowMs-rand)
     * KEYS[2] = adc:sms:code:{phone} (STRING, EX=ttlSec)
     * ARGV[1] = nowMs, ARGV[2] = resendMs, ARGV[3] = hourMs, ARGV[4] = hourlyLimit,
     * ARGV[5] = code, ARGV[6] = ttlSec, ARGV[7] = uniqueMember
     * 返回：0 表示放行；>0 表示需等待的秒数；-1 表示触发小时级防刷上限。
     */
    private static final DefaultRedisScript<Long> ISSUE_SCRIPT = new DefaultRedisScript<>(
            """
            local rlKey = KEYS[1]
            local codeKey = KEYS[2]
            local nowMs = tonumber(ARGV[1])
            local resendMs = tonumber(ARGV[2])
            local hourMs = tonumber(ARGV[3])
            local hourlyLimit = tonumber(ARGV[4])
            local code = ARGV[5]
            local ttlSec = tonumber(ARGV[6])
            local member = ARGV[7]

            redis.call('ZREMRANGEBYSCORE', rlKey, '-inf', nowMs - hourMs)

            local latest = redis.call('ZREVRANGE', rlKey, 0, 0, 'WITHSCORES')
            if #latest >= 2 then
                local lastMs = tonumber(latest[2])
                if nowMs - lastMs < resendMs then
                    return math.floor((resendMs - (nowMs - lastMs)) / 1000) + 1
                end
            end

            local count = redis.call('ZCARD', rlKey)
            if count >= hourlyLimit then
                return -1
            end

            redis.call('ZADD', rlKey, nowMs, member)
            redis.call('PEXPIRE', rlKey, hourMs)
            redis.call('SET', codeKey, code, 'EX', ttlSec)
            return 0
            """,
            Long.class
    );

    /**
     * Redis 原子校验并消费验证码 Lua 脚本：
     * 返回 1=校验通过并已删除；0=不存在或已过期；-1=验证码不匹配。
     */
    private static final DefaultRedisScript<Long> VERIFY_SCRIPT = new DefaultRedisScript<>(
            """
            local v = redis.call('GET', KEYS[1])
            if not v then
                return 0
            end
            if v ~= ARGV[1] then
                return -1
            end
            redis.call('DEL', KEYS[1])
            return 1
            """,
            Long.class
    );

    private final boolean demoEnabled;
    private final String demoCode;
    private final long ttlSeconds;
    private final long resendSeconds;
    private final int hourlyLimit;
    private final boolean redisEnabled;
    private final StringRedisTemplate redis;
    private final SecureRandom random = new SecureRandom();

    private final Map<String, Entry> localCodes = new ConcurrentHashMap<>();
    private final Map<String, Long> localLastSentAt = new ConcurrentHashMap<>();
    private final AtomicInteger localWriteOps = new AtomicInteger();

    private record Entry(String code, long expireAtMillis) {
    }

    /** 签发结果。演示模式下 code 会回显，真实模式下为 null。 */
    public record Issued(String code, long ttlSeconds, boolean demo) {
    }

    @Autowired
    public SmsCodeService(@Value("${adc.sms.demo-enabled:true}") boolean demoEnabled,
                          @Value("${adc.sms.demo-code:123456}") String demoCode,
                          @Value("${adc.sms.ttl-seconds:300}") long ttlSeconds,
                          @Value("${adc.sms.resend-seconds:60}") long resendSeconds,
                          @Value("${adc.sms.hourly-limit:5}") int hourlyLimit,
                          @Value("${adc.redis.enabled:true}") boolean redisEnabled,
                          @Autowired(required = false) StringRedisTemplate redis) {
        this.demoEnabled = demoEnabled;
        this.demoCode = demoCode == null ? "123456" : demoCode.trim();
        this.ttlSeconds = ttlSeconds;
        this.resendSeconds = resendSeconds;
        this.hourlyLimit = Math.max(hourlyLimit, 1);
        this.redisEnabled = redisEnabled;
        this.redis = redis;
    }

    /** 便捷构造器（供不依赖 Redis 的单元测试使用）。 */
    public SmsCodeService(boolean demoEnabled, String demoCode, long ttlSeconds, long resendSeconds) {
        this(demoEnabled, demoCode, ttlSeconds, resendSeconds, 5, false, null);
    }

    /** 发码：同手机号 60 秒内限 1 次，1 小时内限 hourlyLimit 次。 */
    public Issued issue(String phone) {
        String p = normalize(phone);
        if (p.isEmpty()) {
            throw ApiException.badRequest("手机号不能为空");
        }
        String code = demoEnabled ? demoCode : String.format("%06d", random.nextInt(1_000_000));
        long now = System.currentTimeMillis();

        if (redisEnabled && redis != null) {
            try {
                String member = now + "-" + random.nextInt(1_000_000);
                Long rc = redis.execute(
                        ISSUE_SCRIPT,
                        List.of("adc:sms:rl:" + p, "adc:sms:code:" + p),
                        String.valueOf(now),
                        String.valueOf(resendSeconds * 1000L),
                        String.valueOf(HOUR_MILLIS),
                        String.valueOf(hourlyLimit),
                        code,
                        String.valueOf(ttlSeconds),
                        member
                );
                if (rc != null && rc > 0) {
                    throw new ApiException(429, "TOO_MANY_REQUESTS",
                            "请求过于频繁，请 " + rc + " 秒后再试");
                }
                if (rc != null && rc == -1L) {
                    throw new ApiException(429, "TOO_MANY_REQUESTS",
                            "该手机号一小时内获取验证码次数已达上限，请稍后再试");
                }
                return new Issued(demoEnabled ? code : null, ttlSeconds, demoEnabled);
            } catch (ApiException e) {
                throw e;
            } catch (RuntimeException ex) {
                log.warn("Redis 验证码限流不可用，降级为有界本地限流：{}", ex.getMessage());
            }
        }

        issueLocally(p, code, now);
        return new Issued(demoEnabled ? code : null, ttlSeconds, demoEnabled);
    }

    /**
     * 校验。
     * <p>演示模式接受固定演示码（否则服务重启后演示会卡住）；
     * 非演示模式必须与签发的一致、未过期且一次性消费。
     */
    public void verify(String phone, String code) {
        String p = normalize(phone);
        String c = code == null ? "" : code.trim();
        if (c.isEmpty()) {
            throw ApiException.badRequest("请填写短信验证码");
        }
        if (demoEnabled && demoCode.equals(c)) {
            return;
        }

        if (redisEnabled && redis != null) {
            try {
                Long rc = redis.execute(VERIFY_SCRIPT, List.of("adc:sms:code:" + p), c);
                if (rc != null) {
                    if (rc == 1L) {
                        return;
                    }
                    if (rc == -1L) {
                        throw ApiException.badRequest("验证码不正确");
                    }
                    throw ApiException.badRequest("验证码不存在或已过期，请重新获取");
                }
            } catch (ApiException e) {
                throw e;
            } catch (RuntimeException ex) {
                log.warn("Redis 验证码校验不可用，降级查本地缓存：{}", ex.getMessage());
            }
        }

        Entry e = localCodes.get(p);
        if (e == null) {
            throw ApiException.badRequest("请先获取短信验证码");
        }
        if (System.currentTimeMillis() > e.expireAtMillis()) {
            localCodes.remove(p, e);
            throw ApiException.badRequest("验证码已过期，请重新获取");
        }
        if (!e.code.equals(c)) {
            throw ApiException.badRequest("验证码不正确");
        }
        if (!localCodes.remove(p, e)) {
            throw ApiException.badRequest("验证码已失效，请重新获取");
        }
    }

    /** 暴露给测试检查本地兜底表大小是否受有界清理控制。 */
    int localEntryCount() {
        return localCodes.size() + localLastSentAt.size();
    }

    private void issueLocally(String phone, String code, long now) {
        if ((localWriteOps.incrementAndGet() & 63) == 0 || localLastSentAt.size() >= LOCAL_MAX_ENTRIES) {
            evictExpiredLocal(now);
        }
        AtomicLong waitSec = new AtomicLong(-1);
        localLastSentAt.compute(phone, (k, last) -> {
            if (last != null && now - last < resendSeconds * 1000L) {
                waitSec.set((resendSeconds * 1000L - (now - last)) / 1000L + 1L);
                return last;
            }
            return now;
        });
        if (waitSec.get() > 0) {
            throw new ApiException(429, "TOO_MANY_REQUESTS",
                    "请求过于频繁，请 " + waitSec.get() + " 秒后再试");
        }
        localCodes.put(phone, new Entry(code, now + ttlSeconds * 1000L));
    }

    private void evictExpiredLocal(long now) {
        localCodes.entrySet().removeIf(e -> now > e.getValue().expireAtMillis());
        long cutoff = now - Math.max(resendSeconds * 1000L, ttlSeconds * 1000L);
        localLastSentAt.entrySet().removeIf(e -> e.getValue() < cutoff);
        if (localLastSentAt.size() > LOCAL_MAX_ENTRIES) {
            localLastSentAt.clear();
        }
        if (localCodes.size() > LOCAL_MAX_ENTRIES) {
            localCodes.clear();
        }
    }

    private static String normalize(String phone) {
        return phone == null ? "" : phone.trim();
    }
}
