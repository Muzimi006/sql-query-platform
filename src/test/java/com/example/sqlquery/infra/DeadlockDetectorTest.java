package com.example.sqlquery.infra;

import com.example.sqlquery.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 死锁识别的测试。
 *
 * <p>为什么值得单独测：死锁是<b>唯一一种"失败了但数据一定没被改"</b>的写失败
 * （整条语句被回滚），所以它必须被单独认出来 —— 用户看到「死锁，请重新提交」
 * 和看到「结果未知，请先核对数据」，要做的动作完全相反。
 * 认错了方向，就是让人白核对一遍数据，或者让人重复执行一次写。
 */
class DeadlockDetectorTest {

    @Test
    @DisplayName("MySQL 1213 直接命中")
    void errorCode1213() {
        SQLException ex = new SQLException("Deadlock found when trying to get lock; try restarting transaction",
                "40001", 1213);
        assertTrue(DeadlockDetector.isDeadlock(ex));
    }

    @Test
    @DisplayName("被包了好几层也要认出来 —— 异常链是常态")
    void wrappedDeeply() {
        SQLException root = new SQLException("x", "40001", 1213);
        Throwable wrapped = new BusinessException("SQL执行失败", new RuntimeException(root));
        assertTrue(DeadlockDetector.isDeadlock(wrapped));
    }

    @Test
    @DisplayName("只有消息、没有错误码时按消息认")
    void messageOnly() {
        assertTrue(DeadlockDetector.isDeadlock(
                new RuntimeException("nested", new SQLException("Deadlock found when trying to get lock"))));
    }

    @Test
    @DisplayName("其它 SQL 错误不算死锁 —— 尤其不能把「写错 SQL」当成死锁")
    void otherErrorsAreNotDeadlock() {
        assertFalse(DeadlockDetector.isDeadlock(new SQLException("Unknown column 'x'", "42S22", 1054)));
        assertFalse(DeadlockDetector.isDeadlock(new RuntimeException("随便一个错误")));
        assertFalse(DeadlockDetector.isDeadlock(null));
    }
}
