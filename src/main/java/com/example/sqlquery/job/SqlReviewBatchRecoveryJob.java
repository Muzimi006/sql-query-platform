package com.example.sqlquery.job;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.sqlquery.domain.BatchStatus;
import com.example.sqlquery.domain.ItemStatus;
import com.example.sqlquery.entity.SqlReviewBatch;
import com.example.sqlquery.entity.SqlReviewItem;
import com.example.sqlquery.mapper.SqlReviewBatchMapper;
import com.example.sqlquery.mapper.SqlReviewItemMapper;
import com.example.sqlquery.metrics.SqlPlatformMetrics;
import com.example.sqlquery.mq.RabbitConfig;
import com.example.sqlquery.mq.RabbitPublishConfirmer;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 批次工单的补偿任务：把卡住的两个状态各推一把。
 *
 * <h2>和单条工单的补偿同构，但有一处<b>故意不同</b></h2>
 *
 * <p>单条工单的 {@code EXECUTING} 卡死只能标 {@code FAILED}「结果未知」——
 * 因为它是一条语句，要么做了要么没做，中间没有可读的进度。
 *
 * <p>批次不一样：<b>子项上是有进度的</b>。所以这里判死时会去数子项状态，
 * 已经 {@code EXECUTED} 的保留（它们真的改了数据），
 * 剩下没跑的标 {@code SKIPPED}，整批判 {@code PARTIAL}（一条都没成才是 {@code FAILED}）。
 * 这一条不是"更宽松"，而是<b>更准确</b>——把已知的部分和未知的部分分开交给不同的人做。
 *
 * <h2>两条不变式（启动时就校验，别等出事）</h2>
 * <ol>
 *   <li>放弃重投用 {@code reviewedAt} 计时，<b>不能用 updatedAt</b> ——
 *       重投会刷新 updatedAt，用它当计时器，放弃条件永远不成立；</li>
 *   <li>{@code stuck-executing-minutes} 必须<b>大于</b> 最坏执行耗时
 *       （{@code max-items × review.query-timeout-seconds}）：
 *       20 条 × 120 秒 = 40 分钟，所以默认 60 分钟。</li>
 * </ol>
 */
@Slf4j
@Component
public class SqlReviewBatchRecoveryJob {

    private static final String LINK_BATCH = "review-batch";

    private final SqlReviewBatchMapper batchMapper;
    private final SqlReviewItemMapper itemMapper;
    private final RabbitTemplate rabbitTemplate;
    private final RabbitPublishConfirmer publishConfirmer;
    private final SqlPlatformMetrics metrics;

    /** 批准之后多久还没被执行，就重新投递一次。 */
    @Value("${review.batch.stuck-approved-minutes:10}")
    private int stuckApprovedMinutes;

    /** 重投最多持续多久，超过就放弃并标记失败。 */
    @Value("${review.batch.stuck-approved-max-hours:24}")
    private int stuckApprovedMaxHours;

    /** EXECUTING 停留超过这个时长就认定执行中断。 */
    @Value("${review.batch.stuck-executing-minutes:60}")
    private int stuckExecutingMinutes;

    /** 一个批次最多几条语句（和提交侧同一个配置），用于启动时的阈值自检。 */
    @Value("${review.batch.max-items:20}")
    private int maxItems;

    /** 单条语句的执行超时（秒），用于启动时的阈值自检。 */
    @Value("${review.query-timeout-seconds:120}")
    private int statementTimeoutSeconds;

    /** 等重投确认最多等多久。等不到就按"没送出去"处理，下一轮再投。 */
    @Value("${review.batch.recovery-publish-confirm-timeout-ms:5000}")
    private long publishConfirmTimeoutMs;

    public SqlReviewBatchRecoveryJob(SqlReviewBatchMapper batchMapper,
                                     SqlReviewItemMapper itemMapper,
                                     RabbitTemplate rabbitTemplate,
                                     RabbitPublishConfirmer publishConfirmer,
                                     SqlPlatformMetrics metrics) {
        this.batchMapper = batchMapper;
        this.itemMapper = itemMapper;
        this.rabbitTemplate = rabbitTemplate;
        this.publishConfirmer = publishConfirmer;
        this.metrics = metrics;
    }

