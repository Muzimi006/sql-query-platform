package com.example.sqlquery.mq;

import com.example.sqlquery.domain.BatchStatus;
import com.example.sqlquery.domain.ItemStatus;
import com.example.sqlquery.domain.UndoStatus;
import com.example.sqlquery.entity.DbSource;
import com.example.sqlquery.entity.SqlReviewBatch;
import com.example.sqlquery.entity.SqlReviewItem;
import com.example.sqlquery.entity.SqlReviewItemUndo;
import com.example.sqlquery.mapper.SqlReviewBatchMapper;
import com.example.sqlquery.mapper.SqlReviewItemMapper;
import com.example.sqlquery.mapper.SqlReviewItemUndoMapper;
import com.example.sqlquery.metrics.SqlPlatformMetrics;
import com.example.sqlquery.service.DbSourceService;
import com.example.sqlquery.service.SqlPermissionService;
import com.example.sqlquery.service.SqlUndoRecorder;
import com.example.sqlquery.sql.SqlType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;

/**
 * 批次消费者最要紧的三条行为。
 *
 * <p>它们三个一起定义了「批次到底保证了什么」：
 * <ol>
 *   <li><b>失败即停</b>：第 2 条失败之后，第 3 条<b>根本不执行</b>；</li>
 *   <li><b>SKIPPED 不等于 FAILED</b>：没跑过的记 SKIPPED，不能谎报成"跑挂了"；</li>
 *   <li><b>结论分三档</b>：全成 EXECUTED、中途失败且有成功 PARTIAL、第一条就崩 FAILED。</li>
 * </ol>
 *
 * <p>第 3 条抽成了纯函数 {@link SqlReviewBatchConsumer#resolveFinalStatus}，
 * 就是为了能把它单独测死 —— 状态值是最容易"顺手糊成一个"的地方。
 */
class SqlReviewBatchConsumerTest {

    private static final Long USER_ID = 1L;
    private static final Long SOURCE_ID = 100L;
    private static final Long BATCH_ID = 900L;

    private SqlReviewBatchMapper batchMapper;
    private SqlReviewItemMapper itemMapper;
    private SqlReviewItemUndoMapper undoMapper;
    private DbSourceService dbSourceService;
    private SqlPermissionService sqlPermissionService;
    private SqlUndoRecorder undoRecorder;
    private SqlReviewBatchConsumer consumer;

