package com.example.sqlquery.mq;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.sqlquery.domain.BatchStatus;
import com.example.sqlquery.domain.ItemStatus;
import com.example.sqlquery.entity.DbSource;
import com.example.sqlquery.entity.SqlReviewBatch;
import com.example.sqlquery.entity.SqlReviewItem;
import com.example.sqlquery.entity.SqlReviewItemUndo;
import com.example.sqlquery.exception.BusinessException;
import com.example.sqlquery.infra.DbSourceCircuitBreaker;
import com.example.sqlquery.infra.DeadlockDetector;
import com.example.sqlquery.mapper.SqlReviewBatchMapper;
import com.example.sqlquery.mapper.SqlReviewItemMapper;
import com.example.sqlquery.mapper.SqlReviewItemUndoMapper;
import com.example.sqlquery.metrics.SqlPlatformMetrics;
import com.example.sqlquery.service.DbSourceService;
import com.example.sqlquery.service.SqlPermissionService;
import com.example.sqlquery.service.SqlUndoRecorder;
import com.example.sqlquery.sql.SqlDialect;
import com.example.sqlquery.sql.SqlType;
import com.example.sqlquery.sql.SqlValidateUtil;
import com.example.sqlquery.sql.WriteStatementShape;
import com.rabbitmq.client.Channel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 批次工单的消费者：认领批次 → 逐条执行 → 写回。
 *
 * <h2>一、为什么要逐条独立事务，而不是一个事务跑完 N 条</h2>
 *
 * <p>「一个事务跑完」听起来更"原子"，但它是错的方向：
 * <ul>
 *   <li>事务从"一条语句"拉长到 N 条，<b>锁持有时间、连接占用、回滚代价全部线性上涨</b> ——
 *       正好抵消掉单条链路上"事务尽量短"的全部设计；</li>
 *   <li>一旦第 N 条超时，前 N-1 条的<b>锁还攥在手里</b>，业务库上其他人全在等；</li>
 *   <li>最坏情况下这是"拿一把锁去做一次批量订正"，而死锁正是这么来的。</li>
 * </ul>
 *
 * <p>所以语义是：<b>逐条提交、失败即停</b>。批次状态记 {@code PARTIAL}，
 * 并把"从第几条开始没做"写进 {@code result_note} —— 把不确定性明确交给人，
 * 和单条链路上"EXECUTING 卡死标 FAILED、不重投"是同一个取舍。
 *
 * <h2>二、为什么不跳过失败继续跑</h2>
 *
 * <p>第 2 条失败了、第 3 条却依赖第 2 条的结果时，"接着跑"会把一个<b>看起来成功</b>的
 * 错误状态写进业务库。跳过只对"彼此无关的语句"成立，而这个性质提交侧保证不了。
 *
 * <h2>三、和 {@link SqlReviewConsumer} 一致的三个决定</h2>
 *
 * <p>执行前重跑四道防线、失败不自动重试、ack 失败不算执行失败 —— 理由逐条见那个类。
 */
@Slf4j
@Component
public class SqlReviewBatchConsumer {

    private static final String LINK_BATCH = "review-batch";

    private final SqlReviewBatchMapper batchMapper;
    private final SqlReviewItemMapper itemMapper;
    private final SqlReviewItemUndoMapper undoMapper;
    private final DbSourceService dbSourceService;
    private final SqlPermissionService sqlPermissionService;
    private final SqlUndoRecorder undoRecorder;
    private final SqlPlatformMetrics metrics;

    public SqlReviewBatchConsumer(SqlReviewBatchMapper batchMapper,
                                  SqlReviewItemMapper itemMapper,
                                  SqlReviewItemUndoMapper undoMapper,
                                  DbSourceService dbSourceService,
                                  SqlPermissionService sqlPermissionService,
                                  SqlUndoRecorder undoRecorder,
                                  SqlPlatformMetrics metrics) {
        this.batchMapper = batchMapper;
        this.itemMapper = itemMapper;
        this.undoMapper = undoMapper;
        this.dbSourceService = dbSourceService;
        this.sqlPermissionService = sqlPermissionService;
        this.undoRecorder = undoRecorder;
        this.metrics = metrics;
    }

