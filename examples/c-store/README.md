# 便利店语义层：一套可以直接跑的落地样板

这套东西是为「一线/二线城市便利店」这个行业准备的。目标是让 Cairn
从**演示品**变成可以在你企业里跑的东西。

目录里五个文件，按顺序执行：

| 文件 | 做什么 |
|------|--------|
| `01-tables.sql` | 建库建表（组织树、门店、商品、POS 流水、日库存、订货） |
| `02-seed.sql` | 灌演示数据（6 店 × 45 天，约 2.8 万行） |
| `03-ontology.yaml` | 本体：组织树与品类树 |
| `04-model.yaml` | 语义模型：20 个指标、20 条关系 |
| `VerifyModel.java` | 端到端校验：20 项，直接连真库比对数字，含四项口径核对 |

快速跑通：

```bash
mysql -uroot -p < 01-tables.sql
mysql -uroot -p < 02-seed.sql

# 加载 + 看结构
./bin/cairn load examples/c-store/04-model.yaml

# 端到端校验（需要 MySQL 驱动在 classpath 上）
CP="cairn-common-spec/target/classes:$(cat cairn-app-web/target/cp.txt)"
javac -cp "$CP" -d /tmp/cstore examples/c-store/VerifyModel.java
java  -cp "$CP:/tmp/cstore" VerifyModel examples/c-store/04-model.yaml
```

最后一条应当输出 **20 项通过，0 项失败**。

---

## 一、为什么是这样建模的

### 1. 一行一个 SKU，没有订单头

便利店收银系统落库的形态就是这样：`fact_sales_line` 一行一个 SKU，
同一张小票的多行靠 `transaction_no` 串起来。这不是「不够规范」，
而是**真实的形态**。语义层的价值恰恰在于面向这种真实的表把业务含义说清楚。

代价是：客单价、连带率这类指标必须用**不可加**的写法表达。

```yaml
- name: avg_ticket
  expression: {sql: SUM(sales.net_amount) / COUNT(DISTINCT sales.transaction_no)}
  nonportable_extensions:
    - vendor_name: cairn
      data: {additive: false}
```

### 2. 交易单数不可跨组相加 —— 这条最容易被忽略

```sql
-- 真实票数
SELECT COUNT(DISTINCT transaction_no) FROM fact_sales_line;   -- 86,824

-- 按品类分组后把各组加起来
SELECT SUM(t) FROM (
  SELECT COUNT(DISTINCT transaction_no) t
  FROM fact_sales_line f JOIN dim_product p USING(product_id)
  GROUP BY p.category_id
) x;                                                          -- 144,238  ← 虚高 66%
```

原因很简单：一张小票里既有鲜食又有饮品时，两个品类各计了一次这张票。

**Cairn 的行为**：单表内按品类分组照常执行（那个数本身是对的 ——
每个品类各自的去重票数），但证据包里会明确写出
「各组相加会重复计同一张小票」。跨事实表合并时直接拒绝。

这是我们刻意选择的边界：**引擎不替用户拒绝语义上合法、只是需要
按组解释的指标**，但必须把边界说清楚，让看到数字的人知道它能怎么用、不能怎么用。

### 3. 库存是日快照，跨天求和是错的

```yaml
- name: on_hand_units
  description: 在库件数。**某一天**的库存，必须配 snap_date 筛选
```

正确写法：

```
on_hand_units，筛 inventory.snap_date EQ 2024-06-30
```

错误写法（会重复计数，数字看起来还挺合理）：

```
on_hand_units，按月份分组     ← 把 30 天的库存加在一起了
```

库存周转的正确算法是「某日库存 / 日均销量」，需要两次查询，
不是一次聚合能算的。这一点写进了字段描述，模型不假装能一次算出来。

### 4. 两棵层级树，都配了闭包表

组织树（加盟商 → 大区 → 城市 → 门店）和品类树（大类 → 中类 → 小类）
都用自关联 + 闭包表表达：

