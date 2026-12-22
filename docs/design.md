# Cairn 设计

> 状态：随实现演进的架构说明（当前实现细节以代码与 [ADR](decisions/README.md) 为准）
> 目标读者：要评估这个项目是否值得用、或要参与实现的人

---

## 0. 问题定义

### 0.1 语义层要解决什么

语义层把「业务问题」翻译成「物理 SQL」。它要保证同一个业务概念（比如「在保保费」）
不论从哪个入口问，答案都一样。

```
业务问题 ──► 指标语义 ──► 物理映射 ──► SQL ──► 数据
   "上月华东保费"
```

### 0.2 现有语义层放在 AI 时代暴露的问题

用户提到的数仓演进：

| 阶段 | 形态 | 语义层的角色 |
|---|---|---|
| 1.0 | ODS → DWD → DWS → ADS + 维度层 | 无。口径写在每张汇总表里 |
| 2.0 | ODS → DWD + **语义层** | 口径集中管理，替代 DWS/ADS 的一部分 |
| 3.0 | AI-native | 语义层是 **agent 与数据之间的主接口** |

到 3.0 阶段，语义层的消费者从「分析师看报表」变成了「agent 自主查询」。
这对正确性的要求**严格得多**：

- 分析師看到一个可疑数字会怀疑、会追问
- agent 不会。它把数字写进结论，接着往下推理

Snowflake、PwC、Bain 在 2026 年的文章里都指向同一个结论：
**语义层的价值从"方便"变成了"AI 可靠性的前提"**。

### 0.3 Cairn 的取舍

一个语义层有三种可能的失败：

| 失败形态 | 例子 | 危害 |
|---|---|---|
| A. 报错 | 找不到字段 | 低。用户立刻知道 |
| B. 拒绝 | 这个组合证明不了正确性 | 低-中。用户需要换个问法或找管理员 |
| C. **静默错误** | fan trap，数字大一倍 | **最高。没人发现** |

多数语义层在 A 和 C 之间，为了让覆盖率好看而选择猜。
例如 §0.4 的 fan trap：标准做法是「按最短路径 join」，不问那条路径会不会扇出。

**Cairn 只做 A 和 B。** 这是 ADR-0001 的内容，也是整个项目的存在理由。

### 0.4 一个反例：为什么「最短路径 join」是错的

假设 Ossie 模型里有：

```yaml
datasets:
  - name: orders
    source: dw.dwd_orders
    fields: [{name: id, ...}, {name: amount, ...}, {name: customer_id, ...}]
  - name: order_items
    source: dw.dwd_order_items
    fields: [{name: order_id, ...}, {name: qty, ...}]
  - name: customers
    source: dw.dim_customer
    fields: [{name: id, ...}, {name: region, ...}]

relationships:
  - {name: items_to_order, from: order_items, to: orders, from_columns: [order_id], to_columns: [id]}
  - {name: order_to_customer, from: orders, to: customers, from_columns: [customer_id], to_columns: [id]}
```

问「按区域看订单金额」：

```
customers (1) ──◄ orders (多)      ← 反向走这条边是一对多
```

如果规划器只看「能不能连起来」，它会把 `customers → orders` 当成一次普通 join。
方向又是 `orders` 一侧为「多」的时候，`SUM(orders.amount)` 会按订单数正确相加 ——
这个例子恰好不出错。

但只要用户问的是「按区域看订单金额**和**明细数量」：

```
customers ──◄ orders ──◄ order_items
```

两边的 measure 属于不同 dataset，join 之后 `orders.amount` 按明细行数重复。
**规划器必须识别出「一条路径同时经过了两个事实 dataset 的 measure」并拒绝**，
或者改用 §3.3 的分治聚合。

---

## 1. 总体架构

