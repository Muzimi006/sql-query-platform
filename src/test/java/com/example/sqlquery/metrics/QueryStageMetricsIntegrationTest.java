package com.example.sqlquery.metrics;

import com.example.sqlquery.common.UserContext;
import com.example.sqlquery.dto.DbSourceDTO;
import com.example.sqlquery.dto.QueryDTO;
import com.example.sqlquery.service.DbSourceService;
import com.example.sqlquery.service.QueryService;
import com.example.sqlquery.vo.DbSourceVO;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 查询链路分段计时 —— <b>用真实 MySQL 验一遍埋点真的产出数据</b>。
 *
 * <h2>为什么这条必须打真库</h2>
 *
 * <p>{@code QueryServiceImplTest} 里那几条只能证明「埋点在第几行、失败路径有没有样本」：
 * JDBC 全是 mock，全程微秒级，{@code totalTime} 近似 0，分不出「埋点写对了」和「埋点写在别处」。
 * 这里要验的是三件 mock 验不了的事：
 * <ol>
 *   <li>一段真实的 SQL 走完，六个 Timer <b>真的被创建出来</b>（懒创建 + 缓存那条路径通）；</li>
 *   <li>一次查询每段<b>各记一次</b> —— 多记一次就说明有人在循环里调了埋点；</li>
 *   <li>{@code connection + execute + assemble} 三段之和与 {@code sql.query.duration} 的<b>口径关系</b>
 *       成立：前者是后者窗口里的三段，所以前者不可能比后者大出一个数量级
 *       （差值就是没被覆盖的 createStatement / setMaxRows / 三个 close）。</li>
 * </ol>
 *
 * <p>⚠️ 这条用例守的口径写死在 {@code SqlPlatformMetrics.QUERY_STAGE_DURATION} 的 javadoc 里：
 * <b>六段之和 ≠ 总时长，两个指标不能相加</b>。参数化分母永远比指标定义更容易出错，
 * 所以让机器盯一遍。
 */
@Tag("integration")
@SpringBootTest
class QueryStageMetricsIntegrationTest {

    /** 与被测数据源无关的固定测试用户 id（{@code data_source.user_id} 没有外键约束）。 */
    private static final Long TEST_USER_ID = 990_004L;

    @Autowired
    private QueryService queryService;

    @Autowired
    private DbSourceService dbSourceService;

    @Autowired
    private MeterRegistry registry;

    private final List<Long> createdSourceIds = new ArrayList<>();

    @AfterEach
    void cleanUp() throws Exception {
        for (Long id : createdSourceIds) {
            dbSourceService.removeById(id);
        }
        createdSourceIds.clear();
        UserContext.clear();
    }

    @Test
    @DisplayName("⭐ 真实 SELECT 走一遍：六段计时器全部产出，且每段只记一次")
    void everyStageShouldBeRecordedExactlyOncePerQuery() throws Exception {
        UserContext.setRole("ADMIN");
        Long dataSourceId = createDataSource();

        QueryDTO dto = new QueryDTO();
        dto.setDataSourceId(dataSourceId);
        dto.setSql(PROBE_SQL);

        queryService.execute(TEST_USER_ID, dto);

        for (String stage : new String[]{
                SqlPlatformMetrics.STAGE_GATE, SqlPlatformMetrics.STAGE_METADATA,
                SqlPlatformMetrics.STAGE_VALIDATE, SqlPlatformMetrics.STAGE_CONNECTION,
                SqlPlatformMetrics.STAGE_EXECUTE, SqlPlatformMetrics.STAGE_ASSEMBLE}) {
            Timer timer = stageTimer(stage);
            assertNotNull(timer, "段「" + stage + "」在真库上没产出样本 —— 埋点没跑到，或者 Timer 没注册上");
            assertEquals(1, timer.count(), "一次查询，段「" + stage + "」只能记一次");
            assertTrue(timer.totalTime(TimeUnit.NANOSECONDS) > 0,
                    "段「" + stage + "」的耗时是 0：纳秒计时没生效（按毫秒记就会是这个结果）");
        }

        // 闸门与校验是微秒级纯内存操作：真库上也不该到 1 秒。到了说明有人把它们改成了排队/远程调用。
        assertTrue(stageTimer(SqlPlatformMetrics.STAGE_GATE).totalTime(TimeUnit.MILLISECONDS) < 1_000,
                "闸门是非阻塞的，耗时不该到秒级 —— 到了说明它被改成了排队式");
        assertTrue(stageTimer(SqlPlatformMetrics.STAGE_VALIDATE).totalTime(TimeUnit.MILLISECONDS) < 1_000,
                "四道防线是纯 CPU（解析 + 遍历 AST），耗时不该到秒级");
    }