```yaml
- name: org_parent
  from: org_units
  to: org_units
  from_columns: [parent_org_id]
  to_columns: [org_id]
  cardinality: MANY_TO_ONE
  nonportable_extensions:
    - vendor_name: cairn
      data:
        hierarchy: OrgUnit
        closure:
          table: cairn_cstore.dim_org_unit_closure
          ancestor: ancestor_id
          descendant: descendant_id
```

**为什么用闭包表而不是递归 CTE**：Doris、部分 MySQL 托管版本不支持
递归查询。闭包表让层级筛选在任何库上都能跑，代价是要有人负责刷新
（开店 / 关店 / 调整归属时）。刷新频率很低，这个代价可以接受。

筛「上海大区」自动展开成 `S001/S002/S003` 三家店 —— 这正是区域经理
最常出错的地方：手写 `IN` 漏一个门店，数字就少一截，而且没人会发现。

### 5. 两条关系链，不是一张大宽表

```
sales ──→ stores ──→ org_units ──(自关联)──→ org_units ...
sales ──→ products ──→ categories ──(自关联)──→ categories ...
```

每条边都声明了基数（`MANY_TO_ONE`）。这是 Cairn 拒绝 fan trap 的前提：
没有基数的边，依赖它的查询会被拒，而不是给出一个看起来合理的错数字。

---

## 一点五、已确定的口径（你选的，已落到表结构、数据与模型里）

这四条不是「建议」，是这套样板当前的事实。改动它们要同步改
`01-tables.sql`、`02-seed.sql`、`04-model.yaml` 和 `VerifyModel.java` 四处，
否则 `VerifyModel` 会报出口径不一致。

### 1. 成本用**标准成本**

`dim_product.standard_cost` 存每单位的成本，销售行的
`cost_amount = qty × standard_cost`。

和移动加权的区别在这里：**促销让利不会让成本变小**。所以「毛利率下降」
反映的是真实的让利，而不是成本被算低了 —— 用移动加权时，
打折会让分母（销售额）降、成本也跟着降，毛利率的下降会被稀释。

验证：`VerifyModel` 第 ⑦ 项，用
`SUM(cost_amount)` 对比 `SUM(qty × standard_cost)`。

### 2. 退款记**负数行**

退款不另建表，而是在 `fact_sales_line` 里插负数行（`is_return = 1`，
qty 与全部金额字段为负，小票号加 `R` 前缀）。

好处：`SUM(net_amount)` 自动对冲，每条查询不必记得减退货。
代价：**行数统计会把退货行算进去** —— 所以模型里给了两组指标：

| 含退货 | 不含退货 |
|--------|----------|
| `line_count`（全部行） | `sales_line_count` |
| — | `return_line_count` / `returned_units` |
| `net_sales`（自动对冲） | `return_amount`（单独的退款额） |

退款率的分母显式只取非退货行，否则分母偏小、退款率虚高：

```
return_rate = -SUM(退款行 net_amount) / SUM(非退款行 net_amount)
```

### 3. 跨零点算**当天**

`biz_date = DATE(line_time)`。24 小时店凌晨 2 点的销售算当天。

这条决定了「日销」能不能跟财务对账 —— 归前一天的话，
日报表每天都会比收银机少一截（跨零点那部分）。

验证：`VerifyModel` 第 ⑨ 项，扫全表确认
`biz_date = DATE(line_time)` 无例外。这一项第一次跑是**失败的**（5 行
退款行因加了几小时跨了零点），改掉生成逻辑后才通过 —— 这正是把口径
写进校验的价值。

### 4. 鲜食按**品类 ∪ 保质期**

判定条件：品类落在鲜食树（`C01`）下，**或**保质期不超过 48 小时。

取「或」而不是二选一，是因为两种漏判都真实存在：

- 只看品类：漏掉「面包房现烤」（品类可能挂在零食）
- 只看保质期：漏掉「冷藏盒饭」（保质期 24h 但品类挂在熟食）

验证：`VerifyModel` 第 ⑩ 项，用闭包表展开 `C01` 再对保质期取并集，
与 `is_fresh` 标记比对（当前 13 个 SKU 一致）。

这四种口径也解释了为什么「同一份数据、两个分析师算出不同毛利率」——
不是谁算错了，是口径没对齐。语义层把口径写进模型，就是让这件事只发生一次。

