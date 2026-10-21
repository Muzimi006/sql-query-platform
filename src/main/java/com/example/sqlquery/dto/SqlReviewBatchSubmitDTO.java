package com.example.sqlquery.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 提交<b>批次</b>工单的入参：一次贴多条语句。
 *
 * <p>⚠️ {@code statements} 里<b>每一条</b>都必须是单条语句（不允许自带分号串多条）。
 * 这个校验不能靠前端：服务端对每条都跑一遍 {@code SqlValidateUtil}，
 * 里面的第一道防线就是"必须恰好一条语句"。
 *
 * <p>条数上限不是拍脑袋：每条提交时要对业务库跑一次 EXPLAIN（最长 10 秒），
 * 上限 20 条意味着最坏 200 秒的提交耗时 —— 再多就该走别的通道（离线脚本 + DBA 复核），
 * 而不是让一个 HTTP 请求背着跑几分钟。
 */
@Data
public class SqlReviewBatchSubmitDTO {

    @NotNull(message = "数据源不能为空")
    private Long dataSourceId;

    /** 按此顺序执行；失败即停在这一条。 */
    @NotEmpty(message = "至少提交一条语句")
    @Size(max = 20, message = "一个批次最多 20 条语句")
    private List<@NotBlank(message = "语句不能为空") @Size(max = 8000, message = "单条语句不能超过 8000 个字符") String> statements;

    /**
     * 客户端幂等键。
     *
     * <p>同一次提交的重试不会产生第二条批次；不传则为 null（不做去重）。
     * ⚠️ 命中幂等键但内容不同时**必须报错**，不能拿旧批次冒充成功 ——
     * 那等于"提交了一条 SQL，实际执行的是另一条"。
     */
    private String requestToken;
}
