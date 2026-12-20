-- ============================================================================
-- 便利店语义层 —— 演示数据
--
--   先用 mysql -uroot -p < 01-tables.sql 建表
--   再 mysql -uroot -p < 02-seed.sql
--
-- 数据规模：6 家门店 × 45 天 × 36 个 SKU（约 17.5 万行）。
-- 真实规模是 200 店 × 2500 SKU，但演示不需要那么大 ——
-- 本文件要验证的是**语义正确性**（fan trap 拦不拦、层级展不展开、
-- 库存能不能跨天加），不是性能。
--
-- 刻意留了几处「业务上会出错」的地方：
--   * 鲜食的报废率明显高于标准商品
--   * 周六周日客流高，工作日中午有个小高峰
--   * 交通枢纽店的早餐时段占比较高
-- ============================================================================

USE cairn_cstore;

-- ── 组织树：1 加盟商 → 2 大区 → 4 城市 → 6 门店 ──
INSERT INTO dim_org_unit (org_id, org_name, org_type, parent_org_id) VALUES
  ('F01',   '华东加盟商', 'FRANCHISEE', NULL),
  ('R0101', '上海大区',   'REGION',     'F01'),
  ('R0102', '苏州大区',   'REGION',     'F01'),
  ('C0101', '上海市',     'CITY',       'R0101'),
  ('C0102', '苏州市',     'CITY',       'R0102'),
  ('S001',  '静安南京西路店', 'STORE',  'C0101'),
  ('S002',  '徐家汇地铁店',   'STORE',  'C0101'),
  ('S003',  '浦东张江店',     'STORE',  'C0101'),
  ('S004',  '园区星海店',     'STORE',  'C0102'),
  ('S005',  '姑苏观前店',     'STORE',  'C0102'),
  ('S006',  '苏州火车站店',   'STORE',  'C0102');

INSERT INTO dim_org_unit_closure (ancestor_id, descendant_id, depth)
SELECT a.org_id, b.org_id, 0 FROM dim_org_unit a JOIN dim_org_unit b ON a.org_id = b.org_id
UNION ALL
SELECT 'C0101', 'S001', 1 UNION ALL SELECT 'C0101', 'S002', 1 UNION ALL SELECT 'C0101', 'S003', 1
UNION ALL
SELECT 'C0102', 'S004', 1 UNION ALL SELECT 'C0102', 'S005', 1 UNION ALL SELECT 'C0102', 'S006', 1
UNION ALL
SELECT 'R0101', x.d, x.n FROM (
  SELECT 'C0101' d, 1 n UNION ALL SELECT 'S001', 2 UNION ALL SELECT 'S002', 2 UNION ALL SELECT 'S003', 2
) x
UNION ALL
SELECT 'R0102', x.d, x.n FROM (
  SELECT 'C0102' d, 1 n UNION ALL SELECT 'S004', 2 UNION ALL SELECT 'S005', 2 UNION ALL SELECT 'S006', 2
) x
UNION ALL
SELECT 'F01', x.d, x.n FROM (
  SELECT 'R0101' d, 1 n UNION ALL SELECT 'R0102', 1
  UNION ALL SELECT 'C0101', 2 UNION ALL SELECT 'C0102', 2
  UNION ALL SELECT 'S001', 3 UNION ALL SELECT 'S002', 3 UNION ALL SELECT 'S003', 3
  UNION ALL SELECT 'S004', 3 UNION ALL SELECT 'S005', 3 UNION ALL SELECT 'S006', 3
) x;

-- ── 门店 ──
INSERT INTO dim_store (store_id, store_name, org_id, open_date, close_date, format, floor_area, seat_count, is_24h, city_tier) VALUES
  ('S001', '静安南京西路店', 'S001', '2021-03-15', NULL, 'STANDARD', 120.00, 16, 1, 'CITY_TIER_1'),
  ('S002', '徐家汇地铁店',   'S002', '2022-06-01', NULL, 'TRANSIT',   45.00,  0, 1, 'CITY_TIER_1'),
  ('S003', '浦东张江店',     'S003', '2020-11-20', NULL, 'STANDARD', 135.00, 12, 1, 'CITY_TIER_1'),
  ('S004', '园区星海店',     'S004', '2023-01-10', NULL, 'COMPACT',   68.00,  4, 0, 'CITY_TIER_2'),
  ('S005', '姑苏观前店',     'S005', '2019-09-05', NULL, 'STANDARD', 110.00, 10, 1, 'CITY_TIER_2'),
  ('S006', '苏州火车站店',   'S006', '2022-02-18', NULL, 'TRANSIT',   38.00,  0, 1, 'CITY_TIER_2');

