package com.novel.system.service.quota;

import com.novel.system.config.RedisKeyProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 基于 Redis 的按用户配额实现。
 *
 * <p>计数键统一带 {@code xpb:} 前缀，与部署环境的 Redis ACL 授权范围一致。
 *
 * <p><b>降级策略</b>：Redis 不可用时按「放行」处理并记录 WARN。
 * 配额属于成本护栏而非业务正确性的一部分，若因存储故障导致全部创作被拒，
 * 对可用性的损害大于对配额精确性的损害，因此这里选择 fail-open。
 */
@Slf4j
@Service
public class RedisQuotaService implements QuotaService {

    private final StringRedisTemplate redisTemplate;
    private final RedisKeyProvider redisKeys;
    private final int dailyLimit;
    private final int concurrentLimit;

    public RedisQuotaService(StringRedisTemplate redisTemplate,
                             RedisKeyProvider redisKeys,
                             @Value("${novel.quota.daily-max:200}") int dailyLimit,
                             @Value("${novel.quota.concurrent-max:2}") int concurrentLimit) {
        this.redisTemplate = redisTemplate;
        this.redisKeys = redisKeys;
        this.dailyLimit = dailyLimit;
        this.concurrentLimit = concurrentLimit;
    }

    @Override
    public QuotaDecision acquire(String userId) {
        if (userId == null || userId.isBlank()) {
            // 未识别用户身份时不参与配额统计
            return QuotaDecision.allow(0, dailyLimit, 0, concurrentLimit);
        }
        try {
            String dailyKey = dailyKey(userId);
            String concurrentKey = concurrentKey(userId);

            long dailyUsed = increment(dailyKey, durationUntilEndOfDay());
            long concurrent = increment(concurrentKey, Duration.ofHours(1));

            if (dailyUsed > dailyLimit) {
                rollback(dailyKey, concurrentKey);
                return QuotaDecision.deny(
                        String.format("当日生成次数已达上限（%d 次），请明日再试", dailyLimit),
                        dailyUsed, dailyLimit, concurrent, concurrentLimit);
            }
            if (concurrent > concurrentLimit) {
                rollback(dailyKey, concurrentKey);
                return QuotaDecision.deny(
                        String.format("并发生成任务数已达上限（%d 个），请等待当前任务完成", concurrentLimit),
                        dailyUsed, dailyLimit, concurrent, concurrentLimit);
            }
            return QuotaDecision.allow(dailyUsed, dailyLimit, concurrent, concurrentLimit);
        } catch (Exception e) {
            log.warn("配额检查失败，本次按放行处理: userId={}, error={}", userId, e.getMessage());
            return QuotaDecision.allow(0, dailyLimit, 0, concurrentLimit);
        }
    }

    @Override
    public void release(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        try {
            String concurrentKey = concurrentKey(userId);
            String current = redisTemplate.opsForValue().get(concurrentKey);
            long value = current == null ? 0L : Long.parseLong(current);
            if (value > 0) {
                redisTemplate.opsForValue().decrement(concurrentKey);
            }
        } catch (Exception e) {
            log.warn("释放并发配额失败: userId={}, error={}", userId, e.getMessage());
        }
    }

    @Override
    public QuotaDecision usage(String userId) {
        if (userId == null || userId.isBlank()) {
            return QuotaDecision.allow(0, dailyLimit, 0, concurrentLimit);
        }
        try {
            String daily = redisTemplate.opsForValue().get(dailyKey(userId));
            String concurrent = redisTemplate.opsForValue().get(concurrentKey(userId));
            return QuotaDecision.allow(
                    daily == null ? 0L : Long.parseLong(daily),
                    dailyLimit,
                    concurrent == null ? 0L : Long.parseLong(concurrent),
                    concurrentLimit);
        } catch (Exception e) {
            log.warn("查询配额用量失败: userId={}, error={}", userId, e.getMessage());
            return QuotaDecision.allow(0, dailyLimit, 0, concurrentLimit);
        }
    }

    private long increment(String key, Duration ttl) {
        Long value = redisTemplate.opsForValue().increment(key);
        long current = value == null ? 0L : value;
        if (current == 1L && ttl != null && !ttl.isZero() && !ttl.isNegative()) {
            redisTemplate.expire(key, ttl);
        }
        return current;
    }

    /**
     * 拒绝时回滚本次占用的两个计数，使配额值停留在阈值上而非被本次拒绝累加。
     */
    private void rollback(String dailyKey, String concurrentKey) {
        decrementIfPositive(dailyKey);
        decrementIfPositive(concurrentKey);
    }

    private void decrementIfPositive(String key) {
        String current = redisTemplate.opsForValue().get(key);
        long value = current == null ? 0L : Long.parseLong(current);
        if (value > 0) {
            redisTemplate.opsForValue().decrement(key);
        }
    }

    private String dailyKey(String userId) {
        return redisKeys.quotaDaily() + userId + ":" + LocalDate.now();
    }

    private String concurrentKey(String userId) {
        return redisKeys.quotaConcurrent() + userId;
    }

    private Duration durationUntilEndOfDay() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime endOfDay = LocalDate.now().plusDays(1).atStartOfDay();
        return Duration.between(now, endOfDay);
    }
}
