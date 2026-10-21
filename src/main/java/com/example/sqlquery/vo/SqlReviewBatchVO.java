package com.example.sqlquery.vo;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 批次工单的出参。<b>两级结构</b>：批次一层、子项一层。
 *
 * <p>为什么必须把子项一起带出来：用户真正想看的是「第几条、改哪张表、为什么失败」。
 * 只回一个 {@code status=PARTIAL} 等于让人自己去猜。
 *
 * <p>⚠️ 子项里包含完整 {@code sqlText} —— 审批人必须能读到他<b>即将放行</b>的那条语句原文。
 * 不给原文只给摘要，等于让他签一份看不全的合同。
 */
@Data
public class SqlReviewBatchVO {

    private Long id;

    private Long dataSourceId;

    /** 见 {@link com.example.sqlquery.domain.BatchStatus}。 */
    private String status;

    private Integer totalItems;

    /** 进度（不是判据）：已经成功的条数。 */
    private Integer succeededItems;

    private Long reviewerId;

    private String reviewComment;

    private LocalDateTime reviewedAt;

    private LocalDateTime createdAt;

    /** 整批结论：停在第几条、为什么（PARTIAL / FAILED 时才有内容）。 */
    private String resultNote;

    private List<Item> items;

    /** 批次里的一条语句。 */
    @Data
    public static class Item {

        private Long id;

        private Integer seq;

        private String sqlText;

        private String sqlType;

        /** AST 解析出的表名，逗号分隔。 */
        private String involvedTables;

        /** EXPLAIN 的扫描行数（不是影响行数）。 */
        private Long estimatedRows;

        private String estimateNote;

        /** 见 {@link com.example.sqlquery.domain.ItemStatus}。 */
        private String status;

        private Long affectedRows;

        private String errorMessage;

        private LocalDateTime executedAt;
    }
}
