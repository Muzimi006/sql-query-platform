-- ============================================================
-- 演示数据（可重复执行：每次执行都会先清空再灌一遍，结果完全一致）
-- 执行：mysql -u root -p --default-character-set=utf8mb4 < 02-ticketing-seed.sql
-- 依赖：先执行 01-ticketing-schema.sql 建库建表
-- 数据窗口：以「今天」为终点往前 90 天（用 CURDATE() 算出来），
--           所以隔多久重灌一次，数据都正好落在最近 90 天里，演示脚本不用改。
-- 生成方式：数字表 num 自增序列 + 固定公式（取模），不用 RAND()，
--           所以 id、行数、金额合计每次导入都一模一样，演示脚本里的数字不用改。
-- ============================================================
USE demo_ticketing;
SET NAMES utf8mb4;

-- 0. 数字表：n = 1..100000
--    注意：这里必须用普通表而不是 TEMPORARY 表 —— MySQL 的临时表在同一条 SQL 里
--    只能被引用一次（否则报 ERROR 1137 Can't reopen table），而下面要 5 次自连接。
DROP TABLE IF EXISTS dig;
CREATE TABLE dig (i INT NOT NULL);
INSERT INTO dig VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9);
DROP TABLE IF EXISTS num;
CREATE TABLE num (n INT NOT NULL PRIMARY KEY);
INSERT INTO num
SELECT a.i*10000 + b.i*1000 + c.i*100 + d.i*10 + e.i + 1
FROM dig a, dig b, dig c, dig d, dig e;

-- 1. 场馆：12 行
TRUNCATE TABLE venue;
INSERT INTO venue (id, code, name, city, district, open_time, close_time, daily_capacity, status, created_at) VALUES
( 1, 'VN001', '潍坊世界风筝博物馆',   '潍坊', '奎文区',   '09:00:00', '17:00:00',  3000, 1, '2025-03-01 10:00:00'),
( 2, 'VN002', '杨家埠民间艺术大观园', '潍坊', '寒亭区',   '08:30:00', '17:30:00',  5000, 1, '2025-03-01 10:05:00'),
( 3, 'VN003', '青州博物馆',           '潍坊', '青州市',   '09:00:00', '16:30:00',  2500, 1, '2025-03-01 10:10:00'),
( 4, 'VN004', '山东博物馆',           '济南', '历下区',   '09:00:00', '17:00:00',  8000, 1, '2025-03-02 09:00:00'),
( 5, 'VN005', '趵突泉公园',           '济南', '历下区',   '07:00:00', '19:00:00', 12000, 1, '2025-03-02 09:10:00'),
( 6, 'VN006', '青岛啤酒博物馆',       '青岛', '市北区',   '08:30:00', '17:00:00',  4000, 1, '2025-03-03 09:00:00'),
( 7, 'VN007', '崂山风景区',           '青岛', '崂山区',   '06:00:00', '18:00:00', 15000, 1, '2025-03-03 09:10:00'),
( 8, 'VN008', '蓬莱阁景区',           '烟台', '蓬莱区',   '07:30:00', '17:30:00',  9000, 1, '2025-03-04 09:00:00'),
( 9, 'VN009', '泰山红门游客中心',     '泰安', '泰山区',   '06:00:00', '18:00:00', 20000, 1, '2025-03-04 09:10:00'),
(10, 'VN010', '台儿庄古城',           '枣庄', '台儿庄区', '08:00:00', '21:00:00', 18000, 1, '2025-03-05 09:00:00'),
(11, 'VN011', '曲阜三孔景区',         '济宁', '曲阜市',   '08:00:00', '17:00:00', 11000, 0, '2025-03-05 09:10:00'),
(12, 'VN012', '威海刘公岛',           '威海', '环翠区',   '07:30:00', '17:30:00',  7000, 1, '2025-03-06 09:00:00');