-- ── 品类树 ──
INSERT INTO dim_category (category_id, category_name, parent_id, level, is_fresh) VALUES
  ('C01', '鲜食',       NULL,  1, 1),
  ('C011','即食餐',     'C01', 2, 1),
  ('C012','面包甜点',   'C01', 2, 1),
  ('C013','关东煮/卤味','C01', 2, 1),
  ('C02', '饮品',       NULL,  1, 0),
  ('C021','瓶装水',     'C02', 2, 0),
  ('C022','包装饮料',   'C02', 2, 0),
  ('C023','咖啡',       'C02', 2, 0),
  ('C03', '零食',       NULL,  1, 0),
  ('C031','膨化',       'C03', 2, 0),
  ('C032','糖果巧克力', 'C03', 2, 0),
  ('C04', '日用品',     NULL,  1, 0),
  ('C041','个人护理',   'C04', 2, 0),
  ('C042','烟草',       'C04', 2, 0);

-- 闭包：祖先是自己 + 两层
INSERT INTO dim_category_closure (ancestor_id, descendant_id, depth)
SELECT category_id, category_id, 0 FROM dim_category;
INSERT INTO dim_category_closure (ancestor_id, descendant_id, depth)
SELECT parent_id, category_id, 1 FROM dim_category WHERE parent_id IS NOT NULL;

-- ── 商品：36 个 SKU，覆盖鲜食与常规 ──
-- shelf_life_hours 只有鲜食有；自有品牌集中在鲜食与咖啡（毛利高）
-- standard_cost 按「售价 × 成本率」定：鲜食 62%、水 60%、咖啡 32%、烟草 88%、其余 72%。
-- 与售价一起写死，避免两处口径漂移。
INSERT INTO dim_product
  (product_id, product_name, category_id, brand, supplier_id, unit, is_fresh, shelf_life_hours,
   standard_cost, is_own_brand, launch_date)
SELECT x.product_id, x.product_name, x.category_id, x.brand, x.supplier_id, x.unit,
       x.is_fresh, x.shelf_life_hours,
       ROUND(x.unit_price * x.cost_rate, 4),
       x.is_own_brand, x.launch_date
