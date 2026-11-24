package com.example.sqlquery.service.impl;

import com.example.sqlquery.common.UserContext;
import com.example.sqlquery.domain.UserRole;
import com.example.sqlquery.dto.QueryDTO;
import com.example.sqlquery.entity.DbSource;
import com.example.sqlquery.exception.BusinessException;
import com.example.sqlquery.metrics.SqlPlatformMetrics;
import com.example.sqlquery.service.DbSourceService;
import com.example.sqlquery.service.QueryHistoryService;
import com.example.sqlquery.service.SqlPermissionService;
import com.example.sqlquery.infra.ConnectionManager;
import com.example.sqlquery.infra.DbSourceCircuitBreaker;
import com.example.sqlquery.guard.QueryConcurrencyGuard;
import com.example.sqlquery.sql.SqlType;
import com.example.sqlquery.vo.QueryVO;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 查询链路的失败传播 —— 特别盯着"熔断器认不认得出基础设施失败"这条链。
 *
 * <h2>为什么要专门写这个类</h2>
 *
 * <p>审计发现：熔断器（三层保护里的第二层）**在真实调用链上永远不会打开**。
 * 原因是 {@code QueryServiceImpl} 把 {@code SQLException} 包成 {@code BusinessException} 时
 * <b>只传了 message、把 cause 丢掉了</b>，而熔断器靠"沿 cause 链认连接类异常"判断 ——
 * 拿到一个 cause 为 null 的异常，判定恒为"不是基础设施失败"。
 *
 * <p>所以这个类里用<b>真实的</b> {@link DbSourceCircuitBreaker}（不是 mock）：
 * 只有真熔断器，才能验"包装完的异常它还认不认得出"。
 * 用 mock 的话，这条链上的断点会被 mock 掩盖掉。
 */
class QueryServiceImplTest {

    private static final Long DATA_SOURCE_ID = 7L;
    private static final Long USER_ID = 1L;

    private DbSourceService dbSourceService;
    private QueryHistoryService queryHistoryService;
    private ConnectionManager connectionManager;
    private SqlPermissionService sqlPermissionService;
    private QueryConcurrencyGuard concurrencyGuard;
    private DbSourceCircuitBreaker circuitBreaker;
    private QueryServiceImpl service;
    private SqlPlatformMetrics metrics;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        dbSourceService = Mockito.mock(DbSourceService.class);
        queryHistoryService = Mockito.mock(QueryHistoryService.class);
        connectionManager = Mockito.mock(ConnectionManager.class);
        sqlPermissionService = Mockito.mock(SqlPermissionService.class);
        concurrencyGuard = Mockito.mock(QueryConcurrencyGuard.class);

        // ⭐ 真实熔断器：阈值 3、熔断 60 秒
        circuitBreaker = new DbSourceCircuitBreaker(3, 60_000,
                new SqlPlatformMetrics(new SimpleMeterRegistry()));

        registry = new SimpleMeterRegistry();
        metrics = new SqlPlatformMetrics(registry);
        service = new QueryServiceImpl(dbSourceService, queryHistoryService, connectionManager,
                metrics, sqlPermissionService, concurrencyGuard, circuitBreaker);

