# 零售企业案例：从零走一遍

> 这不是语法演示，是一个**能照着做**的完整案例。
> 每一步都告诉你：在页面上点什么、为什么这么做、做错了会看到什么。

---

## 这个案例演示什么

零售企业的语义层要回答三个真实问题，每个都对应一类经典错误：

| 你要问的 | 会踩的坑 | Cairn 怎么处理 |
|---|---|---|
| 各地区营收多少？ | 有人顺手 join 了明细表 → 订单金额被乘 N 倍 | **拒绝**，告诉你为什么 |
| 营收和退货额一起看 | 两个事实表直接 join → 互相乘 | **分治聚合**，各自汇总后再合并 |
| 华东大区的业绩 | 数据里只有华东/华南，得自己记大区口径 | **本体闭包**，筛大区自动展开 |

---

## 第 0 步：准备数据

在 MySQL 里执行建表脚本（会创建 `cairn_retail` 库和 5 张表）：

```bash
mysql -uroot -p < 01-demo-tables.sql
```

执行完你会看到 5 行数据量统计。**记住这几个数字，后面验证数字对不对要用**：

```
orders      6 条
order_items 10 条
returns     3 条
```

---

## 第 1 步：建本体（先建本体，再建模型）

> **为什么本体在前？** 模型里的字段会"声明自己属于哪个概念"。
> 先有本体，声明时才有东西可选；后建也能补，但要多走一趟体检。

### 在页面上操作

1. 打开配置台：`http://127.0.0.1:8080/console/ontologies`
2. 点右上角 **「新建本体」**
3. 名字填 `retail_org`，说明填「零售业务的概念层级」
4. 点 **「创建」** → 会自动跳到本体详情页
5. 点 **「＋ 新草稿」** → 编辑器里会出现一份模板
6. **切到 YAML 模式**（表单也能做，但粘贴更快），全选替换成 `02-ontology.yaml` 的内容
7. 点 **「保存」**
8. 点 **「发布」**

### 你会看到

发布后，页面下方的「生效状态」面板会显示：

```
生效中                      ← 这个标记说明查询现在用的是它
概念层级怎么写
生效状态  没有已发布模型引用当前本体的概念。删概念不会影响任何模型。
```

**这一步成功的样子**：顶部标题旁有绿色的「生效中」标签。

### 为什么这么设计

`华东大区` 这个概念 `extends` 了 `SuperRegion`，同时 `华东` 和 `华南` 都 `extends` 它。
发布后，筛 `华东大区` 会展开成 `IN ('华东大区', '华东', '华南')` —— 三个值。

而筛 `华东` 只展开成 `IN ('华东')` —— **不包含兄弟 `华南`**。

这个区别很重要：用户说"华东"，他要的是华东，不是华东大区。

> **一个字段只能挂一个概念。** 所以 `region` 字段挂到了 `华东大区`——
> 这样"筛大区"能展开。代价是"筛 `北方大区`"不会展开成 `华北`
> （因为 `华北` 是另一个分支，字段挂不到它下面）。
>
> 这是当前实现的真实限制，不是 bug。要同时支持两边，
> 需要字段支持多概念归属 —— 那还没有做。

这也解释了 lint 里那条提示：**字段挂在叶子概念上时，闭包永远不展开**。
如果你把 `region` 挂到叶子 `华东`，那么筛 `华东大区` 就不会展开——
因为字段的闭包不包含 `华东大区`。体检会告诉你这件事。

---

## 第 2 步：建模型

### 在页面上操作

1. 打开：`http://127.0.0.1:8080/console/models`
2. 点 **「新建模型」** → 名字 `retail`
3. 进详情页，点 **「＋ 新草稿」**
4. 切到 **YAML 模式**，替换成 `03-model.yaml` 的内容
5. 点 **「保存」**
6. **先别急着发布**，点 **「体检」**

### 你会看到

体检应当通过（`ok: true`，没有 findings）。

**如果体检报错**，最可能是这两个，按提示修：

| 报错 | 意思 | 怎么修 |
|---|---|---|
| `没有声明 cardinality` | 某条关系没说会不会放大行数 | 在关系上补 `cardinality` |
| `这个概念归属在生效的本体里找不到` | 字段挂的概念名拼错了 | 去本体确认概念名，或在模型里改 |

### 现在在表单里玩一下

切回 **「表单」** 模式，你会看到：

- **数据集**：customers / products / orders / order_items / returns 五张卡片
- 点任意一张的「字段 N」可以展开，看到字段表格
- **关系** 表格能看到 `MANY_TO_ONE` 基数
- 页面下方的 **「概念归属」** 列出每个字段当前挂的概念（`customers.region → 华东大区`、
  `products.category → Category`），草稿里可直接改下拉；改完记得点「保存」