FROM (
SELECT 'P0001' product_id,'照烧鸡腿饭' product_name,'C011' category_id,'自有' brand,'SUP01' supplier_id,'份' unit,1 is_fresh,24 shelf_life_hours,0.62 cost_rate,1 is_own_brand,'2023-04-01' launch_date, 15.50 unit_price
UNION ALL SELECT 'P0002','三文鱼饭团','C011','自有','SUP01','份',1,24,0.62,1,'2023-04-01', 12.50
UNION ALL SELECT 'P0003','金枪鱼饭团','C011','自有','SUP01','份',1,24,0.62,1,'2023-04-01', 11.50
UNION ALL SELECT 'P0004','意大利肉酱面','C011','自有','SUP01','份',1,24,0.62,1,'2023-06-01', 16.00
UNION ALL SELECT 'P0005','咖喱牛肉饭','C011','自有','SUP01','份',1,24,0.62,1,'2023-06-01', 17.50
UNION ALL SELECT 'P0006','三明治火腿','C011','自有','SUP01','份',1,48,0.62,1,'2023-04-01', 9.50
UNION ALL SELECT 'P0007','奶油面包','C012','自有','SUP02','个',1,48,0.62,1,'2023-03-01', 6.50
UNION ALL SELECT 'P0008','红豆面包','C012','自有','SUP02','个',1,48,0.62,1,'2023-03-01', 6.00
UNION ALL SELECT 'P0009','可颂','C012','好利','SUP02','个',1,48,0.62,0,'2023-03-01', 8.00
UNION ALL SELECT 'P0010','关东煮-萝卜','C013','自有','SUP03','份',1,8,0.62,1,'2023-01-01', 3.50
UNION ALL SELECT 'P0011','关东煮-鱼丸','C013','自有','SUP03','份',1,8,0.62,1,'2023-01-01', 4.50
UNION ALL SELECT 'P0012','关东煮-魔芋丝','C013','自有','SUP03','份',1,8,0.62,1,'2023-01-01', 3.50
UNION ALL SELECT 'P0013','卤蛋','C013','自有','SUP03','个',1,8,0.62,1,'2023-01-01', 2.50
UNION ALL SELECT 'P0101','农夫山泉550ml','C021','农夫山泉','SUP04','瓶',0,NULL,0.60,0,'2019-01-01', 2.00
UNION ALL SELECT 'P0102','怡宝555ml','C021','怡宝','SUP04','瓶',0,NULL,0.60,0,'2019-01-01', 2.00
UNION ALL SELECT 'P0103','百岁山570ml','C021','百岁山','SUP04','瓶',0,NULL,0.60,0,'2019-01-01', 2.50
UNION ALL SELECT 'P0104','可口可乐500ml','C022','可口可乐','SUP05','瓶',0,NULL,0.72,0,'2019-01-01', 3.00
UNION ALL SELECT 'P0105','零度可乐500ml','C022','可口可乐','SUP05','瓶',0,NULL,0.72,0,'2019-01-01', 3.00
UNION ALL SELECT 'P0106','雪碧500ml','C022','可口可乐','SUP05','瓶',0,NULL,0.72,0,'2019-01-01', 3.00
UNION ALL SELECT 'P0107','东方树叶500ml','C022','农夫山泉','SUP04','瓶',0,NULL,0.72,0,'2021-01-01', 5.00
UNION ALL SELECT 'P0108','元气森林白桃','C022','元气森林','SUP05','瓶',0,NULL,0.72,0,'2021-06-01', 5.50
UNION ALL SELECT 'P0109','红牛250ml','C022','红牛','SUP05','罐',0,NULL,0.72,0,'2019-01-01', 6.00
UNION ALL SELECT 'P0110','美式咖啡(中)','C023','自有','SUP06','杯',0,NULL,0.32,1,'2022-01-01', 5.00
UNION ALL SELECT 'P0111','拿铁(中)','C023','自有','SUP06','杯',0,NULL,0.32,1,'2022-01-01', 5.00
UNION ALL SELECT 'P0112','生椰拿铁(中)','C023','自有','SUP06','杯',0,NULL,0.32,1,'2023-05-01', 5.00
UNION ALL SELECT 'P0201','乐事原味','C031','乐事','SUP07','包',0,NULL,0.72,0,'2019-01-01', 6.50
UNION ALL SELECT 'P0202','乐事黄瓜味','C031','乐事','SUP07','包',0,NULL,0.72,0,'2019-01-01', 6.50
UNION ALL SELECT 'P0203','上好佳虾片','C031','上好佳','SUP07','包',0,NULL,0.72,0,'2019-01-01', 5.00
UNION ALL SELECT 'P0204','德芙牛奶巧克力','C032','德芙','SUP07','块',0,NULL,0.72,0,'2019-01-01', 8.50
UNION ALL SELECT 'P0205','士力架','C032','玛氏','SUP07','条',0,NULL,0.72,0,'2019-01-01', 4.50
UNION ALL SELECT 'P0206','曼妥思','C032','不凡帝','SUP07','盒',0,NULL,0.72,0,'2019-01-01', 5.50
UNION ALL SELECT 'P0301','高露洁牙膏','C041','高露洁','SUP08','支',0,NULL,0.72,0,'2019-01-01', 12.00
UNION ALL SELECT 'P0302','舒肤佳香皂','C041','舒肤佳','SUP08','块',0,NULL,0.72,0,'2019-01-01', 6.50
UNION ALL SELECT 'P0303','面巾纸','C041','维达','SUP08','包',0,NULL,0.72,0,'2019-01-01', 5.00
UNION ALL SELECT 'P0401','中华(软)','C042','中华','SUP09','包',0,NULL,0.88,0,'2019-01-01', 70.00
UNION ALL SELECT 'P0402','利群(新版)','C042','利群','SUP09','包',0,NULL,0.88,0,'2019-01-01', 25.00
) x;

