package com.example.sqlquery.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.sqlquery.common.PageConstants;
import com.example.sqlquery.common.UserContext;
import com.example.sqlquery.domain.BatchStatus;
import com.example.sqlquery.domain.ItemStatus;
import com.example.sqlquery.dto.SqlReviewBatchSubmitDTO;
import com.example.sqlquery.entity.DbSource;
import com.example.sqlquery.entity.SqlReviewBatch;
import com.example.sqlquery.entity.SqlReviewItem;
import com.example.sqlquery.exception.BusinessException;
import com.example.sqlquery.exception.SqlTypeNotAllowedException;
import com.example.sqlquery.mapper.SqlReviewBatchMapper;
import com.example.sqlquery.mapper.SqlReviewItemMapper;
import com.example.sqlquery.metrics.SqlPlatformMetrics;
import com.example.sqlquery.mq.RabbitConfig;
import com.example.sqlquery.service.DbSourceService;
import com.example.sqlquery.service.SqlPermissionService;
import com.example.sqlquery.service.SqlReviewBatchService;
import com.example.sqlquery.sql.SqlDialect;
import com.example.sqlquery.sql.SqlImpactAnalyzer;
import com.example.sqlquery.sql.SqlType;
import com.example.sqlquery.sql.SqlValidateUtil;
import com.example.sqlquery.sql.WriteStatementShape;
import com.example.sqlquery.vo.SqlReviewBatchVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 批次工单的实现。
 *
 * <h2>它守住的四条边界（每一条都能在代码里指出来）</h2>
 *
 * <ol>
 *   <li><b>每条语句仍然各过一遍四道防线</b> —— 循环里逐条 validate，
 *       不是"批过了就等于条条都过了"；</li>
 *   <li><b>多表写语句直接拒</b> —— 提交一处、执行一处；</li>
 *   <li><b>审批只有一次</b> —— 批次上一条条件更新 PENDING → APPROVED，
 *       N 条语句共享这一次判断，这是批次存在的全部理由；</li>
 *   <li><b>落库是一个平台库事务</b> —— 交给独立 Bean 的 persister（跨 Bean 调用才走代理）。</li>
 * </ol>
 */
@Slf4j
@Service
public class SqlReviewBatchServiceImpl implements SqlReviewBatchService {

    /** 指标里的链路标签（与单条工单的 "review" 区分开，否则两张看板会串）。 */
    private static final String LINK_BATCH = "review-batch";

    private final SqlReviewBatchMapper batchMapper;
    private final SqlReviewItemMapper itemMapper;
    private final SqlReviewBatchPersister persister;
    private final DbSourceService dbSourceService;
    private final SqlPermissionService sqlPermissionService;
    private final SqlImpactAnalyzer impactAnalyzer;
    private final RabbitTemplate rabbitTemplate;
    private final SqlPlatformMetrics metrics;

    /** 一个批次最多几条语句；与 DTO 上的 @Size 保持一致。 */
    @Value("${review.batch.max-items:20}")
    private int maxItems;

    /** 是否允许审批自己提交的批次。默认不允许（四眼原则）。 */
    @Value("${review.allow-self-approve:false}")
    private boolean allowSelfApprove;

    public SqlReviewBatchServiceImpl(SqlReviewBatchMapper batchMapper,
                                     SqlReviewItemMapper itemMapper,
                                     SqlReviewBatchPersister persister,
                                     DbSourceService dbSourceService,
                                     SqlPermissionService sqlPermissionService,
                                     SqlImpactAnalyzer impactAnalyzer,
                                     RabbitTemplate rabbitTemplate,
                                     SqlPlatformMetrics metrics) {
        this.batchMapper = batchMapper;
        this.itemMapper = itemMapper;
        this.persister = persister;
        this.dbSourceService = dbSourceService;
        this.sqlPermissionService = sqlPermissionService;
        this.impactAnalyzer = impactAnalyzer;
        this.rabbitTemplate = rabbitTemplate;
        this.metrics = metrics;
    }