```
┌───────────────────────────────────────────────────────────┐
│  消费者                                                     │
│    BI 工具（JDBC / SQL）   Agent（MCP）   应用（REST）       │
└───────────────┬───────────────────┬───────────────────────┘
                │                   │
┌───────────────▼───────────────────▼───────────────────────┐
│  cairn-app-web    接口 / 权限 / 审计 / 缓存                  │
└───────────────────────────┬───────────────────────────────┘
                            │  MetricQuery
┌───────────────────────────▼───────────────────────────────┐
│  cairn-common-spec        编译器（纯库，无框架）                     │
│                                                           │
│   Ossie 文档 ──► 校验 ──► 语义图 ──► 查询 IR ──► 物理计划     │
│                                        │                  │
│                                        ▼                  │
│                                 方言 SQL 生成               │
└───────────────────────────┬───────────────────────────────┘
                            │ 语义图 + 约束
┌───────────────────────────▼───────────────────────────────┐
│  cairn-common-ontology    子类型闭包 / 约束求值 / 派生关系           │
└───────────────────────────────────────────────────────────┘
```

### 1.1 分层原则

`cairn-common-spec` **不依赖 Spring**。它是一个纯函数库：

```java
SemanticModel model = OssieLoader.load(Path.of("sales.ossie.yaml"));
QueryResult r = Cairn.compile(model, MetricQuery.of("revenue").groupBy("region"));
// r 是一个 sealed 的 CompileResult：Success(sql, plan) | Rejected(reason)
```

理由：编译逻辑是这个项目最需要被测试、被复用、被嵌进别的服务的部分。
与 Web 框架耦合会让它既难测又难移植。

### 1.2 为什么用 compile 返回结果而不是抛异常

`Rejected` 是**正常返回值**，不是异常。因为「拒绝」是一个合法的、需要被展示给用户的结果：

```java
sealed interface CompileResult permits Compiled, Rejected {
    record Compiled(String sql, QueryPlan plan, List<Diagnostic> notes) implements CompileResult {}
    record Rejected(RejectionReason reason, List<Diagnostic> details) implements CompileResult {}
}
```

`Monoid` 式的错误累积也比异常好：一次编译可能同时发现三个问题
（两个字段不存在、一个 fan trap），用户应该一次看到全部，而不是改一个重启一次。

---

## 2. 模型层：Apache Ossie

### 2.1 为什么用 Ossie 而不是自造

- **已经是标准**：Apache 孵化，Snowflake / dbt / AtScale / Databricks / ThoughtSpot /
  Lightdash / Starburst 共同维护
- **有机器可读 schema**：仓库自带 `ossie-schema.json`，Java 侧可以直接用 JSON Schema 校验
- **有转换器**：`apache/ossie-converters` 提供 MetricFlow / GoodData / Polaris / Salesforce
  的双向转换。意味着已有的 dbt 项目可以无痛迁入
- **四层全都有**：模型定义、关系查询接口、宽表查询接口、本体

自造格式的唯一好处是「完全贴合我的需求」，代价是「完全没人用」。

### 2.2 Java 侧如何消费 Ossie

Ossie 官方 SDK 是 Python（Pydantic v2）。Java 侧有两条路：

| 方案 | 做法 | 取舍 |
|---|---|---|
| **Jackson + JSON Schema 校验** ✅ | `ossie-schema.json` 做结构校验，Jackson 映射到自己的 record | 不引入运行时依赖 Python；schema 是标准的一部分，跟得上演进 |
| 调用 Python SDK | 起一个 Python sidecar 做校验 | 多一个运行时、多一种语言、部署复杂度翻倍 |

选前者。风险是「规范演进时 Java 侧要跟」，缓解办法是 CI 里跑 Ossie 官方的
`compliance/` 测试夹具 —— 那套夹具是规范的一部分，能通过就说明实现没跑偏。

### 2.3 内部模型

Ossie 文档是**交换格式**，不是内部表示。内部表示要为了「编译查询」而优化：
预建索引、算好基数、解析好表达式。

```
OssieDocument (Jackson 映射，1:1 对应 YAML)
      │  OssieLoader
      ▼
SemanticModel (不可变，构造时建索引，线程安全)
   ├── Map<String, Dataset>      按名字
   ├── Map<String, Metric>       指标，含 model-scoped 与 dataset-scoped
   ├── JoinGraph                 关系图 + 基数
   └── ExpressionIndex           字段表达式，含方言变体
```

`SemanticModel` 构造时做**全部静态校验**，之后只读：

- 关系两端的 dataset 存在
- `from_columns` / `to_columns` 长度一致（Ossie 规范要求）
- 指标表达式引用的字段存在（按 Ossie 的 name resolution 规则）
- 每个实体 dataset 有 `primary_key`（否则基数无法判定）

