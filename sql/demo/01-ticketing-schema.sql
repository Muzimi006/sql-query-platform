-- ============================================================
-- 演示用业务库：文旅场馆票务（demo_ticketing，7 张表 / 36,160 行 / 3 万单）
-- 执行：mysql -u root -p --default-character-set=utf8mb4 < 01-ticketing-schema.sql
-- 幂等：会 DROP DATABASE demo_ticketing 后重建，只影响演示库
-- 作用：给 SQL 查询与审核平台准备一个「可以随便折腾」的业务库
-- 执行：mysql -u root -p123456 --default-character-set=utf8mb4 -e "source 本文件绝对路径"
-- 说明：
--   1) 故意不建外键 —— 外键会让 TRUNCATE 失效，也会让审核平台执行的
--      DELETE/UPDATE 多出一层约束耦合；业务一致性放在应用层保证，这也是
--      多数互联网业务库的真实做法。
--   2) ticket_order.order_status 故意【不建索引】—— 演示 EXPLAIN 时用来对比
--      「走索引」和「全表扫描」，这是本项目最重要的一个演示点。
--   3) 数据全部由固定公式生成，不是随机数，所以行数、id、汇总值每次导入都一样。
-- ============================================================

DROP DATABASE IF EXISTS demo_ticketing;
CREATE DATABASE demo_ticketing DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE demo_ticketing;