-- ── 销售流水：45 天 × 6 店，每天每店约 300 张小票 ──
--
-- 生成方式是「先造小票、再拆成明细行」：真实收银系统就是这样落库的，
-- 客单价、连带率（每单件数）这类指标**只有在票级粒度上才有意义**。
-- 若按「每个 SKU 每天卖几件」去造，得到的是一张没有小票结构的表。
--
-- 规模：6 店 × 45 天 × 约 300 单 × 约 2.5 行 ≈ 20 万行。
-- 便利店真实日销 60 万行，这里取约 1/3 —— 足以验证语义，导入又不至于太慢。
CREATE TEMPORARY TABLE seq_days (n INT);
INSERT INTO seq_days (n) VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9),(10),(11),(12),(13),(14),
  (15),(16),(17),(18),(19),(20),(21),(22),(23),(24),(25),(26),(27),(28),(29),(30),(31),(32),
  (33),(34),(35),(36),(37),(38),(39),(40),(41),(42),(43),(44);

-- SKU 按「是否鲜食」分组编号，供后面按确定性伪随机挑选
CREATE TEMPORARY TABLE seq_sku (product_id VARCHAR(16), rn INT, total INT, is_fresh TINYINT);
INSERT INTO seq_sku (product_id, rn, total, is_fresh)
SELECT product_id,
       ROW_NUMBER() OVER (PARTITION BY is_fresh ORDER BY product_id),
       COUNT(*)     OVER (PARTITION BY is_fresh),
       is_fresh
FROM dim_product;

-- 小票序列：每店每天一筐
CREATE TEMPORARY TABLE seq_txn (
  store_id VARCHAR(16), biz_date DATE, txn_no VARCHAR(32), txn_time DATETIME,
  is_member TINYINT, line_cnt INT, pick_seed INT);
INSERT INTO seq_txn (store_id, biz_date, txn_no, txn_time, is_member, line_cnt, pick_seed)
SELECT
  st.store_id,
  DATE_SUB('2024-06-30', INTERVAL d.n DAY) AS biz_date,
  CONCAT(st.store_id, '-', DATE_FORMAT(DATE_SUB('2024-06-30', INTERVAL d.n DAY), '%Y%m%d'),
         '-', LPAD(t.t + 1, 5, '0')) AS txn_no,
  -- 时段分布：7–9 早峰、11–13 午峰、17–20 晚峰。用固定小时表而非 RAND()，
  -- 保证每次导入结果一致，便于对着文档核对数字。
  TIMESTAMP(DATE_SUB('2024-06-30', INTERVAL d.n DAY),
    MAKETIME(
      ELT(1 + ((d.n * 7 + t.t * 3 + CAST(SUBSTRING(st.store_id,2) AS UNSIGNED)) % 17),
          6,7,7,8,8,9,10,11,12,12,13,14,15,16,17,18,19),
      (d.n * 13 + t.t * 7 + CAST(SUBSTRING(st.store_id,2) AS UNSIGNED)) % 60, 0)) AS txn_time,
  CASE WHEN (d.n + t.t) % 3 = 0 THEN 1 ELSE 0 END AS is_member,
  -- 连带率（每单件数）：枢纽店多为 1–2 件快取，社区店 1–3 件。
  -- 真实便利店客单价 20–35 元，件数偏高会把客单价顶到 60 以上。
  1 + ((d.n * 5 + t.t * 11 + CAST(SUBSTRING(st.store_id,2) AS UNSIGNED)) %
       CASE WHEN st.format = 'TRANSIT' THEN 2 ELSE 3 END) AS line_cnt,
  (d.n * 977 + t.t * 131 + CAST(SUBSTRING(st.store_id,2) AS UNSIGNED) * 37) AS pick_seed
FROM seq_days d
CROSS JOIN dim_store st
-- 0..399 的单号序列（两张 20 行表交叉）
CROSS JOIN (
  SELECT 0 v UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
  UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9
  UNION ALL SELECT 10 UNION ALL SELECT 11 UNION ALL SELECT 12 UNION ALL SELECT 13 UNION ALL SELECT 14
  UNION ALL SELECT 15 UNION ALL SELECT 16 UNION ALL SELECT 17 UNION ALL SELECT 18 UNION ALL SELECT 19
) h
CROSS JOIN (
  SELECT 0 w UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
  UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9
  UNION ALL SELECT 10 UNION ALL SELECT 11 UNION ALL SELECT 12 UNION ALL SELECT 13 UNION ALL SELECT 14
  UNION ALL SELECT 15 UNION ALL SELECT 16 UNION ALL SELECT 17 UNION ALL SELECT 18 UNION ALL SELECT 19
) m
CROSS JOIN LATERAL (SELECT h.v * 20 + m.w AS t) t
-- 每天的单量：工作日 260+，周末 350+。店型规模由面积带一点差异
WHERE t.t < (CASE WHEN DAYOFWEEK(DATE_SUB('2024-06-30', INTERVAL d.n DAY)) IN (1,7)
                  THEN 350 ELSE 260 END)
            + (CAST(SUBSTRING(st.store_id,2) AS UNSIGNED) * 11 + d.n * 3) % 70;

