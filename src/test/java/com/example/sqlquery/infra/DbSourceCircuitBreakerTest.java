package com.example.sqlquery.infra;

import com.example.sqlquery.exception.BusinessException;
import com.example.sqlquery.metrics.SqlPlatformMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.sql.SQLTransientConnectionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 熔断器的行为 —— 特别是<b>它到底认不认得出"基础设施失败"</b>。
 *
 * <h2>为什么要专门写这条用例</h2>
 *
 * <p>熔断器是这个项目"三层保护"里的第二层，文档里一直把它当作已有能力讲。
 * 但审计发现：**它在真实调用链上永远不会打开** ——
 * {@code QueryServiceImpl} 把 {@code SQLException} 包成 {@code BusinessException} 时
 * <b>把 cause 丢掉了</b>，而熔断器是靠"沿 cause 链找连接类异常"判断的，
 * 于是它拿到的永远是一个 cause 为 null 的异常 → 判定恒为"不是基础设施失败"。
 *
 * <p>这条用例把这个不变量钉死：**带 cause 的包装异常必须仍然被认出是基础设施失败。**
 * 谁要是再把 cause 丢掉（或者给 BusinessException 换个构造器），这里会立刻红。
 */
class DbSourceCircuitBreakerTest {

    private static final Long DATA_SOURCE_ID = 1L;

    /**
     * 阈值 3、熔断 60 秒（和默认配置一致，这里显式写出来让用例自解释）。
     *
     * <p>metrics 用真的 {@code SimpleMeterRegistry} 而不是 mock：
     * 这个类要验的是"熔断器认不认得出基础设施失败"，指标只是记录，
     * 用真实现能顺带保证计数那条路径不会抛异常。
     */
    /**
     * 冷却窗口取允许的最小值（1 秒）。
     *
     * <p>真实类内部用的是 `System.currentTimeMillis()`，<b>没有注入时钟的口子</b>
     * （见 `DbSourceCircuitBreakerTuningTest` 的说明），所以要跨过冷却窗口只能真等。
     * 用例里的等待都是「比窗口略长」的下界：机器慢只会让它更稳，不会让它变红。
     */
    private DbSourceCircuitBreaker quickBreaker() {
        return new DbSourceCircuitBreaker(3, 1, new SqlPlatformMetrics(new SimpleMeterRegistry()));
    }

    /** 用连接类失败把它打开（阈值 3）。 */
    private void openIt(DbSourceCircuitBreaker breaker) {
        for (int i = 0; i < 3; i++) {
            breaker.recordFailure(DATA_SOURCE_ID, new SQLTransientConnectionException("池子拿不到连接"));
        }
    }

    private DbSourceCircuitBreaker breaker() {
        return new DbSourceCircuitBreaker(3, 60_000, new SqlPlatformMetrics(new SimpleMeterRegistry()));
    }

    @Test
    @DisplayName("⭐ 连不上 → 连续失败到阈值 → 熔断真的打开")
    void connectionFailureShouldOpenTheBreaker() {
        DbSourceCircuitBreaker breaker = breaker();

        for (int i = 0; i < 3; i++) {
            breaker.recordFailure(DATA_SOURCE_ID, new SQLTransientConnectionException("池子拿不到连接"));
        }

        assertFalse(breaker.allowRequest(DATA_SOURCE_ID), "连续 3 次连接类失败之后必须熔断");
    }

    @Test
    @DisplayName("⭐⭐ 被 BusinessException 包过、但带着 cause —— 依然必须认出是基础设施失败")
    void wrappedFailureShouldStillOpenTheBreaker() {
        // 这一条就是审计发现的回归点：以前 BusinessException **不带 cause**，
        // 于是 QueryServiceImpl 包装完之后熔断器完全认不出来 → 永远不打开。
        DbSourceCircuitBreaker breaker = breaker();

        for (int i = 0; i < 3; i++) {
            breaker.recordFailure(DATA_SOURCE_ID, new BusinessException("SQL执行失败：连接中断",
                    new SQLTransientConnectionException("池子拿不到连接")));
        }

        assertFalse(breaker.allowRequest(DATA_SOURCE_ID),
                "包装异常带着 cause 时，熔断器必须还能认出底层是连接类失败；"
                        + "认不出来就等于熔断器是死的");
    }

    @Test
    @DisplayName("两层的包装也能认出来（沿 cause 链一路找）")
    void nestedWrappingShouldBeRecognised() {
        DbSourceCircuitBreaker breaker = breaker();

        Throwable deeplyWrapped = new BusinessException("最外层",
                new BusinessException("中间层", new ConnectException("Connection refused")));
        for (int i = 0; i < 3; i++) {
            breaker.recordFailure(DATA_SOURCE_ID, deeplyWrapped);
        }

        assertFalse(breaker.allowRequest(DATA_SOURCE_ID));
    }

    @Test
    @DisplayName("用户写错 SQL（业务失败）绝不能熔断数据源")
    void businessFailureShouldNotOpenTheBreaker() {
        DbSourceCircuitBreaker breaker = breaker();

        // 这条守的是"熔断器没有过度反应"：
        // 连续写错 3 次 SQL 就把整个数据源熔断掉，别人也用不了了。
        for (int i = 0; i < 5; i++) {
            breaker.recordFailure(DATA_SOURCE_ID, new BusinessException("Unknown column 'x'"));
        }

        assertTrue(breaker.allowRequest(DATA_SOURCE_ID), "业务失败不该触发熔断");
    }

