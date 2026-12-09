package com.novel.system.service.quota;

import com.novel.system.config.RedisKeyProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisQuotaServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    /** 模拟 Redis 计数器 */
    private final Map<String, Long> store = new HashMap<>();

    private static final String USER = "user-1";
    private static final int DAILY_LIMIT = 3;
    private static final int CONCURRENT_LIMIT = 2;

    private RedisQuotaService quotaService;

    @BeforeEach
    void setUp() {
        store.clear();
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        lenient().when(valueOps.increment(anyString())).thenAnswer(inv ->
                store.merge((String) inv.getArgument(0), 1L, Long::sum));
        lenient().when(valueOps.get(anyString())).thenAnswer(inv -> {
            Long v = store.get(inv.getArgument(0));
            return v == null ? null : String.valueOf(v);
        });
        lenient().when(valueOps.decrement(anyString())).thenAnswer(inv ->
                store.merge((String) inv.getArgument(0), -1L, Long::sum));
        lenient().when(redisTemplate.expire(anyString(), any(Duration.class))).thenReturn(true);

        quotaService = new RedisQuotaService(
                redisTemplate, new RedisKeyProvider("xpb:"), DAILY_LIMIT, CONCURRENT_LIMIT);
    }

    @Test
    void acquire_withinLimits_isAllowed() {
        QuotaDecision decision = quotaService.acquire(USER);

        assertTrue(decision.allowed());
        assertNull(decision.reason());
        assertEquals(1, decision.dailyUsed());
        assertEquals(1, decision.concurrentRunning());
    }

    @Test
    void acquire_beyondDailyLimit_isDeniedAndCountersRolledBack() {
        for (int i = 0; i < DAILY_LIMIT; i++) {
            assertTrue(quotaService.acquire(USER).allowed());
            quotaService.release(USER);
        }

        QuotaDecision denied = quotaService.acquire(USER);

        assertFalse(denied.allowed());
        assertNotNull(denied.reason());
        assertTrue(denied.reason().contains("当日生成次数"));
        // 被拒绝后当日计数回退到上限值，不会被本次拒绝继续累加
        assertEquals(DAILY_LIMIT, quotaService.usage(USER).dailyUsed());
    }

    @Test
    void acquire_beyondConcurrentLimit_isDenied() {
        assertTrue(quotaService.acquire(USER).allowed());
        assertTrue(quotaService.acquire(USER).allowed());

        QuotaDecision denied = quotaService.acquire(USER);

        assertFalse(denied.allowed());
        assertTrue(denied.reason().contains("并发生成任务数"));
        // 并发计数回退到上限值
        assertEquals(CONCURRENT_LIMIT, quotaService.usage(USER).concurrentRunning());
    }

    @Test
    void release_decrementsConcurrentCount() {
        quotaService.acquire(USER);
        quotaService.acquire(USER);

        quotaService.release(USER);

        assertEquals(1, quotaService.usage(USER).concurrentRunning());
    }

    @Test
    void release_doesNotGoNegative() {
        quotaService.release(USER);
        quotaService.release(USER);

        assertEquals(0, quotaService.usage(USER).concurrentRunning());
    }

    @Test
    void usage_doesNotConsumeQuota() {
        QuotaDecision usage = quotaService.usage(USER);

        assertTrue(usage.allowed());
        assertEquals(0, usage.dailyUsed());
        assertEquals(0, usage.concurrentRunning());
        // 只读查询不应写入任何计数
        assertTrue(store.isEmpty());
    }

    @Test
    void acquire_withNullUserId_isAllowedWithoutTouchingRedis() {
        QuotaDecision decision = quotaService.acquire(null);

        assertTrue(decision.allowed());
        assertTrue(store.isEmpty());
    }

    @Test
    void keys_useConfiguredPrefix() {
        quotaService.acquire(USER);

        assertTrue(store.keySet().stream().anyMatch(k -> k.startsWith("xpb:quota:daily:")));
        assertTrue(store.keySet().stream().anyMatch(k -> k.startsWith("xpb:quota:concurrent:")));
    }

    @Test
    void acquire_whenRedisFails_failsOpen() {
        when(valueOps.increment(anyString())).thenThrow(new RuntimeException("redis down"));

        QuotaDecision decision = quotaService.acquire(USER);

        assertTrue(decision.allowed());
    }
}
