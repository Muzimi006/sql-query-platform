package com.example.sqlquery.mq;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.sqlquery.common.UserContext;
import com.example.sqlquery.domain.BatchStatus;
import com.example.sqlquery.domain.DbSourceStatus;
import com.example.sqlquery.domain.ItemStatus;
import com.example.sqlquery.domain.UndoStatus;
import com.example.sqlquery.domain.UserRole;
import com.example.sqlquery.dto.SqlReviewBatchSubmitDTO;
import com.example.sqlquery.entity.DbSource;
import com.example.sqlquery.entity.SqlReviewBatch;
import com.example.sqlquery.entity.SqlReviewItem;
import com.example.sqlquery.entity.SqlReviewItemUndo;
import com.example.sqlquery.exception.BusinessException;
import com.example.sqlquery.mapper.DbSourceMapper;
import com.example.sqlquery.mapper.SqlReviewBatchMapper;
import com.example.sqlquery.mapper.SqlReviewItemMapper;
import com.example.sqlquery.mapper.SqlReviewItemUndoMapper;
import com.example.sqlquery.service.SqlReviewBatchService;
import com.example.sqlquery.util.AesUtil;
import com.example.sqlquery.vo.SqlReviewBatchVO;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批次工单的<b>端到端</b>实测：提交 → 审批 → 认领 → 逐条执行 → 留痕。
 *
 * <h2>为什么必须打真库</h2>
 *
 * <p>批次这件事要验的东西，恰好在 mock 里全都看不见：
 * <ul>
 *   <li><b>失败即停</b>：第 2 条失败后第 3 条到底跑没跑 —— 只有真库上的数据能证；</li>
 *   <li><b>逐条独立事务</b>：第 1 条已提交、第 3 条没执行，这种"半成功"只有真库能摆出来；</li>
 *   <li><b>留痕</b>：前镜像与反向 SQL 是对着真实表结构和真实列生成的。</li>
 * </ul>
 *
 * <p>探针表用的不是 `SET v = 42`（跑两次也是 42），而是 <b>`SET v = v + N`</b> ——
 * 它<b>不幂等</b>，跑两次就能从数值上抓出来。
 *
 * <p>⚠️ 本用例<b>不需要 RabbitMQ/Redis</b>：监听容器关掉了，投递失败会被服务端吞掉（那是设计如此），
 * 执行则直接调消费者的 `execute` —— 因为「审批一次 + 逐条执行」才是要验的东西，
 * 「消息怎么送过去」是另一条链路的用例（SqlReviewWorkflowIntegrationTest）负责的。
 */
@Slf4j
@Tag("integration")
@SpringBootTest
class SqlReviewBatchExecutionIntegrationTest {

    private static final Long USER_ID = 991_001L;
    private static final Long REVIEWER_ID = 991_002L;
    private static final String BUSINESS_DB = "demo_ticketing";
    private static final String PROBE_TABLE = "it_batch_probe";

    /** 与其它集成用例一致的约定：优先读环境变量，缺省用本地 docker compose 的账号。 */
    private static final String DB_USER = env("DB_USERNAME", "root");
    private static final String DB_PASSWORD = env("DB_PASSWORD", "123456");
    private static final String BUSINESS_URL = "jdbc:mysql://localhost:3306/" + BUSINESS_DB
            + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true";