---

## 二、模型里刻意留下的三个「坑」

这三处不是 bug，是便利店经营里真实存在、且最容易算错的地方。
模型把它们显式建模，是为了让 Cairn 能识别并在证据里说清楚。

| 坑 | 表现 | Cairn 怎么处理 |
|----|------|---------------|
| 单数跨品类相加 | 虚高 66% | 证据包点明「不能跨组相加」；跨表合并直接拒绝 |
| 库存跨天求和 | 重复计数 | 字段描述写明「必须筛到单日」 |
| 报废率分母用销售额 | 报废率虚低 | 模型里分母是「销货成本 + 报废成本」 |

第三条值得单独说：报废的商品没有销售额。如果用
`报废金额 / 销售额` 算报废率，分母里根本没有报废的那部分，
算出来会明显偏低。模型里用的是：

```yaml
- name: waste_rate
  expression:
    {sql: SUM(inventory.waste_amount) / (SUM(sales.cost_amount) + SUM(inventory.waste_amount))}
```

---

## 三、指标清单（20 个）

### 销售（`sales`，14 个指标）

| 指标 | 表达式 | 可加 | 备注 |
|------|--------|------|------|
| `net_sales` | `SUM(net_amount)` | ✓ | 含退货负数行，自动对冲 |
| `gross_sales` | `SUM(gross_amount)` | ✓ | 原价，含退货行 |
| `discount_total` | `SUM(discount_amount)` | ✓ | |
| `cogs` | `SUM(cost_amount)` | ✓ | 标准成本口径 |
| `gross_profit` | `SUM(net_amount - cost_amount)` | ✓ | |
| `units_sold` | `SUM(qty)` | ✓ | 负数量即退货 |
| `line_count` | `COUNT(1)` | ✓ | **含**退货行 |
| `sales_line_count` | `COUNT(CASE WHEN is_return=0 …)` | ✓ | 不含退货 |
| `return_line_count` | `COUNT(CASE WHEN is_return=1 …)` | ✓ | |
| `return_amount` | `SUM(CASE WHEN is_return=1 …)` | ✓ | 负数 |
| `returned_units` | `ABS(SUM(CASE WHEN is_return=1 …))` | ✓ | 取绝对值便于阅读 |
| `basket_count` | `COUNT(DISTINCT transaction_no)` | **✗** | 不可跨组相加 |
| `member_units` | `SUM(qty)` | ✓ | |

### 库存（`inventory`，4 个）

`on_hand_units`、`waste_units`、`waste_cost`、`stock_in_units`

### 订货（`orders`，2 个）

`order_units`、`received_units`

### 模型级（6 个，跨表或需要两个数一起算）

| 指标 | 说明 | 可加 |
|------|------|------|
| `avg_ticket` | 客单价 | ✗ |
| `units_per_ticket` | 连带率 | ✗ |
| `gross_margin_rate` | 毛利率（标准成本口径） | ✗ |
| `discount_rate` | 折扣率 | ✗ |
| `return_rate` | 退款率（分母只取非退货行） | ✗ |
| `waste_rate` | 报废率（分母含报废成本） | ✗ |

合计 25 个指标。

---

## 四、这套模型能回答的问题

```
# 各店今天的销售额与毛利
指标：net_sales, gross_profit
维度：stores.store_name
筛选：sales.biz_date EQ 2024-06-30

# 上海大区本月的销售（层级筛选，自动含三家门店）
指标：net_sales
筛选：stores.org_id IN_SUBTREE R0101 @OrgUnit

# 鲜食类目的报废率（品类层级）
指标：waste_rate, waste_cost
筛选：products.category_id IN_SUBTREE C01 @Category

# 各店客单价（按门店分组时正确）
指标：avg_ticket, basket_count
维度：stores.store_name

# 某日的库存
指标：on_hand_units
维度：stores.store_name
筛选：inventory.snap_date EQ 2024-06-30
```

---

## 五、接你自己的数据，需要提供什么

这是最重要的一节。下面按「必须先有」到「有了更好」排列。

