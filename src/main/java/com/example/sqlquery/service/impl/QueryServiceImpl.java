package com.example.sqlquery.service.impl;

import com.example.sqlquery.dto.QueryDTO;
import com.example.sqlquery.common.UserContext;
import com.example.sqlquery.sql.SqlDialect;
import com.example.sqlquery.service.SqlPermissionService;
import com.example.sqlquery.sql.SqlType;
import com.example.sqlquery.entity.DbSource;
import com.example.sqlquery.exception.BusinessException;
import com.example.sqlquery.exception.RejectedBeforeWorkException;
import com.example.sqlquery.metrics.SqlPlatformMetrics;
import com.example.sqlquery.service.DbSourceService;
import com.example.sqlquery.service.QueryHistoryService;
import com.example.sqlquery.service.QueryService;
import com.example.sqlquery.infra.ConnectionManager;
import com.example.sqlquery.infra.DbSourceCircuitBreaker;
import com.example.sqlquery.guard.QueryConcurrencyGuard;
import com.example.sqlquery.sql.SqlValidateUtil;
import com.example.sqlquery.vo.QueryVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
public class QueryServiceImpl implements QueryService {

    private final DbSourceService dbSourceService;
    private final QueryHistoryService queryHistoryService;
    private final ConnectionManager connectionManager;
    private final SqlPlatformMetrics metrics;
    private final SqlPermissionService sqlPermissionService;
    private final QueryConcurrencyGuard concurrencyGuard;
    private final DbSourceCircuitBreaker circuitBreaker;

    /** 单次查询最多返回的行数，超出则截断并置 truncated 标记。 */
    private static final int MAX_ROWS = 1000;

    /** 单条 SQL 的执行超时（秒），防止慢查询长期占用连接。 */
    private static final int QUERY_TIMEOUT_SECONDS = 30;

    public QueryServiceImpl(DbSourceService dbSourceService,
                            QueryHistoryService queryHistoryService,
                            ConnectionManager connectionManager,
                            SqlPlatformMetrics metrics,
                            SqlPermissionService sqlPermissionService,
                            QueryConcurrencyGuard concurrencyGuard,
                            DbSourceCircuitBreaker circuitBreaker) {
        this.dbSourceService = dbSourceService;
        this.queryHistoryService = queryHistoryService;
        this.connectionManager = connectionManager;
        this.metrics = metrics;
        this.sqlPermissionService = sqlPermissionService;
        this.concurrencyGuard = concurrencyGuard;
        this.circuitBreaker = circuitBreaker;
    }

