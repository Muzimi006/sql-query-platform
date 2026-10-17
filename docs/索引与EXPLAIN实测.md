# 索引与 EXPLAIN 实测（平台库）

> **这份文档回答一个问题**：本项目自己写的那十几条 SQL，索引到底用没用上？哪些是走了索引、哪些在回表、哪些在排序，**都是我拿 EXPLAIN 一条条跑出来的**，不是照着八股推的。
>
> 数据全部来自**本地开发库**（`sql_query_platform`，MySQL 8.0.19），不是生产数据；数字只代表这台机器上的这批数据规模。

---

## 0. 结论先说（四条）

| # | 事实 | 出自 |
|---|---|---|
| 1 | `query_history` 的列表查询**没有 filesort**，因为索引是复合的 `(user_id, created_at)` | 见 §2 |
| 2 | `favorite_sql` / `export_task` 的列表查询**有 filesort**，因为它们只建了单列 `idx_user_id` | 见 §3 |
| 3 | 同一个「删旧数据」的查询，`ORDER BY id + LIMIT` 让扫描量从 **111623 行**降到 **1000 行** | 见 §4 |
| 4 | 条件更新（幂等的那三条）实测 **只锁一行**（`type=range`、`PRIMARY`、`rows=1`） | 见 §5 |

---

## 1. 环境与数据规模

```text
MySQL 8.0.19（本地 Windows 服务 MySQL80）
库：sql_query_platform
```

| 表 | 行数（`information_schema` 估算）| 索引 |
|---|---|---|
| `query_history` | 57 104 | PK `id`、`idx_user_id_created (user_id, created_at)` |
| `audit_log` | 111 623 | PK `id`、`idx_user_id (user_id)` |
| `data_source` | 1 428 | PK `id`、唯一 `uk_user_id_name (user_id, name)` |
| `sql_review_request` | 3 | PK `id`、`uk_user_token (user_id, request_token)`、`idx_user_status`、`idx_status_created` |
| `export_task` | 3 | PK `id`、`idx_user_id` |
| `favorite_sql` | 1 | PK `id`、`idx_user_id` |

复现方式：`EXPLAIN <SQL>` 即可，本文所有数字都直接取自 `EXPLAIN` 的 `type` / `key` / `rows` / `Extra` 四列。

---

## 2. 覆盖索引：同一条查询，只改 select 列表

索引：`idx_user_id_created (user_id, created_at)`，查询条件固定 `user_id=44`（该用户有 17 974 条历史）。

| SQL | `type` | `key` | `Extra` |
|---|---|---|---|
| `SELECT * FROM query_history WHERE user_id=44 ORDER BY created_at DESC LIMIT 20` | `ref` | `idx_user_id_created` | `Backward index scan` |
| `SELECT id,user_id,created_at FROM query_history WHERE user_id=44 ORDER BY created_at DESC LIMIT 20` | `ref` | `idx_user_id_created` | `Backward index scan; Using index` |
| `SELECT COUNT(*) FROM query_history WHERE user_id=44` | `ref` | `idx_user_id_created` | `Using index` |
| `SELECT id FROM query_history WHERE user_id=44 AND status='SUCCESS' LIMIT 20` | `ref` | `idx_user_id_created` | `Using where`（**`Using index` 掉了**）|
| `SELECT COUNT(*) FROM query_history WHERE user_id=44 AND status='SUCCESS'` | `ref` | `idx_user_id_created` | `Using where`（同上）|

**读出来的三件事**

1. **覆盖索引只差一个 select 列表**：前两条走的是同一个索引、同一段扫描，唯一的区别是第二条不需要回表，于是多了 `Using index`。
2. **`COUNT(*)` 天然是覆盖的**：分页查询里 `count` 那一句不产生回表，回表只发生在数据页那一句 —— 这也是"深分页先查 id 再回表"能成立的原因。
3. **`status` 不在索引里，覆盖立刻失效**（第 4、5 行）。覆盖索引要求「**过滤条件 + 返回列**都在索引里」，只把返回列放进索引是不够的 —— 这一点只看定义容易漏掉。

---