校验失败 → 构造失败。**不存在「加载成功但半残」的模型。**

---

## 3. 编译：从查询到 SQL

### 3.1 查询 IR

Ossie 定义了两个查询接口（relational / wide-table）。Cairn 采用 wide-table 形状的限制版：

```java
record MetricQuery(
    List<String> metrics,          // 指标名
    List<String> groupBy,          // 维度名（dataset.field 或模型级字段）
    List<Filter> filters,          // 筛选
    TimeGrain grain,               // 时间粒度：DAY/MONTH/QUARTER/YEAR
    TimeRange timeRange,           // 半开区间 [from, to)，字段必须是时间维度
    List<OrderBy> orderBy,         // 只允许按本次查询选中的指标/维度排序
    Integer limit
) {}
```

为什么限制版：Ossie 的 relational 接口允许任意 SQL 组合，那是给 BI 工具的通道，
不是给 agent 的。Agent 需要的恰恰是一个**受限但可证明正确**的接口。

### 3.2 编译管线

```
MetricQuery
   │ ① 解析：指标/维度 → (Dataset, Field)
   ▼
BoundQuery          每个引用都绑定到具体的 dataset + 字段表达式
   │ ② 分组：按 measure 所属 dataset 分组
   ▼
MeasureGroups       如果只有一组 → 单事实路径
   │                如果多组 → chasm 判定
   ▼
PhysicalPlan        单事实：一次 join + group by
   │                多事实：各自 CTE 预聚合 + 最后 join
   ▼
SqlDraft            方言无关的 SQL 结构（AST，不是字符串）
   │ ③ 方言渲染
   ▼
String sql
```

### 3.3 分治聚合（aggregate locality）

这是 Cairn 与普通「最短路径 join」的第二个区别。

**触发条件**：一个查询里出现来自多个 fact dataset 的 measure。

**做法**：

```sql
WITH m_a AS (
  SELECT region_key, SUM(amount) AS a
  FROM orders ... GROUP BY region_key
),
m_b AS (
  SELECT region_key, SUM(qty) AS b
  FROM order_items ... GROUP BY region_key
)
SELECT d.region, m_a.a, m_b.b
FROM dim_region d
LEFT JOIN m_a ON m_a.region_key = d.key
LEFT JOIN m_b ON m_b.region_key = d.key
```

每个 measure 在自己的粒度上聚合完，再 join。矩阵不会相遇，就不会相乘。

**边界**：如果某个 measure 和维度分属不同 fact 而**没有共享维度**，那是真的连不起来 ——
拒绝，而不是猜一条路径。

### 3.4 何时拒绝

拒绝分三类，每类都要给人能行动的说明：

| 原因 | 触发 | 给用户的话 |
|---|---|---|
| `UNKNOWN_REFERENCE` | 指标/维度名不存在 | 「模型里没有叫「毛利率」的指标。相近的有：毛利率_含税、毛利率_不含税」 |
| `AMBIGUOUS_FIELD` | 同一名字对应多个字段 | 「「区域」在多张表里都有定义：orders.region / customer.area。请用全名指定」 |
| `UNSAFE_FANOUT` | 必须走一对多 join 才能聚合 | 「按区域汇总订单金额与明细数量，需要把两张事实表连起来，那会让金额重复计算 3.2 倍。请分开查，或为这两张表配置共享的汇总粒度」 |
| `CONSTRAINT_VIOLATED` | 本体约束与筛选冲突 | 「本体声明 Amount > 0，但你筛选了 amount < 0」 |
| `GRAIN_MISMATCH` | 维度粒度比指标更细 | ⚠️ 警告而非拒绝：升到指标粒度，并在 `notes` 里说明 |

**`UNSAFE_FANOUT` 的检查是精确的，不是启发式的。**
做法：对每条 join 边记录基数（一对多/多对一/一对一）。规划时对路径做乘法：

```
路径基数 = ∏ 每条边的基数
```

如果路径基数是「放大」（任何一条边是一对多且方向朝着 measure 一侧），
且聚合发生在 join 之后 —— 拒绝。这个判定是纯算术，可以完整测试。

---

## 4. 本体层

### 4.1 Ossie 本体能做什么

Ossie 的 ontology 规范里有四件 Cairn 会用到的：

