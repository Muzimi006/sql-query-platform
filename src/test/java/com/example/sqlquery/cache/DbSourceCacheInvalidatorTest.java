package com.example.sqlquery.cache;

import com.example.sqlquery.infra.ConnectionManager;
import com.example.sqlquery.infra.SchemaIntrospector;
import com.example.sqlquery.metrics.SqlPlatformMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 延迟双删：兜「先更库后删缓存」下的旧值回填窗口。
 *
 * <h2>为什么要有这一层</h2>
 *
 * <p>回源者在缓存 miss 后读到的旧值，可能在「配置已更新、缓存已删」之后才写回 ——
 * 脏值回填后没有任何机制清它，只能等 TTL（30 分钟）。第一次删除后的 1 秒再删一次，
 * 把这个窗口从「最多 30 分钟」缩到「1 秒内的回填」。
 */
class DbSourceCacheInvalidatorTest {

    private static final Long DATA_SOURCE_ID = 7L;

    private DbSourceCacheInvalidator invalidator;
    private StringRedisTemplate redisTemplate;
    private SqlPlatformMetrics metrics;
    private SimpleMeterRegistry registry;
    private ScheduledExecutorService executor;

    private void setUp() {
        redisTemplate = Mockito.mock(StringRedisTemplate.class);
        registry = new SimpleMeterRegistry();
        metrics = new SqlPlatformMetrics(registry);
        executor = Mockito.mock(ScheduledExecutorService.class);
        invalidator = new DbSourceCacheInvalidator(redisTemplate,
                Mockito.mock(ConnectionManager.class), metrics,
                Mockito.mock(SchemaIntrospector.class), executor);
    }

    @Test
    @DisplayName("⭐ 变更后必须调度一次延迟删除：1 秒后对同一个键再 DEL 一次")
    void invalidationMustScheduleDelayedDelete() {
        setUp();
        Mockito.when(executor.schedule(Mockito.any(Runnable.class), eq(1000L), eq(TimeUnit.MILLISECONDS)))
                .thenReturn(null);

        invalidator.invalidateEverywhere(DATA_SOURCE_ID);

        ArgumentCaptor<Runnable> captor = ArgumentCaptor.forClass(Runnable.class);
        Mockito.verify(executor).schedule(captor.capture(), eq(1000L), eq(TimeUnit.MILLISECONDS));
        // 执行第二次删除：必须真的对同一个缓存键 DEL，并留下计数
        captor.getValue().run();
        Mockito.verify(redisTemplate, Mockito.times(2)).delete("datasource:" + DATA_SOURCE_ID);
        assertEquals(1.0, registry.get("datasource.cache.delayed-delete").counter().count(),
                "第二次删除执行后必须留痕") ;
    }

    @Test
    @DisplayName("同一次变更只补删一次（排队集合去重），不堆叠")
    void repeatedInvalidationMustDeduplicate() {
        setUp();

        invalidator.invalidateEverywhere(DATA_SOURCE_ID);
        invalidator.invalidateEverywhere(DATA_SOURCE_ID);

        Mockito.verify(executor, Mockito.times(1))
                .schedule(Mockito.any(Runnable.class), eq(1000L), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    @DisplayName("广播接收端（evictLocal）不调度延迟删除：删一次已经是全局动作")
    void localEvictMustNotSchedule() {
        setUp();

        invalidator.evictLocal(DATA_SOURCE_ID);

        Mockito.verify(executor, Mockito.never())
                .schedule(Mockito.any(Runnable.class), anyLong(), Mockito.any(TimeUnit.class));
    }

    @Test
    @DisplayName("广播失败也要补删：回填是全局的，与广播无关")
    void broadcastFailureMustStillScheduleDelayedDelete() {
        setUp();
        Mockito.when(redisTemplate.convertAndSend(anyString(), anyString()))
                .thenThrow(new RuntimeException("Redis 不可用"));

        invalidator.invalidateEverywhere(DATA_SOURCE_ID);

        Mockito.verify(executor, Mockito.times(1))
                .schedule(Mockito.any(Runnable.class), eq(1000L), eq(TimeUnit.MILLISECONDS));
    }
}