-- 2. 员工：20 行（写工单演示用的小表）
TRUNCATE TABLE staff;
INSERT INTO staff (id, venue_id, name, role, salary, hired_at, status) VALUES
( 1,  1, '孙志强', '馆长',     9800.00, '2019-04-01', 1),
( 2,  1, '李慧敏', '讲解员',   6200.00, '2021-07-15', 1),
( 3,  1, '王海涛', '检票员',   5400.00, '2022-03-10', 1),
( 4,  2, '张桂芳', '馆长',     9200.00, '2018-09-01', 1),
( 5,  2, '刘文博', '运营专员', 6800.00, '2020-11-20', 1),
( 6,  3, '陈立群', '馆长',     8900.00, '2017-06-01', 1),
( 7,  3, '赵晓宁', '文物修复', 7600.00, '2021-02-18', 1),
( 8,  4, '周建国', '馆长',    11200.00, '2015-08-01', 1),
( 9,  4, '吴晓蕾', '策展人',   9400.00, '2019-10-08', 1),
(10,  4, '郑天宇', '安保主管', 7100.00, '2020-05-06', 1),
(11,  5, '冯丽娜', '园区经理', 8300.00, '2018-03-12', 1),
(12,  6, '蒋少华', '馆长',     9600.00, '2016-11-01', 1),
(13,  6, '沈嘉怡', '讲解员',   5900.00, '2022-08-22', 1),
(14,  7, '韩伟东', '景区主管', 8700.00, '2017-04-17', 1),
(15,  8, '杨宏伟', '景区主管', 8500.00, '2018-07-09', 1),
(16,  9, '朱春燕', '游客中心经理', 8100.00, '2019-01-14', 1),
(17, 10, '秦光明', '古城运营', 8800.00, '2016-09-05', 1),
(18, 11, '许静怡', '馆长助理', 6400.00, '2021-12-01', 0),
(19, 12, '何长海', '馆长',     9100.00, '2017-02-27', 1),
(20, 12, '吕晓曼', '讲解员',   6000.00, '2023-04-11', 1);

-- 3. 票种：48 行（每馆 4 种，id 由公式固定：(场馆-1)*4 + 1..4）
TRUNCATE TABLE ticket_type;
INSERT INTO ticket_type (id, venue_id, name, price, stock, sold_total, status)
SELECT (v.id - 1) * 4 + k.k, v.id, k.name,
       ROUND((40 + (v.id * 13) % 60) * k.rate, 0),
       5000 + v.id * 100, 0, 1
FROM venue v
JOIN (SELECT 1 AS k, '成人票' AS name, 1.0 AS rate
      UNION ALL SELECT 2, '学生票', 0.5
      UNION ALL SELECT 3, '老人票', 0.3
      UNION ALL SELECT 4, '儿童票', 0.2) k;

-- 4. 游客：2000 行（姓名/证件号/手机号都是公式生成的假数据）
TRUNCATE TABLE visitor;
INSERT INTO visitor (id, name, id_card, phone, channel, created_at)
SELECT n,
       CONCAT(SUBSTRING('赵钱孙李周吴郑王冯陈褚卫蒋沈韩杨', (n % 16) + 1, 1),
              SUBSTRING('伟芳娜秀英敏静丽强磊洋艳勇军杰娟涛明超霞平刚桂', (n % 20) + 1, 1)),
       CONCAT('3707', '02', LPAD(n % 100, 2, '0'), LPAD(n % 12 + 1, 2, '0'),
              LPAD(n % 28 + 1, 2, '0'), LPAD(n % 9000 + 1000, 4, '0')),
       CONCAT('138', LPAD(n % 100000000, 8, '0')),
       CASE WHEN n % 10 < 6 THEN 'MINIAPP' WHEN n % 10 < 9 THEN 'WEB' ELSE 'WINDOW' END,
       DATE_ADD('2025-06-01 09:00:00', INTERVAL (n % 400) DAY)
FROM num WHERE n <= 2000 ORDER BY n;

-- 5. 订单：30000 行（演示主力表）
--    order_status 故意没有索引；venue_id+created_at 有复合索引，用来做 EXPLAIN 对比。
TRUNCATE TABLE ticket_order;
-- 时间基准：今天往前 89 天 + 8 小时 => 数据窗口正好是最近 90 天
SET @base = DATE_ADD(DATE_ADD(CURDATE(), INTERVAL -89 DAY), INTERVAL 8 HOUR);
INSERT INTO ticket_order (order_no, venue_id, ticket_type_id, visitor_id, quantity, unit_price, amount,
                          order_status, channel, visit_date, created_at, paid_at)
