package com.example.sqlquery.infra;

import java.sql.SQLException;

/**
 * 判断一次失败是不是<b>数据库死锁</b>（MySQL 1213 / {@code Deadlock found when trying to get lock}）。
 *
 * <h2>为什么要单独认这一类失败</h2>
 *
 * <p>写语句执行失败的原因有很多，但它们<b>对用户的含义完全不同</b>：
 *
 * <table border="1">
 *   <caption>三类失败</caption>
 *   <tr><th>失败</th><th>数据被改了吗</th><th>用户该做什么</th></tr>
 *   <tr><td>语法错 / 列不存在</td><td>没有，一条都没执行</td><td>改 SQL 重新提交</td></tr>
 *   <tr><td><b>死锁 1213</b></td><td><b>没有 —— 死锁是整条语句被回滚</b></td>
 *       <td><b>直接重新提交即可</b>（这次失败是干净的）</td></tr>
 *   <tr><td>执行成功但结果没写回</td><td><b>有</b></td><td>先去核对数据</td></tr>
 * </table>
 *
 * <p>把死锁混进"未知"里，用户会去做一次本来不必要的核对；
 * 而把它当成"可重试"又过头了——{@link #isDeadlock(Throwable)} 只负责<b>把话说准</b>，
 * 决策仍然是"不自动重试、交给人重新提交"：写语句不幂等，
 * 我们只能证明"这一条被回滚了"，证明不了"重跑一次的业务语义还对"。
 */
public final class DeadlockDetector {

    /** MySQL 的死锁错误码（ER_LOCK_DEADLOCK）。 */
    private static final int MYSQL_DEADLOCK_ERROR_CODE = 1213;

    private DeadlockDetector() {
    }

    /**
     * 沿异常链判断这次失败是不是死锁。
     *
     * <p>必须走 cause 链：异常经常被包好几层
     * （{@code BusinessException} → {@code MyBatisSystemException} → {@code SQLException}）。
     */
    public static boolean isDeadlock(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 10) {   // 防御异常链成环
            if (current instanceof SQLException sqlEx
                    && sqlEx.getErrorCode() == MYSQL_DEADLOCK_ERROR_CODE) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.contains("Deadlock found when trying to get lock")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