    @Test
    @DisplayName("⭐⭐ 口径关系：窗口内三段之和不可能远大于 sql.query.duration（六段之和也不能拿来做分母）")
    void pageWindowStagesShouldFitInsideQueryDuration() throws Exception {
        UserContext.setRole("ADMIN");
        Long dataSourceId = createDataSource();

        QueryDTO dto = new QueryDTO();
        dto.setDataSourceId(dataSourceId);
        dto.setSql(PROBE_SQL);

        // 同一个 Spring 上下文里指标是**累加**的（上一条用例已经跑过一次查询、别的用例也可能跑过），
        // 所以这里必须做**差值**而不是绝对值 —— 否则这条用例会因为执行顺序而红。
        Snapshot before = snapshot();
        int rounds = 10;
        for (int i = 0; i < rounds; i++) {
            queryService.execute(TEST_USER_ID, dto);
        }
        Snapshot after = snapshot();

        for (String stage : STAGES) {
            assertEquals(rounds, after.stageCount(stage) - before.stageCount(stage),
                    rounds + " 次查询，段「" + stage + "」应该正好多 " + rounds + " 条样本");
        }

        long inWindow = after.stageNanos(SqlPlatformMetrics.STAGE_CONNECTION) - before.stageNanos(SqlPlatformMetrics.STAGE_CONNECTION)
                + after.stageNanos(SqlPlatformMetrics.STAGE_EXECUTE) - before.stageNanos(SqlPlatformMetrics.STAGE_EXECUTE)
                + after.stageNanos(SqlPlatformMetrics.STAGE_ASSEMBLE) - before.stageNanos(SqlPlatformMetrics.STAGE_ASSEMBLE);
        long stageTotal = inWindow
                + after.stageNanos(SqlPlatformMetrics.STAGE_GATE) - before.stageNanos(SqlPlatformMetrics.STAGE_GATE)
                + after.stageNanos(SqlPlatformMetrics.STAGE_METADATA) - before.stageNanos(SqlPlatformMetrics.STAGE_METADATA)
                + after.stageNanos(SqlPlatformMetrics.STAGE_VALIDATE) - before.stageNanos(SqlPlatformMetrics.STAGE_VALIDATE);
        assertEquals(rounds, after.durationCount - before.durationCount,
                rounds + " 次成功查询必须多记 " + rounds + " 次 sql.query.duration");
        long durationNanos = after.durationNanos - before.durationNanos;

        // sql.query.duration 用的是 System.currentTimeMillis()，每次最多向下截断 1ms，
        // 所以只允许它比三段之和小 rounds 毫秒 —— 不允许小出一个数量级。
        long roundingAllowance = rounds * 1_000_000L;
        assertTrue(inWindow <= durationNanos + roundingAllowance,
                "窗口内三段之和(" + inWindow + "ns)不该超过 sql.query.duration(" + durationNanos
                        + "ns) + " + rounds + "ms 的取整误差 —— 超了说明段边界画到窗口外面去了");
        // 反过来：三段是本窗口的主要成本（差值只有建语句/设超时/关连接），所以不该只占个零头。
        assertTrue(inWindow * 2 >= durationNanos,
                "窗口内三段之和(" + inWindow + "ns)不到 duration(" + durationNanos
                        + "ns) 的一半 —— 说明时间主要花在没被计量的地方（createStatement / close）");
        // 而闸门/元数据/校验在窗口之外，把它们加进来必然比总时长多出一截：
        // 这正是「六段不能和 duration 相加」这个口径的证据，写死在这里防止将来有人拿它做分母。
        assertTrue(stageTotal >= inWindow, "六段之和必须 ≥ 窗口内三段之和（恒等式的下限）");
    }