    @Override
    public QueryVO execute(Long userId, QueryDTO dto) {
        // ⚠️ 并发闸门必须在<b>最前面</b>，而且它是**非阻塞**的。
        //
        // 这里是全项目唯一一个被连接池卡住的地方：每个业务数据源的池子只有
        // ConnectionManager.MAX_POOL_SIZE(5) 个连接，而且查询、导出、工单执行共用。
        //
        // 没有这道闸门时，第 6 个并发请求会在 getConnection() 里等满
        // connectionTimeout(10 秒) 才失败 —— 而这 10 秒它一直占着一个 Web 线程。
        // 并发一上来，Tomcat 的线程池会先于数据库被打满，现象是"整个平台打不开"。
        //
        // 有了闸门，超出的请求在<b>碰到数据库之前</b>就拿到一句人话，
        // 而不是 10 秒后一个超时的 500。**用大资源（Web 线程）去等小资源（数据库连接）
        // 是排队的经典反模式。**
        // 分段计时的第 ① 段：闸门（含"这个用户/这个数据源的闸门对象"的首次创建）。
        // 现在它是**非阻塞**的（tryAcquire），所以这一段应该长期在几十微秒量级 ——
        // 一旦它开始变长，说明有人把它改成了排队式，或者锁桶上出现了争用。
        // 用纳秒记：按毫秒记会全是 0，看不出任何变化。
        //
        // ⚠️ 六段统一"进去就记、finally 里落笔"，不许写成"调用完再记"。
        // 差别不是风格：拿连接超时 10 秒的那次请求会抛异常，调用完再记的话
        // **connection 段一条样本都不会留下**，看板上只剩下一串顺利的请求 ——
        // 最该被看见的那批样本恰好被丢掉了。这是典型的幸存者偏差。
        QueryConcurrencyGuard.RejectReason rejectReason;
        long gateStart = System.nanoTime();
        try {
            rejectReason = concurrencyGuard.tryAcquire(dto.getDataSourceId(), userId);
        } finally {
            metrics.recordQueryStage(SqlPlatformMetrics.STAGE_GATE, System.nanoTime() - gateStart);
        }
        if (rejectReason != QueryConcurrencyGuard.RejectReason.NONE) {
            // ⭐ 用 RejectedBeforeWorkException 而不是裸的 BusinessException：
            //    这个请求**一个资源都没碰到**，所以审计切面不该为它往主库写一条记录
            //    （见 AuditLogAspect 与类注释里那段压测数据）。
            //    对用户的表现完全不变：文案、HTTP 状态、业务 code 都一样。
            throw new RejectedBeforeWorkException(concurrencyGuard.rejectionMessage(rejectReason));
        }

        try {
            // 熔断：如果这个数据源最近连续"连不上"，就不再浪费 5 秒的建连超时去打它。
            //
            // ⚠️ 注意熔断**只认真实的基础设施失败**（连不上、建连超时、池子拿不到连接），
            // **不算"用户写错 SQL"** —— 否则用户连续写错 5 次 SQL 就能把整个数据源熔断，
            // 别人也用不了了。判断逻辑在 DbSourceCircuitBreaker 里。
            if (!circuitBreaker.allowRequest(dto.getDataSourceId())) {
                // 同理：熔断拒绝也**没有真的去连数据库**（那正是熔断的意义），
                // 所以不该产生一条审计写 —— 这也是同一个类型存在的原因。
                throw new RejectedBeforeWorkException(
                        "该数据源最近连续连接失败，已暂时熔断，请稍后重试");
            }

            QueryVO vo = doExecuteWithGuard(userId, dto);
            circuitBreaker.recordSuccess(dto.getDataSourceId());
            return vo;
        } catch (BusinessException e) {
            // 交给熔断器判断"这次失败算不算基础设施问题"（它只认真实连接故障）
            circuitBreaker.recordFailure(dto.getDataSourceId(), e);
            // ⭐ doExecuteWithGuard 会把 SQLException 包成「SQL执行失败：…」再抛上来，
            //    所以超时也可能走这个 catch —— 这里同样要换成拆分提示（不进熔断计数，recordFailure 已处理）。
            if (DbSourceCircuitBreaker.classifyFailure(e) == DbSourceCircuitBreaker.FailureClass.TIMEOUT) {
                throw new BusinessException("查询执行超时（" + QUERY_TIMEOUT_SECONDS
                        + " 秒）。查询可能太慢或数据量太大，请缩小查询范围或拆分后重试", e);
            }
            throw e;
        } catch (Exception e) {
            // ⭐ 这一条是第六轮补的，它修的是一个"熔断器根本不知道"的盲区：
            //
            // 数据源连不上时，**连接池是在第一次 getConnection 时才创建的**（惰性），
            // 而 HikariCP 创建池失败抛的是 PoolInitializationException（RuntimeException，
            // 不属于 java.sql 体系）。它以前会直接穿过上面那个 catch (BusinessException)，
            // 一路冒到全局兜底，后果有两个：
            //   ① 熔断器**从来没被告知**这个数据源连不上 → 连续失败永远不计数 → 永远不打开；
            //   ② 用户每次拿到的是"系统异常"，而真实原因是"这个库连不上"。
            // 实测证据见 DbSourceCircuitBreakerIntegrationTest（毫秒级对比）。
            DbSourceCircuitBreaker.FailureClass failureClass =
                    circuitBreaker.recordFailureAndClassify(dto.getDataSourceId(), e);
            if (failureClass == DbSourceCircuitBreaker.FailureClass.TIMEOUT) {
                // ⭐ 超时不是「连不上」：不进熔断计数，给用户一句「拆分/缩小范围」的提示。
                //    注意这句话只属于读链路 —— 写语句的超时是另一套话术（结果未知，见 SqlReviewConsumer）。
                throw new BusinessException(
                        "查询执行超时（" + QUERY_TIMEOUT_SECONDS
                                + " 秒）。查询可能太慢或数据量太大，请缩小查询范围或拆分后重试", e);
            }
            if (failureClass == DbSourceCircuitBreaker.FailureClass.INFRASTRUCTURE) {
                throw new BusinessException(
                        "该数据源当前不可用（连接失败），请检查数据源配置或稍后重试", e);
            }
            throw e;
        } finally {
            // 必须在 finally 里放：中途任何一条路径抛出（数据源不存在、校验不通过、SQL 报错）
            // 都要把许可还回去，否则这个用户/数据源的许可会被永久泄漏 ——
            // 泄漏几次之后，那个人就再也执行不了查询了。
            concurrencyGuard.release(dto.getDataSourceId(), userId);
        }
    }

