package com.example.sqlquery.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.example.sqlquery.dto.SqlReviewBatchSubmitDTO;
import com.example.sqlquery.vo.SqlReviewBatchVO;

/**
 * 批次工单：一次提交 N 条语句、一次审批、逐条执行。
 *
 * <h2>它和 {@link SqlReviewService} 的关系</h2>
 *
 * <p>单条工单的一条语句仍然是这个平台<b>唯一</b>的执行单元 —— 批次不改变它，
 * 只是在它外面加了一层"一次审批"。
 *
 * <p>⚠️ 两条边界必须说清楚，否则批次就会被当成"批量执行"：
 * <ul>
 *   <li><b>不是一个事务</b>：第 k 条失败时，前 k-1 条<b>已经提交</b>，
 *       批次状态记 {@code PARTIAL}，必须人工核对；</li>
 *   <li><b>不跳过失败继续跑</b>：失败即停，后面的子项记 {@code SKIPPED}（从未执行）。
 *       "接着跑"听起来更高效，但它会让"前一条没成功、后一条依赖它"的语义悄悄错掉。</li>
 * </ul>
 */
public interface SqlReviewBatchService {

    /** 提交批次：逐条过四道防线 + 形态校验 + 影响面预估，然后落一张 PENDING 批次。 */
    SqlReviewBatchVO submit(Long userId, SqlReviewBatchSubmitDTO dto);

    /** 我提交的批次（分页）。 */
    IPage<SqlReviewBatchVO> pageMine(Long userId, long current, long size);

    /** 待审批队列（仅 ADMIN）。 */
    IPage<SqlReviewBatchVO> pagePending(long current, long size);

    /** 批次详情（含子项）：申请人本人或 ADMIN。 */
    SqlReviewBatchVO detail(Long userId, Long id);

    /** 批准：一条条件更新 {@code PENDING → APPROVED}，然后异步投递执行消息。 */
    void approve(Long reviewerId, Long id, String comment);

    /** 驳回：一条条件更新 {@code PENDING → REJECTED}，不执行任何 SQL。 */
    void reject(Long reviewerId, Long id, String comment);
}
