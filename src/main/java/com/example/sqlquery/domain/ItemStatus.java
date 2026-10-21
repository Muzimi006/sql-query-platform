package com.example.sqlquery.domain;

/**
 * 批次里<b>单条</b>语句的状态。
 *
 * <p>它和 {@link BatchStatus} 是两级状态：批次回答"这一批整体怎么样"，
 * 子项回答"具体第几条、为什么"。只有两级都有，用户看到的才不是一句
 * "本批执行失败"，而是"第 3 条失败：Unknown column，前 2 条已生效"。
 *
 * <p>{@link #SKIPPED} 是刻意独立的一个值：前一条失败之后，后面的语句
 * <b>根本没被执行</b>——把它记成 FAILED，等于谎报"这条也跑挂了"。
 */
public final class ItemStatus {

    private ItemStatus() {
    }

    /** 等待执行。 */
    public static final String PENDING = "PENDING";

    /** 已被消费者认领，正在执行。 */
    public static final String EXECUTING = "EXECUTING";

    /** 执行成功（终态）。 */
    public static final String EXECUTED = "EXECUTED";

    /** 执行失败（终态）。 */
    public static final String FAILED = "FAILED";

    /** 前一条失败，本条被跳过、从未执行（终态）。 */
    public static final String SKIPPED = "SKIPPED";
}