## 3. 排序：复合索引省掉 filesort，单列索引省不掉

三个列表接口的查询形状完全一样：`WHERE user_id = ? ORDER BY created_at DESC`。区别只在索引。

| 表 | 索引 | `Extra` |
|---|---|---|
| `query_history` | `idx_user_id_created (user_id, created_at)` | `Backward index scan`（**无 filesort**）|
| `favorite_sql` | `idx_user_id (user_id)` | **`Using filesort`** |
| `export_task` | `idx_user_id (user_id)` | **`Using filesort`** |

**为什么**：`query_history` 的复合索引里 `created_at` 就在索引末尾，索引本身按 `(user_id, created_at)` 有序，倒序取前 N 条就是从头往后读；另外两张表 `created_at` 不在索引里，只能先把该用户的全部行找出来再排一次。

**这是一处真实的取舍没做全**：`favorite_sql`（收藏列表）和 `export_task`（导出任务列表）都是真实的代码路径，量小时无所谓，量大时排序成本随该用户的行数线性上涨。要改就是：

```sql
-- 如果要保留单列索引（其他按 user_id 的查询还在用），可以再加一个复合索引：
ALTER TABLE favorite_sql ADD KEY idx_user_created (user_id, created_at);
ALTER TABLE export_task  ADD KEY idx_user_created (user_id, created_at);
-- 或者直接把 `idx_user_id` 升级成复合的（更省空间，但要注意最左前缀是否还覆盖得住在建索引列别的位置上的查询）
```

> 本次**没有改**：加索引属于 schema 变更，要走迁移脚本（`sql/migrate_006_*`）+ 在老库上验证，属于单独一轮的范围。

---

## 4. 保留清理：`ORDER BY id + LIMIT` 把 111623 行压到 1000 行

`DataRetentionJob` 清理三张表，条件都是 `created_at < cutoff`，而 `created_at` 都不是任何索引的最左列。同一张 `audit_log`（111 623 行）两种写法：

| SQL | `type` | `key` | `rows` | `Extra` |
|---|---|---|---|---|
| `SELECT id FROM audit_log WHERE created_at < '2025-01-01' LIMIT 1000` | `ALL` | `NULL` | **111 623** | `Using where` |
| `SELECT id FROM audit_log WHERE created_at < '2025-01-01' ORDER BY id ASC LIMIT 1000`（**代码里的实际写法**）| `index` | `PRIMARY` | **1 000** | `Using where` |

**第二行就是 `DataRetentionJob.purgeTarget` 拼出来的 SQL。** 当初写 `orderByAsc(QueryHistory::getId)` 的理由写在代码注释里：**「按主键升序：先删最老的，删不完也是'最老的先走'」** —— 是为了删除顺序的公平性，不是为了性能。

这次 EXPLAIN 才发现它顺带把扫描量压到批量大小（1000）以内：主键顺序扫 + `LIMIT` 可以"扫够就停"，而不带排序时优化器走的是全表扫。

> **诚实边界**：这是**歪打正着**，不是设计时算出来的。真要按 `created_at` 高效清理，正解仍是给 `created_at` 建索引（或者用主键分段 + 时间下界双条件）。

---

## 5. 条件更新：幂等靠的就是「只锁一行」

三条状态迁移（审批、执行认领、导出认领）都是 `WHERE id = ? AND status = ?`：

| SQL | `type` | `key` | `rows` |
|---|---|---|---|
| `UPDATE sql_review_request SET status='APPROVED' WHERE id=1 AND status='PENDING'` | `range` | `PRIMARY` | 1 |
| `UPDATE sql_review_request SET status='EXECUTING' WHERE id=1 AND status='APPROVED'` | `range` | `PRIMARY` | 1 |
| `UPDATE export_task SET status='RUNNING', started_at=NOW() WHERE id=1 AND status='PENDING'` | `range` | `PRIMARY` | 1 |

对照一条**没有索引条件**的 UPDATE：

| SQL | `type` | `key` | `rows` |
|---|---|---|---|
| `UPDATE query_history SET status='X' WHERE status='FAILED'` | `index` | `PRIMARY` | **57 104** |
| `UPDATE query_history SET status='X' WHERE id=1` | `range` | `PRIMARY` | 1 |