    /**
     * 启动自检：判死阈值必须大于最坏执行耗时。
     *
     * <p>否则会出现这种事：一个正在正常跑第 12 条的批次被判成"卡死"，
     * 用户在详情页看到"执行中断"配着一批正在生效的语句 —— 状态和数据对不上，
     * 而根因只是两个配置值的关系没对上。启动日志会被刷过去，这条 WARN 至少留在日志里。
     */
    @PostConstruct
    void warnIfTimeBudgetTooSmall() {
        long worstCaseSeconds = (long) maxItems * statementTimeoutSeconds;
        long thresholdSeconds = (long) stuckExecutingMinutes * 60;
        if (thresholdSeconds <= worstCaseSeconds) {
            log.warn("review.batch.stuck-executing-minutes={}（={}秒）<= max-items({}) x review.query-timeout-seconds({}) = {}秒。"
                            + "正在正常执行的批次可能被判成卡死，请调大判死阈值或调小批次上限。",
                    stuckExecutingMinutes, thresholdSeconds, maxItems, statementTimeoutSeconds, worstCaseSeconds);
        }
    }

    /** 默认每 5 分钟扫一次（与单条工单同频，运维只需要记一个节奏）。 */
    @Scheduled(cron = "${review.batch.recovery-cron:0 */5 * * * ?}")
    public void recover() {
        resendStuckApproved();
        failStuckExecuting();
    }

    /** APPROVED 卡住 → 重新投递执行消息（重复投递是安全的，认领会挡掉）。 */
    private void resendStuckApproved() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime resendBefore = now.minusMinutes(stuckApprovedMinutes);
        LocalDateTime giveUpBefore = now.minusHours(stuckApprovedMaxHours);

        List<SqlReviewBatch> stuck = batchMapper.selectList(new LambdaQueryWrapper<SqlReviewBatch>()
                .eq(SqlReviewBatch::getStatus, BatchStatus.APPROVED)
                .lt(SqlReviewBatch::getUpdatedAt, resendBefore));

