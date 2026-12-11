-- ============================================================================
-- 零售企业的演示数据。三步走完这个案例要用到的全部表。
--
-- 为什么用零售：它同时具备语义层最难的三种情况 ——
--   1. 一对多（一张订单多个明细行）→ fan trap 的温床
--   2. 两个事实表共用一个维度（订单 / 退货）→ chasm trap
--   3. 概念有层级（华东/华南都属"华东大区"）→ 本体子类型闭包
--
-- 在 MySQL 里执行：
--   mysql -uroot -p < 01-demo-tables.sql
-- ============================================================================

CREATE DATABASE IF NOT EXISTS cairn_retail DEFAULT CHARSET utf8mb4;

USE cairn_retail;

-- ---------------------------------------------------------------------------
-- 维度表：客户
-- ---------------------------------------------------------------------------
DROP TABLE IF EXISTS customers;
CREATE TABLE customers (
  customer_id  INT PRIMARY KEY,
  customer_name VARCHAR(64) NOT NULL,
  region       VARCHAR(32) NOT NULL,          -- 华东 / 华南 / 华北
  level        VARCHAR(16) NOT NULL,          -- 黄金 / 白银 / 普通
  signup_date  DATE NOT NULL
) COMMENT '客户维度。region 会被用在行级权限上';

INSERT INTO customers VALUES
  (1, '上海便利店集团', '华东', '黄金', '2023-01-15'),
  (2, '杭州连锁超市',   '华东', '黄金', '2023-03-02'),
  (3, '广州餐饮连锁',   '华南', '白银', '2023-05-20'),
  (4, '北京物流公司',   '华北', '普通', '2023-08-11'),
  (5, '深圳电商平台',   '华南', '黄金', '2024-02-05');

-- ---------------------------------------------------------------------------
-- 维度表：商品
-- ---------------------------------------------------------------------------
DROP TABLE IF EXISTS products;
CREATE TABLE products (
  product_id   INT PRIMARY KEY,
  product_name VARCHAR(64) NOT NULL,
  category     VARCHAR(32) NOT NULL,          -- 电子 / 家居 / 食品
  cost         DECIMAL(12,2) NOT NULL          -- 成本价
) COMMENT '商品维度。category 会挂到本体概念上';

INSERT INTO products VALUES
  (1, '无线耳机',  '电子', 120.00),
  (2, '蓝牙音箱',  '电子', 200.00),
  (3, '收纳箱',    '家居', 25.00),
  (4, '保温杯',    '家居', 18.00),
  (5, '挂耳咖啡',  '食品', 30.00);

-- ---------------------------------------------------------------------------
-- 事实表 1：订单（订单粒度 = 一行一单）
-- ---------------------------------------------------------------------------
DROP TABLE IF EXISTS orders;
CREATE TABLE orders (
  order_id    INT PRIMARY KEY,
  customer_id INT NOT NULL,
  order_date  DATE NOT NULL,
  amount      DECIMAL(12,2) NOT NULL           -- 订单总额
) COMMENT '订单事实。与 order_items 是一对多';

INSERT INTO orders VALUES
  (1001, 1, '2024-06-01',  500.00),
  (1002, 1, '2024-06-15',  320.00),
  (1003, 2, '2024-06-20',  800.00),
  (1004, 3, '2024-07-01',  250.00),
  (1005, 4, '2024-07-10',  150.00),
  (1006, 5, '2024-07-22', 1200.00);

-- ---------------------------------------------------------------------------
-- 事实表 2：订单明细（明细粒度 = 一行一商品）
--
-- **这是关键**：一张订单有 1~N 行明细。
-- 如果按"地区"汇总订单金额，却 join 了明细表，订单金额会被乘 N 倍 ——
-- 这正是 Cairn 要拦的 fan trap。
-- ---------------------------------------------------------------------------
DROP TABLE IF EXISTS order_items;
CREATE TABLE order_items (
  item_id     INT PRIMARY KEY,
  order_id    INT NOT NULL,
  product_id  INT NOT NULL,
  quantity    INT NOT NULL,
  unit_price  DECIMAL(12,2) NOT NULL
) COMMENT '订单明细事实。一行一个商品';

INSERT INTO order_items VALUES
  -- 订单 1001：2 行明细，合计 500
  (1, 1001, 1, 2, 150.00),
  (2, 1001, 3, 8,  25.00),
  -- 订单 1002：1 行
  (3, 1002, 2, 1, 320.00),
  -- 订单 1003：3 行，合计 800
  (4, 1003, 1, 3, 150.00),
  (5, 1003, 2, 1, 200.00),
  (6, 1003, 4, 5,  30.00),
  -- 订单 1004：1 行
  (7, 1004, 3, 10, 25.00),
  -- 订单 1005：1 行
  (8, 1005, 4, 5, 30.00),
  -- 订单 1006：2 行，合计 1200
  (9, 1006, 1, 4, 150.00),
  (10,1006, 2, 3, 200.00);

-- ---------------------------------------------------------------------------
-- 事实表 3：退货（与订单**没有**直接关系，但共用客户维度）
--
-- **这是第二个关键**：退货金额和订单金额都挂在客户上。
-- 想在一个查询里同时看"订单总额"和"退货总额"，如果直接 join 会互相乘 ——
-- 这是 chasm trap。Cairn 会先各自聚合再合并。
-- ---------------------------------------------------------------------------
DROP TABLE IF EXISTS returns;
CREATE TABLE returns (
  return_id   INT PRIMARY KEY,
  customer_id INT NOT NULL,
  return_date DATE NOT NULL,
  return_amount DECIMAL(12,2) NOT NULL
) COMMENT '退货事实。与订单是不同的粒度，共用客户维度';

INSERT INTO returns VALUES
  (1, 1, '2024-06-10', 100.00),
  (2, 3, '2024-07-05',  50.00),
  (3, 5, '2024-07-28', 200.00);

-- ---------------------------------------------------------------------------
-- 自检：确认数据量对得上
-- ---------------------------------------------------------------------------
SELECT 'customers' AS t, COUNT(*) AS n FROM customers
UNION ALL SELECT 'products', COUNT(*) FROM products
UNION ALL SELECT 'orders', COUNT(*) FROM orders
UNION ALL SELECT 'order_items', COUNT(*) FROM order_items
UNION ALL SELECT 'returns', COUNT(*) FROM returns;