    /**
     * 写查询历史 —— <b>失败了也绝不影响这次执行的结论</b>。
     *
     * <h2>为什么必须包起来</h2>
     *
     * <p>审计发现：`saveHistory` 抛的是 `DataAccessException`（RuntimeException），
     * 而外层的 catch 只包 `SQLException` —— 于是平台库一抖，异常就穿到全局兜底，
     * 用户看到的是「系统异常」。**可那条 SQL 已经真的执行了**（管理员还能在查询页跑写语句），
     * 用户以为失败就会重试 → **重复改一次数据**。
     *
     * <p>历史记录是**附属品**，它没写进去不该改变"这条语句执行成功了"这个事实。
     * 失败本身要留痕：计数器 + WARN 日志（不静默）。
     */
    private void saveHistoryQuietly(Long userId, Long dataSourceId, String sql,
                                    String status, long cost, String error) {
        try {
            queryHistoryService.saveHistory(userId, dataSourceId, sql, status, cost, error);
        } catch (Exception e) {
            // 注意级别：这是**可预期的降级**（平台库抖一下就会走到这里），用 WARN 不用 ERROR，
            // 而且要能告警 —— 见 SqlPlatformMetrics.HISTORY_SAVE_FAILED
            metrics.recordHistorySaveFailed();
            log.warn("查询历史写入失败（**本次执行结果不受影响**）。dataSourceId={}, status={}",
                    dataSourceId, status, e);
        }
    }