| 构造 | 含义 | Cairn 用途 |
|---|---|---|
| `extends` | 子类型 | 维度继承：筛选父类型自动含子类型 |
| `identify_by` | 标识关系 | 本版不解析（保留给未来） |
| `requires` | 约束表达式 | 本版**只读出**（`constraintsOf`），不做隐式下推 |
| `derived_by` | 派生（含递归） | 本版不解析字符串；层级改由关系上的声明表达 |

### 4.2 三个具体场景

**场景 A：维度继承（子类型闭包）**

```yaml
ontology:
  - concept: Dept
    type: EntityType
    relationships:
      - name: parent
        roles: [{concept: Dept}]
  - concept: TechDept
    type: EntityType
    extends: [Dept]
  - concept: RndDept
    type: EntityType
    extends: [TechDept]
```

用户筛选「技术体系」时，SQL 生成 `dept_id IN (SELECT id FROM depts WHERE type IN ('TechDept','RndDept'))`。
闭包在编译期算好，不是运行时递归查询。

**场景 B：约束前移**

```yaml
concept: Amount
type: ValueType
extends: [Decimal]
requires: ["Amount > 0"]
```

Cairn **不**把 `requires` 隐式拼进 WHERE：静默过滤会悄悄改变数字口径。
本版只通过 `Ontology.constraintsOf` 把约束读出来供调用方使用，
将来若要做也应是显式的「约束校验」步骤（ADR-0013）。

**场景 C：派生关系（递归）**

```yaml
- name: ancestor_of
  derived_by:
    - "Dept.parent(ancestor)"                 # 归纳基
    - "Dept.ancestor_of.parent(ancestor)"     # 递归
```

Cairn 本版的实现是**层级筛选**（`IN_SUBTREE` / `IN_ANCESTORS`）：层级声明在模型关系上，
支持递归的库展开为 `WITH RECURSIVE`，环由 `UNION` 去重自然终止（无深度上限）；
不支持递归的 Doris 在编译期明确拒绝，可改用预先物化的闭包表（ADR-0029/0030）。
`derived_by` 字符串本身不解析。

### 4.3 本体层与语义层的接口

本体不直接生成 SQL，它只回答两个问题：

```java
public interface ConceptClosure {
    /** 一个概念的传递闭包（含自身）。 */
    Set<String> closureOf(String concept);

    /** 概念/关系的约束表达式（只读暴露，不隐式下推）。 */
    default List<String> constraintsOf(String concept) { return List.of(); }
}
```

这样语义层在生成 SQL 时调用本体，本体不知道 SQL 的存在，两者可独立测试。

---

## 5. Agent 接入（MCP）

### 5.1 为什么 MCP 而不是只用 REST

MCP 已是 agent 接语义层的事实标准：

- dbt MCP server：`list_metrics` / `get_dimensions` / `query_metrics`
- Cube MCP server：`searchDataModel` / `runQuery`

用同一套工具名，agent 的 prompt 可以复用。

### 5.2 Cairn 的工具集

| 工具 | 作用 | 与 dbt 的差异 |
|---|---|---|
| `list_metrics` | 列出可用指标 | 多返回「指标所属事实表」与「可安全组合的维度」 |
| `describe_metric` | 单个指标的完整定义 | 返回口径、单位、约束、**已知的坑** |
| `get_dimensions` | 某指标可用的维度 | **只返回与该指标组合不会 fan-out 的维度** |
| `query_metrics` | 执行 | 失败时返回可行动的拒绝原因，结果带证据包 |
| `explain_rejection` | 解释上一次为什么拒绝 | 这是 Cairn 独有的工具 |
| `rejection_stats` | 最近 N 天拒绝按原因聚合 | 带 fixableBy、修复建议与受影响的 relationship |
| `lineage` | 指标从哪里来 | 读哪些物理表、dataset、字段 |
| `field_impact` | 改一个字段会影响谁 | 受影响指标 + 字段用在哪些关系 |
| `join_paths` | 两张表之间的 join 路径 | 每条路径是否放大行数与安全证明 |

`get_dimensions` 只返回安全维度，是 Cairn 在 agent 场景下最关键的一个设计：
**把不确定性挡在 agent 的决策之前。** agent 根本看不到会出错的组合。

