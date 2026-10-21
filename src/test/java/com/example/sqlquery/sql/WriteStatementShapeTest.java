package com.example.sqlquery.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「工单只收单表写语句」这条约束的判据测试。
 *
 * <p>为什么值得单独测：这条判据以前<b>只存在于留存层</b>（多表写语句照跑、只是不留前镜像），
 * 于是对外那句「我的链路是单表单语句」是说不通的 —— 多表 UPDATE 能过白名单、
 * 会同时锁两张表、还生成不出反向 SQL。现在它是约束，判据就必须锁死。
 */
class WriteStatementShapeTest {

    @Nested
    @DisplayName("多表写：必须识别出来")
    class MultiTable {

        @Test
        @DisplayName("UPDATE ... JOIN：MySQL 的多表更新")
        void updateWithJoin() {
            assertTrue(WriteStatementShape.isMultiTableWrite(
                    "update t_order o join t_venue v on o.venue_id = v.id set o.status = 'x'"));
        }

        @Test
        @DisplayName("DELETE t1 FROM t1 JOIN t2：第一种多表 DELETE 写法")
        void deleteUsingJoin() {
            assertTrue(WriteStatementShape.isMultiTableWrite(
                    "delete o from t_order o join t_venue v on o.venue_id = v.id where v.id = 1"));
        }

        @Test
        @DisplayName("DELETE t1, t2 FROM ...：第二种多表 DELETE 写法（落在 getTables 上）")
        void deleteMultipleTargets() {
            assertTrue(WriteStatementShape.isMultiTableWrite(
                    "delete o, v from t_order o, t_venue v where o.venue_id = v.id"));
        }
    }

    @Nested
    @DisplayName("单表写：不能误杀")
    class SingleTable {

        @Test
        @DisplayName("普通单表 UPDATE")
        void plainUpdate() {
            assertFalse(WriteStatementShape.isMultiTableWrite(
                    "update t_order set status = 'x' where id = 1"));
        }

        @Test
        @DisplayName("单表 DELETE")
        void plainDelete() {
            assertFalse(WriteStatementShape.isMultiTableWrite(
                    "delete from t_order where id = 1"));
        }

        @Test
        @DisplayName("带子查询的 UPDATE：第 2 张表只被读，不算多表写")
        void updateWithSubqueryRead() {
            assertFalse(WriteStatementShape.isMultiTableWrite(
                    "update t_order set venue_id = (select id from t_venue where code = 'a') where id = 1"));
        }

        @Test
        @DisplayName("INSERT：不是 UPDATE/DELETE，不该被这条判据拦下")
        void insert() {
            assertFalse(WriteStatementShape.isMultiTableWrite(
                    "insert into t_order (id, status) values (1, 'x')"));
        }
    }

    @Test
    @DisplayName("解析不了的语句返回 false —— 语法错误交给第 1 道防线去报")
    void unparseableReturnsFalse() {
        assertFalse(WriteStatementShape.isMultiTableWrite("this is not sql at all"));
        assertFalse(WriteStatementShape.isMultiTableWrite(null));
    }
}
