-- ============================================================================
-- migrate_006 · SQL 审核批次（一张批次工单底下挂 N 条语句）
--
-- 为什么要有它：一张工单只允许一条语句（第 1 道防线「必须恰好一条」），
-- 这挡住了多语句注入，代价是一次跨表订正要拆成 N 张工单、批 N 次。
-- 批次不是把这个约束放开，而是把「一次审批」和「一条语句」解耦：
--   · 审批仍是一次（batch 上的一条条件更新）；
--   · 执行仍是逐条、每条一个独立事务（失败停在那一条，前面已成功的保留）。
-- 所以「一条 SQL 一个事务」这个不变式没有被破坏，被打破的只是「一次只能提一条」。
--
-- 全部 CREATE TABLE IF NOT EXISTS，可重复执行。
-- ============================================================================

CREATE TABLE IF NOT EXISTS sql_review_batch (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    user_id         BIGINT       NOT NULL COMMENT '申请人',
    data_source_id  BIGINT       NOT NULL COMMENT '提交时就绑定，执行时以它为准',
    status          VARCHAR(16)  NOT NULL COMMENT 'PENDING/APPROVED/EXECUTING/EXECUTED/PARTIAL/FAILED/REJECTED',
    total_items     INT          NOT NULL COMMENT '本批语句条数，落库时固定',
    succeeded_items INT          NOT NULL DEFAULT 0 COMMENT '成功条数（进度，不是判据）',
    reviewer_id     BIGINT                DEFAULT NULL,
    review_comment  VARCHAR(500)          DEFAULT NULL,
    reviewed_at     DATETIME              DEFAULT NULL COMMENT '审批通过那一刻；补偿放弃以它计时',
    request_token   VARCHAR(64)           DEFAULT NULL COMMENT '客户端幂等键',
    result_note     VARCHAR(500)          DEFAULT NULL COMMENT '整批的结论：停在第几条、为什么',
    created_at      DATETIME     NOT NULL,
    updated_at      DATETIME     NOT NULL,
    PRIMARY KEY (id),
    -- 幂等：同一次提交的重试不产生第二条批次（与 sql_review_request 同构）
    UNIQUE KEY uk_user_batch_token (user_id, request_token),
    KEY idx_status_updated (status, updated_at),
    KEY idx_user_created (user_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'SQL 审核批次（父工单）';

CREATE TABLE IF NOT EXISTS sql_review_item (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    batch_id        BIGINT       NOT NULL,
    seq             INT          NOT NULL COMMENT '从 1 开始的执行顺序，独一无二',
    sql_text        TEXT         NOT NULL COMMENT '执行以这一列为准，绝不接受前端再传',
    sql_type        VARCHAR(16)  NOT NULL,
    involved_tables VARCHAR(500)          DEFAULT NULL,
    estimated_rows  BIGINT                DEFAULT NULL COMMENT 'EXPLAIN 的扫描行数，不是影响行数',
    estimate_note   VARCHAR(255)          DEFAULT NULL,
    status          VARCHAR(16)  NOT NULL COMMENT 'PENDING/EXECUTING/EXECUTED/FAILED/SKIPPED',
    affected_rows   BIGINT                DEFAULT NULL,
    error_message   VARCHAR(500)          DEFAULT NULL,
    executed_at     DATETIME              DEFAULT NULL,
    created_at      DATETIME     NOT NULL,
    updated_at      DATETIME     NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_batch_seq (batch_id, seq),
    KEY idx_batch_status (batch_id, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'SQL 审核批次的子项';

CREATE TABLE IF NOT EXISTS sql_review_item_undo (
    item_id        BIGINT       NOT NULL COMMENT '主键就是子项 id：一条子项只该有一笔留存',
    capture_status VARCHAR(16)  NOT NULL COMMENT 'CAPTURED/SKIPPED/FAILED',
    reason         VARCHAR(500)          DEFAULT NULL,
    table_name     VARCHAR(128)          DEFAULT NULL,
    row_count      INT                   DEFAULT NULL,
    before_json    MEDIUMTEXT            DEFAULT NULL,
    after_json     MEDIUMTEXT            DEFAULT NULL,
    inverse_sql    MEDIUMTEXT            DEFAULT NULL,
    created_at     DATETIME     NOT NULL,
    PRIMARY KEY (item_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '批次子项的前镜像与反向 SQL';
