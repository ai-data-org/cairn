-- ============================================================================
-- 便利店语义层 —— 建表与演示数据
--
--   mysql -uroot -p < 01-tables.sql
--
-- 这套表刻意做成 POS 原始落库的形态，不是「理想的数仓」：
--   * 一行一个 SKU（收银机就是这么打的），没有订单头
--   * 库存是一天一张快照（不是流水），因为便利店订货是按天的
--   * 门店、区域、加盟商是三层，区域经理看的是「大区」
--
-- 为什么不做成理想形态：语义层的价值恰恰在于**面向真实的脏表**
-- 说清业务含义。如果表已经完美了，就不需要语义层了。
--
-- 规模参考：一线/二线城市，200 家直营 + 加盟混合，单店日客流 600-1200，
-- SKU 约 2500（其中鲜食 180），日销 60 万行上下。
-- ============================================================================

DROP DATABASE IF EXISTS cairn_cstore;
CREATE DATABASE cairn_cstore DEFAULT CHARSET utf8mb4;
USE cairn_cstore;

-- ── 组织：加盟商 → 大区 → 城市 → 门店（四层，层级筛选的主角）──
CREATE TABLE dim_org_unit (
  org_id        VARCHAR(16)  NOT NULL COMMENT '组织单元标识。门店、城市、大区、加盟商都在这一棵树里',
  org_name      VARCHAR(64)  NOT NULL,
  org_type      VARCHAR(16)  NOT NULL COMMENT 'FRANCHISEE / REGION / CITY / STORE',
  parent_org_id VARCHAR(16)  NULL     COMMENT '上级。根节点为 NULL',
  PRIMARY KEY (org_id),
  KEY idx_parent (parent_org_id),
  KEY idx_type (org_type)
) COMMENT '组织树。门店挂在城市下，城市挂大区，大区挂加盟商';

-- 预先展开的闭包表（ADR-0030）。Doris 这类库没有递归 CTE，
-- 层级筛选只能走它。含自反行 (n, n)，深度覆盖到根。
CREATE TABLE dim_org_unit_closure (
  ancestor_id   VARCHAR(16) NOT NULL,
  descendant_id VARCHAR(16) NOT NULL,
  depth         INT NOT NULL COMMENT '祖先到后代的步数。0 表示自己',
  PRIMARY KEY (ancestor_id, descendant_id),
  KEY idx_desc (descendant_id)
) COMMENT '组织树闭包。刷新频率：开店/关店/调整归属时';

CREATE TABLE dim_store (
  store_id      VARCHAR(16) NOT NULL PRIMARY KEY,
  store_name    VARCHAR(64) NOT NULL,
  org_id        VARCHAR(16) NOT NULL COMMENT '指向 dim_org_unit 里 type=STORE 的那个节点',
  open_date     DATE        NOT NULL,
  close_date    DATE        NULL     COMMENT 'NULL 表示在营',
  format        VARCHAR(16) NOT NULL COMMENT 'STANDARD 标准店 / COMPACT 紧凑店 / TRANSIT 交通枢纽店',
  floor_area    DECIMAL(8,2) NOT NULL COMMENT '营业面积（平方米）。选品与坪效的分母',
  seat_count    INT         NOT NULL DEFAULT 0 COMMENT '堂食座位数。鲜食占比高的店会有',
  is_24h        TINYINT     NOT NULL DEFAULT 0 COMMENT '是否 24 小时营业',
  city_tier     VARCHAR(16) NOT NULL COMMENT 'CITY_TIER_1 / CITY_TIER_2 —— 一线、二线',
  KEY idx_org (org_id)
) COMMENT '门店维度。一楼一店';

CREATE TABLE dim_product (
  product_id    VARCHAR(16) NOT NULL PRIMARY KEY,
  product_name  VARCHAR(128) NOT NULL,
  category_id   VARCHAR(16) NOT NULL COMMENT '指向品类树节点',
  brand         VARCHAR(64)  NULL,
  supplier_id   VARCHAR(16)  NULL,
  unit          VARCHAR(8)   NOT NULL COMMENT '个 / 瓶 / 份 / 包',
  -- 鲜食判定采用**双条件**：落在鲜食品类树（C01）下，或保质期不超过 48 小时。
  -- 两个条件取「或」—— 品类是主口径，保质期兜住品类标错的情况。
  -- 为什么不是二选一：按品类删选会把「面包房现烤」漏掉（品类可能挂零食），
  -- 按保质期删选会把「冷藏盒饭」漏掉（保质期 24h 但品类挂在熟食）。
  -- 两者都判、交叉核对，不一致的 SKU 在 VerifyModel 里会被点名。
  is_fresh      TINYINT      NOT NULL DEFAULT 0 COMMENT '是否鲜食。口径：品类在鲜食树下（C01）或保质期 <= 48h',
  shelf_life_hours INT       NULL     COMMENT '保质期（小时）。鲜食必有，常规商品为空',
  standard_cost DECIMAL(12,4) NOT NULL COMMENT '标准成本（每单位）。成本口径已定为标准成本',
  is_own_brand  TINYINT      NOT NULL DEFAULT 0 COMMENT '是否自有品牌。毛利与复购的关键变量',
  launch_date   DATE         NULL,
  KEY idx_category (category_id)
) COMMENT '商品维度（SKU）';