### 5.1 必须先有（没有就做不了）

**A. 组织层级表**

| 列 | 说明 |
|----|------|
| 组织单元 ID | 门店、城市、大区各自唯一的标识 |
| 名称 | |
| 类型 | 门店 / 城市 / 大区 / 加盟商 |
| 上级 ID | 根节点为空 |

还需要一张**闭包表**（祖先、后代、层级差）。如果你们没有，可以用一条
递归查询一次性生成并定期刷新：

```sql
INSERT INTO 闭包表 (ancestor_id, descendant_id, depth)
WITH RECURSIVE t AS (
  SELECT org_id AS ancestor_id, org_id AS descendant_id, 0 AS depth FROM 组织表
  UNION ALL
  SELECT t.ancestor_id, o.org_id, t.depth + 1
  FROM t JOIN 组织表 o ON o.parent_id = t.descendant_id
)
SELECT * FROM t;
```

**注意**：`(n, n)` 这行自反记录不能少。少了它，筛一个叶子门店会得到空集，
而那看起来像「这家店没卖东西」。

**B. 门店表**

门店 ID、名称、所属组织节点、开业日期、营业面积、店型、城市等级。

坪效（销售额 / 面积）是便利店最核心的指标之一，**没有面积就算不了**。

**C. POS 销售明细**

| 列 | 必需 | 说明 |
|----|------|------|
| 营业日期 | ✓ | 注意 24 小时店跨零点怎么归属（按营业日还是自然日，你们的口径） |
| 门店 ID | ✓ | |
| 商品 ID | ✓ | |
| 小票号 | ✓ | **客单价、连带率全靠它** |
| 售出时刻 | 建议 | 时段分析（早餐/午餐/晚间）靠它 |
| 数量 | ✓ | |
| 销售额 | ✓ | 要区分原价与实收 |
| 折扣金额 | 建议 | 折扣率分析 |
| 成本 | ✓ | 毛利算不了 |
| 会员标识 | 建议 | 会员占比、会员复购 |
| 是否退货 | 建议 | |

**这里最容易出问题的三件事**（本项目已定，见下一节）：
成本口径、退款怎么记、跨零点怎么归属。

**D. 商品与品类表**

商品 ID、名称、品类 ID、是否鲜食、保质期、是否自有品牌。
品类表需要父子结构（同组织树，也要闭包表）。

鲜食的判定标准要跟你们的口径一致 —— 是看品类，还是看保质期，
还是看存放温度？这直接影响报废率的算法。

### 5.2 强烈建议有

**E. 日库存快照**

一天的库存 = 当天日终的 `on_hand_qty`。没有这张表，
**库存周转、缺货率、报废率全都做不了**，而这三项是便利店经营的核心。

| 列 | 说明 |
|----|------|
| 快照日期 | |
| 门店 ID | |
| 商品 ID | |
| 在库数量 | |
| 到货数量 | |
| 报废数量与金额 | 鲜食最关键 |

如果你们现在只有「库存流水」没有「日快照」，需要先落一张快照表 ——
每天的流水累加算库存，在订货与报废同时发生时很容易算错。

**F. 订货表**

订货日期、门店、商品、订货量、实收量、到货日期。
到货率（实收 / 订货）是评估供应商的起点。

### 5.3 有了更好

| 数据 | 能多回答什么 |
|------|-------------|
| 会员表（等级、注册日期） | 会员分层、新客占比、会员复购率 |
| 促销活动表（活动、商品、时间） | 促销效果归因，而不是只看折扣率 |
| 商品调价历史 | 价格弹性分析 |
| 排班表 | 人效（销售额 / 工时） |
| 天气数据 | 天气对客流与鲜食的影响 |
| 竞品门店位置 | 商圈分析 |

### 5.4 数据规模参考

这套演示用的是 6 店 × 45 天。真实规模按下面的量级估算：

| 表 | 200 店 / 2500 SKU 的量级 |
|----|--------------------------|
| POS 明细 | 每天 40–80 万行，一年 1.5–3 亿行 |
| 日库存快照 | 每天 50 万行，一年 1.8 亿行 |
| 订货 | 每天 20 万行 |