-- 每一列都由不同的模数派生，并且刻意挑 7 / 11 这种【除不尽 1080】的模数。
-- 原因：每一行数据都可以写成 n = 1080*r + 12*day + venue，而 1080 = 2^3 * 3^3 * 5，
-- 所以 mod 2/3/4/5/6/8/9/10/12 的取值只由 venue 决定、跟日期无关 —— 那样生成出来
-- 的数据会出现「每天的成交额一模一样」这种一眼假的规律。换成 mod 7 / mod 11，
-- 取值才会随日期变化。
SELECT CONCAT('TK', DATE_FORMAT(x.created, '%Y%m%d'), LPAD(x.n, 6, '0')),
       x.venue_id,                                                 -- 场馆 1..12
       (x.venue_id - 1) * 4 + (x.n DIV 12) % 4 + 1,                 -- 票种：4 种各占 1/4（k=n DIV 12 随日期变，所以日汇总不会天天一样）
       ((x.n * 17) % 2000) + 1,                                    -- 下单人 visitor.id
       1 + (x.n DIV 7) % 4,                                        -- 张数 1~4
       ROUND(tt.price * (1 - (x.n % 11) % 3 * 0.05), 2),           -- 单价：原价打 0/5%/10% 促销折扣
       (1 + (x.n DIV 7) % 4)
         * ROUND(tt.price * (1 - (x.n % 11) % 3 * 0.05), 2),       -- 金额 = 张数 * 实付单价
       CASE WHEN x.st < 55 THEN 'PAID'
            WHEN x.st < 75 THEN 'USED'
            WHEN x.st < 85 THEN 'REFUNDED'
            WHEN x.st < 95 THEN 'CLOSED'
            ELSE 'PENDING' END,                                    -- 状态分布 55/20/10/10/5
       CASE WHEN x.n DIV 11 % 10 < 4 THEN 'MINIAPP'
            WHEN x.n DIV 11 % 10 < 6 THEN 'WEB'
            WHEN x.n DIV 11 % 10 < 8 THEN 'OTA'
            ELSE 'WINDOW' END,                                     -- 渠道分布 40/20/20/20
       DATE_ADD(DATE(x.created), INTERVAL (x.n DIV 11) % 7 DAY),   -- 参观日期：下单后 0~6 天
       x.created,
       CASE WHEN x.st >= 95 THEN NULL
            ELSE DATE_ADD(x.created, INTERVAL (x.n % 300) SECOND) END
FROM (SELECT n,
             (n % 12) + 1 AS venue_id,
             DATE_ADD(@base, INTERVAL ((n DIV 12) % 90) DAY)
               + INTERVAL (((n DIV 12) * 37) % 36000) SECOND AS created,
             ((n DIV 12) * 7) % 100 AS st
      FROM num WHERE n <= 30000) x
JOIN ticket_type tt ON tt.id = (x.venue_id - 1) * 4 + ((x.n DIV 12) DIV 90) % 4 + 1
ORDER BY x.n;

-- 6. 退款流水：由 REFUNDED 订单生成
TRUNCATE TABLE refund_log;
INSERT INTO refund_log (order_id, order_no, refund_amount, reason, operator, status, created_at)
SELECT o.id, o.order_no, o.amount,
       CASE WHEN (o.id * 7) % 20 < 8  THEN '行程取消'
            WHEN (o.id * 7) % 20 < 14 THEN '重复下单'
            WHEN (o.id * 7) % 20 < 17 THEN '场馆临时闭馆'
            ELSE '天气原因' END,
       CONCAT('客服', LPAD(1 + o.id % 8, 2, '0')),
       CASE WHEN o.id % 10 = 0 THEN 'DONE' ELSE 'REFUNDED' END,
       DATE_ADD(o.created_at, INTERVAL 1 DAY)
FROM ticket_order o
WHERE o.order_status = 'REFUNDED'
ORDER BY o.id;

-- 6b. 票种累计售出 / 剩余库存：回填成和订单对得上（演示时用来说明「数据是自洽的」）
UPDATE ticket_type tt
   SET sold_total = (SELECT COUNT(*) FROM ticket_order o WHERE o.ticket_type_id = tt.id),
       stock      = 5000 - (SELECT COUNT(*) FROM ticket_order o WHERE o.ticket_type_id = tt.id);

-- 7. 日客流统计：由订单聚合得出（所以和订单表的合计永远对得上）
TRUNCATE TABLE daily_stats;
INSERT INTO daily_stats (stat_date, venue_id, order_count, ticket_count, amount)
SELECT DATE(created_at), venue_id, COUNT(*), SUM(quantity), SUM(amount)
FROM ticket_order
GROUP BY DATE(created_at), venue_id
ORDER BY 1, 2;

-- 8. 清理辅助表（演示库里只留 7 张业务表）
DROP TABLE IF EXISTS num;
DROP TABLE IF EXISTS dig;

-- 9. 汇总（演示文档里的数字以这里为准）
SELECT 'venue' AS t, COUNT(*) AS rows_cnt FROM venue
UNION ALL SELECT 'staff', COUNT(*) FROM staff
UNION ALL SELECT 'ticket_type', COUNT(*) FROM ticket_type
UNION ALL SELECT 'visitor', COUNT(*) FROM visitor
UNION ALL SELECT 'ticket_order', COUNT(*) FROM ticket_order
UNION ALL SELECT 'refund_log', COUNT(*) FROM refund_log
UNION ALL SELECT 'daily_stats', COUNT(*) FROM daily_stats;