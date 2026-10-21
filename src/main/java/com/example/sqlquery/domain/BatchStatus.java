package com.example.sqlquery.domain;

/**
 * SQL 审核<b>批次</b>的状态。
 *
 * <h2>状态机（6 条边，和单条工单同构）</h2>
 *
 * <pre>
 *   PENDING ──批准──▶ APPROVED ──消费者认领──▶ EXECUTING ──全部成功──▶ EXECUTED
 *      │                                            ├──部分成功──▶ PARTIAL
 *      │                                            └──第一条就失败▶ FAILED
 *      └──驳回──▶ REJECTED
 *
 *   APPROVED ──补偿放弃──▶ FAILED
 * </pre>
 *
 * <p>为什么<b>多出一个 PARTIAL</b>：一批 N 条里，第 k 条失败、前 k-1 条已经提交，
 * 这时候既不能说"成功"也不能说"失败"——运维要做的事完全不同：
 * <b>PARTIAL 必须去核对前 k-1 条</b>（它们真的改了数据），
 * FAILED 则要看第一条为什么没跑起来。
 *
 * <p>⚠️ 这和 REJECTED / FAILED 分开是同一个理由：<b>状态值一糊，处置动作就跟着糊</b>。
 *
 * <p>终态：EXECUTED / PARTIAL / FAILED / REJECTED —— 都没有回边。
 */
public final class BatchStatus {

    private BatchStatus() {
    }

    /** 已提交，等待审批。 */
    public static final String PENDING = "PENDING";

    /** 审批通过，等待执行。 */
    public static final String APPROVED = "APPROVED";

    /** 被驳回（终态）。 */
    public static final String REJECTED = "REJECTED";

    /** 已被消费者认领，正在逐条执行。 */
    public static final String EXECUTING = "EXECUTING";

    /** 全部子项成功（终态）。 */
    public static final String EXECUTED = "EXECUTED";

    /** 中途失败：前面若干条已经生效（终态，需要人工核对）。 */
    public static final String PARTIAL = "PARTIAL";

    /** 第一条就失败 / 补偿放弃（终态）。 */
    public static final String FAILED = "FAILED";

    /** 还没结束、需要轮询或补偿的状态。 */
    public static boolean isOpen(String status) {
        return PENDING.equals(status) || APPROVED.equals(status) || EXECUTING.equals(status);
    }
}
