package com.example.sqlquery.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * SQL 审核<b>批次</b>——一次提交、一次审批、N 条语句。
 *
 * <p>它补的是「一条工单只能一条语句」带来的可用性缺口：
 * 跨表数据订正要么拆成 N 张工单批 N 次，要么根本表达不了顺序。
 *
 * <p>⚠️ 但它<b>没有</b>放松任何一条安全约束：
 * <ul>
 *   <li>每条语句仍然要过完整的四道防线（提交一处、执行一处）；</li>
 *   <li>每条语句仍然是<b>独立事务</b>——不存在"N 条一个大事务"；</li>
 *   <li>每条语句仍然各自取前镜像、各自生成反向 SQL。</li>
 * </ul>
 * 被解耦的只是「一次审批」和「一条语句」，不是「一条语句」和「一个事务」。
 */
@Data
@TableName("sql_review_batch")
public class SqlReviewBatch {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 申请人。 */
    private Long userId;

    /** 提交时绑定的数据源；执行时以它为准，不接受前端再传。 */
    private Long dataSourceId;

    /** 见 {@link com.example.sqlquery.domain.BatchStatus}。 */
    private String status;

    /** 本批语句条数，落库时固定 —— 后续子项数量对不上就是数据被改过。 */
    private Integer totalItems;

    /**
     * 已成功的条数。
     *
     * <p>⚠️ 它是<b>进度</b>，不是判据：真正的"这条做过没有"看
     * {@code sql_review_item.status}。计数会被重试覆盖，状态不会。
     */
    private Integer succeededItems;

    private Long reviewerId;

    private String reviewComment;

    private LocalDateTime reviewedAt;

    /** 客户端幂等键，同一次提交的重试不会产生第二条批次。 */
    private String requestToken;

    /**
     * 整批的结论 —— 停在第几条、为什么。
     *
     * <p>为什么要有它：{@code PARTIAL} 只说明"有些成功有些不成功"，
     * 而运维真正要的是"从第几条开始别信了、要去核对前几条"。
     * 只给状态不给这句话，等于把找第一行日志的活推给了别人。
     */
    private String resultNote;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