        DbSource dbSource = new DbSource();
        dbSource.setId(DATA_SOURCE_ID);
        dbSource.setType("MySQL");
        Mockito.when(dbSourceService.getEnabledByIdAndUserId(USER_ID, DATA_SOURCE_ID)).thenReturn(dbSource);
        Mockito.when(sqlPermissionService.getAllowedTypes(ArgumentMatchers.any())).thenReturn(Set.of(SqlType.SELECT));
        Mockito.when(concurrencyGuard.tryAcquire(ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(QueryConcurrencyGuard.RejectReason.NONE);

        UserContext.set(USER_ID);
        UserContext.setRole(UserRole.ADMIN);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private QueryDTO dto() {
        QueryDTO dto = new QueryDTO();
        dto.setDataSourceId(DATA_SOURCE_ID);
        dto.setSql("select 1");
        return dto;
    }

    @Test
    @DisplayName("⭐ 底层是连接类异常时，包装后的 BusinessException **必须带上 cause**")
    void wrappedExceptionMustCarryTheCause() throws Exception {
        Mockito.when(connectionManager.getConnection(ArgumentMatchers.any()))
                .thenThrow(new SQLTransientConnectionException("池子拿不到连接"));

        BusinessException thrown = assertThrows(BusinessException.class,
                () -> service.execute(USER_ID, dto()));

        // 这就是审计发现的断点：以前 cause 是 null，于是下面那条断言永远不成立
        assertInstanceOf(SQLTransientConnectionException.class, thrown.getCause(),
                "包装底层异常时必须带上 cause —— 否则熔断器认不出基础设施失败，永远不会打开");
    }

    @Test
    @DisplayName("⭐⭐ 连续连不上 3 次 → 真实熔断器必须打开（这条在修复前必红）")
    void repeatedConnectionFailureShouldOpenTheBreaker() throws Exception {
        Mockito.when(connectionManager.getConnection(ArgumentMatchers.any()))
                .thenThrow(new SQLTransientConnectionException("池子拿不到连接"));

        for (int i = 0; i < 3; i++) {
            assertThrows(BusinessException.class, () -> service.execute(USER_ID, dto()));
        }

        assertFalse(circuitBreaker.allowRequest(DATA_SOURCE_ID),
                "连续 3 次连接类失败之后必须熔断，否则「不让一个坏掉的库拖垮平台」就是空话");
    }

    @Test
    @DisplayName("⭐⭐ 查询超时不是「连不上」：给拆分提示、绝不熔断数据源")
    void queryTimeoutMustNotMeltTheBreaker() throws Exception {
        java.sql.Connection connection = Mockito.mock(java.sql.Connection.class);
        Mockito.when(connectionManager.getConnection(ArgumentMatchers.any())).thenReturn(connection);
        Mockito.when(connection.createStatement())
                .thenThrow(new SQLTimeoutException("Statement cancelled due to timeout or client request"));

        for (int i = 0; i < 5; i++) {
            BusinessException thrown = assertThrows(BusinessException.class,
                    () -> service.execute(USER_ID, dto()));
            assertTrue(thrown.getMessage().contains("查询执行超时"),
                    "超时提示必须引导拆分/缩小范围，实际：" + thrown.getMessage());
        }

        assertTrue(circuitBreaker.allowRequest(DATA_SOURCE_ID),
                "5 条慢查询绝不能熔断一个健康的数据源");
    }

    @Test
    @DisplayName("⭐ 查询历史写不进去，绝不能把一次成功的执行报成「系统异常」")
    void historySaveFailureMustNotChangeTheOutcome() throws Exception {
        // 业务库是好的：一行一列，走结果集路径
        stubResultSetPath();

        // 而平台库（写历史）挂了
        Mockito.doThrow(new RuntimeException("平台库不可用"))
                .when(queryHistoryService).saveHistory(ArgumentMatchers.any(), ArgumentMatchers.any(),
                        ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                        ArgumentMatchers.anyLong(), ArgumentMatchers.any());

        // ⭐ 必须正常返回：那条 SQL **已经真的执行了**，
        //    把它报成失败会让用户重试 —— 而写语句重试就是**重复改一次数据**。
        QueryVO vo = service.execute(USER_ID, dto());

        assertNotNull(vo, "历史写失败不该影响这次执行的结论");
        assertNotNull(vo.getColumns());
        // 但也不能静默：失败要有计数器（这个类用的是真实 metrics，所以断言计数值）
        assertEquals(1.0, registry.get(SqlPlatformMetrics.HISTORY_SAVE_FAILED).counter().count(),
                "历史写失败必须留下一个可告警的计数器");
    }

    // ================= 分段计时（高并发方向的埋点） ================= 

    @Test
    @DisplayName("⭐ 一次走结果集的成功查询，六段耗时全部落库 —— 少一段就等于那一段慢是瞎的")
    void successfulSelectShouldRecordAllSixStages() throws Exception {
        stubResultSetPath();
        // 走 SELECT 白名单，直通结果集路径
        Mockito.when(sqlPermissionService.getAllowedTypes(ArgumentMatchers.any()))
                .thenReturn(Set.of(SqlType.SELECT));

        service.execute(USER_ID, dto());

        for (String stage : new String[]{
                SqlPlatformMetrics.STAGE_GATE, SqlPlatformMetrics.STAGE_METADATA,
                SqlPlatformMetrics.STAGE_VALIDATE, SqlPlatformMetrics.STAGE_CONNECTION,
                SqlPlatformMetrics.STAGE_EXECUTE, SqlPlatformMetrics.STAGE_ASSEMBLE}) {
            Timer timer = registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                    .tag("stage", stage).timer();
            assertNotNull(timer, "段「" + stage + "」没被记录，这一段慢起来就查不出来");
            assertEquals(1, timer.count(), "一次查询，每一段只能记一次：" + stage);
        }
    }

    @Test
    @DisplayName("⭐⭐ 被闸门拒掉的请求只留 gate 一段：它没碰数据库，不该出现在 execute 的分位数里")
    void gateRejectedRequestShouldOnlyRecordGateStage() {
        // 这一条守的是分位数的可信度。压测时 91.6% 的请求都是被闸门拒的，
        // 如果它们也往 connection / execute 里记一笔（0 纳秒或几微秒），
        // 那 execute 段的 P50 会被大量「根本没执行」的样本拉到接近 0 ——
        // 看板会显示「数据库执行很快」，而真实的慢查询被淹掉。
        Mockito.when(concurrencyGuard.tryAcquire(ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(QueryConcurrencyGuard.RejectReason.PER_USER);

        assertThrows(RuntimeException.class, () -> service.execute(USER_ID, dto()));

        // 闸门这一段必须留下：它才是「闸门在拦人」的直接证据
        assertNotNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                        .tag("stage", SqlPlatformMetrics.STAGE_GATE).timer(),
                "被拒的请求也必须量到闸门耗时，否则看不到闸门上的争用");
        for (String stage : new String[]{
                SqlPlatformMetrics.STAGE_METADATA, SqlPlatformMetrics.STAGE_VALIDATE,
                SqlPlatformMetrics.STAGE_CONNECTION, SqlPlatformMetrics.STAGE_EXECUTE,
                SqlPlatformMetrics.STAGE_ASSEMBLE}) {
            assertNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION).tag("stage", stage).timer(),
                    "被闸门拒掉的请求没执行到「" + stage + "」，不该留下这一段的样本");
        }
    }

    @Test
    @DisplayName("⭐ 写语句（无结果集）没有组装段：五段，不是六段")
    void updatePathShouldNotRecordAssembleStage() throws Exception {
        java.sql.Statement statement = Mockito.mock(java.sql.Statement.class);
        // execute() 返回 false = 这次执行不产生结果集（UPDATE/INSERT/DELETE 的正常返回）
        Mockito.when(statement.execute(ArgumentMatchers.anyString())).thenReturn(false);
        Mockito.when(statement.getUpdateCount()).thenReturn(3);
        java.sql.Connection connection = Mockito.mock(java.sql.Connection.class);
        Mockito.when(connection.createStatement()).thenReturn(statement);
        Mockito.when(connectionManager.getConnection(ArgumentMatchers.any())).thenReturn(connection);
        Mockito.when(sqlPermissionService.getAllowedTypes(ArgumentMatchers.any()))
                .thenReturn(Set.of(SqlType.UPDATE));
        // 语句本身也得是 UPDATE：白名单放行 UPDATE，但拿一条 SELECT 进来还是会被解析结果拦下
        QueryDTO updateDto = new QueryDTO();
        updateDto.setDataSourceId(DATA_SOURCE_ID);
        updateDto.setSql("update t_order set status = 1 where id = 1");

        service.execute(USER_ID, updateDto);

        for (String stage : new String[]{
                SqlPlatformMetrics.STAGE_GATE, SqlPlatformMetrics.STAGE_METADATA,
                SqlPlatformMetrics.STAGE_VALIDATE, SqlPlatformMetrics.STAGE_CONNECTION,
                SqlPlatformMetrics.STAGE_EXECUTE}) {
            assertNotNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                            .tag("stage", stage).timer(),
                    "写语句也要量到「" + stage + "」这一段");
        }
        // 没有结果集就没有组装动作，凭空补一条只会让 assemble 的分位数凭空变好看
        assertNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                        .tag("stage", SqlPlatformMetrics.STAGE_ASSEMBLE).timer(),
                "没有结果集时不存在组装段，不该有这条时间线");
    }

    @Test
    @DisplayName("⭐⭐ 闸门排在元数据之前 —— 被拒的请求一次平台库都没查")
    void gateMustRunBeforeMetadataLookup() {
        // 顺序是这套埋点的前提：闸门在最前面，才能在「碰到数据库之前」挡掉超额请求。
        // 一旦有人把闸门挪到元数据之后，被拒的请求会先去平台库查一次数据源，
        // 于是「闸门省下的资源」被这一次查询又还回去了 —— 而这个顺序从行为上看不出来。
        Mockito.when(concurrencyGuard.tryAcquire(ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(QueryConcurrencyGuard.RejectReason.PER_DATA_SOURCE);

        assertThrows(RuntimeException.class, () -> service.execute(USER_ID, dto()));

        Mockito.verifyNoInteractions(dbSourceService);
    }

    @Test
    @DisplayName("⭐⭐ 拿连接超时的那一次，connection 段**必须留下样本**（否则最该看的样本被丢了）")
    void connectionFailureShouldStillLeaveAConnectionSample() throws Exception {
        // 这一条是"埋点写进 finally"的反向验证对象：
        // 池子等满 connectionTimeout(10 秒) 才失败，如果埋点写成"调用完再记"，
        // 这次请求会因为抛异常而**一条 connection 样本都不留** —— 而它正是最该被看见的那条。
        // 删掉 QueryServiceImpl 里 connection 段的 finally，这条必须变红。
        Mockito.when(connectionManager.getConnection(ArgumentMatchers.any()))
                .thenThrow(new SQLTransientConnectionException("池子拿不到连接"));

        assertThrows(BusinessException.class, () -> service.execute(USER_ID, dto()));

        for (String stage : new String[]{
                SqlPlatformMetrics.STAGE_GATE, SqlPlatformMetrics.STAGE_METADATA,
                SqlPlatformMetrics.STAGE_VALIDATE, SqlPlatformMetrics.STAGE_CONNECTION}) {
            assertNotNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION).tag("stage", stage).timer(),
                    "走到过「" + stage + "」，再抛出去也必须留下这一段的样本");
        }
        // 而它没走过的段不该有样本：失败点从"哪一段开始没有样本"就能直接读出来
        assertNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                        .tag("stage", SqlPlatformMetrics.STAGE_EXECUTE).timer(),
                "连接都没拿到，不可能有 execute 段的样本");
        assertNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION)
                        .tag("stage", SqlPlatformMetrics.STAGE_ASSEMBLE).timer());
    }

    @Test
    @DisplayName("⭐ 被校验拦下的请求到 validate 为止 —— 后面三段一条样本都不该有")
    void validateRejectionShouldStopTheFunnel() {
        // setUp 里放行的是 SELECT，这里只放行 UPDATE：语句类型对不上，validate 段抛出去
        Mockito.when(sqlPermissionService.getAllowedTypes(ArgumentMatchers.any()))
                .thenReturn(Set.of(SqlType.UPDATE));

        assertThrows(BusinessException.class, () -> service.execute(USER_ID, dto()));

        for (String stage : new String[]{
                SqlPlatformMetrics.STAGE_GATE, SqlPlatformMetrics.STAGE_METADATA,
                SqlPlatformMetrics.STAGE_VALIDATE}) {
            assertNotNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION).tag("stage", stage).timer(),
                    "走到过「" + stage + "」，被拦在它里面也要留下样本");
        }
        for (String stage : new String[]{
                SqlPlatformMetrics.STAGE_CONNECTION, SqlPlatformMetrics.STAGE_EXECUTE,
                SqlPlatformMetrics.STAGE_ASSEMBLE}) {
            assertNull(registry.find(SqlPlatformMetrics.QUERY_STAGE_DURATION).tag("stage", stage).timer(),
                    "校验就把它拦了，根本没碰数据库，不该有「" + stage + "」的样本");
        }
        Mockito.verifyNoInteractions(connectionManager);
    }

    /** 业务库是好的：一行一列，走完整的结果集路径。 */
    private void stubResultSetPath() throws Exception {
        java.sql.ResultSetMetaData metaData = Mockito.mock(java.sql.ResultSetMetaData.class);
        Mockito.when(metaData.getColumnCount()).thenReturn(1);
        Mockito.when(metaData.getColumnLabel(1)).thenReturn("v");
        java.sql.ResultSet resultSet = Mockito.mock(java.sql.ResultSet.class);
        Mockito.when(resultSet.getMetaData()).thenReturn(metaData);
        Mockito.when(resultSet.next()).thenReturn(true, false);
        Mockito.when(resultSet.getObject(1)).thenReturn(1);
        java.sql.Statement statement = Mockito.mock(java.sql.Statement.class);
        Mockito.when(statement.execute(ArgumentMatchers.anyString())).thenReturn(true);
        Mockito.when(statement.getResultSet()).thenReturn(resultSet);
        java.sql.Connection connection = Mockito.mock(java.sql.Connection.class);
        Mockito.when(connection.createStatement()).thenReturn(statement);
        Mockito.when(connectionManager.getConnection(ArgumentMatchers.any())).thenReturn(connection);
    }

    @Test
    @DisplayName("用户写错 SQL（业务失败）不会把数据源熔断")
    void businessFailureShouldNotOpenTheBreaker() {
        DbSource dbSource = new DbSource();
        dbSource.setId(DATA_SOURCE_ID);
        dbSource.setType("MySQL");
        Mockito.when(dbSourceService.getEnabledByIdAndUserId(USER_ID, DATA_SOURCE_ID)).thenReturn(dbSource);

        // 校验阶段就被拦下（不是 select）—— 连数据库都没碰
        Mockito.when(sqlPermissionService.getAllowedTypes(ArgumentMatchers.any())).thenReturn(Set.of(SqlType.UPDATE));

        for (int i = 0; i < 5; i++) {
            assertThrows(BusinessException.class, () -> service.execute(USER_ID, dto()));
        }

        assertTrue(circuitBreaker.allowRequest(DATA_SOURCE_ID),
                "业务失败不该熔断数据源（否则一个人连写错 5 次 SQL 就能把整个库封掉）");
    }
}