    /**
     * 提交批次。
     *
     * <p>⚠️ <b>刻意不加 @Transactional</b>，理由和单条工单一样：
     * 中间有 N 次 EXPLAIN，每一次都是连业务库的外部调用（最长 10 秒）。
     * 把它们包进一个平台库事务里，等于拿着平台库连接去等别人的库。
     *
     * <p>顺序也是刻意的：<b>先全部校验完，再开始跑 EXPLAIN</b>。
     * 反过来的话，第 5 条语法错会让前 4 次 EXPLAIN 白跑 —— 而它们都连业务库。
     */
    @Override
    public SqlReviewBatchVO submit(Long userId, SqlReviewBatchSubmitDTO dto) {
        DbSource dbSource = dbSourceService.getEnabledByIdAndUserId(userId, dto.getDataSourceId());
        SqlDialect dialect = SqlDialect.fromType(dbSource.getType());

        List<String> statements = dto.getStatements();
        if (statements == null || statements.isEmpty()) {
            throw new BusinessException("至少提交一条语句");
        }
        if (statements.size() > maxItems) {
            throw new BusinessException("一个批次最多 " + maxItems + " 条语句，当前 " + statements.size() + " 条");
        }

        Set<SqlType> allowed = sqlPermissionService.getReviewableTypes();

        // ---- 第一步：全部校验（含形态），一条不合法就整批拒绝 ----
        List<SqlValidateUtil.ValidationResult> validated = new ArrayList<>(statements.size());
        for (int i = 0; i < statements.size(); i++) {
            int seq = i + 1;
            String sql = statements.get(i);
            if (sql == null || sql.isBlank()) {
                throw new BusinessException("第 " + seq + " 条是空语句");
            }
            SqlValidateUtil.ValidationResult result;
            try {
                result = SqlValidateUtil.validate(sql, allowed, dialect);
            } catch (SqlTypeNotAllowedException e) {
                throw new BusinessException("第 " + seq + " 条：" + explainNotReviewable(e.getActualType()));
            } catch (BusinessException e) {
                throw new BusinessException("第 " + seq + " 条：" + e.getMessage());
            }
            if (WriteStatementShape.isMultiTableWrite(sql)) {
                throw new BusinessException("第 " + seq + " 条是多表 UPDATE / DELETE：会同时对多张表加锁，"
                        + "且无法生成反向 SQL。请拆成多条单表语句");
            }
            validated.add(result);
        }

        // ---- 第二步：逐条影响面（连业务库跑 EXPLAIN，失败不影响提交） ----
        List<SqlImpactAnalyzer.ImpactAnalysis> impacts = new ArrayList<>(statements.size());
        for (int i = 0; i < statements.size(); i++) {
            impacts.add(impactAnalyzer.analyze(dbSource, dialect, statements.get(i), validated.get(i).tables()));
        }

        // ---- 第三步：落库（平台库唯一一个事务） ----
        SqlReviewBatch batch = new SqlReviewBatch();
        batch.setUserId(userId);
        batch.setDataSourceId(dbSource.getId());
        batch.setStatus(BatchStatus.PENDING);
        batch.setTotalItems(statements.size());
        batch.setSucceededItems(0);
        batch.setRequestToken(blankToNull(dto.getRequestToken()));

        List<SqlReviewItem> items = new ArrayList<>(statements.size());
        for (int i = 0; i < statements.size(); i++) {
            SqlValidateUtil.ValidationResult v = validated.get(i);
            SqlImpactAnalyzer.ImpactAnalysis impact = impacts.get(i);
            SqlReviewItem item = new SqlReviewItem();
            item.setSeq(i + 1);
            item.setSqlText(statements.get(i));
            item.setSqlType(v.sqlType().name());
            item.setInvolvedTables(String.join(",", impact.tables()));
            item.setEstimatedRows(impact.estimatedRows());
            item.setEstimateNote(impact.note());
            item.setStatus(ItemStatus.PENDING);
            items.add(item);
        }

        SqlReviewBatch saved;
        boolean reused;
        try {
            persister.insertBatchWithItems(batch, items);
            saved = batch;
            reused = false;
        } catch (DuplicateKeyException e) {
            // 幂等键 (user_id, request_token) 挡住了重复提交 —— 但必须确认是"同一次提交"
            SqlReviewBatch existing = findByToken(userId, batch.getRequestToken());
            if (existing == null) {
                // 撞的是别的唯一键，不是幂等键：原样抛出，别伪装成"重复提交"
                throw e;
            }
            if (!isSameSubmission(existing, batch, items)) {
                throw new BusinessException("这个 requestToken 已经用于另一次提交了。"
                        + "幂等键代表「同一次提交的重试」，换一批 SQL 请换一个 token");
            }
            log.info("重复提交命中幂等键，返回已存在的批次。userId={}, token={}, batchId={}",
                    userId, batch.getRequestToken(), existing.getId());
            saved = existing;
            reused = true;
        }

        // ---- 第四步：投递（落库之后才发；发不出去不抛给用户，交给补偿任务） ----
        if (!reused) {
            enqueueForExecution(saved.getId());
        }

        return toVO(saved, reused ? listItems(saved.getId()) : items);
    }