    @RabbitListener(queues = RabbitConfig.REVIEW_BATCH_QUEUE, ackMode = "MANUAL")
    public void handle(Long batchId, Channel channel,
                       @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        try {
            if (!tryClaim(batchId)) {
                // 重复投递 / 已经执行过 / 已被驳回：MQ 至少一次投递，这是正常情况
                log.info("批次不处于可执行状态，跳过本次投递（幂等保护）。batchId={}", batchId);
                ack(channel, deliveryTag);
                return;
            }
            execute(batchId);
            ack(channel, deliveryTag);
        } catch (Exception e) {
            log.error("批次执行结果未能落库，投递到死信队列。batchId={}, dlq={}",
                    batchId, RabbitConfig.REVIEW_BATCH_DLQ, e);
            nackToDlq(channel, deliveryTag);
        }
    }

    /**
     * 原子认领：只有 APPROVED 才能被置为 EXECUTING。
     *
     * <p>同一条认领语句换来的是<b>整批</b>的执行权 —— 这是批次唯一的"并发闸门"。
     */
    boolean tryClaim(Long batchId) {
        int affected = batchMapper.update(null, new LambdaUpdateWrapper<SqlReviewBatch>()
                .eq(SqlReviewBatch::getId, batchId)
                .eq(SqlReviewBatch::getStatus, BatchStatus.APPROVED)
                .set(SqlReviewBatch::getStatus, BatchStatus.EXECUTING)
                // 显式写 updated_at：补偿任务按它判卡死，必须与判定用同一个时钟
                .set(SqlReviewBatch::getUpdatedAt, LocalDateTime.now()));
        boolean claimed = affected == 1;
        if (claimed) {
            metrics.recordTaskClaimed(LINK_BATCH);
        }
        return claimed;
    }

    /**
     * 逐条执行。
     *
     * <p>业务失败不往外抛（写进子项、整批收尾即可）——
     * 只有"连结果都写不进数据库"才抛出去交给死信队列。
     */
    void execute(Long batchId) {
        SqlReviewBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            log.warn("批次不存在，跳过。batchId={}", batchId);
            return;
        }