    /**
     * 把连接串和凭据从<b>环境</b>注入，而不是写死在注解里。
     *
     * <p>为什么不用 `SpringBootTest(properties=...)`：那里只能写死常量，
     * 换台机器（不同的 root 密码、不同的库名）就要改代码。
     * 同时把监听容器关掉：本用例**不需要** RabbitMQ，「消息怎么送到消费者」是
     * SqlReviewWorkflowIntegrationTest 负责的，这里要验的是「审批一次 + 逐条执行」。
     */
    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://localhost:3306/sql_query_platform"
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false"
                + "&allowPublicKeyRetrieval=true&connectTimeout=5000&socketTimeout=60000");
        registry.add("spring.datasource.username", () -> DB_USER);
        registry.add("spring.datasource.password", () -> DB_PASSWORD);
        registry.add("jwt.secret", () -> env("JWT_SECRET", "batch-it-secret-0123456789abcdef"));
        registry.add("aes.key", () -> env("AES_KEY", "0123456789abcdef0123456789abcdef"));
        registry.add("spring.rabbitmq.listener.simple.auto-startup", () -> "false");
        registry.add("spring.rabbitmq.connection-timeout", () -> "1000");
    }

    private static String env(String key, String defaultValue) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    @Autowired
    private SqlReviewBatchService batchService;

    @Autowired
    private SqlReviewBatchConsumer consumer;

    @Autowired
    private SqlReviewBatchMapper batchMapper;

    @Autowired
    private SqlReviewItemMapper itemMapper;

    @Autowired
    private SqlReviewItemUndoMapper undoMapper;

    @Autowired
    private DbSourceMapper dbSourceMapper;

    @Autowired
    private AesUtil aesUtil;

    private Long dataSourceId;

    @BeforeEach
    void setUp() throws Exception {
        // 业务侧探针表：只有 id + v 两列，v 是"不幂等"的累加目标
        try (Connection c = DriverManager.getConnection(BUSINESS_URL, DB_USER, DB_PASSWORD);
             Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + PROBE_TABLE);
            st.execute("CREATE TABLE " + PROBE_TABLE + " (id INT PRIMARY KEY, v INT NOT NULL) ENGINE=InnoDB");
            st.execute("INSERT INTO " + PROBE_TABLE + " VALUES (1, 0), (2, 0), (3, 0)");
        }

        // 平台侧数据源：密码用真实 AES 加密，保证执行时能连上
        DbSource dbSource = new DbSource();
        dbSource.setUserId(USER_ID);
        dbSource.setName("批次实测-" + PROBE_TABLE);
        dbSource.setType("mysql");
        dbSource.setHost("localhost");
        dbSource.setPort(3306);
        dbSource.setDatabaseName(BUSINESS_DB);
        dbSource.setUsername("root");
        dbSource.setPasswordEncrypted(aesUtil.encrypt("123456"));
        dbSource.setStatus(DbSourceStatus.ENABLED);
        dbSourceMapper.insert(dbSource);
        dataSourceId = dbSource.getId();

        UserContext.set(USER_ID);
        UserContext.setRole(UserRole.USER);
    }

    @AfterEach
    void tearDown() throws Exception {
        UserContext.clear();
        batchMapper.delete(new LambdaQueryWrapper<SqlReviewBatch>().eq(SqlReviewBatch::getUserId, USER_ID));
        List<SqlReviewBatch> leftovers = batchMapper.selectList(new LambdaQueryWrapper<>());
        itemMapper.delete(new LambdaQueryWrapper<SqlReviewItem>()
                .notIn(SqlReviewItem::getBatchId,
                        leftovers.isEmpty() ? List.of(-1L) : leftovers.stream().map(SqlReviewBatch::getId).toList()));
        undoMapper.delete(new LambdaQueryWrapper<SqlReviewItemUndo>());
        dbSourceMapper.deleteById(dataSourceId);
        try (Connection c = DriverManager.getConnection(BUSINESS_URL, DB_USER, DB_PASSWORD);
             Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + PROBE_TABLE);
        }
    }

    // ------------------------------------------------------------------
    // 提交
    // ------------------------------------------------------------------

    @Test
    @DisplayName("提交批次：每条语句各自过防线、各自算影响面，落一张 PENDING 批次")
    void submitCreatesPendingBatch() {
        SqlReviewBatchVO vo = batchService.submit(USER_ID, dto("tok-submit",
                "update " + PROBE_TABLE + " set v = v + 10 where id = 1",
                "update " + PROBE_TABLE + " set v = v + 20 where id = 2"));

        assertEquals(BatchStatus.PENDING, vo.getStatus());
        assertEquals(2, vo.getTotalItems());
        assertEquals(2, vo.getItems().size());
        assertEquals(1, vo.getItems().get(0).getSeq());
        // EXPLAIN 影响面是真的跑了业务库拿到的（连不上时会退化成 note，这里要求它成功）
        assertNotNull(vo.getItems().get(0).getInvolvedTables(), "影响面里的表名不该为空");
        assertTrue(vo.getItems().get(0).getInvolvedTables().contains(PROBE_TABLE));
    }

    @Test
    @DisplayName("多表写语句：提交侧直接拒（这是「单表」从叙述变成约束的地方）")
    void multiTableStatementIsRejectedOnSubmit() {
        BusinessException e = assertThrows(BusinessException.class, () -> batchService.submit(USER_ID, dto("tok-multi",
                "update " + PROBE_TABLE + " p join venue v on p.id = v.id set p.v = 1")));

        assertTrue(e.getMessage().contains("多表"), "提示要说清是多表写语句，实际：" + e.getMessage());
        assertEquals(0, batchMapper.selectCount(new LambdaQueryWrapper<SqlReviewBatch>()
                .eq(SqlReviewBatch::getUserId, USER_ID)), "整批应该一条都没落库");
    }

    @Test
    @DisplayName("幂等：同一个 requestToken 重试返回同一条批次；换了内容则拒绝复用")
    void idempotency() {
        SqlReviewBatchVO first = batchService.submit(USER_ID, dto("tok-idem",
                "update " + PROBE_TABLE + " set v = v + 1 where id = 1"));
        SqlReviewBatchVO again = batchService.submit(USER_ID, dto("tok-idem",
                "update " + PROBE_TABLE + " set v = v + 1 where id = 1"));
        assertEquals(first.getId(), again.getId(), "同一次提交的重试必须回到同一张批次");

        assertThrows(BusinessException.class, () -> batchService.submit(USER_ID, dto("tok-idem",
                "update " + PROBE_TABLE + " set v = v + 999 where id = 2")),
                "token 被复用但内容不同，必须报错而不是拿旧批次冒充成功");
    }

    // ------------------------------------------------------------------
    // 审批
    // ------------------------------------------------------------------

    @Test
    @DisplayName("审批：非 ADMIN 批不了；自己也批不了自己")
    void onlyAdminAndNotSelf() {
        Long batchId = batchService.submit(USER_ID, dto("tok-auth",
                "update " + PROBE_TABLE + " set v = v + 1 where id = 1")).getId();

        assertThrows(BusinessException.class, () -> batchService.approve(REVIEWER_ID, batchId, "ok"),
                "普通用户不能审批");

        UserContext.setRole(UserRole.ADMIN);
        assertThrows(BusinessException.class, () -> batchService.approve(USER_ID, batchId, "自批"),
                "四眼原则：不能批自己提交的批次");

        batchService.approve(REVIEWER_ID, batchId, "通过");
        assertEquals(BatchStatus.APPROVED, batchMapper.selectById(batchId).getStatus());
    }

    // ------------------------------------------------------------------
    // 执行（真库）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("执行：逐条跑、各自留痕、整批 EXECUTED，且每条只跑了一次")
    void executesEveryItemOnce() throws Exception {
        Long batchId = approvedBatch("tok-run",
                "update " + PROBE_TABLE + " set v = v + 10 where id = 1",
                "update " + PROBE_TABLE + " set v = v + 20 where id = 2");

        assertTrue(consumer.tryClaim(batchId), "第一次认领必须拿到执行权");
        consumer.execute(batchId);

        SqlReviewBatch batch = batchMapper.selectById(batchId);
        assertEquals(BatchStatus.EXECUTED, batch.getStatus());
        assertEquals(2, batch.getSucceededItems());

        List<SqlReviewItem> items = items(batchId);
        assertTrue(items.stream().allMatch(i -> ItemStatus.EXECUTED.equals(i.getStatus())));

        // 真的改了数据，而且只改了一次（v = v + N 是不幂等的探针）
        assertEquals(10, value(1));
        assertEquals(20, value(2));
        assertEquals(0, value(3), "没被任何语句命中的行必须原样不动");

        // 每条各自留痕、各自有反向 SQL
        List<SqlReviewItemUndo> undos = undoMapper.selectList(new LambdaQueryWrapper<SqlReviewItemUndo>()
                .in(SqlReviewItemUndo::getItemId, items.stream().map(SqlReviewItem::getId).toList()));
        assertEquals(2, undos.size(), "两条语句应各有一笔留痕");
        assertTrue(undos.stream().allMatch(u -> UndoStatus.CAPTURED.equals(u.getCaptureStatus())));
        assertTrue(undos.stream().allMatch(u -> u.getInverseSql() != null && !u.getInverseSql().isBlank()));
    }

    @Test
    @DisplayName("失败即停：第 2 条失败 → 第 1 条保留、第 3 条 SKIPPED、整批 PARTIAL")
    void stopsAtFirstFailure() throws Exception {
        Long batchId = approvedBatch("tok-partial",
                "update " + PROBE_TABLE + " set v = v + 10 where id = 1",
                "update " + PROBE_TABLE + " set nope_column = 1 where id = 2",
                "update " + PROBE_TABLE + " set v = v + 30 where id = 3");

        assertTrue(consumer.tryClaim(batchId));
        consumer.execute(batchId);

        SqlReviewBatch batch = batchMapper.selectById(batchId);
        assertEquals(BatchStatus.PARTIAL, batch.getStatus(), "有成功有失败必须是 PARTIAL，不能记成 FAILED");
        assertEquals(1, batch.getSucceededItems());
        assertNotNull(batch.getResultNote());
        assertTrue(batch.getResultNote().contains("第 2 条"), "结论里要指出从第几条开始别信，实际：" + batch.getResultNote());

        List<SqlReviewItem> items = items(batchId);
        assertEquals(ItemStatus.EXECUTED, items.get(0).getStatus());
        assertEquals(ItemStatus.FAILED, items.get(1).getStatus());
        assertEquals(ItemStatus.SKIPPED, items.get(2).getStatus(), "没跑的必须记 SKIPPED，不能谎报成 FAILED");

        // 第 1 条真的生效了；第 3 条一条语句都没挨到
        assertEquals(10, value(1));
        assertEquals(0, value(3), "失败即停：第 3 条必须一行都没改");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private SqlReviewBatchSubmitDTO dto(String token, String... statements) {
        SqlReviewBatchSubmitDTO dto = new SqlReviewBatchSubmitDTO();
        dto.setDataSourceId(dataSourceId);
        dto.setRequestToken(token);
        dto.setStatements(List.of(statements));
        return dto;
    }

    /** 提交并审批通过（审批人不是申请人），返回批次 id。 */
    private Long approvedBatch(String token, String... statements) {
        Long batchId = batchService.submit(USER_ID, dto(token, statements)).getId();
        UserContext.setRole(UserRole.ADMIN);
        batchService.approve(REVIEWER_ID, batchId, "通过");
        UserContext.setRole(UserRole.USER);
        return batchId;
    }

    private List<SqlReviewItem> items(Long batchId) {
        return itemMapper.selectList(new LambdaQueryWrapper<SqlReviewItem>()
                .eq(SqlReviewItem::getBatchId, batchId)
                .orderByAsc(SqlReviewItem::getSeq));
    }

    private int value(int id) throws Exception {
        try (Connection c = DriverManager.getConnection(BUSINESS_URL, DB_USER, DB_PASSWORD);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("select v from " + PROBE_TABLE + " where id = " + id)) {
            assertTrue(rs.next(), "探针表里应该有 id=" + id);
            return rs.getInt(1);
        }
    }
}