    @Override
    public IPage<SqlReviewBatchVO> pageMine(Long userId, long current, long size) {
        Page<SqlReviewBatch> page = new Page<>(current, clampSize(size));
        return batchMapper.selectPage(page, new LambdaQueryWrapper<SqlReviewBatch>()
                        .eq(SqlReviewBatch::getUserId, userId)
                        .orderByDesc(SqlReviewBatch::getId))
                .convert(batch -> toVO(batch, List.of()));
    }

    @Override
    public IPage<SqlReviewBatchVO> pagePending(long current, long size) {
        requireAdmin();
        Page<SqlReviewBatch> page = new Page<>(current, clampSize(size));
        return batchMapper.selectPage(page, new LambdaQueryWrapper<SqlReviewBatch>()
                        .eq(SqlReviewBatch::getStatus, BatchStatus.PENDING)
                        // 先提交的先审：按 id 升序而不是时间，同秒内次序才稳定
                        .orderByAsc(SqlReviewBatch::getId))
                .convert(batch -> toVO(batch, List.of()));
    }

    @Override
    public SqlReviewBatchVO detail(Long userId, Long id) {
        SqlReviewBatch batch = load(id);
        if (!Objects.equals(batch.getUserId(), userId) && !UserContext.isAdmin()) {
            // 统一回「不存在」：回「无权查看」等于告诉对方这个 id 是真的（可被枚举）
            throw new BusinessException("批次不存在");
        }
        return toVO(batch, listItems(id));
    }

    /**
     * 批准。
     *
     * <p>和单条工单完全同构：四眼原则 → 一条条件更新 PENDING → APPROVED → 落库之后才投递。
     * 唯一区别是这一条 UPDATE 换来了 N 条语句的放行 ——
     * 这正是批次的意义，也是它必须同样严格的原因：<b>一次误批的爆炸半径是 N 条</b>。
     */
    @Override
    public void approve(Long reviewerId, Long id, String comment) {
        requireAdmin();
        SqlReviewBatch batch = load(id);

        if (Objects.equals(batch.getUserId(), reviewerId) && !allowSelfApprove) {
            throw new BusinessException("不能审批自己提交的批次，请由另一位管理员处理");
        }

        int affected = batchMapper.update(null, new LambdaUpdateWrapper<SqlReviewBatch>()
                .eq(SqlReviewBatch::getId, id)
                // 把"必须是 PENDING"写进 WHERE：两个管理员同时点通过，只有一个能 affected=1
                .eq(SqlReviewBatch::getStatus, BatchStatus.PENDING)
                .set(SqlReviewBatch::getStatus, BatchStatus.APPROVED)
                .set(SqlReviewBatch::getReviewerId, reviewerId)
                .set(SqlReviewBatch::getReviewComment, blankToNull(comment))
                .set(SqlReviewBatch::getReviewedAt, LocalDateTime.now())
                // 显式写 updated_at：补偿任务按它判卡死，必须与判定用同一个时钟
                .set(SqlReviewBatch::getUpdatedAt, LocalDateTime.now()));

        if (affected != 1) {
            throw new BusinessException("批次已被处理过，请刷新后查看最新状态");
        }

        enqueueForExecution(id);
    }

    @Override
    public void reject(Long reviewerId, Long id, String comment) {
        requireAdmin();
        if (comment == null || comment.isBlank()) {
            throw new BusinessException("驳回必须写明原因，否则申请人不知道需要修改什么");
        }
        if (batchMapper.selectById(id) == null) {
            throw new BusinessException("批次不存在");
        }

        // 驳回不限制"自己驳回自己"：那本质上就是撤回
        int affected = batchMapper.update(null, new LambdaUpdateWrapper<SqlReviewBatch>()
                .eq(SqlReviewBatch::getId, id)
                .eq(SqlReviewBatch::getStatus, BatchStatus.PENDING)
                .set(SqlReviewBatch::getStatus, BatchStatus.REJECTED)
                .set(SqlReviewBatch::getReviewerId, reviewerId)
                .set(SqlReviewBatch::getReviewComment, comment.trim())
                .set(SqlReviewBatch::getReviewedAt, LocalDateTime.now())
                .set(SqlReviewBatch::getUpdatedAt, LocalDateTime.now()));

        if (affected != 1) {
            throw new BusinessException("批次已被处理过，请刷新后查看最新状态");
        }
        log.info("批次被驳回。batchId={}, reviewerId={}", id, reviewerId);
    }

    // ------------------------------------------------------------------
    // 内部方法
    // ------------------------------------------------------------------

    /** 投递执行消息：绝不把异常抛给审批人（批准已经生效，抛错会被误读成"没成功"）。 */
    private void enqueueForExecution(Long batchId) {
        try {
            rabbitTemplate.convertAndSend(RabbitConfig.REVIEW_BATCH_QUEUE, batchId,
                    new CorrelationData("review-batch-" + batchId));
        } catch (Exception e) {
            metrics.recordPublishFailure(LINK_BATCH);
            log.error("批次已批准但投递执行消息失败，批次将停在 APPROVED，"
                    + "由 SqlReviewBatchRecoveryJob 补偿重投。batchId={}", batchId, e);
        }
    }