    private QueryVO doExecuteWithGuard(Long userId, QueryDTO dto) {
        // 走「缓存 + 分布式锁 + 启用状态校验」入口：数据源元数据是查询热路径上读得最多的数据，
        // 直接调 MyBatis-Plus 的 getById 会绕过 Redis 缓存，让缓存形同虚设
        // 分段计时的第 ② 段：取数据源元数据（Redis 缓存 → 未命中才回源平台库）。
        // 缓存命中是几微秒、未命中是平台库的一次往返，差两个数量级，所以必须单独量。
        DbSource dbSource;
        long metadataStart = System.nanoTime();
        try {
            dbSource = dbSourceService.getEnabledByIdAndUserId(userId, dto.getDataSourceId());
        } finally {
            metrics.recordQueryStage(SqlPlatformMetrics.STAGE_METADATA, System.nanoTime() - metadataStart);
        }

        // 分段计时的第 ③ 段：校验。
        // 边界包含"取角色允许的语句类型"和"判方言"这两步：它们是纯内存查表（微秒级），
        // 但它们就是"这条 SQL 能不能执行"这个判断的一部分。漏在段外的话，
        // 段与段之间会留下一条看不见的空隙 —— 谁也不知道段之和比总时长短的那一截去了哪里。
        // 方言取自这个数据源自己 —— 危险函数与系统库的名单是方言相关的，
        // 拿 MySQL 的名单去检查 PostgreSQL 的 SQL 等于没检查。
        // 主体是纯 CPU（解析 + 遍历 AST + 一次字符串扫描），正常应该在亚毫秒级；
        // 如果它变长，说明 SQL 长度或者解析开销出了问题。
        long validateStart = System.nanoTime();
        try {
            Set<SqlType> allowedTypes = sqlPermissionService.getAllowedTypes(UserContext.getRole());
            SqlValidateUtil.validate(dto.getSql(), allowedTypes, SqlDialect.fromType(dbSource.getType()));
        } finally {
            metrics.recordQueryStage(SqlPlatformMetrics.STAGE_VALIDATE, System.nanoTime() - validateStart);
        }

        // 计时从"真正要发给数据库"开始。
        // 注意 SqlValidateUtil.validate 在上面就已经执行过了 —— 被白名单或危险规则
        // 拦下的请求<b>不会</b>进入这里的统计。这是有意的：那些请求根本没碰数据库，
        // 混进耗时分位数里只会把真实的慢查询压下去。
        long start = System.currentTimeMillis();
        try {
            QueryVO vo = doExecute(dbSource, dto.getSql());
            long cost = System.currentTimeMillis() - start;

            metrics.recordQuerySuccess(cost);
            if (Boolean.TRUE.equals(vo.getTruncated())) {
                metrics.recordQueryTruncated();
            }

            saveHistoryQuietly(userId, dbSource.getId(), dto.getSql(), "SUCCESS", cost, null);

            vo.setCostMs(cost);
            return vo;
        } catch (SQLException e) {
            long cost = System.currentTimeMillis() - start;

            metrics.recordQueryFailure(cost);

            saveHistoryQuietly(userId, dbSource.getId(), dto.getSql(), "FAILED", cost, e.getMessage());

            // ⚠️ 必须把 cause 带上：熔断器是靠"沿 cause 链找连接类异常"判断的，
            //    以前这里只传 message，于是熔断器拿到的异常链是断的 ——
            //    判定恒为"不是基础设施失败"，**熔断永远不会打开**。
            throw new BusinessException("SQL执行失败：" + e.getMessage(), e);
        }
    }

    /**
     * 组装"没有结果集"的执行结果（INSERT / UPDATE / DELETE）。
     *
     * <p>返回空的 `columns`/`rows` 加上影响行数，而不是硬塞一个假的结果集 ——
     * 前端可以据此显示"影响 N 行"，不需要去猜"rows 为空"到底是"查到 0 行"
     * 还是"这条语句本来就不返回数据"。
     */
    private QueryVO buildUpdateResult(Statement statement) throws SQLException {
        QueryVO vo = new QueryVO();
        vo.setColumns(List.of());
        vo.setRows(List.of());
        vo.setTruncated(false);
        vo.setAffectedRows(statement.getUpdateCount());
        return vo;
    }

