package com.example.sqlquery.service.impl;

import com.example.sqlquery.entity.SqlReviewBatch;
import com.example.sqlquery.entity.SqlReviewItem;
import com.example.sqlquery.mapper.SqlReviewBatchMapper;
import com.example.sqlquery.mapper.SqlReviewItemMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 把一个批次和它的子项<b>一次性</b>写进平台库。
 *
 * <h2>为什么单独一个 Bean，而不是在 {@code SqlReviewBatchServiceImpl} 里写个私有方法</h2>
 *
 * <p>因为 <b>Spring 的事务是基于代理的</b>：同类内部方法互相调用<b>不走代理</b>，
 * 写在私有/自调用方法上的 {@code @Transactional} <b>完全不会生效</b> ——
 * 而且不会报错，只会静默地"没有事务"。
 *
 * <p>这个坑在"批量子项写一半失败"时表现得很具体：批次行已经落库、
 * 只写进去 3 条子项（{@code total_items}=5），之后执行侧会发现数量对不上，
 * 于是一条本来可以正常提交的批次变成了一条永远修不好的脏数据。
 *
 * <p>所以这里刻意抽成<b>独立 Bean</b>：跨 Bean 调用才走代理，{@code @Transactional} 才真的存在。
 * （这也是 {@code @Transactional} 失效的四类场景里的第一类：自调用。）
 */
@Slf4j
@Component
public class SqlReviewBatchPersister {

    private final SqlReviewBatchMapper batchMapper;
    private final SqlReviewItemMapper itemMapper;

    public SqlReviewBatchPersister(SqlReviewBatchMapper batchMapper,
                                   SqlReviewItemMapper itemMapper) {
        this.batchMapper = batchMapper;
        this.itemMapper = itemMapper;
    }

    /**
     * 批次 + 子项同一个事务落库。
     *
     * <p>⚠️ 这里<b>只能</b>有平台库的写：中间没有任何外部调用（EXPLAIN 已经在调用方做完了），
     * 所以这个事务是短的、只持平台库连接几百微秒。
     */
    @Transactional(rollbackFor = Exception.class)
    public void insertBatchWithItems(SqlReviewBatch batch, List<SqlReviewItem> items) {
        // insert 之后 MyBatis-Plus 会把自增 id 回填到 batch 上
        batchMapper.insert(batch);
        for (SqlReviewItem item : items) {
            item.setBatchId(batch.getId());
            itemMapper.insert(item);
        }
        log.debug("批次已落库。batchId={}, items={}", batch.getId(), items.size());
    }
}