-- 品类树：同样是一棵层级树。便利店的核心分析轴之一
CREATE TABLE dim_category (
  category_id   VARCHAR(16) NOT NULL PRIMARY KEY,
  category_name VARCHAR(64) NOT NULL,
  parent_id     VARCHAR(16) NULL,
  level         INT         NOT NULL COMMENT '1 大类 / 2 中类 / 3 小类',
  is_fresh      TINYINT     NOT NULL DEFAULT 0 COMMENT '这一支下面是否鲜食。C01 及其子类为 1',
  KEY idx_parent (parent_id)
) COMMENT '品类树';

CREATE TABLE dim_category_closure (
  ancestor_id   VARCHAR(16) NOT NULL,
  descendant_id VARCHAR(16) NOT NULL,
  depth         INT NOT NULL,
  PRIMARY KEY (ancestor_id, descendant_id),
  KEY idx_desc (descendant_id)
) COMMENT '品类树闭包';

-- ── POS 流水：一行 = 一个 SKU 的一次销售 ──
--
-- 注意这里没有 order_id 级别的订单头。便利店收银系统通常只有这张明细表，
-- 「客单价」要靠交易号 + 时段反推。模型里要用不可加指标表达，不能 SUM。
CREATE TABLE fact_sales_line (
  line_id       BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
  -- 营业日按**自然日**，即 biz_date = DATE(line_time)。
  -- 24 小时店凌晨 2 点的销售算当天，不往前一天归。
  -- 这条口径决定了「日销」能不能跟财务对账 —— 归前一天的话，
  -- 日报表每天都会比收银机少一截（跨零点那部分）。
  biz_date      DATE        NOT NULL COMMENT '营业日 = DATE(line_time)。凌晨销售算当天',
  store_id      VARCHAR(16) NOT NULL,
  product_id    VARCHAR(16) NOT NULL,
  transaction_no VARCHAR(32) NOT NULL COMMENT '小票号。同一张小票可能有多行',
  line_time     DATETIME    NOT NULL COMMENT '售出时间。鲜食按时段分析靠它',
  member_id     BIGINT      NULL     COMMENT '会员标识。NULL 表示非会员交易',
  qty           DECIMAL(10,3) NOT NULL,
  gross_amount  DECIMAL(12,2) NOT NULL COMMENT '含税销售额（原价，未扣折扣）',
  discount_amount DECIMAL(12,2) NOT NULL DEFAULT 0,
  net_amount    DECIMAL(12,2) NOT NULL COMMENT '实收。gross - discount',
  cost_amount   DECIMAL(12,2) NOT NULL COMMENT '成本。口径为标准成本 = qty * dim_product.standard_cost',
  -- 退款记为**负数行**，不是单独一张表、也不是正数打标记。
  -- 好处：净销售额 = SUM(net_amount) 自动对冲，不用在每条查询里记得减退货。
  -- 代价：行数统计（line_count）会把退货行也算进去，所以模型里另给了
  -- sales_line_count（排除退货）与 return_amount 两个指标。
  is_return     TINYINT     NOT NULL DEFAULT 0 COMMENT '是否退货行。qty 与金额均为负',
  KEY idx_date_store (biz_date, store_id),
  KEY idx_product (product_id),
  KEY idx_time (line_time)
) COMMENT 'POS 销售明细。一行一个 SKU';

-- ── 库存：一天一张快照 ──
--
-- 库存周转是便利店最核心的经营指标之一，但它**不能跨天 SUM** ——
-- 那会把同一天同一 SKU 的库存重复累加。必须用「日均库存」的写法。
CREATE TABLE fact_inventory_daily (
  snap_date     DATE        NOT NULL,
  store_id      VARCHAR(16) NOT NULL,
  product_id    VARCHAR(16) NOT NULL,
  on_hand_qty   DECIMAL(10,3) NOT NULL COMMENT '日终库存',
  in_qty        DECIMAL(10,3) NOT NULL DEFAULT 0 COMMENT '当日到货',
  waste_qty     DECIMAL(10,3) NOT NULL DEFAULT 0 COMMENT '当日报废（鲜食过期）',
  waste_amount  DECIMAL(12,2) NOT NULL DEFAULT 0 COMMENT '报废金额，按成本价',
  PRIMARY KEY (snap_date, store_id, product_id),
  KEY idx_store_date (store_id, snap_date)
) COMMENT '日库存快照。一行 = 一天一店一 SKU';

-- ── 订货：一天一张 ──
CREATE TABLE fact_order_daily (
  order_date    DATE        NOT NULL,
  store_id      VARCHAR(16) NOT NULL,
  product_id    VARCHAR(16) NOT NULL,
  order_qty     DECIMAL(10,3) NOT NULL,
  received_qty  DECIMAL(10,3) NOT NULL DEFAULT 0,
  arrive_date   DATE        NULL,
  PRIMARY KEY (order_date, store_id, product_id)
) COMMENT '门店订货。鲜食是日配，标准商品是隔日';