### 5.3 拒绝原因要能被 agent 理解

```json
{
  "status": "rejected",
  "reason": "UNSAFE_FANOUT",
  "message": "按区域汇总订单金额与明细数量，需要把两张事实表连起来，会让金额重复计算。",
  "suggestion": "分开查询，或使用 metric 'order_amount_with_items_qty'（已配置为分治聚合）",
  "alternatives": [
    {"metrics": ["order_amount"], "groupBy": ["region"]},
    {"metrics": ["item_qty"], "groupBy": ["region"]}
  ]
}
```

`suggestion` 与 `alternatives` 让 agent 可以**自我修复**，而不是把错误抛给用户。

---

## 6. 服务层

### 6.1 接口

| 接口 | 协议 | 谁的入口 |
|---|---|---|
| REST | JSON over HTTP（`/compile`、`/query`、`/health`、`/models` + 配置台 `/api/v1/**`） | 应用 / agent（非 MCP） |
| 配置台 | Web（`/console/**`，与 REST 同端口） | 模型/本体/策略/数据源/治理管理员 |
| MCP | stdio（`cairn mcp`）或 Web 进程内置 HTTP/SSE（`/mcp`、`/sse` + `/mcp/message`，ADR-0040） | AI agent |
| CLI | `cairn load/lint/plan/serve/mcp` | 调试与 CI |

JDBC 是一个长期的集成面，第一版先用 REST + MCP，JDBC 排在后面。
默认模式（`cairn.iam.enabled=false`）服务本身不做认证，信任网关/反向代理注入的身份头；必须部署在可信网关之后。启用 iam-platform 集成（`CAIRN_IAM_ENABLED=true`，ADR-0038）后，改为 Bearer 不透明令牌内省 + 浏览器 OAuth2(PKCE) 会话，`X-Cairn-*` 头被忽略。

### 6.2 权限

权限必须在**编译之前**生效，不是查询之后过滤。

```java
record Principal(String userId, Set<String> roles, Map<String, String> attrs) {}

// 编译时传入 principal
CompileResult r = Cairn.compile(model, query, principal);
```

三类规则：

- **行级**：`principal.attrs.region` → 强制 `region = ?` 谓词
- **列级**：无权访问的列 → 编译期从 SELECT 中移除或替换为 `NULL`
- **对象级**：无权访问的 metric / dataset → 在 `UNKNOWN_REFERENCE` 之前先返回 `FORBIDDEN`

**列级脱敏在 SQL 里完成**（渲染成常量或 `NULL`），不是查回来再遮盖。
理由：数据根本不出库，审计上说得清。

### 6.3 审计

每次编译产生一条审计记录：查询 IR、渲染的 SQL、计划（哪些 dataset、哪些 join）、
拒绝原因、耗时。审计是**编译器输出的一部分**，不是后加的日志：

```java
record Compiled(String sql, QueryPlan plan, List<Diagnostic> notes) {}
record QueryPlan(List<DatasetAccess> datasets, List<JoinEdge> joins, boolean aggregateLocality) {}
```

---

## 7. 正确性如何被验证

这是决定项目成败的部分。**没有测试策略的「正确性优先」是口号。**

### 7.1 三层测试

**① 单元测试**：join 基数乘法、闭包计算、表达式解析。
覆盖目标是 `cairn-common-spec` 的行覆盖 80%+。

**② 差分测试（differential test）** —— 核心手段：
对每个测试模型，手写一份**正确的** SQL，让 Cairn 编译同一个查询，比较结果集。
TSBS / TPC-DS 的公开数据集可以直接用。

**③ 负向测试（Cairn 特有）**：
每个「应该拒绝」的场景都有一个用例，断言**确实拒绝了**。
包括：

- 两事实表跨查询
- 无共享维度的路径
- 歧义字段
- 约束冲突
- 递归超深

**这类测试比正向测试更重要** —— 它的存在保证了「拒绝」不会被后来的重构悄悄取消。

### 7.2 与 Ossie 兼容性测试

CI 里跑：

- 用 Ossie 官方的最小模型 / TPC-DS 示例 / 本体样例校验加载与编译
- 在真实 MySQL 8、PostgreSQL 17 上跑差分测试（`cairn-common-exec`），Doris 本地可选
- 检查差分测试没有被跳过，避免「绿着什么都没验」（ADR-0017）
- 覆盖率门禁按模块执行（`mvn verify`）

