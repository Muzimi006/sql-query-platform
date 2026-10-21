package com.example.sqlquery.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.example.sqlquery.common.PageConstants;
import com.example.sqlquery.common.Result;
import com.example.sqlquery.common.UserContext;
import com.example.sqlquery.dto.SqlReviewBatchSubmitDTO;
import com.example.sqlquery.dto.SqlReviewDecisionDTO;
import com.example.sqlquery.exception.BusinessException;
import com.example.sqlquery.infra.RateLimitUtil;
import com.example.sqlquery.service.SqlReviewBatchService;
import com.example.sqlquery.vo.SqlReviewBatchVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 批次工单接口：一次提交 N 条语句、一次审批、逐条执行。
 *
 * <h2>为什么单独一组接口，而不是给 /api/review 加个 "batch" 参数</h2>
 *
 * <p>两条链路的<b>入参形状不同</b>（单条是 {@code sql}，批次是 {@code statements}），
 * 而且限流阈值也该不同：一次批次提交最坏会跑 20 次 EXPLAIN（每次连业务库、最长 10 秒），
 * 用单条的 20 次/分钟去限批次，等于允许一个人每分钟制造 400 次跨库 EXPLAIN。
 *
 * <p>⚠️ 权限模型和单条完全一致，没有放宽：
 * 谁都能提交（申请本身不改数据），<b>只有 ADMIN 能审批</b>，且不能批自己的。
 */
@Tag(name = "批次工单", description = "一次提交多条语句、一次审批、逐条执行（失败即停）")
@RestController
// ⚠️ 挂在 /api/sql-review 下，和单条工单同一棵路径树 ——
//    两条链路是同一个业务域的两种粒度，路径上分开会让前端和运维都要记两套前缀。
//    /batch 是字面量段，Spring 会优先匹配它而不是 /{id}。
@RequestMapping("/api/sql-review/batch")
public class SqlReviewBatchController {

    private final SqlReviewBatchService batchService;
    private final RateLimitUtil rateLimitUtil;

    /**
     * 单用户每分钟最多提交多少个批次。
     *
     * <p>比单条的 20 次/分钟严得多，因为一个批次的代价是 N 次跨库 EXPLAIN：
     * 上限 20 条 × 5 次/分钟 = 100 次 EXPLAIN/分钟，和单条链路的量级相当。
     */
    @Value("${review.batch.rate-limit.max-requests:5}")
    private int maxRequests;

    @Value("${review.batch.rate-limit.window-seconds:60}")
    private int windowSeconds;

    public SqlReviewBatchController(SqlReviewBatchService batchService, RateLimitUtil rateLimitUtil) {
        this.batchService = batchService;
        this.rateLimitUtil = rateLimitUtil;
    }

    @Operation(summary = "提交批次",
            description = "任何登录用户都可以提交（申请本身不改任何数据）。"
                    + "⚠️ 每条语句都单独过一遍四道防线；多表 UPDATE/DELETE 会被拒绝；"
                    + "一个批次最多 20 条，**按顺序执行、失败即停**。")
    @PostMapping
    public Result<SqlReviewBatchVO> submit(@Valid @RequestBody SqlReviewBatchSubmitDTO dto) {
        Long userId = UserContext.get();
        if (!rateLimitUtil.tryAcquireSlidingWindow(
                "rate:sql-review-batch:" + userId, maxRequests, windowSeconds, "sql-review-batch")) {
            throw new BusinessException("批次提交太频繁，请稍后再试");
        }
        return Result.success(batchService.submit(userId, dto));
    }

    @Operation(summary = "我提交的批次", description = "任何登录用户，只返回自己的批次")
    @GetMapping("/mine")
    public Result<IPage<SqlReviewBatchVO>> mine(
            @RequestParam(defaultValue = "1")
            @Min(value = 1, message = "页码不能小于 1") long current,
            @RequestParam(defaultValue = "10")
            @Min(value = 1, message = "每页条数不能小于 1")
            @Max(value = PageConstants.MAX_PAGE_SIZE,
                    message = "每页条数不能超过 " + PageConstants.MAX_PAGE_SIZE) long size) {
        return Result.success(batchService.pageMine(UserContext.get(), current, size));
    }

    @Operation(summary = "待审批批次", description = "🔒 **仅 ADMIN** 可用。")
    @GetMapping("/pending")
    public Result<IPage<SqlReviewBatchVO>> pending(
            @RequestParam(defaultValue = "1")
            @Min(value = 1, message = "页码不能小于 1") long current,
            @RequestParam(defaultValue = "10")
            @Min(value = 1, message = "每页条数不能小于 1")
            @Max(value = PageConstants.MAX_PAGE_SIZE,
                    message = "每页条数不能超过 " + PageConstants.MAX_PAGE_SIZE) long size) {
        return Result.success(batchService.pagePending(current, size));
    }

    @Operation(summary = "批次详情", description = "申请人本人或 ADMIN，**含每条语句的原文、影响面与执行结果**。"
            + "⚠️ 看别人的批次返回「批次不存在」而不是「无权限」。")
    @GetMapping("/{id}")
    public Result<SqlReviewBatchVO> detail(@PathVariable Long id) {
        return Result.success(batchService.detail(UserContext.get(), id));
    }

    @Operation(summary = "批准批次", description = "🔒 **仅 ADMIN** 可用，且**不能审批自己提交的批次**。"
            + "⚠️ 批准的是**一整批**（爆炸半径是 N 条），执行是异步的、逐条、失败即停："
            + "返回 200 只代表进入 APPROVED，要轮询详情看 EXECUTED / PARTIAL / FAILED。")
    @PostMapping("/{id}/approve")
    public Result<Void> approve(@PathVariable Long id,
                                @Valid @RequestBody(required = false) SqlReviewDecisionDTO dto) {
        batchService.approve(UserContext.get(), id, dto == null ? null : dto.getComment());
        return Result.success();
    }

    @Operation(summary = "驳回批次", description = "🔒 **仅 ADMIN** 可用，**意见必填**。驳回不执行任何 SQL。")
    @PostMapping("/{id}/reject")
    public Result<Void> reject(@PathVariable Long id,
                               @Valid @RequestBody(required = false) SqlReviewDecisionDTO dto) {
        batchService.reject(UserContext.get(), id, dto == null ? null : dto.getComment());
        return Result.success();
    }
}