    private SqlReviewBatch load(Long id) {
        SqlReviewBatch batch = batchMapper.selectById(id);
        if (batch == null) {
            throw new BusinessException("批次不存在");
        }
        return batch;
    }

    private List<SqlReviewItem> listItems(Long batchId) {
        return itemMapper.selectList(new LambdaQueryWrapper<SqlReviewItem>()
                .eq(SqlReviewItem::getBatchId, batchId)
                .orderByAsc(SqlReviewItem::getSeq));
    }

    private SqlReviewBatch findByToken(Long userId, String token) {
        if (token == null) {
            return null;
        }
        return batchMapper.selectOne(new LambdaQueryWrapper<SqlReviewBatch>()
                .eq(SqlReviewBatch::getUserId, userId)
                .eq(SqlReviewBatch::getRequestToken, token));
    }

    /**
     * 幂等键命中时，确认这是同一次提交，而不是被复用的 token。
     *
     * <p>前端如果把 token 做成"一个会话一个"，用户第二次提交一批完全不同的 SQL
     * 就会落到这里：直接返回旧批次，界面显示"提交成功"，而那批新 SQL 从来没入库 ——
     * 这和"审批人看到 A、执行的是 B"是同一类问题。
     */
    private boolean isSameSubmission(SqlReviewBatch existing, SqlReviewBatch current, List<SqlReviewItem> items) {
        if (!Objects.equals(existing.getDataSourceId(), current.getDataSourceId())) {
            return false;
        }
        if (!Objects.equals(existing.getTotalItems(), current.getTotalItems())) {
            return false;
        }
        List<SqlReviewItem> stored = listItems(existing.getId());
        if (stored.size() != items.size()) {
            return false;
        }
        for (int i = 0; i < stored.size(); i++) {
            if (!Objects.equals(stored.get(i).getSqlText(), items.get(i).getSqlText())) {
                return false;
            }
        }
        return true;
    }

    /** 类型不在受理范围时，说一句对用户真正有用的话（与单条工单口径一致）。 */
    private String explainNotReviewable(SqlType type) {
        if (type == SqlType.SELECT) {
            return "这是查询语句，不需要走审核工单，直接在查询页执行即可";
        }
        if (type == SqlType.DDL) {
            return "结构变更（DDL）不在工单受理范围内。工单是给「改数据」用的，"
                    + "这类操作请走 DBA 流程";
        }
        return "该类型的语句不在工单受理范围内：" + type;
    }

    private void requireAdmin() {
        if (!UserContext.isAdmin()) {
            throw new BusinessException("只有管理员可以审批 SQL 工单");
        }
    }

    private long clampSize(long size) {
        if (size <= 0) {
            return 10;
        }
        return Math.min(size, PageConstants.MAX_PAGE_SIZE);
    }

    private String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private SqlReviewBatchVO toVO(SqlReviewBatch batch, List<SqlReviewItem> items) {
        SqlReviewBatchVO vo = new SqlReviewBatchVO();
        vo.setId(batch.getId());
        vo.setDataSourceId(batch.getDataSourceId());
        vo.setStatus(batch.getStatus());
        vo.setTotalItems(batch.getTotalItems());
        vo.setSucceededItems(batch.getSucceededItems());
        vo.setReviewerId(batch.getReviewerId());
        vo.setReviewComment(batch.getReviewComment());
        vo.setReviewedAt(batch.getReviewedAt());
        vo.setCreatedAt(batch.getCreatedAt());
        vo.setResultNote(batch.getResultNote());

        List<SqlReviewBatchVO.Item> itemVOs = new ArrayList<>(items.size());
        for (SqlReviewItem item : items) {
            SqlReviewBatchVO.Item iv = new SqlReviewBatchVO.Item();
            iv.setId(item.getId());
            iv.setSeq(item.getSeq());
            iv.setSqlText(item.getSqlText());
            iv.setSqlType(item.getSqlType());
            iv.setInvolvedTables(item.getInvolvedTables());
            iv.setEstimatedRows(item.getEstimatedRows());
            iv.setEstimateNote(item.getEstimateNote());
            iv.setStatus(item.getStatus());
            iv.setAffectedRows(item.getAffectedRows());
            iv.setErrorMessage(item.getErrorMessage());
            iv.setExecutedAt(item.getExecutedAt());
            itemVOs.add(iv);
        }
        vo.setItems(itemVOs);
        return vo;
    }
}