-- 把小票拆成明细行
INSERT INTO fact_sales_line
  (biz_date, store_id, product_id, transaction_no, line_time, member_id,
   qty, gross_amount, discount_amount, net_amount, cost_amount, is_return)
SELECT
  s.biz_date,
  s.store_id,
  p.product_id,
  s.txn_no,
  s.txn_time,
  CASE WHEN s.is_member = 1
       THEN 900000 + (s.pick_seed * 7) % 5000 ELSE NULL END AS member_id,
  calc.q AS qty,
  ROUND(calc.q * price.unit_price, 2) AS gross_amount,
  ROUND(calc.q * price.unit_price * calc.discount_pct, 2) AS discount_amount,
  ROUND(calc.q * price.unit_price * (1 - calc.discount_pct), 2) AS net_amount,
  -- 成本口径：标准成本 × 数量。不随售价与折扣变化 ——
  -- 这正是标准成本与移动加权的区别：促销让利不会让成本变小，
  -- 所以毛利率下降反映的是真实的让利，不是成本被算低了。
  ROUND(calc.q * price.standard_cost, 2) AS cost_amount,
  0
FROM seq_txn s
JOIN (
  SELECT 0 k UNION ALL SELECT 1 UNION ALL SELECT 2
  UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5
) l ON l.k < s.line_cnt
-- 挑 SKU：前 40% 的行落在鲜食（便利店客流与毛利都靠它），其余落常规商品
JOIN seq_sku p
  ON p.is_fresh = (CASE WHEN ((s.pick_seed + l.k) % 5) < 2 THEN 1 ELSE 0 END)
 AND p.rn = 1 + ((s.pick_seed * 7 + l.k * 13) % p.total)
JOIN (
  SELECT
    p2.product_id,
    CASE
      WHEN p2.is_fresh = 1 THEN 8.00 + (CAST(SUBSTRING(p2.product_id,2) AS UNSIGNED) % 7) * 1.50
      WHEN p2.product_id IN ('P0101','P0102','P0103') THEN 2.00
      WHEN p2.product_id LIKE 'P011%' THEN 5.00
      WHEN p2.product_id LIKE 'P040%' THEN 25.00 + (CAST(SUBSTRING(p2.product_id,2) AS UNSIGNED) % 5) * 5
      ELSE 3.50 + (CAST(SUBSTRING(p2.product_id,2) AS UNSIGNED) % 9) * 1.20
    END AS unit_price,
    p2.standard_cost
  FROM dim_product p2
) price ON price.product_id = p.product_id
JOIN LATERAL (
  SELECT
    -- 单行数量：鲜食与咖啡通常 1 件，瓶装水与烟草 1–3 件
    1 + (s.pick_seed + l.k * 5) % CASE WHEN p.is_fresh = 1 THEN 2 ELSE 3 END AS q,
    -- 折扣：鲜食临期（晚 8 点后）三折，会员日 15%，其余偶发第二件优惠
    CASE
      WHEN p.is_fresh = 1 AND HOUR(s.txn_time) >= 20 THEN 0.30
      WHEN s.is_member = 1 AND s.pick_seed % 7 = 0 THEN 0.15
      WHEN (s.pick_seed + l.k) % 11 = 0 THEN 0.10
      ELSE 0
    END AS discount_pct
) calc ON TRUE;

-- ── 退款：负数行 ──
--
-- 退款不另建表，而是在销售流水里插**负数行**：
-- qty、gross_amount、discount_amount、net_amount、cost_amount 全为负，
-- is_return = 1，transaction_no 用 `R` 前缀与原单区分。
--
-- 为什么这样做：净销售额 = SUM(net_amount) 自动对冲，每条查询都不必
-- 记得减退货。代价是 COUNT(*) 会把退货行算进去 —— 所以模型里
-- line_count 是「全部行」，另有 sales_line_count（is_return = 0）。
--
-- 退款率按便利店实际水平取约 0.4%：每天每店随机挑几张票退掉。
-- 鲜食几乎不退（吃了就退了），所以退货行集中在常规商品。
INSERT INTO fact_sales_line
  (biz_date, store_id, product_id, transaction_no, line_time, member_id,
   qty, gross_amount, discount_amount, net_amount, cost_amount, is_return)