-- ------------------------------------------------------------
-- 1. 场馆（12 行）
-- ------------------------------------------------------------
CREATE TABLE venue (
  id             INT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
  code           VARCHAR(16)  NOT NULL COMMENT '场馆编码 VN001..VN012',
  name           VARCHAR(64)  NOT NULL COMMENT '场馆名称',
  city           VARCHAR(32)  NOT NULL COMMENT '城市',
  district       VARCHAR(32)  NOT NULL COMMENT '区县',
  open_time      TIME         NOT NULL COMMENT '开馆时间',
  close_time     TIME         NOT NULL COMMENT '闭馆时间',
  daily_capacity INT          NOT NULL COMMENT '日承载量（人）',
  status         TINYINT      NOT NULL DEFAULT 1 COMMENT '1=正常 0=闭馆维护',
  created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_code (code),
  KEY idx_city (city)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='场馆';

-- ------------------------------------------------------------
-- 2. 票种（48 行 = 12 馆 × 4 种）
-- ------------------------------------------------------------
CREATE TABLE ticket_type (
  id         INT UNSIGNED  NOT NULL AUTO_INCREMENT COMMENT '主键',
  venue_id   INT UNSIGNED  NOT NULL COMMENT '所属场馆 venue.id',
  name       VARCHAR(32)   NOT NULL COMMENT '票种：成人票/学生票/老人票/儿童票',
  price      DECIMAL(10,2) NOT NULL COMMENT '单价（元）',
  stock      INT           NOT NULL COMMENT '剩余库存',
  sold_total INT           NOT NULL DEFAULT 0 COMMENT '累计售出',
  status     TINYINT       NOT NULL DEFAULT 1 COMMENT '1=在售 0=停售',
  PRIMARY KEY (id),
  KEY idx_venue (venue_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='票种';

-- ------------------------------------------------------------
-- 3. 游客（2000 行，id_card / phone 是「敏感列」的演示素材）
-- ------------------------------------------------------------
CREATE TABLE visitor (
  id         INT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
  name       VARCHAR(32)  NOT NULL COMMENT '姓名',
  id_card    VARCHAR(32)  NOT NULL COMMENT '证件号（演示：这类列根本不该被随手 SELECT *）',
  phone      VARCHAR(20)  NOT NULL COMMENT '手机号',
  channel    VARCHAR(16)  NOT NULL COMMENT '注册来源',
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '注册时间',
  PRIMARY KEY (id),
  KEY idx_phone (phone)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='游客';

-- ------------------------------------------------------------
-- 4. 订单（30000 行，演示主力表）
-- ------------------------------------------------------------
CREATE TABLE ticket_order (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
  order_no       VARCHAR(32)   NOT NULL COMMENT '订单号 TK+日期+流水号',
  venue_id       INT UNSIGNED  NOT NULL COMMENT '场馆 venue.id',
  ticket_type_id INT UNSIGNED  NOT NULL COMMENT '票种 ticket_type.id',
  visitor_id     INT UNSIGNED  NOT NULL COMMENT '下单人 visitor.id',
  quantity       TINYINT       NOT NULL COMMENT '张数',
  unit_price     DECIMAL(10,2) NOT NULL COMMENT '单价快照',
  amount         DECIMAL(10,2) NOT NULL COMMENT '金额=quantity*unit_price',
  order_status   VARCHAR(16)   NOT NULL COMMENT 'PAID/USED/REFUNDED/CLOSED/PENDING（故意不加索引）',
  channel        VARCHAR(16)   NOT NULL COMMENT 'MINIAPP/WEB/OTA/WINDOW',
  visit_date     DATE          NOT NULL COMMENT '参观日期',
  created_at     DATETIME      NOT NULL COMMENT '下单时间',
  paid_at        DATETIME      NULL COMMENT '支付时间，未支付为 NULL',
  PRIMARY KEY (id),
  UNIQUE KEY uk_order_no (order_no),
  KEY idx_venue_created (venue_id, created_at),
  KEY idx_visitor (visitor_id),
  KEY idx_visit_date (visit_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='门票订单';

-- ------------------------------------------------------------
-- 5. 退款流水
-- ------------------------------------------------------------
CREATE TABLE refund_log (
  id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
  order_id      BIGINT UNSIGNED NOT NULL COMMENT '订单 ticket_order.id',
  order_no      VARCHAR(32)   NOT NULL COMMENT '订单号快照',
  refund_amount DECIMAL(10,2) NOT NULL COMMENT '退款金额',
  reason        VARCHAR(64)   NOT NULL COMMENT '退款原因',
  operator      VARCHAR(32)   NOT NULL COMMENT '处理人',
  status        VARCHAR(16)   NOT NULL COMMENT 'REFUNDED/DONE',
  created_at    DATETIME      NOT NULL COMMENT '退款时间',
  PRIMARY KEY (id),
  KEY idx_order (order_id),
  KEY idx_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='退款流水';

-- ------------------------------------------------------------
-- 6. 员工（20 行，小表：写工单演示专用，前镜像只有 1 行）
-- ------------------------------------------------------------
CREATE TABLE staff (
  id       INT UNSIGNED  NOT NULL AUTO_INCREMENT COMMENT '主键',
  venue_id INT UNSIGNED  NOT NULL COMMENT '所属场馆',
  name     VARCHAR(32)   NOT NULL COMMENT '姓名',
  role     VARCHAR(32)   NOT NULL COMMENT '岗位',
  salary   DECIMAL(10,2) NOT NULL COMMENT '月薪（演示改这一列）',
  hired_at DATE          NOT NULL COMMENT '入职日期',
  status   TINYINT       NOT NULL DEFAULT 1 COMMENT '1=在职 0=离职',
  PRIMARY KEY (id),
  KEY idx_venue (venue_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='场馆员工';

-- ------------------------------------------------------------
-- 7. 日客流统计（按订单聚合出来的结果表，用于演示聚合查询）
-- ------------------------------------------------------------
CREATE TABLE daily_stats (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
  stat_date   DATE          NOT NULL COMMENT '统计日期',
  venue_id    INT UNSIGNED  NOT NULL COMMENT '场馆',
  order_count INT           NOT NULL COMMENT '订单数',
  ticket_count INT          NOT NULL COMMENT '票数',
  amount      DECIMAL(12,2) NOT NULL COMMENT '成交金额',
  PRIMARY KEY (id),
  UNIQUE KEY uk_date_venue (stat_date, venue_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='日客流统计';

SELECT '01-建库建表 执行完成' AS msg;