        List<SqlReviewItem> items = itemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SqlReviewItem>()
                        .eq(SqlReviewItem::getBatchId, batchId)
                        .orderByAsc(SqlReviewItem::getSeq));

        // 条数对不上说明数据被改过（或落库时缺了）—— 宁可明确失败，也不要按"现有的几条"执行
        if (items.size() != batch.getTotalItems()) {
            String why = "批次数据不一致：total_items=" + batch.getTotalItems()
                    + "，实际子项 " + items.size() + " 条，未执行任何语句";
            log.error(why + "。batchId={}", batchId);
            finishBatch(batchId, BatchStatus.FAILED, 0, why);
            return;
        }

        DbSource dbSource;
        SqlDialect dialect;
        try {
            // 与单条链路同一个入口：归属校验 + 启用状态校验。
            // 一个批次只取一次数据源 —— 批次就是"一次提交"，语义上等同单条工单的一次取。
            dbSource = dbSourceService.getEnabledByIdAndUserId(batch.getUserId(), batch.getDataSourceId());
            dialect = SqlDialect.fromType(dbSource.getType());
        } catch (Exception e) {
            String why = "数据源不可用，未执行任何语句：";
            log.error(why + "batchId={}", batchId, e);
            markAllSkipped(batchId, why + brief(e.getMessage()));
            finishBatch(batchId, BatchStatus.FAILED, 0, why + brief(e.getMessage()));
            return;
        }

        int succeeded = 0;
        String stopReason = null;

        for (SqlReviewItem item : items) {
            if (!claimItem(item)) {
                // 已经不是 PENDING：重投/重试时走到这里，说明这一条之前已经有结论了。
                // ⚠️ 只有"确实已经执行成功"才计入进度 —— 被别的执行者拿走的（EXECUTING）
                //    和已经失败的不算，否则 succeeded_items 会虚高。
                SqlReviewItem current = itemMapper.selectById(item.getId());
                if (current != null && ItemStatus.EXECUTED.equals(current.getStatus())) {
                    succeeded++;
                }
                continue;
            }

            boolean executed = false;
            try {
                // 执行前重跑四道防线（理由见 SqlReviewConsumer 类注释第二节）
                SqlValidateUtil.ValidationResult validation = SqlValidateUtil.validate(
                        item.getSqlText(), sqlPermissionService.getReviewableTypes(), dialect);
                if (validation.sqlType() == SqlType.SELECT) {
                    throw new BusinessException("批次只执行写语句，第 " + item.getSeq() + " 条是查询语句");
                }
                if (WriteStatementShape.isMultiTableWrite(item.getSqlText())) {
                    throw new BusinessException("批次只执行单表写语句，第 " + item.getSeq() + " 条是多表 UPDATE / DELETE");
                }

                SqlUndoRecorder.WriteResult result = undoRecorder.executeWithUndo(dbSource, item.getSqlText());
                // 从这一刻起，业务库上的这一条已经提交
                executed = true;

                persistUndo(item.getId(), result.capture());
                finishItem(item.getId(), ItemStatus.EXECUTED, result.affectedRows(), null);
                succeeded++;
                log.info("批次子项执行成功。batchId={}, seq={}, affectedRows={}, undo={}",
                        batchId, item.getSeq(), result.affectedRows(), result.capture().status());
            } catch (Exception e) {
                String why;
                if (executed) {
                    why = "本条已生效，但结果未能写回，请先核对数据：";
                } else if (DbSourceCircuitBreaker.classifyFailure(e) == DbSourceCircuitBreaker.FailureClass.TIMEOUT) {
                    // ⭐ 与单条链路同一套「结果未知」话术（理由见 SqlReviewConsumer）：
                    //    写语句超时不承诺「已回滚」，用户照着重试就是重复写。
                    metrics.recordDataSourceTimeout(LINK_BATCH);
                    why = "本条写语句执行超时：是否已生效无法确定（可能已执行、也可能未执行），"
                            + "请先核对数据，勿直接重新提交：";
                } else if (DeadlockDetector.isDeadlock(e)) {
                    why = "本语句因数据库死锁被回滚，未改动任何数据：";
                } else {
                    why = "本轮未执行任何语句（已回滚）：";
                }
                log.error("批次子项执行失败。batchId={}, seq={}, executed={}",
                        batchId, item.getSeq(), executed, e);

                if (!executed) {
                    persistUndo(item.getId(), SqlUndoRecorder.UndoCapture.failed(why + brief(e.getMessage())));
                }
                finishItem(item.getId(), ItemStatus.FAILED, null, why + brief(e.getMessage()));
                stopReason = "第 " + item.getSeq() + " 条失败，批次在此中断：" + why + brief(e.getMessage());
                break;   // 失败即停
            }
        }

        if (stopReason != null) {
            markRemainingSkipped(batchId, stopReason);
        }

        String finalStatus = resolveFinalStatus(succeeded, stopReason != null);
        finishBatch(batchId, finalStatus, succeeded, stopReason);
        metrics.recordTaskExecuted(LINK_BATCH, finalStatus.toLowerCase());
    }

    /**
     * 整批结论：全成 → EXECUTED；中途停且有成功 → PARTIAL；一条都没成 → FAILED。
     *
     * <p>抽成纯函数是刻意的：状态值是最容易"顺手糊成一个"的地方
     * （比如把 PARTIAL 也算成 FAILED，用户就不知道该不该去核对前几条），
     * 而纯函数能被单独测死。
     *
     * @param succeeded 已成功的子项数
     * @param stopped   是否因为某条失败而中断
     */
    static String resolveFinalStatus(int succeeded, boolean stopped) {
        if (!stopped) {
            return BatchStatus.EXECUTED;
        }
        return succeeded > 0 ? BatchStatus.PARTIAL : BatchStatus.FAILED;
    }

    /** 原子认领一条子项：只有 PENDING 才能被置为 EXECUTING。 */
    private boolean claimItem(SqlReviewItem item) {
        int affected = itemMapper.update(null, new LambdaUpdateWrapper<SqlReviewItem>()
                .eq(SqlReviewItem::getId, item.getId())
                .eq(SqlReviewItem::getStatus, ItemStatus.PENDING)
                .set(SqlReviewItem::getStatus, ItemStatus.EXECUTING)
                .set(SqlReviewItem::getUpdatedAt, LocalDateTime.now()));
        return affected == 1;
    }

    /** 写回一条子项的结果（条件更新：只允许从 EXECUTING 迁移）。 */
    private void finishItem(Long itemId, String status, Long affectedRows, String errorMessage) {
        itemMapper.update(null, new LambdaUpdateWrapper<SqlReviewItem>()
                .eq(SqlReviewItem::getId, itemId)
                .eq(SqlReviewItem::getStatus, ItemStatus.EXECUTING)
                .set(SqlReviewItem::getStatus, status)
                .set(SqlReviewItem::getAffectedRows, affectedRows)
                .set(SqlReviewItem::getErrorMessage, errorMessage)
                .set(SqlReviewItem::getExecutedAt, LocalDateTime.now())
                .set(SqlReviewItem::getUpdatedAt, LocalDateTime.now()));
    }

    /** 把还没跑的子项标成 SKIPPED —— 它们<b>从未执行</b>，不能记成 FAILED。 */
    private void markRemainingSkipped(Long batchId, String reason) {
        itemMapper.update(null, new LambdaUpdateWrapper<SqlReviewItem>()
                .eq(SqlReviewItem::getBatchId, batchId)
                .eq(SqlReviewItem::getStatus, ItemStatus.PENDING)
                .set(SqlReviewItem::getStatus, ItemStatus.SKIPPED)
                .set(SqlReviewItem::getErrorMessage, "前一条失败，本条未执行：" + reason)
                .set(SqlReviewItem::getUpdatedAt, LocalDateTime.now()));
    }

    private void markAllSkipped(Long batchId, String reason) {
        itemMapper.update(null, new LambdaUpdateWrapper<SqlReviewItem>()
                .eq(SqlReviewItem::getBatchId, batchId)
                .in(SqlReviewItem::getStatus, ItemStatus.PENDING, ItemStatus.EXECUTING)
                .set(SqlReviewItem::getStatus, ItemStatus.SKIPPED)
                .set(SqlReviewItem::getErrorMessage, reason)
                .set(SqlReviewItem::getUpdatedAt, LocalDateTime.now()));
    }

    /** 写回整批结论。<b>必须是条件更新</b>：只允许从 EXECUTING 迁移。 */
    private void finishBatch(Long batchId, String status, int succeeded, String resultNote) {
        int affected = batchMapper.update(null, new LambdaUpdateWrapper<SqlReviewBatch>()
                .eq(SqlReviewBatch::getId, batchId)
                .eq(SqlReviewBatch::getStatus, BatchStatus.EXECUTING)
                .set(SqlReviewBatch::getStatus, status)
                .set(SqlReviewBatch::getSucceededItems, succeeded)
                .set(SqlReviewBatch::getResultNote, resultNote)
                .set(SqlReviewBatch::getUpdatedAt, LocalDateTime.now()));

        if (affected == 0) {
            metrics.recordResultDropped(LINK_BATCH);
            log.error("批次已不再处于 EXECUTING，本次执行结果未落库，需人工核对。batchId={}, 本次结果={}",
                    batchId, status);
        }
    }

    /** 落前镜像；失败只记日志（留痕丢在日志里还能捞回来，反过来不行）。 */
    private void persistUndo(Long itemId, SqlUndoRecorder.UndoCapture capture) {
        try {
            SqlReviewItemUndo undo = new SqlReviewItemUndo();
            undo.setItemId(itemId);
            undo.setCaptureStatus(capture.status());
            undo.setReason(capture.reason());
            undo.setTableName(capture.tableName());
            undo.setRowCount(capture.rowCount());
            undo.setBeforeJson(capture.beforeJson());
            undo.setAfterJson(capture.afterJson());
            undo.setInverseSql(capture.inverseSql());
            undo.setCreatedAt(LocalDateTime.now());
            if (undoMapper.selectById(itemId) == null) {
                undoMapper.insert(undo);
            } else {
                undoMapper.updateById(undo);
            }
        } catch (Exception e) {
            log.error("批次子项留痕写入失败（反向 SQL 见本行日志，可人工捞回）。itemId={}, inverseSql={}",
                    itemId, capture.inverseSql(), e);
        }
    }

    private void ack(Channel channel, long deliveryTag) {
        try {
            channel.basicAck(deliveryTag, false);
        } catch (Exception e) {
            metrics.recordAckFailed(LINK_BATCH);
            log.warn("确认消息失败（channel 已坏？）。这不代表执行失败：消息重投会被认领逻辑挡住。deliveryTag={}",
                    deliveryTag, e);
        }
    }

    private void nackToDlq(Channel channel, long deliveryTag) {
        try {
            channel.basicNack(deliveryTag, false, false);
        } catch (Exception e) {
            metrics.recordAckFailed(LINK_BATCH);
            log.warn("投递到死信队列失败（channel 已坏？）。消息会在 channel 关闭后重投。deliveryTag={}",
                    deliveryTag, e);
        }
    }

    private String brief(String message) {
        return message == null ? "未知错误" : (message.length() > 200 ? message.substring(0, 200) + "…" : message);
    }
}