SELECT
  f.biz_date,
  f.store_id,
  f.product_id,
  CONCAT('R', f.transaction_no) AS transaction_no,
  -- 退款发生在售出后几小时，但**不能跨零点** ——
  -- 营业日 = DATE(line_time) 是本项目定下的口径（凌晨销售算当天），
  -- 所以退款时刻必须落在同一个自然日内。取当天 20–23 点之间的一个时刻。
  TIMESTAMP(f.biz_date, MAKETIME(20 + (f.line_id % 4), (f.line_id * 7) % 60, 0)) AS line_time,
  f.member_id,
  -f.qty AS qty,
  -f.gross_amount AS gross_amount,
  -f.discount_amount AS discount_amount,
  -f.net_amount AS net_amount,
  -- 成本也冲回：退货商品若能二次销售，成本不该留在损益里
  -f.cost_amount AS cost_amount,
  1 AS is_return
FROM fact_sales_line f
WHERE f.is_return = 0
  -- 约 0.4% 的销售行会被退：用确定性谓词，保证每次导入结果一致
  AND (f.line_id * 7919) % 251 = 0
  -- 鲜食不退（保质期太短，基本没有退货场景）
  AND f.product_id NOT IN (
       SELECT product_id FROM dim_product WHERE is_fresh = 1);

-- ── 日库存快照 ──
INSERT INTO fact_inventory_daily (snap_date, store_id, product_id, on_hand_qty, in_qty, waste_qty, waste_amount)
SELECT
  DATE_SUB('2024-06-30', INTERVAL s.n DAY),
  st.store_id,
  p.product_id,
  -- 鲜食库存低（周转快），标准商品库存高
  CASE WHEN p.is_fresh = 1 THEN 2 + (s.n + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 8
       ELSE 10 + (s.n * 3 + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 40 END,
  CASE WHEN p.is_fresh = 1 THEN 10 + (s.n + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 10
       ELSE 12 + (s.n + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 30 END,
  -- 鲜食报废率显著更高，这是便利店的真实痛点
  CASE WHEN p.is_fresh = 1 AND (s.n + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 4 = 0
       THEN 1 + (s.n + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 3
       ELSE 0 END,
  CASE WHEN p.is_fresh = 1 AND (s.n + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 4 = 0
       THEN ROUND((1 + (s.n + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 3)
                  * (8.00 + (CAST(SUBSTRING(p.product_id,2) AS UNSIGNED) % 7) * 1.50 * 0.62), 2)
       ELSE 0 END
FROM seq_days s
CROSS JOIN dim_store st
CROSS JOIN dim_product p
WHERE (s.n * 41 + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED) * 7 + CAST(SUBSTRING(st.store_id,2) AS UNSIGNED) * 13) % 10 < 8;

-- ── 订货 ──
INSERT INTO fact_order_daily (order_date, store_id, product_id, order_qty, received_qty, arrive_date)
SELECT
  DATE_SUB('2024-06-30', INTERVAL s.n DAY),
  st.store_id,
  p.product_id,
  CASE WHEN p.is_fresh = 1 THEN 10 + (s.n + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 12
       ELSE 15 + (s.n * 3 + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 35 END,
  CASE WHEN p.is_fresh = 1 THEN 10 + (s.n + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 12 - 1
       ELSE 15 + (s.n * 3 + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED)) % 35 END,
  -- 鲜食日配（次晨到），常规隔日
  CASE WHEN p.is_fresh = 1 THEN DATE_ADD(DATE_SUB('2024-06-30', INTERVAL s.n DAY), INTERVAL 1 DAY)
       ELSE DATE_ADD(DATE_SUB('2024-06-30', INTERVAL s.n DAY), INTERVAL 2 DAY) END
FROM seq_days s
CROSS JOIN dim_store st
CROSS JOIN dim_product p
WHERE (s.n * 41 + CAST(SUBSTRING(p.product_id,2) AS UNSIGNED) * 7 + CAST(SUBSTRING(st.store_id,2) AS UNSIGNED) * 13) % 10 < 8;

DROP TEMPORARY TABLE seq_days;