试着改一个字段的说明、点「写回编辑器」，再点「保存」。
**注意**：表单写回会重排 YAML 格式并丢掉行间注释，但 `ai_context` 这些字段会原样保留。

---

## 第 3 步：发布前的影响面

点 **「发布」** 时，会弹出确认框：

```
发布 v1

这会让所有后续查询改用这个版本。
如果这个版本有问题（比如少了一条关系的基数），
原本能查的请求会开始被拒绝。

影响面
无法分析影响面。模板里还没有任何历史查询。
这不代表「没有影响」，只代表查不出来。发布前请自行确认。
```

**首次发布看到这个是正常的** —— 影响面分析要回放历史查询，而你现在还没查过。

点 **「确认发布」**。

---

## 第 4 步：查数据，验证数字

### 4.1 最简单的查询

```bash
curl -s -X POST http://127.0.0.1:8080/query \
  -H 'Content-Type: application/json' \
  -d '{"model":"retail","metrics":["revenue"],"groupBy":["customers.region"]}'
```

**期望结果**（对着第 0 步的数据手算）：

```
华东  1620.00   ← 订单 1001 (500) + 1002 (320) + 1003 (800)
华南  1450.00   ← 订单 1004 (250) + 1006 (1200)
华北   150.00   ← 订单 1005 (150)
```

**这就是重点**：不要相信"看起来对"的数字，一定要对着源表手算一次。

顺带说一个容易算错的地方：华南有**两笔**订单（客户 3 的 250 和客户 5 的 1200），
不是一笔。只看前几行很容易漏掉后面那笔 —— 这正是"手算"的意义，
它能逼你确认自己真的理解了数据。

```sql
-- 手动验证
SELECT c.region, SUM(o.amount)
FROM cairn_retail.orders o
JOIN cairn_retail.customers c ON c.customer_id = o.customer_id
GROUP BY c.region;
```

---

### 4.2 跨事实表汇总（Cairn 会帮你分治）

想按地区同时看"营收"和"销售件数"：

```bash
curl -s -X POST http://127.0.0.1:8080/query \
  -H 'Content-Type: application/json' \
  -d '{"model":"retail","metrics":["revenue","units_sold"],"groupBy":["customers.region"]}'
```

**这个查询能成功**，因为 `revenue` 和 `units_sold` 来自**两个不同的事实表**
（orders 和 order_items），而 Cairn 会**分治聚合**：

```sql
WITH c0 AS (   -- 先按区域汇总订单金额
  SELECT region, SUM(amount) AS revenue
  FROM orders JOIN customers USING (customer_id)
  GROUP BY region
),
c1 AS (        -- 再按区域汇总件数
  SELECT region, SUM(quantity) AS units_sold
  FROM order_items
  JOIN orders USING (order_id)
  JOIN customers USING (customer_id)
  GROUP BY region
)
SELECT c0.region, c0.revenue, c1.units_sold
FROM c0 JOIN c1 USING (region)
```

**各自在自己的粒度上聚合，最后再合并** —— 数字互不干扰。

看返回的 `plan.aggregateLocality` 是 `true`。

> 如果贪图省事直接 `orders JOIN order_items`，一张订单的金额会被乘上
> 明细行数。SQL 完全合法，数据库不会报错，数字就是错的。

---

### 4.3 真正会被拒绝的查询（**这是本案例的重点**）

现在故意做一个**做不到**的查询：按"每件商品的数量"分组来看订单总额。

```bash
curl -s -X POST http://127.0.0.1:8080/query \
  -H 'Content-Type: application/json' \
  -d '{"model":"retail","metrics":["revenue"],"groupBy":["order_items.quantity"]}'
```

**这次会被拒绝**（HTTP 422）：

```json
{
  "status": "rejected",
  "reason": "UNSAFE_FANOUT",
  "diagnostics": [{
    "message": "按 order_items.quantity 汇总 revenue 需要经过 orders→order_items(一对多)，那会把 orders 的行放大"
  }]
}
```

**为什么拒绝，而 4.2 能成？** 区别很关键：

| 场景 | 聚合粒度 | 结果 |
|---|---|---|
| 4.2 两个指标**各自**按 region 聚合 | 各自在原生粒度 | ✅ 分治 |
| 4.3 一个指标按**明细**的粒度分组 | 订单金额要被拆到明细行 | ❌ 无法证明正确 |

4.3 的问题是：`revenue` 是订单级的，`quantity` 是明细级的。
把订单金额按明细数量分组，等于要求"这张订单的金额里，有多少来自数量=2 的行" ——
**这个数不存在**。订单金额不按明细行拆分。

Cairn 拒绝是对的：它给不出这个数字，而给一个"看起来合理"的猜测，
正是它要避免的。