        for (SqlReviewBatch batch : stuck) {
            try {
                resendOne(batch, giveUpBefore);
            } catch (Exception e) {
                // 逐条捕获：一条投递失败不能把这一轮剩下的全跳过
                log.error("批次补偿重投失败。batchId={}", batch.getId(), e);
            }
        }
    }

    private void resendOne(SqlReviewBatch batch, LocalDateTime giveUpBefore) {
        // ⚠️ 放弃判定用 reviewedAt（审批那一刻，写一次不再变动），
        //    不能用 updatedAt —— 重投会刷新它，放弃条件就永远不成立了
        LocalDateTime approvedAt = batch.getReviewedAt() != null
                ? batch.getReviewedAt()
                : batch.getUpdatedAt();
        if (approvedAt != null && approvedAt.isBefore(giveUpBefore)) {
            int affected = batchMapper.update(null, new LambdaUpdateWrapper<SqlReviewBatch>()
                    .eq(SqlReviewBatch::getId, batch.getId())
                    .eq(SqlReviewBatch::getStatus, BatchStatus.APPROVED)
                    .set(SqlReviewBatch::getStatus, BatchStatus.FAILED)
                    .set(SqlReviewBatch::getResultNote,
                            "批准后长时间无法投递到消息队列，已停止重试。请确认 RabbitMQ 正常后重新提交这一批")
                    .set(SqlReviewBatch::getUpdatedAt, LocalDateTime.now()));
            if (affected == 1) {
                log.error("批次批准后超过 {} 小时仍未投递成功，已放弃重试。batchId={}",
                        stuckApprovedMaxHours, batch.getId());
            }
            return;
        }

        CorrelationData correlationData = new CorrelationData("review-batch-retry-" + batch.getId());
        try {
            rabbitTemplate.convertAndSend(RabbitConfig.REVIEW_BATCH_QUEUE, batch.getId(), correlationData);
        } catch (AmqpException e) {
            // 投递都没成功，就不要动 updated_at —— 下一轮早点重试更好
            throw e;
        }

        // 必须等到 Broker 确认：队列满时（x-overflow=reject-publish-dlx）Broker 是**异步否定确认**，
        // convertAndSend 照样平静返回。不等就会把"被拒收"当成投递成功，
        // 把 updated_at 推到 now，于是下一轮认为"刚处理过"，重投被一轮轮推迟。
        if (!publishConfirmer.awaitConfirmed(correlationData, publishConfirmTimeoutMs, LINK_BATCH)) {
            throw new AmqpException("批次重投未能取得 Broker 确认（队列满 / Broker 抖动），本轮不刷新 updated_at");
        }

        // 投递成功才刷新 updated_at：重投间隔等于 stuck-approved-minutes
        batchMapper.update(null, new LambdaUpdateWrapper<SqlReviewBatch>()
                .eq(SqlReviewBatch::getId, batch.getId())
                .eq(SqlReviewBatch::getStatus, BatchStatus.APPROVED)
                .set(SqlReviewBatch::getUpdatedAt, LocalDateTime.now()));
    }

    /**
     * EXECUTING 卡住 → 按<b>子项进度</b>判死。
     *
     * <p>这是批次和单条最大的不同：单条只能笼统地说"结果未知"，
     * 而批次知道"前 k 条已经 EXECUTED"。所以这里的结论是
     * "前 k 条已生效、剩下没跑"，而不是"整批未知"。
     */
    private void failStuckExecuting() {
        LocalDateTime deadline = LocalDateTime.now().minusMinutes(stuckExecutingMinutes);

        List<SqlReviewBatch> stuck = batchMapper.selectList(new LambdaQueryWrapper<SqlReviewBatch>()
                .eq(SqlReviewBatch::getStatus, BatchStatus.EXECUTING)
                .lt(SqlReviewBatch::getUpdatedAt, deadline));

        for (SqlReviewBatch batch : stuck) {
            try {
                judgeOne(batch);
            } catch (Exception e) {
                log.error("批次判死失败。batchId={}", batch.getId(), e);
            }
        }
    }

    private void judgeOne(SqlReviewBatch batch) {
        Long batchId = batch.getId();

        // 先把还挂着的子项标 SKIPPED：它们**从未执行**（或执行中被打断，结果未知），
        // 但无论如何都不该继续跑 —— 重跑等于拿一次不确定的结果去赌
        itemMapper.update(null, new LambdaUpdateWrapper<SqlReviewItem>()
                .eq(SqlReviewItem::getBatchId, batchId)
                .in(SqlReviewItem::getStatus, ItemStatus.PENDING, ItemStatus.EXECUTING)
                .set(SqlReviewItem::getStatus, ItemStatus.SKIPPED)
                .set(SqlReviewItem::getErrorMessage,
                        "执行中断（结果未知，请人工核对）：批次停留在 EXECUTING 超过 "
                                + stuckExecutingMinutes + " 分钟")
                .set(SqlReviewItem::getUpdatedAt, LocalDateTime.now()));

        long executed = itemMapper.selectCount(new LambdaQueryWrapper<SqlReviewItem>()
                .eq(SqlReviewItem::getBatchId, batchId)
                .eq(SqlReviewItem::getStatus, ItemStatus.EXECUTED));

        String resultNote = executed > 0
                ? "执行中断：前 " + executed + " 条已生效，请核对后再决定剩下 " + (batch.getTotalItems() - executed)
                        + " 条是否需要重新提交"
                : "执行中断，结果未知，请人工核对";

        int affected = batchMapper.update(null, new LambdaUpdateWrapper<SqlReviewBatch>()
                .eq(SqlReviewBatch::getId, batchId)
                .eq(SqlReviewBatch::getStatus, BatchStatus.EXECUTING)
                .set(SqlReviewBatch::getStatus, executed > 0 ? BatchStatus.PARTIAL : BatchStatus.FAILED)
                .set(SqlReviewBatch::getSucceededItems, (int) executed)
                .set(SqlReviewBatch::getResultNote, resultNote)
                .set(SqlReviewBatch::getUpdatedAt, LocalDateTime.now()));

        if (affected == 1) {
            metrics.recordRecoveryFailed(LINK_BATCH);
            log.error("批次停留在 EXECUTING 超过 {} 分钟，已判死。batchId={}, 已生效 {} 条",
                    stuckExecutingMinutes, batchId, executed);
        }
    }
}
