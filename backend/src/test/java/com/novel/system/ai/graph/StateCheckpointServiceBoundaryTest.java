package com.novel.system.ai.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.novel.system.config.RedisKeyProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 检查点服务（StateCheckpointService）的边界条件测试：
 * 空键集合、未知节点名、值为空、Redis 异常时加载/清理不炸。
 */
class StateCheckpointServiceBoundaryTest {

    private RedisTemplate<String, String> redisTemplate;
    private ValueOperations<String, String> valueOps;
    private StateCheckpointService service;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(RedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        service = new StateCheckpointService(
                redisTemplate,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                new RedisKeyProvider("xpb:"));
    }

    @Test
    void loadLatestCheckpoint_noMatchingKeys_returnsEmpty() {
        when(redisTemplate.keys("xpb:novel:checkpoint:n1:2:*")).thenReturn(Set.of());

        Optional<StateSnapshot> snap = service.loadLatestCheckpoint("n1", 2);

        assertFalse(snap.isPresent());
        verifyNoInteractions(valueOps);
    }

    @Test
    void loadLatestCheckpoint_onlyUnknownNodeNames_returnsEmpty() {
        // 键存在但节点名不在管线顺序（outline/writing/audit_router）里
        when(redisTemplate.keys("xpb:novel:checkpoint:n1:2:*")).thenReturn(Set.of(
                "xpb:novel:checkpoint:n1:2:some_future_node",
                "xpb:novel:checkpoint:n1:2:"));

        Optional<StateSnapshot> snap = service.loadLatestCheckpoint("n1", 2);

        assertFalse(snap.isPresent());
        verifyNoInteractions(valueOps);
    }

    @Test
    void loadLatestCheckpoint_valueAlreadyExpiredToNull_returnsEmpty() {
        when(redisTemplate.keys("xpb:novel:checkpoint:n1:2:*"))
                .thenReturn(Set.of("xpb:novel:checkpoint:n1:2:writing"));
        when(valueOps.get("xpb:novel:checkpoint:n1:2:writing")).thenReturn(null);

        Optional<StateSnapshot> snap = service.loadLatestCheckpoint("n1", 2);

        assertFalse(snap.isPresent());
    }

    @Test
    void loadLatestCheckpoint_redisThrowsDuringKeys_returnsEmptyNotCrash() {
        when(redisTemplate.keys(anyString()))
                .thenThrow(new RuntimeException("redis down"));

        Optional<StateSnapshot> snap =
                assertDoesNotThrow(() -> service.loadLatestCheckpoint("n1", 2));

        assertFalse(snap.isPresent());
    }

    @Test
    void saveCheckpoint_redisThrows_isSwallowed() {
        org.mockito.Mockito.doThrow(new RuntimeException("redis down"))
                .when(valueOps).set(anyString(), anyString(), any(java.time.Duration.class));
        NovelAgentState state = NovelAgentState.builder().novelId("n1").chapterNum(1).build();

        assertDoesNotThrow(() -> service.saveCheckpoint("writing", state));
    }

    @Test
    void clearCheckpoints_noMatchingKeys_deleteNotCalled() {
        when(redisTemplate.keys("xpb:novel:checkpoint:n1:9:*")).thenReturn(Set.of());

        service.clearCheckpoints("n1", 9);

        verify(redisTemplate, org.mockito.Mockito.never())
                .delete(org.mockito.ArgumentMatchers.<java.util.Collection<String>>any());
    }

    @Test
    void clearCheckpoints_allKeysDeleted() {
        Set<String> keys = Set.of(
                "xpb:novel:checkpoint:n1:9:outline",
                "xpb:novel:checkpoint:n1:9:writing");
        when(redisTemplate.keys("xpb:novel:checkpoint:n1:9:*")).thenReturn(keys);

        service.clearCheckpoints("n1", 9);

        verify(redisTemplate).delete(eq(keys));
    }
}