### 7.3 回归基线

给每个「曾出过静默错误」的场景留一个固定的输入 + 期望输出。
一旦哪天改动让它变成「返回数字」，CI 立刻红。

---

## 8. 分阶段实施

| 阶段 | 内容 | 状态 |
|---|---|---|
| **M0** | Ossie 加载 + 校验 + 语义图 | 已完成 |
| **M1** | 单事实编译 + 方言渲染（MySQL / PG / Doris） | 已完成 |
| **M2** | 基数感知 join + fan/chasm 判定 | 已完成 |
| **M3** | 分治聚合 | 已完成 |
| **M4** | 服务层（REST）+ 权限 + 审计 | 已完成 |
| **M5** | MCP server | 已完成（目前 9 个工具） |
| **M6** | 配置台、权限策略、数据源注册、审计查询、Docker | 已完成 |
| **M7** | 跨模型搜索、试查、服务端分页 | 已完成 |
| **M8** | 治理：健康度、通知、责任人、评论 | 已完成 |
| **M9** | 层级筛选：递归 CTE / 闭包表 | 已完成 |
| **M10** | 查询证据包 | 已完成 |
| **可选** | iam-platform 登录与权限集成 | 已完成（默认关闭） |
| **后续** | 拒绝统计、数据源热更新、多实例一致性（ADR-0039）、MCP HTTP/SSE 传输（ADR-0040）、排序与时间范围、`AGG()` 校验 | 已完成 |

当前状态与运行方式以 [README](../README.md) 为准。

---

## 9. 已知风险与未解问题

诚实列出，不掩盖：

| 风险 | 影响 | 应对 |
|---|---|---|
| Ossie 0.3.0 还是 draft，schema 会变 | 高 | 版本化适配层；只在 stable 字段上建依赖 |
| Java 侧没有官方 SDK | 中 | 按规范映射 + 校验，用 Ossie 示例与测试守住兼容边界 |
| 本体表达力有限 | 中 | 只做子类型闭包与层级筛选，明确说不支持什么 |
| 分治聚合的性能 | 中 | 多一个 CTE 扫描；后续做预聚合下推 |
| 开源自立项目需要社区 | 高 | 差异点必须足够尖锐（正确性 + 本体），否则淹没在已有项目里 |
| 拒绝率高会让用户不愿用 | 中 | 拒绝要带替代方案；`get_dimensions` 提前过滤掉坏组合 |

### 待决问题

1. **是否要自带一个 UI？** 已落地：配置台（`cairn-console` + `/api/v1/**`）与查询端点
   在同一个 Spring MVC 应用、同一个端口里；Ossie 文本仍可用任何编辑器 + Git 管理。
   配置台默认无认证（定位内网工具）；可选接入 iam-platform（ADR-0038），开启后走 IAM 登录与功能权限，默认关闭。
2. **预聚合要不要做？** Cube 靠这个做性能差异。Cairn 第一版不做，
   但 IR 要预留「物化」的位置
3. **多租户？** 第一版单租户。但 `Principal` 模型要留好扩展点
4. **指标版本管理？** MetricFlow 靠 Git 做版本。Cairn 是否要内置 versioning？
   倾向：跟随 Git，不自建

---

## 10. 设计经验的来源

Cairn 的设计吸收了语义层与数据平台实践中的若干教训，但不复用外部项目代码：

| 经验来源 | 学到的教训 | Cairn 如何体现 |
|---|---|---|
| 早期问数/语义项目 | DSL 作为权限检查点是对的；别名由语义层统一分配保证 SQL 可复现 | 保留这两个设计，写进 cairn-common-spec |
| 早期问数/语义项目 | 关系只记 join 类型、不记基数，最短路径 join 是 fan trap 温床 | **这是 Cairn 要修的头号问题** |
| 数据质量项目 | 指标点的时间戳是业务时间不是采集时间 | 影响 `TimeRange` 的语义定义 |
| 数据质量项目 | 「判定」与「观测」要分离 | 影响 `constraintsOf` 与数据质量的分界 |

Cairn 是独立的 Maven 工程，采用 Apache License 2.0，按自己的节奏发布。