**这就是「幂等用条件更新、不用锁」的物理依据**：`WHERE id=? AND status=?` 走主键、只锁一行、`affected=1` 才算抢到；而一条走不上索引的 UPDATE 会扫 5.7 万行、锁一大片 —— 这也是工单审批页必须显示 `estimatedRows`（预估**扫描**行数，不是影响行数）的原因。

---

## 6. 索引下推（`Using index condition`）

| SQL | `type` | `key` | `Extra` |
|---|---|---|---|
| `SELECT * FROM data_source WHERE user_id=44 AND name LIKE '%probe%'` | `ref` | `uk_user_id_name` | **`Using index condition`** |
| `SELECT * FROM data_source WHERE user_id=44 AND name='<真实名称>'` | `const` | `uk_user_id_name` | —（唯一索引等值，最多回表一次）|
| `SELECT COUNT(*) FROM data_source WHERE user_id=44 AND name LIKE '%probe%'` | `ref` | `uk_user_id_name` | `Using where; Using index` |
| `SELECT * FROM query_history WHERE user_id=44 AND created_at >= '2026-01-01' LIMIT 20` | `range` | `idx_user_id_created` | **`Using index condition`** |

`name LIKE '%…%'` 前导通配不能用于定位，但 `name` 本身在索引里，于是这个条件被**下推到存储引擎层**、用索引里现成的值先过滤一遍再回表。三个 `Extra` 的区别：

- `Using index` = 覆盖索引，**不回表**；
- `Using index condition` = 索引下推，**回表前先用索引里的列过滤**；
- `Using where` = 只能回表之后在 server 层过滤。

---

## 7. 深分页：写成子查询没用，得在应用层做

| SQL | `type` | `Extra` |
|---|---|---|
| `SELECT * FROM query_history WHERE user_id=44 ORDER BY created_at DESC LIMIT 5000,20` | `ref` | `Backward index scan`（看不出代价，但要回表 5020 次）|
| `SELECT * FROM query_history WHERE id IN (SELECT id FROM (SELECT id FROM ... LIMIT 5000,20) t)` | **`ALL`** | —（派生表被物化）|

**结论**：想"先用覆盖索引取 id、再按 id 回表"，必须在**应用层分两次查**；把两段查硬塞进一条 SQL 的子查询里，优化器会物化成临时表，反而更差。

---

## 8. 已知但本次未处理的问题（都写在这里，不藏）

| 问题 | 现状 | 影响 | 处理方向 |
|---|---|---|---|
| `favorite_sql` / `export_task` 列表 filesort | 只建了单列 `idx_user_id` | 用户行数大时排序成本线性上涨 | 迁移脚本加 `(user_id, created_at)` |
| `GET /api/history`（不分页那个接口）| 一次返回该用户**全部**历史（本地最大 17 974 条）| 走索引、无 filesort，但要回表 1.8 万次 + 传输全量 | 强制翻页，或改游标分页 |
| 保留清理依赖 `created_at` | `created_at` 不是任何索引的最左列，靠 `ORDER BY id + LIMIT` 限制扫描量 | 默认关闭（`retention.enabled`），开启后每轮最多扫批量大小 | 给 `created_at` 建索引或改双条件下界 |
| 平台库连接池 | `maximum-pool-size: 10`（业务数据源每池 5） | 平台库池与业务池是两条独立的池子，压测报告里的"5 个连接"指业务池 | 文档/压测口径需分开描述 |

---

## 9. 一条方法论备注

这次实测里有**两条结论是"读代码读不出来"的**：

1. `ORDER BY id ASC` 同时是「删除公平性」和「限制扫描量」——前者写在注释里，后者只有 EXPLAIN 能看出来；
2. 把「深分页两段查」写成子查询会退化成 `type=ALL` —— 这条只有`跑过`才知道，因为两种写法在逻辑上等价。

**所以：配了索引 ≠ 用上了索引，用上了 ≠ 覆不覆盖，覆盖了 ≠ 排序有没有文件。** 四件事要各查一次。
