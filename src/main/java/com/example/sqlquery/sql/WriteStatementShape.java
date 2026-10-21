package com.example.sqlquery.sql;

import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.update.Update;

import java.util.List;

/**
 * 判断一条写语句的<b>形态</b>：它到底动了几张表。
 *
 * <h2>为什么需要它 —— 这是"单表单语句"这句话从叙述变成约束的地方</h2>
 *
 * <p>以前平台对多表写语句的态度是"照常执行，只是不留存前镜像"（记一条 SKIPPED）。
 * 于是有一句在面试里说不通的话：「我的链路是单表单语句，天然没有跨表加锁」——
 * 而 {@code UPDATE a JOIN b SET a.x = ...} 是<b>能通过白名单的</b>，
 * 它会同时对两张表加锁，反向 SQL 生成不出来，用户还以为有回滚依据。
 *
 * <p>现在改成<b>提交时就拒绝</b>。拒绝的理由不是"我们做不了"，
 * 而是这三条里任何一条都足以让它不该走工单：
 * <ol>
 *   <li><b>它同时锁多张表</b>，加锁顺序由优化器决定，两条并发工单很容易死锁；</li>
 *   <li><b>它生不出一条正确的反向 SQL</b>——不是"难"，是"写出来也是错的"；</li>
 *   <li><b>它没有"单表 + 主键"的可核对边界</b>，出事后没人能照着它对数据。</li>
 * </ol>
 *
 * <p>⚠️ 判据必须同时看 JOIN 和表集合：MySQL 的多表 DELETE 有两种写法
 * （{@code DELETE t1 FROM t1 JOIN t2 ...} 与 {@code DELETE t1, t2 FROM ...}），
 * 它们落在不同字段上，只查一个会漏。这里的判据与
 * {@code SqlUndoRecorder.parseWritable} <b>共用同一套</b>，
 * 避免出现"留存认为它是多表、校验认为它是单表"这种自相矛盾。
 */
public final class WriteStatementShape {

    private WriteStatementShape() {
    }

    /**
     * 是不是多表写语句（多表 UPDATE / 多表 DELETE）。
     *
     * <p>解析失败返回 {@code false}：语法错误应该由第 1 道防线（解析）去报，
     * 这里不该抢在它前面给一个语义更差的错误。
     *
     * @param sql 已经过四道防线、确定为写语句的 SQL
     */
    public static boolean isMultiTableWrite(String sql) {
        Object statement;
        try {
            statement = CCJSqlParserUtil.parse(sql);
        } catch (Exception e) {
            return false;
        }

        if (statement instanceof Update update) {
            // ⚠️ 对 UPDATE 来说，**只要存在 join 就是多表**：
            //    `UPDATE a JOIN b ON ...` 解析成 startJoins=[JOIN b] —— 只有一个元素，
            //    用 size() > 1 去判会漏掉它（这条漏判是单元测试抓出来的，
            //    而旧的留存层用的正是 size() > 1，于是多表 UPDATE 被当成单表去取像）。
            return notEmpty(update.getJoins()) || notEmpty(update.getStartJoins());
        }
        if (statement instanceof Delete delete) {
            // DELETE 的形态和前一种不同：`DELETE t1, t2 FROM ...` 里的 t1/t2 是被删的目标表，
            // 而 `DELETE t1 FROM t1 JOIN t2` 的目标表只有一个、另一张在 joins 里。
            // 两种都要看，只查一个会漏一半。
            return notEmpty(delete.getJoins())
                    || (delete.getTables() != null && delete.getTables().size() > 1);
        }
        return false;
    }

    private static boolean notEmpty(List<?> list) {
        return list != null && !list.isEmpty();
    }
}