    /**
     * MyBatis-Plus 的 LambdaUpdateWrapper 需要先有实体的 TableInfo 缓存，
     * 否则 {@code set(SqlReviewItem::getStatus, ...)} 会抛
     * "can not find lambda cache for this entity" —— 那是<b>纯单测里</b>才有的问题
     * （正常启动时 @MapperScan 会把这些缓存建好）。不初始化它，这条用例测的就不是业务逻辑了。
     */
    @BeforeEach
    void initTableInfo() {
        com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
                new com.baomidou.mybatisplus.core.MybatisConfiguration();
        org.apache.ibatis.builder.MapperBuilderAssistant assistant =
                new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, "");
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant, SqlReviewItem.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant, SqlReviewBatch.class);
    }

    @BeforeEach
    void setUp() {
        batchMapper = Mockito.mock(SqlReviewBatchMapper.class);
        itemMapper = Mockito.mock(SqlReviewItemMapper.class);
        undoMapper = Mockito.mock(SqlReviewItemUndoMapper.class);
        dbSourceService = Mockito.mock(DbSourceService.class);
        sqlPermissionService = Mockito.mock(SqlPermissionService.class);
        undoRecorder = Mockito.mock(SqlUndoRecorder.class);

        consumer = new SqlReviewBatchConsumer(batchMapper, itemMapper, undoMapper,
                dbSourceService, sqlPermissionService, undoRecorder,
                new SqlPlatformMetrics(new SimpleMeterRegistry()));
    }

    // ------------------------------------------------------------------
    // 纯函数：整批结论
    // ------------------------------------------------------------------

    @Test
    @DisplayName("全部成功 → EXECUTED")
    void allSucceeded() {
        assertEquals(BatchStatus.EXECUTED, SqlReviewBatchConsumer.resolveFinalStatus(3, false));
    }

    @Test
    @DisplayName("中途失败但有成功 → PARTIAL（不能记成 FAILED）")
    void partialWhenSomeSucceeded() {
        assertEquals(BatchStatus.PARTIAL, SqlReviewBatchConsumer.resolveFinalStatus(2, true));
    }

    @Test
    @DisplayName("第一条就失败 → FAILED")
    void failedWhenNothingSucceeded() {
        assertEquals(BatchStatus.FAILED, SqlReviewBatchConsumer.resolveFinalStatus(0, true));
    }

    // ------------------------------------------------------------------
    // 失败即停
    // ------------------------------------------------------------------

    @Test
    @DisplayName("第 2 条失败后第 3 条根本不会执行 —— 失败即停")
    void stopsAtFirstFailure() throws Exception {
        SqlReviewBatch batch = new SqlReviewBatch();
        batch.setId(BATCH_ID);
        batch.setUserId(USER_ID);
        batch.setDataSourceId(SOURCE_ID);
        batch.setStatus(BatchStatus.EXECUTING);
        batch.setTotalItems(3);
        Mockito.when(batchMapper.selectById(BATCH_ID)).thenReturn(batch);
        Mockito.when(batchMapper.update(ArgumentMatchers.isNull(), any())).thenReturn(1);

        SqlReviewItem one = item(11L, 1);
        SqlReviewItem two = item(12L, 2);
        SqlReviewItem three = item(13L, 3);
        Mockito.when(itemMapper.selectList(any())).thenReturn(List.of(one, two, three));
        // 认领 / 写回 / 跳过的 UPDATE 一律返回 1（模拟条件更新都命中）
        Mockito.when(itemMapper.update(ArgumentMatchers.isNull(), any())).thenReturn(1);
        Mockito.when(undoMapper.selectById(any())).thenReturn(null);

        DbSource dbSource = new DbSource();
        dbSource.setId(SOURCE_ID);
        dbSource.setUserId(USER_ID);
        dbSource.setType("mysql");
        Mockito.when(dbSourceService.getEnabledByIdAndUserId(USER_ID, SOURCE_ID)).thenReturn(dbSource);
        Mockito.when(sqlPermissionService.getReviewableTypes()).thenReturn(Set.of(SqlType.UPDATE));

        SqlUndoRecorder.UndoCapture captured = new SqlUndoRecorder.UndoCapture(
                UndoStatus.CAPTURED, null, "t_order", 1, "[]", "[]", "update t_order set x = 0 where id = 1");
        Mockito.when(undoRecorder.executeWithUndo(any(), any()))
                .thenReturn(new SqlUndoRecorder.WriteResult(1, captured))
                .thenThrow(new SQLException("Unknown column 'nope'", "42S22", 1054));

        consumer.execute(BATCH_ID);

        // 关键断言：只执行了 2 条 —— 第 3 条从未被执行
        Mockito.verify(undoRecorder, Mockito.times(2)).executeWithUndo(any(), any());
        // 留痕写了两次：第 1 条 CAPTURED、第 2 条 FAILED（未生效，可以记）
        Mockito.verify(undoMapper, Mockito.times(2)).insert(any(SqlReviewItemUndo.class));
    }

    private SqlReviewItem item(Long id, int seq) {
        SqlReviewItem item = new SqlReviewItem();
        item.setId(id);
        item.setBatchId(BATCH_ID);
        item.setSeq(seq);
        item.setStatus(ItemStatus.PENDING);
        item.setSqlText("update t_order set status = 'x' where id = " + seq);
        item.setSqlType("UPDATE");
        return item;
    }
}