    private QueryVO doExecute(DbSource dbSource, String sql) throws SQLException {
        // 分段计时的第 ④ 段：从连接池取连接 —— **这里是整条链路上真正会阻塞的地方**，
        // 也是容量上限所在（每个业务数据源只有 ConnectionManager.MAX_POOL_SIZE 个连接）。
        // 把这一段单独量出来，才能区分"数据库慢"和"排队等连接"：
        // 排队时这一段涨、execute 段不动；数据库慢时正好反过来。
        Connection connection;
        long connectionStart = System.nanoTime();
        try {
            connection = connectionManager.getConnection(dbSource);
        } finally {
            // 池子拿不到连接会抛（等满 connectionTimeout 之后），那一次恰恰是最该被记下来的样本
            metrics.recordQueryStage(SqlPlatformMetrics.STAGE_CONNECTION,
                    System.nanoTime() - connectionStart);
        }

        try (connection; Statement statement = connection.createStatement()) {

            // 多读一行，用于判断结果是否被截断
            statement.setMaxRows(MAX_ROWS + 1);
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);

            // ⚠️ 用 execute() 而不是 executeQuery()。
            // executeQuery() 只接受"会产生结果集"的语句，对 INSERT/UPDATE/DELETE 会直接抛
            // "Statement.executeQuery() cannot issue statements that do not produce result sets"。
            // 这条限制在"所有角色都只能 SELECT"的时候看不出来，
            // 但一旦按角色放开写语句，就会出现「权限放行了、执行层却做不到」的自相矛盾。
            // execute() 返回"这次执行有没有结果集"，两种情况分别处理。
            // 分段计时的第 ⑤ 段：库里执行语句本身（不含取结果）。
            // ⚠️ 它不是"纯数据库服务端时间"：对 SELECT 来说，驱动准备 + 首屏结果传输也算在里面
            // （取决于 fetchSize）。这里要回答的是"语句发出去到拿到第一手结果花了多久"。
            boolean hasResultSet;
            long executeStart = System.nanoTime();
            try {
                hasResultSet = statement.execute(sql);
            } finally {
                // 超时（setQueryTimeout 30 秒）和 SQL 报错都从这里抛出去，样本同样要留下
                metrics.recordQueryStage(SqlPlatformMetrics.STAGE_EXECUTE,
                        System.nanoTime() - executeStart);
            }

            if (!hasResultSet) {
                return buildUpdateResult(statement);
            }

            // 分段计时的第 ⑥ 段：遍历结果集、组装成 List<Map>（含 resultSet.close()）。
            // 这一段混了两件事，都要说清楚：
            //   ① 应用侧开销：1000 行 × 多列的 getObject + put，纯 CPU 和内存，
            //      行多时组装本身就可能比 execute 还慢；
            //   ② 网络等待：resultSet.next() 的**下一批结果还没到**时会阻塞在这里，
            //      所以它也不是纯 JVM 成本（首屏在 execute 段里，剩下的在这里）。
            // 截断时那次 subList 拷贝也算在内 —— 它是真实发生的成本，不该被藏起来。
            long assembleStart = System.nanoTime();
            try {
                return assembleResultSet(statement.getResultSet());
            } finally {
                metrics.recordQueryStage(SqlPlatformMetrics.STAGE_ASSEMBLE,
                        System.nanoTime() - assembleStart);
            }
        }
    }

    /**
     * 把结果集读成 {@code List<Map>}，并组装返回体。
     *
     * <p>单独抽出来是为了让 {@code doExecute} 里的计时能<b>包住 resultSet.close()</b>：
     * 关流不是零成本（驱动可能要读完剩余的行、释放游标），把它留在段外，
     * 段之和就会永远比 {@code sql.query.duration} 短一截，而且没人知道短在哪。
     *
     * @param resultSet 已经是本次执行的返回集；由本方法负责关闭
     */
    private QueryVO assembleResultSet(ResultSet resultSet) throws SQLException {
        try (resultSet) {
            ResultSetMetaData metaData = resultSet.getMetaData();
            int columnCount = metaData.getColumnCount();

            List<String> columns = new ArrayList<>();
            for (int i = 1; i <= columnCount; i++) {
                columns.add(metaData.getColumnLabel(i));
            }

            List<Map<String, Object>> rows = new ArrayList<>();
            while (resultSet.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= columnCount; i++) {
                    row.put(metaData.getColumnLabel(i), resultSet.getObject(i));
                }
                rows.add(row);
            }

            QueryVO vo = new QueryVO();
            vo.setColumns(columns);

            boolean truncated = rows.size() > MAX_ROWS;
            if (truncated) {
                rows = new ArrayList<>(rows.subList(0, MAX_ROWS));
            }
            vo.setRows(rows);
            vo.setTruncated(truncated);
            return vo;
        }
    }
}
