package com.example.sqlquery.metrics;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 指标定义本身的行为。
 *
 * <p>用 {@link SimpleMeterRegistry} 而不是起 Spring 上下文：
 * 这个类要验的是"指标名、标签、数值对不对"，跟 Spring 装配没关系，
 * 而装配错误（比如 {@code MeterRegistry} 没注入）会在应用启动时立刻暴露，
 * 用集成测试更合适。
 *
 * <p>这里守的是两个容易出问题的点：
 * <ol>
 *   <li><b>标签必须分开计数</b>：成功和失败的耗时混在一个时间线里，
 *       会把真实的慢查询掩盖掉；</li>
 *   <li><b>连接池指标必须能注销</b>：数据源可以被反复增删，
 *       不注销就是随操作次数增长的指标基数泄漏。</li>
 * </ol>
 */
class SqlPlatformMetricsTest {

    private SimpleMeterRegistry registry;
    private SqlPlatformMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new SqlPlatformMetrics(registry);
    }

    @Test
    @DisplayName("成功与失败的耗时分属两条时间线，不会互相掩盖")
    void successAndFailureDurationShouldBeTaggedSeparately() {
        metrics.recordQuerySuccess(10);
        metrics.recordQuerySuccess(20);
        metrics.recordQueryFailure(3);

        Timer success = registry.find(SqlPlatformMetrics.QUERY_DURATION).tag("outcome", "success").timer();
        Timer failed = registry.find(SqlPlatformMetrics.QUERY_DURATION).tag("outcome", "failed").timer();

        assertNotNull(success, "成功耗时的计时器没注册");
        assertNotNull(failed, "失败耗时的计时器没注册");
        assertEquals(2, success.count());
        assertEquals(1, failed.count());
        // 合并成一条的话，P50 会被那些"很快就失败"的请求拉到很低
        assertTrue(success.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS) > 0);
    }

    @Test
    @DisplayName("截断与限流各自独立计数")
    void truncationAndRateLimitShouldBeCountedSeparately() {
        metrics.recordQueryTruncated();
        metrics.recordQueryTruncated();
        metrics.recordRateLimited("query");

        Counter truncated = registry.find(SqlPlatformMetrics.QUERY_TRUNCATED).counter();
        Counter limited = registry.find(SqlPlatformMetrics.QUERY_RATE_LIMITED)
                .tag("scope", "query").counter();

        assertEquals(2.0, truncated.count());
        assertEquals(1.0, limited.count());
    }

    @Test
    @DisplayName("七道限流共用同一个计数器，必须靠 scope 标签区分")
    void rateLimitCounterShouldCarryScopeTag() {
        metrics.recordRateLimited("login-ip");
        metrics.recordRateLimited("login-account");
        metrics.recordRateLimited("query");

        // "哪一道限流在拦人"是看板要回答的第一个问题：
        // 不带标签的话，登录被撞库刷爆和某个用户刷查询导出的是同一个数字，
        // 看到它在涨也不知道该动哪个阈值。
        assertEquals(1.0, registry.find(SqlPlatformMetrics.QUERY_RATE_LIMITED)
                .tag("scope", "login-ip").counter().count());
        assertEquals(1.0, registry.find(SqlPlatformMetrics.QUERY_RATE_LIMITED)
                .tag("scope", "login-account").counter().count());
        assertEquals(1.0, registry.find(SqlPlatformMetrics.QUERY_RATE_LIMITED)
                .tag("scope", "query").counter().count());
        assertNull(registry.find(SqlPlatformMetrics.QUERY_RATE_LIMITED)
                        .tag("scope", "nl2sql").counter(),
                "没有触发过的 scope 不该凭空出现一条时间线");
    }

    @Test
    @DisplayName("缓存命中与未命中分开计数，相除就是命中率")
    void cacheHitAndMissShouldBeCountedSeparately() {
        metrics.recordCacheHit();
        metrics.recordCacheHit();
        metrics.recordCacheHit();
        metrics.recordCacheMiss();

        assertEquals(3.0, registry.find(SqlPlatformMetrics.CACHE_HIT).counter().count());
        assertEquals(1.0, registry.find(SqlPlatformMetrics.CACHE_MISS).counter().count());
    }

    @Test
    @DisplayName("连接池指标：读数从 MXBean 透传，且按数据源打标签")
    void poolGaugesShouldReflectPoolState() {
        HikariDataSource pool = newPool(3, 2, 5, 1);

        metrics.registerPoolGauges(7L, pool);

        assertEquals(3.0, gaugeValue("datasource.pool.connections.active", "7"));
        assertEquals(2.0, gaugeValue("datasource.pool.connections.idle", "7"));
        assertEquals(5.0, gaugeValue("datasource.pool.connections.total", "7"));
        // waiting > 0 是"池子不够用"最直接的信号，必须真的读出来
        assertEquals(1.0, gaugeValue("datasource.pool.connections.waiting", "7"));
    }

    @Test
    @DisplayName("注销之后指标要从注册表里消失，否则反复增删数据源会撑大指标基数")
    void poolGaugesShouldBeRemovable() {
        metrics.registerPoolGauges(7L, newPool(1, 1, 1, 0));
        assertNotNull(registry.find("datasource.pool.connections.active")
                .tag("dataSourceId", "7").gauge());

        metrics.removePoolGauges(7L);

        assertNull(registry.find("datasource.pool.connections.active")
                        .tag("dataSourceId", "7").gauge(),
                "注销之后指标应该从注册表里消失");
    }

    @Test
    @DisplayName("重新注册同一个数据源：不应留下两条同名同标签的时序")
    void reRegisteringShouldReplacePreviousGauges() {
        metrics.registerPoolGauges(8L, newPool(1, 0, 1, 0));
        metrics.registerPoolGauges(8L, newPool(4, 0, 4, 0));

        assertEquals(1, registry.find("datasource.pool.connections.active")
                .tag("dataSourceId", "8").gauges().size(),
                "同名同标签的指标只能有一条，否则 Prometheus 会报重复时序");
        // 读到的应该是新池子的值，不是被替换掉的那个
        assertEquals(4.0, gaugeValue("datasource.pool.connections.active", "8"));
    }

    @Test
    @DisplayName("Redis 降级按原因分标签计数 —— 这是'Redis 挂了'唯一可靠的观测点")
    void redisDegradationShouldBeCountedByReason() {
        var cause = new RuntimeException("Unable to connect to Redis");

        metrics.recordRedisDegradation("cache-read", "cacheKey=datasource:1", cause);
        metrics.recordRedisDegradation("cache-read", "cacheKey=datasource:2", cause);
        metrics.recordRedisDegradation("blacklist-read", "token 检查", cause);

        assertEquals(2.0, registry.get("redis.degradation").tag("reason", "cache-read").counter().count());
        assertEquals(1.0, registry.get("redis.degradation").tag("reason", "blacklist-read").counter().count());
    }

    @Test
    @DisplayName("⭐ 计数不受日志限流影响：重复降级只打一条日志，但计数必须每次都加")
    void countingMustNotBeSuppressedByLogThrottling() {
        var cause = new RuntimeException("Unable to connect to Redis");

        for (int i = 0; i < 500; i++) {
            metrics.recordRedisDegradation("blacklist-read", "第 " + i + " 次", cause);
        }

        // 日志被限流成 1 条，但计数是 500 —— 这正是"降级日志降为 WARN + 限流"之后
        // 仍然能告警的前提：日志负责"长什么样"，计数器负责"有多少"。
        assertEquals(500.0, registry.get("redis.degradation").tag("reason", "blacklist-read").counter().count());
    }

    @Test
    @DisplayName("降级记录不能因为 cause 为 null 而抛异常")
    void nullCauseShouldBeTolerated() {
        metrics.recordRedisDegradation("cache-write", "cacheKey=datasource:9", null);

        assertEquals(1.0, registry.get("redis.degradation").tag("reason", "cache-write").counter().count());
    }

    @Test
    @DisplayName("连接池尚未启动（MXBean 为 null）时读数为 0，不能抛异常")
    void gaugeShouldSurviveNullPoolBean() {
        HikariDataSource notStarted = org.mockito.Mockito.mock(HikariDataSource.class);
        org.mockito.Mockito.when(notStarted.getHikariPoolMXBean()).thenReturn(null);

        metrics.registerPoolGauges(9L, notStarted);

        // Gauge 在抓取时抛异常会让整个 /actuator/prometheus 返回 500，
        // 一条指标的问题会连带把其它指标一起弄没
        assertEquals(0.0, gaugeValue("datasource.pool.connections.active", "9"));
    }

    /** 按 {@code scope} 标签读一条 Gauge（闸门那两条指标用的是 scope 而不是 dataSourceId）。 */
    private double scopeGauge(String name, String scope) {
        Gauge gauge = registry.find(name).tag("scope", scope).gauge();
        assertNotNull(gauge, "指标没注册上：" + name);
        return gauge.value();
    }

    private double gaugeValue(String name, String dataSourceId) {
        Gauge gauge = registry.find(name).tag("dataSourceId", dataSourceId).gauge();
        assertNotNull(gauge, "指标没注册上：" + name);
        return gauge.value();
    }

    /**
     * 造一个假的连接池：只实现"读水位"这一条路径。
     *
     * <p>不用真池子是因为那需要 classpath 上有对应 JDBC 驱动，
     * 而本用例要验的是"读数有没有从 MXBean 透传到 Gauge"，
     * 与真实连接没有任何关系。
     */
    @Test
    @DisplayName("⭐ 投递失败按链路分标签 —— 两条链路的处置不同，指标更不能混")
    void publishFailureShouldBeTaggedByLink() {
        // 为什么值得单独钉一条：这两个计数器是「Broker 出问题了」唯一可靠的观测点。
        // 两条链路对失败的处置完全相反（工单吞掉等补偿重投 / 导出立刻标失败），
        // 混成一个 counter 的话，看板上只能看到「投递失败 3 次」，
        // 而不知道该去查工单的 APPROVED 积压还是导出的失败任务。
        metrics.recordPublishFailure(SqlPlatformMetrics.LINK_REVIEW);
        metrics.recordPublishFailure(SqlPlatformMetrics.LINK_REVIEW);
        metrics.recordPublishFailure(SqlPlatformMetrics.LINK_EXPORT);

        assertEquals(2.0, registry.get(SqlPlatformMetrics.PUBLISH_FAILED)
                .tag("link", SqlPlatformMetrics.LINK_REVIEW).counter().count());
        assertEquals(1.0, registry.get(SqlPlatformMetrics.PUBLISH_FAILED)
                .tag("link", SqlPlatformMetrics.LINK_EXPORT).counter().count());
    }

    @Test
    @DisplayName("投递失败计数器天然可告警：初始必须为 0，且不会被别的路径误增")
    void publishFailureShouldStartAtZero() {
        // 「持续大于 0 就是 Broker 出问题了」——这句告警规则要成立，
        // 前提是**正常运行时它必须稳定在 0**。
        // 这里顺带钉住它不会被别的路径误增：跑一遍其它指标方法，它必须纹丝不动。
        metrics.recordQuerySuccess(10);
        metrics.recordQueryFailure(10);
        metrics.recordQueryTruncated();
        metrics.recordRateLimited("query");
        metrics.recordQueryRejected("per-user");
        metrics.recordCircuitRejected();
        metrics.recordCircuitOpened();
        metrics.recordCacheHit();
        metrics.recordCacheMiss();
        metrics.recordConsumerRetry("export.queue");

        assertNull(registry.find(SqlPlatformMetrics.PUBLISH_FAILED).counter(),
                "没有任何投递失败时，这个计数器不该存在（更不该大于 0）");
    }
    @Test
    @DisplayName("⭐ 任务认领与执行完成按链路分标签：认领数 = 执行次数（表字段会被覆盖，只有这个计数靠得住）")
    void taskClaimAndExecuteShouldBeTaggedByLink() {
        metrics.recordTaskClaimed(SqlPlatformMetrics.LINK_REVIEW);
        metrics.recordTaskClaimed(SqlPlatformMetrics.LINK_REVIEW);
        metrics.recordTaskClaimed(SqlPlatformMetrics.LINK_EXPORT);

        metrics.recordTaskExecuted(SqlPlatformMetrics.LINK_REVIEW, "success");
        metrics.recordTaskExecuted(SqlPlatformMetrics.LINK_EXPORT, "failed");

        Counter reviewClaim = registry.find(SqlPlatformMetrics.TASK_CLAIMED)
                .tag("link", SqlPlatformMetrics.LINK_REVIEW).counter();
        Counter exportClaim = registry.find(SqlPlatformMetrics.TASK_CLAIMED)
                .tag("link", SqlPlatformMetrics.LINK_EXPORT).counter();
        Counter reviewDone = registry.find(SqlPlatformMetrics.TASK_EXECUTED)
                .tag("link", SqlPlatformMetrics.LINK_REVIEW).tag("outcome", "success").counter();
        Counter exportDone = registry.find(SqlPlatformMetrics.TASK_EXECUTED)
                .tag("link", SqlPlatformMetrics.LINK_EXPORT).tag("outcome", "failed").counter();

        assertNotNull(reviewClaim, "工单链路的认领计数没注册");
        assertNotNull(exportClaim, "导出链路的认领计数没注册");
        assertEquals(2.0, reviewClaim.count(), "工单认领了两次就必须记两次 —— 这就是「执行了几次」的依据");
        assertEquals(1.0, exportClaim.count());
        assertEquals(1.0, reviewDone.count());
        assertEquals(1.0, exportDone.count());
        // 成功与失败必须分开：混在一条线上就分不清"又跑了一次"和"这次失败了"
        assertNull(registry.find(SqlPlatformMetrics.TASK_EXECUTED)
                .tag("link", SqlPlatformMetrics.LINK_REVIEW).tag("outcome", "failed").counter(),
                "工单只成功过一次，不该出现 failed 标签");
    }
    @Test
    @DisplayName("⭐ 分段耗时按 stage 分标签：把「哪一段慢」从一条总耗时里拆出来")
    void queryStageDurationShouldBeTaggedByStage() {
        // 只有一条 query.duration 的话，P99 变高只能说明「整个查询慢了」，
        // 而慢在闸门排队、慢在拿连接、慢在数据库执行，三种情况要动的东西完全不同
        // （调闸门阈值 / 加池子 / 优化 SQL）。拆开之后看板才能直接指出是哪一段。
        metrics.recordQueryStage(SqlPlatformMetrics.STAGE_GATE, 3_000L);
        metrics.recordQueryStage(SqlPlatformMetrics.STAGE_VALIDATE, 12_000L);
        metrics.recordQueryStage(SqlPlatformMetrics.STAGE_EXECUTE, 250_000_000L);

        Timer gate = registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                .tag("stage", SqlPlatformMetrics.STAGE_GATE).timer();
        Timer validate = registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                .tag("stage", SqlPlatformMetrics.STAGE_VALIDATE).timer();
        Timer execute = registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                .tag("stage", SqlPlatformMetrics.STAGE_EXECUTE).timer();

        assertNotNull(gate, "闸门段的计时器没注册");
        assertNotNull(validate, "校验段的计时器没注册");
        assertNotNull(execute, "执行段的计时器没注册");
        assertEquals(1, gate.count());
        assertEquals(1, validate.count());
        assertEquals(1, execute.count());

        // 入参是纳秒：微秒级的两段一旦按毫秒记就全被压成 0，
        // 这里必须看到 3000ns / 12000ns 真实落了进去，而不是 0
        assertEquals(3_000L, gate.totalTime(TimeUnit.NANOSECONDS),
                "闸门段只花了 3 微秒，按毫秒记会被压成 0 —— 这段耗时必须按纳秒记");
        assertEquals(12_000L, validate.totalTime(TimeUnit.NANOSECONDS));
        assertEquals(250_000_000L, execute.totalTime(TimeUnit.NANOSECONDS));
    }

    @Test
    @DisplayName("⭐ 六个 stage 各是一条独立时序，且不存在的 stage 不该凭空出现")
    void sixStagesShouldProduceSixIndependentTimeseries() {
        for (String stage : new String[]{
                SqlPlatformMetrics.STAGE_GATE, SqlPlatformMetrics.STAGE_METADATA,
                SqlPlatformMetrics.STAGE_VALIDATE, SqlPlatformMetrics.STAGE_CONNECTION,
                SqlPlatformMetrics.STAGE_EXECUTE, SqlPlatformMetrics.STAGE_ASSEMBLE}) {
            metrics.recordQueryStage(stage, 1_000L);
        }

        // stage 是固定枚举值而不是 userId/dataSourceId 这类变量，
        // 所以时间线条数恒定为 6 —— 这是这段埋点可以放心开在高频路径上的前提
        assertEquals(6, registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION).timers().size(),
                "六个阶段必须正好六条时序，多一条就意味着有变量被拼进了标签");
        assertNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                        .tag("stage", "nl2sql").timer(),
                "没有走过的阶段不该凭空出现一条时间线");
    }

    @Test
    @DisplayName("分段耗时吞掉负值：nanoTime 相减在多次调用之间理论上可能为负，不能把它记进时间线")
    void negativeStageCostShouldBeClampedToZero() {
        // System.nanoTime() 的绝对值无意义、且不保证单调（允许回退），
        // 两个采样点相减出现负数是个位数概率的事件。
        // 直接 record(负数) 会让那一条时序的最小值变成负的，P50/P99 跟着失真。
        metrics.recordQueryStage(SqlPlatformMetrics.STAGE_GATE, -5_000L);

        Timer gate = registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                .tag("stage", SqlPlatformMetrics.STAGE_GATE).timer();
        assertNotNull(gate);
        assertEquals(0L, gate.totalTime(TimeUnit.NANOSECONDS));
        assertEquals(1, gate.count(), "负值要被夹成 0 记一次，而不是被丢掉（丢一次分母就少一个）");
    }

    @Test
    @DisplayName("⭐ 在途数 Gauge 读的是「上限 − 剩余许可」，两张表的 scope 分开")
    void guardInflightShouldReflectHeldPermits() {
        java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.Semaphore> userGates =
                new java.util.concurrent.ConcurrentHashMap<>();
        java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.Semaphore> dataSourceGates =
                new java.util.concurrent.ConcurrentHashMap<>();
        metrics.registerConcurrencyGateGauges(dataSourceGates, userGates, 5, 3);

        // 还没有人进来：表是空的，在途数必须是 0（而不是 null / 缺失）
        assertEquals(0.0, scopeGauge(SqlPlatformMetrics.GUARD_INFLIGHT, "user"));

        // 用户 1 拿去 2 个许可（上限 3）、用户 2 拿走 1 个 → 全局在途 3
        userGates.put(1L, new java.util.concurrent.Semaphore(3, true));
        userGates.put(2L, new java.util.concurrent.Semaphore(3, true));
        assertTrue(userGates.get(1L).tryAcquire(2));
        assertTrue(userGates.get(2L).tryAcquire());

        assertEquals(3.0, scopeGauge(SqlPlatformMetrics.GUARD_INFLIGHT, "user"),
                "user 这个 scope 是所有用户之和：2 + 1 = 3");

        // 数据源那一层独立统计，不受用户层影响
        dataSourceGates.put(7L, new java.util.concurrent.Semaphore(5, true));
        assertTrue(dataSourceGates.get(7L).tryAcquire());
        assertEquals(1.0, scopeGauge(SqlPlatformMetrics.GUARD_INFLIGHT, "data-source"));
        assertEquals(3.0, scopeGauge(SqlPlatformMetrics.GUARD_INFLIGHT, "user"),
                "两张表各算各的，不能串");

        // 释放之后要跟着降回去：Gauge 存的是引用，不是抓取时的快照
        userGates.get(1L).release(2);
        assertEquals(1.0, scopeGauge(SqlPlatformMetrics.GUARD_INFLIGHT, "user"));
    }

    @Test
    @DisplayName("上限被调小（重启改配置）时在途数不能变成负数")
    void guardInflightShouldNotGoNegative() {
        java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.Semaphore> userGates =
                new java.util.concurrent.ConcurrentHashMap<>();
        // 闸门还是按旧的、更大的上限建的（3）；新配置的上限是 1
        userGates.put(1L, new java.util.concurrent.Semaphore(3, true));
        metrics.registerConcurrencyGateGauges(new java.util.concurrent.ConcurrentHashMap<>(),
                userGates, 5, 1);

        // 剩余 3、上限 1 → 直接相减是 -2。负的在途数会让看板算出负的占用率，
        // 比缺这条指标更容易误导人，所以夹到 0。
        assertEquals(0.0, scopeGauge(SqlPlatformMetrics.GUARD_INFLIGHT, "user"));
    }

    @Test
    @DisplayName("⭐ 有人把变量拼进 stage 标签时必须被挡住 —— 一条也不能进注册表")
    void unknownStageShouldBeIgnoredInsteadOfCreatingATimeSeries() {
        // stage 是 public 方法的裸 String 参数，这是这段埋点唯一的薄弱环节：
        // 一旦有人写成 recordQueryStage("datasource-" + id, cost)，
        // 每来一个数据源就多一条时间线，而且**不会有任何报错**。
        // 这一条钉住「宁可丢样本，也不开这个口子」。
        metrics.recordQueryStage("datasource-7", 1_000L);
        metrics.recordQueryStage("userId-42", 1_000L);
        metrics.recordQueryStage("", 1_000L);

        assertNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION).timer(),
                "非法段名一条都不该进注册表 —— 进了就是基数泄漏的开始");

        // 合法段名照常工作，说明校验只挡了非法值，没有把整条路径关掉
        metrics.recordQueryStage(SqlPlatformMetrics.STAGE_GATE, 1_000L);
        assertNotNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION).timer());
        assertEquals(1, registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION).timers().size());
    }

    private HikariDataSource newPool(int active, int idle, int total, int waiting) {
        HikariPoolMXBean bean = org.mockito.Mockito.mock(HikariPoolMXBean.class);
        org.mockito.Mockito.when(bean.getActiveConnections()).thenReturn(active);
        org.mockito.Mockito.when(bean.getIdleConnections()).thenReturn(idle);
        org.mockito.Mockito.when(bean.getTotalConnections()).thenReturn(total);
        org.mockito.Mockito.when(bean.getThreadsAwaitingConnection()).thenReturn(waiting);

        HikariDataSource pool = org.mockito.Mockito.mock(HikariDataSource.class);
        org.mockito.Mockito.when(pool.getHikariPoolMXBean()).thenReturn(bean);
        return pool;
    }
}