---

### 4.4 两个事实表一起查（chasm trap）

```bash
curl -s -X POST http://127.0.0.1:8080/query \
  -H 'Content-Type: application/json' \
  -d '{"model":"retail","metrics":["revenue","refund_amount"],"groupBy":["customers.region"]}'
```

**这次会成功，但走的是分治聚合**。看返回的 `plan`：

```json
"plan": {
  "aggregateLocality": true,     ← 关键
  "grain": "DAY"
}
```

意思是：Cairn 先按各区域汇总订单金额，再按各区域汇总退货金额，
最后把两个结果 join 起来。**互不干扰**。

如果直接 join `orders` 和 `returns`，每个订单会和每个退货组合，
金额互相乘 —— 那才是错的。

**验证**：`revenue` 的数字应当和 4.1 完全一致（华东 1620 / 华南 1450 / 华北 150）。

---

### 4.5 用本体筛大区（本案例的收尾）

```bash
curl -s -X POST http://127.0.0.1:8080/query \
  -H 'Content-Type: application/json' \
  -d '{"model":"retail","metrics":["revenue"],
       "groupBy":["customers.region"],
       "filters":[{"field":"customers.region","operator":"EQ","value":"华东大区"}]}'
```

**看返回的 SQL**：

```sql
WHERE `customers`.`region` IN (?, ?, ?)    -- 三个参数（MySQL 方言；PostgreSQL 反引号换成双引号）
```

参数是 `华东大区`、`华东`、`华南`（实测顺序是 `华东`、`华东大区`、`华南`，
按概念名排序，顺序不影响结果）。

**这就是本体在起作用**：你写了一个值，它展开成三个 —— 因为本体声明了
`华东` 和 `华南` 都 `extends 华东大区`。

**期望结果**（华东 + 华南两个区域都回来了）：

```
华东  1620.00
华南  1450.00
```

再试一次，筛具体的 `华东`：

```bash
... "value":"华东"
```

这次只展开成**一个**参数 `华东`。**不包含兄弟 `华南`** ——
因为用户说的是具体的华东，不是整个大区。

---

## 第 5 步：用 MCP 让 AI 帮你查（可选）

```bash
export SPRING_DATASOURCE_URL='jdbc:mysql://127.0.0.1:3306/cairn'
export SPRING_DATASOURCE_USERNAME=root SPRING_DATASOURCE_PASSWORD=...
export CAIRN_JDBC_URL='jdbc:mysql://127.0.0.1:3306/cairn_retail'
export CAIRN_JDBC_USER=root CAIRN_JDBC_PASSWORD=...
./bin/cairn mcp --open
```

把这段接到 Claude Code 后，你可以直接问：

> "帮我看看各地区营收"

AI 会调用 `get_dimensions` 拿到**安全的维度**（它看不到会 fan-out 的组合），
然后调 `query_metrics` 拿数据。

如果它问了一个会出错的组合，会收到 `UNSAFE_FANOUT` 和 `alternatives`，
**它能自己改问法重试**，而不是把错误丢给你。

---

## 常见困惑

### "为什么我的查询被拒了？"

八成是这三个原因之一：

1. `MISSING_CARDINALITY` —— 模型里漏了某条关系的基数
2. `UNSAFE_FANOUT` —— 指标和维度组合会让行数翻倍
3. `FORBIDDEN` —— 权限策略不允许

**被拒是正常工作**，不是 bug。Cairn 的立场是"证明不了正确就不给数字"。

### "我改完模型，查询怎么没变？"

模型改了但**没发布**。查询用的是最近发布的那个版本。
去配置台看版本列表，草稿旁边有"草稿"标签，发布后才会生效。

### "本体删不掉？"

正在生效的本体不能删。删掉它会让所有按概念筛选的查询**静默不展开子类型**
—— 查询照跑，但结果少了子概念，而没人会发现。

要删它：先发布另一个本体顶替。

### "表单和 YAML 用哪个？"

- **日常改字段、加数据集** → 表单
- **写注释、用表单没覆盖的字段** → YAML
- 表单写回会重排格式并**丢掉行间注释**，需要保留注释就留在 YAML 模式
- 概念归属既可以在模型页的「概念归属」面板改（只改草稿文本、需再点保存），
  也可以直接在 YAML 里写 `nonportable_extensions: [{vendor_name: cairn, data: {concept: 华东大区}}]`

---

## 文件清单

| 文件 | 用途 |
|---|---|
| `01-demo-tables.sql` | 建库建表 + 演示数据 |
| `02-ontology.yaml` | 本体（概念层级） |
| `03-model.yaml` | 语义模型（带完整基数声明） |
| `README.md` | 你正在读的这份 |