到这个量级，**doris / ClickHouse 比 MySQL 更合适**。Cairn 对 Doris 的
递归 CTE 有已知限制，所以闭包表不是可选项 —— 这套模型已经配好了。

---

## 六、上线路径（建议分四步）

### 第一步：只读，先对账

接上真实数据，**不要先给业务用**。用 `VerifyModel` 那套办法：
把 Cairn 算出来的数字跟你们现有报表逐项比对。

比对的优先级：

1. `net_sales` 月度总额 —— 跟财务对得上吗？
2. 单店单日销售额 —— 跟店长报表对得上吗？
3. 鲜食报废金额 —— 跟损耗表对得上吗？

**这一步出现差异是好事**。差异通常来自口径（退货怎么算、跨零点怎么归属），
而这正是语义层要说清楚的东西。

### 第二步：给区域经理用「大区」这个能力

先只开放一个场景：**按大区看销售与毛利**。

理由是：层级筛选是便利店最容易出错的环节（手写 IN 漏门店），
而区域经理每天都在做这件事，收益最直接、风险最低。

同时把「不可加指标」的提示给他们看 —— 让他们知道
「客单价按品类分组后不能相加」。

### 第三步：加库存与报废

库存周转和报废率是便利店经营的两条命脉。这一步需要日库存快照就位。

到这一步，Cairn 的价值才真正显现：**它不会给你一个看起来合理、
实际错了几个点的周转率**。它会告诉你「库存是日快照，跨天求和没有意义」。

### 第四步：接权限

按组织树配行级权限：区域经理只能看自己大区的门店。
Cairn 的权限策略是「数据」，写成 YAML：

```yaml
default: "deny"
rules:
  - name: "区域经理看本大区门店"
    roles: ["region_manager"]
    effect: "allow"
    dataset: "stores"
    rows:
      - field: "stores.org_id"
        operator: "IN_SUBTREE"
        value: "$attr.region_org_id"
```

这条策略的含义：区域经理的身份里带一个 `region_org_id` 属性，
查询自动收窄到那个节点下的所有门店。**属性取不到时拒绝，不会退化成「看全部」**。

---

## 七、这套模型刻意没做的事

说清楚边界，比假装什么都能做有用：

1. **库存周转只建模了「某日库存」**。真正的周转率需要库存与销量在
   时间上对齐（期初 + 期末 / 2 除以日均销量），这要两次查询或一个预处理视图。
   模型里没有假装一个聚合能算出来。

2. **没有做「同店增长」**。同店口径要求排除新开与新关的门店，
   需要按开业日期筛选。模型提供了 `stores.open_date`，但没封装成指标 ——
   因为每家企业的同店口径不一样（13 个月还是 12 个月？装修算不算？）。
   这是**业务口径**，不该由语义层替你定。

3. **没有香烟的销量分析**。烟草是便利店的重要品类，但销量与库存
   在很多地区有专卖管控，数据形态特殊。模型里有品类节点，
   但没有专门的指标。

4. **没有做加盟商结算**。加盟店的结算涉及分成比例、配送费、
   损耗承担等合同条款，每家都不一样。这部分建议单独建模型。

---

## 八、你提供的每个部分能支持什么分析

把这一步对应到数据，便于你判断优先级：

| 你提供 | 立刻能做的分析 |
|--------|---------------|
| 组织树 + 门店 | 大区/城市/门店三级销售、坪效、店型对比 |
| POS 明细 | 客单价、连带率、时段分布、品类结构、会员占比 |
| 商品 + 品类 | 品类贡献、鲜食占比、自有品牌占比、SKU 排行 |
| 日库存快照 | 库存周转、缺货率、报废率、鲜食损耗 |
| 订货 | 到货率、订货准确度、供应商评估 |
| 会员 | 会员分层、复购、新客获取 |
| 促销活动 | 促销效果、折扣率归因 |
| 排班 | 人效 |

**最小可跑通集合**：组织树 + 门店 + POS 明细 + 商品品类。
有这四样，上面第一节到第五节的指标就能跑起来。