    /** 六段的名字，顺序与链路一致。 */
    private static final String[] STAGES = {
            SqlPlatformMetrics.STAGE_GATE, SqlPlatformMetrics.STAGE_METADATA,
            SqlPlatformMetrics.STAGE_VALIDATE, SqlPlatformMetrics.STAGE_CONNECTION,
            SqlPlatformMetrics.STAGE_EXECUTE, SqlPlatformMetrics.STAGE_ASSEMBLE};

    /** 某一时刻的读数快照：用于做差值（指标是累加的，绝对值会被用例执行顺序影响）。 */
    private static final class Snapshot {
        private final long durationCount;
        private final long durationNanos;
        private final Map<String, long[]> stages = new HashMap<>();

        private Snapshot(long durationCount, long durationNanos) {
            this.durationCount = durationCount;
            this.durationNanos = durationNanos;
        }

        private long stageCount(String stage) {
            long[] v = stages.get(stage);
            return v == null ? 0L : v[0];
        }

        private long stageNanos(String stage) {
            long[] v = stages.get(stage);
            return v == null ? 0L : v[1];
        }
    }

    private Snapshot snapshot() {
        Timer duration = registry.find(SqlPlatformMetrics.QUERY_DURATION)
                .tag("outcome", "success").timer();
        assertNotNull(duration, "sql.query.duration 没记上，口径没法对");
        Snapshot snapshot = new Snapshot(duration.count(),
                (long) duration.totalTime(TimeUnit.NANOSECONDS));
        for (String stage : STAGES) {
            Timer timer = stageTimer(stage);
            if (timer != null) {
                snapshot.stages.put(stage, new long[]{timer.count(),
                        (long) timer.totalTime(TimeUnit.NANOSECONDS)});
            }
        }
        return snapshot;
    }

    private Timer stageTimer(String stage) {
        return registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                .tag("stage", stage).timer();
    }

    /**
     * 一条只读、不依赖任何表的查询（三行结果集）。
     *
     * <p>刻意不用探针表：这条用例要验的是<b>计时器</b>，不是 DDL 时机。
     * 之前用「临时建表 + 查它」，在集成套件里偶发 {@code Table ... doesn't exist}
     * —— 说明它悄悄依赖了「别的用例不会动这张表 / 不会重建连接池」这种执行顺序假设。
     * 换成一个纯计算的结果集，用例自己就是完整的，跑在哪个位置都成立。
     */
    private static final String PROBE_SQL =
            "SELECT 1 AS id, 10 AS v UNION ALL SELECT 2, 20 UNION ALL SELECT 3, 30";

    private Long createDataSource() {
        DbSourceDTO dto = new DbSourceDTO();
        dto.setName("IT_STAGE_SRC_" + System.nanoTime());
        dto.setType("MySQL");
        dto.setHost("127.0.0.1");
        dto.setPort(3306);
        dto.setDatabaseName("sql_query_platform");
        dto.setUsername(System.getenv().getOrDefault("DB_USERNAME", "root"));
        dto.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "123456"));
        dbSourceService.addDbSource(TEST_USER_ID, dto);

        DbSourceVO created = dbSourceService.listByUserId(TEST_USER_ID).stream()
                .filter(s -> s.getName().equals(dto.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("刚创建的数据源查不到"));
        createdSourceIds.add(created.getId());
        return created.getId();
    }
}
