package com.example.sqlquery.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 批次里的一条语句。
 *
 * <p>⚠️ <b>执行时以 {@link #sqlText} 存的为准，绝不接受前端再传一次</b>——
 * 否则会出现"审批人看到的是 A、实际执行的是 B"，这是审批类系统最经典的洞（TOCTOU）。
 */
@Data
@TableName("sql_review_item")
public class SqlReviewItem {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long batchId;

    /** 从 1 开始的执行顺序；(batch_id, seq) 上有唯一索引。 */
    private Integer seq;

    private String sqlText;

    private String sqlType;

    /** AST 解析出的表名，逗号分隔 —— 审批人靠它看"这一条会动哪几张表"。 */
    private String involvedTables;

    /** EXPLAIN 的<b>扫描</b>行数（不是影响行数，字段命名要诚实）。 */
    private Long estimatedRows;

    private String estimateNote;

    /** 见 {@link com.example.sqlquery.domain.ItemStatus}。 */
    private String status;

    private Long affectedRows;

    private String errorMessage;

    private LocalDateTime executedAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