    @Test
    @DisplayName("没有失败过的数据源永远是放行的")
    void freshDataSourceShouldBeAllowed() {
        assertTrue(breaker().allowRequest(DATA_SOURCE_ID));
    }

    @Test
    @DisplayName("⭐⭐ 半开探针撞上业务失败 → 必须重新计时，不能永久卡在 HALF_OPEN")
    void halfOpenProbeFailingWithBusinessErrorMustNotStickTheBreaker() throws Exception {
        // 复现步骤就是这四条断言：
        //   ① 连续连接失败 → OPEN
        //   ② 冷却到期 → 下一个请求被当作**探针**放进去，state = HALF_OPEN
        //   ③ 这个探针撞上的是**业务失败**（用户 SQL 写错）→ 不属于基础设施失败
        //   ④ 再等一个冷却周期 —— 如果还拒绝，说明 state 永远停在 HALF_OPEN
        //
        // 后果不是「少一个可用数据源」，是**这个数据源对所有人永久不可用**，
        // 直到进程重启。熔断器本来是为可用性服务的，这里反过来变成永久阻断。
        DbSourceCircuitBreaker breaker = quickBreaker();
        openIt(breaker);
        assertFalse(breaker.allowRequest(DATA_SOURCE_ID), "打开期间必须拒绝");

        Thread.sleep(1_200);
        assertTrue(breaker.allowRequest(DATA_SOURCE_ID), "冷却到期后必须放一个探针进去");

        // 探针连上了库、拿到了回应，只是用户的 SQL 写错了
        breaker.recordFailure(DATA_SOURCE_ID, new BusinessException("Unknown column 'x'"));

        Thread.sleep(1_200);
        assertTrue(breaker.allowRequest(DATA_SOURCE_ID),
                "半开探针失败后必须重新计时并再次放行；"
                        + "停在 HALF_OPEN 等于这个数据源对所有人永久返回「已暂时熔断」");
    }

    @Test
    @DisplayName("⭐ 探针发出去了却一直没有回执（线程被杀 / 漏调）→ 也不能永久卡死")
    void lostProbeWithoutFeedbackMustNotStickTheBreaker() throws Exception {
        // 上一条件用修好之后，唯一还会卡死 HALF_OPEN 的场景是「探针没有任何回执」：
        // 探针线程被 kill，或者将来有人改调用链时漏调 recordSuccess / recordFailure。
        // 所以半开状态自己也要有**超时**兜底 —— 不能只在两个回调里做状态迁移。
        DbSourceCircuitBreaker breaker = quickBreaker();
        openIt(breaker);
        assertFalse(breaker.allowRequest(DATA_SOURCE_ID), "打开期间必须拒绝");

        Thread.sleep(1_200);
        assertTrue(breaker.allowRequest(DATA_SOURCE_ID), "冷却到期后必须放一个探针进去");

        // 探针一直没有回执
        Thread.sleep(1_200);
        assertFalse(breaker.allowRequest(DATA_SOURCE_ID),
                "探针超时按「重新熔断」处理：这一轮先拒，不要连放两个探针");

        Thread.sleep(1_200);
        assertTrue(breaker.allowRequest(DATA_SOURCE_ID),
                "再下一个冷却周期必须放新的探针 —— 否则同样是永久卡死");
    }

    // ------------------------------------------------------------------
    // 超时类 vs 连接类（「5 条慢查询熔断一个健康数据源」那条设计债）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("⭐⭐ 语句超时（慢查询）绝不能计入熔断 —— 5 条慢查询不该熔断健康数据源")
    void statementTimeoutMustNotOpenTheBreaker() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        DbSourceCircuitBreaker breaker =
                new DbSourceCircuitBreaker(3, 60_000, new SqlPlatformMetrics(registry));

        for (int i = 0; i < 5; i++) {
            breaker.recordFailure(DATA_SOURCE_ID,
                    new java.sql.SQLTimeoutException("Statement cancelled due to timeout or client request"));
        }

        assertTrue(breaker.allowRequest(DATA_SOURCE_ID), "慢查询不能熔断数据源");
        assertEquals(5.0, registry.get("datasource.timeout").tag("scope", "query").counter().count(),
                "超时必须单独计数，交给失败率告警");
    }

    @Test
    @DisplayName("⭐⭐ socket 读超时（慢/半死）不算连不上；socket 建连超时（TCP 黑洞）才算")
    void socketTimeoutIsClassifiedByPhase() {
        DbSourceCircuitBreaker readTimeoutBreaker = breaker();
        for (int i = 0; i < 5; i++) {
            readTimeoutBreaker.recordFailure(DATA_SOURCE_ID,
                    new java.net.SocketTimeoutException("Read timed out"));
        }
        assertTrue(readTimeoutBreaker.allowRequest(DATA_SOURCE_ID),
                "读超时是「慢」的表现，不该熔断");

        DbSourceCircuitBreaker connectTimeoutBreaker = breaker();
        for (int i = 0; i < 3; i++) {
            connectTimeoutBreaker.recordFailure(DATA_SOURCE_ID,
                    new java.net.SocketTimeoutException("connect timed out"));
        }
        assertFalse(connectTimeoutBreaker.allowRequest(DATA_SOURCE_ID),
                "建连超时说明连不上（TCP 黑洞），必须熔断");
    }
}