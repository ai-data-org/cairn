# 路线：从「能对数字负责」到「agent 用得对」

> 写于 2026-12-11，基于 [与 Datus-agent 的对比](datus-comparison.md)
> 当前状态见 [README](../README.md)「状态」：M0–M10 与 L1–L3 完成，9 个 MCP 工具（含 L3.3 `rejection_stats`），
> 另有 Web 进程内置的 MCP HTTP/SSE 传输（ADR-0040）。

## 先说清楚：往 agent 上做，不等于做成 agent 平台

这是本路线最重要的约束，先说结论：

| 做法 | 例子 | Cairn 该不该做 |
|---|---|---|
| **做 agent 的语义层** | 给 Claude / Cursor / 自研 agent 提供可靠的数据接口 | ✅ 这正是 Cairn |
| **做 agent 平台** | 自带 chat UI、上下文引擎、subagent 打包、BI 集成 | ❌ 那是 Datus |

旗子上的字不能变：**Cairn 是一把不会骗人的尺子，不是一个聪明的助手。**

所以下面的规划里，每一件都满足同一个标准：

> **「agent 拿到它之后，更不容易问出一个错问题」**
> 而不是「agent 能做的事更多了」。

后者是平台的路，前者是尺子的路。

---

## 四层能力，按依赖排序

```
L4  协作与制品          ← 将来（前提是有真实多用户）
    ↑
L3  推理与解释          ← 已完成
    ↑
L2  正确性前置          ← 已完成
    ↑
L1  基础语义接口        ← 已完成（M5）
```

**不要跳层。** L3 建立在 L2 之上：只有「安全集合」足够可用，
「为什么安全」才有意义。

---

## L1：基础语义接口 —— 已完成

现状（`cairn-app-mcp`，9 个工具）：

| 工具 | 作用 |
|---|---|
| `list_metrics` | 有哪些指标 |
| `describe_metric` | 单指标全貌 + 安全/不安全维度 |
| `get_dimensions` | **只返回能编译通过的维度**（逐个真编译） |
| `query_metrics` | 执行，拒绝时给可行动原因，结果带证据包 |
| `explain_rejection` | 解释上一次为什么被拒 |
| `rejection_stats` | 最近 N 天拒绝按原因聚合，指向模型该改哪里（L3.3） |
| `lineage` | 指标读了哪些物理表 / dataset / 字段 |
| `field_impact` | 改一个字段会影响哪些指标与关系 |
| `join_paths` | 两表之间的所有 join 路径及每步基数 |

**这一层的设计已经是对的**，不需要返工。它的核心价值在
`get_dimensions`：把不确定性挡在 agent 决策之前（ADR-0016）。

---

## L2：正确性前置 —— 已完成

目标：**在 agent 提问之前，就让它知道哪些问法会出错、为什么。**

### L2.1 维度元数据：`required` / `recommended`

**问题**：`get_dimensions` 现在只有「安全 / 不安全」两态。但安全维度里，
有些是「必须带」的（例如按时间聚合的指标需要时间轴），有些是「推荐」
的（例如按区域看更自然）。agent 看不出区别。

**做法**（借鉴 Dosi 的 `DimensionInfo`）：

```java
public record DimensionOption(
        String name, String field, String concept, boolean isTime,
        // 新增
        boolean required,        // 这个指标是否必须带它才能查
        String requiredReason,   // 为什么必须 —— 给 agent 读
        boolean recommended,     // 是否推荐用于分组
        List<String> timeGranularities  // 时间维度的可选粒度
) {}
```

**`required` 怎么判定？** 不能靠猜。两个来源：

1. **模型里声明**（新增一个扩展字段），优先
2. **试出来**：如果一个指标不带任何维度就查不了（比如它的表达式里有
   窗口函数依赖时间），那它的时间维度就是 `required`

第 2 条要真编译验证，与 `get_dimensions` 现有做法一致 —— **不写第二套规则**。

**验收**：`get_dimensions` 返回的每个 `required=true` 的维度，
去掉它之后编译必须失败。有测试钉住。

**状态：已完成。** `DimensionOption` 增加了 `required` / `requiredReason`（由规划器的真实判定得出，
不是另写一套规则），MCP `get_dimensions` 原样返回并给出 `requiredReason`。
`recommended` / `timeGranularities` 未加 —— 当前没有能让「推荐」成为真实判定的依据，不凭空造。

### L2.2 关系路径推理：`concept_paths` / `join_paths`

**问题**：Cairn 的本体能回答「这个概念有哪些子类型」，但答不了
「从 A 到 B 怎么走」。而 agent 最常困住的恰恰是后者。

**做法**（借鉴 Dosi 的 `concept_paths`，但**加上 Cairn 的判定**）：

```java
/** 两个 dataset 之间的所有简单路径，带每一步的基数与证明结论。 */
public record JoinPath(
        List<Step> steps,
        boolean provenSafe,          // 全部边都不放大
        List<String> riskNotes       // 会放大的边 + 为什么
) {}

public record Step(
        String from, String to, String relationship,
        String cardinality,          // 声明值（含 UNKNOWN）
        Role role                    // 这条边在查询里的角色
) {}
```

新工具 `explain_path(from, to)`：

```json
{
  "paths": [
    {"steps": ["order_items → orders (MANY_TO_ONE)", "orders → customers (MANY_TO_ONE)"],
     "provenSafe": true},
    {"steps": ["order_items → products (MANY_TO_ONE)"],
     "provenSafe": true}
  ],
  "note": "order_items 到 customers 有 1 条安全路径；到 products 有 1 条"
}
```

**为什么这个和 Cairn 相容**：路径判定本身就是证明问题。而 Dosi 的
`concept_paths` 只讲拓扑，不讲会不会放大 —— Cairn 加上后者，
是**在同一个能力上加了自己的差异**。

**验收**：对 retail 案例，`explain_path(order_items, customers)` 应报出
安全路径；人为把某条边设成 `UNKNOWN`，应报 `provenSafe=false` 并说明。

**状态：已完成。** 实现为 MCP 工具 `join_paths`（每步带基数，`provenSafe` 与 `riskNotes`）。
`concept_paths` 的名字没有采用 —— 工具按 dataset 到 dataset 的 join 路径工作，不涉及概念层。

### L2.3 拒绝的「可修复性」分级

**问题**：现在 `explain_rejection` 给 `recoverable: true/false`。但 agent
更需要知道**怎么修复**：

| 拒绝原因 | agent 能做什么 |
|---|---|
| `UNKNOWN_REFERENCE` | 换个名字（它自己能做） |
| `UNSAFE_FANOUT` | 分开查（它能做） |
| `MISSING_CARDINALITY` | **改模型**（它做不了，要告诉人） |
| `FORBIDDEN` | 申请权限（它做不了） |

**做法**：给每个 `RejectionReason` 加一个 `fixableBy` 字段：

```java
enum RejectionReason {
    UNKNOWN_REFERENCE(AGENT),      // agent 自己改
    UNSAFE_FANOUT(AGENT),
    MISSING_CARDINALITY(MODEL_AUTHOR),
    FORBIDDEN(ADMIN),
    ...
}
```

`explain_rejection` 返回它，agent 就不会在「需要改模型」的问题上反复重试。

**验收**：每个原因都有分类，且测试覆盖「分类与建议一致」
（说 `AGENT` 的，建议里必须有一条 agent 能直接执行的替代方案）。

**状态：已完成。** `RejectionReason` 带 `FixableBy`（AGENT / MODEL_AUTHOR / ADMIN）；
`query_metrics` 拒绝时、`explain_rejection`、`rejection_stats` 都返回 `fixableBy` 与 `nextStep`。

---

## L3：推理与解释 —— 已完成

目标：**让 agent 能向人解释「为什么这个数字可信」。**

这一层是 Cairn 真正的差异化。Datus 给的是「更多上下文」，Cairn 给的是
「**这个数字的证据**」。

### L3.1 血缘图：`lineage`

**为什么**：`query_metrics` 的响应里已有 `plan`（含 joins）。但那是
「这次查询用了什么」，不是「这个指标从哪来」。

**做法**：新工具 `lineage(metric 或 dataset)`，复用现有的
`SemanticModel` + `JoinGraph`：

```json
{
  "layers": [
    {"kind": "physical",  "items": ["cairn_retail.orders"]},
    {"kind": "dataset",   "items": ["orders"]},
    {"kind": "field",     "items": ["amount"]},
    {"kind": "metric",    "items": ["revenue"]}
  ],
  "edges": [
    {"from": "orders", "to": "cairn_retail.orders", "kind": "sourced_from"},
    {"from": "amount", "to": "orders", "kind": "belongs_to"},
    {"from": "revenue", "to": "amount", "kind": "aggregates"}
  ]
}
```

**关键**：Cairn 的血缘要能**反查** —— 「改了 orders.amount 会影响哪些指标」。
这是 Datus 的 `lineage_graph` 没有的方向（它给的是正向 DAG）。

这个能力和你已有的**发布影响面**（ADR-0011）是同一条线：

| 已有 | 加血缘后 |
|---|---|
| 发布模型 → 回放历史查询，看哪些会失败 | 改字段 → 直接影响哪些指标 |

**状态：已完成。** 实现为 MCP 工具 `lineage` 与 `field_impact`，控制台有单模型血缘页与跨模型血缘页
（ADR-0023 / ADR-0034）。

### L3.2 数字的证据包：`evidence`

**为什么**：`query_metrics` 现在返回 `sql` + `plan`。但人要判断
「这个数字可信吗」，需要看到**为什么这条 SQL 是对的**：

```json
{
  "value": 1620.00,
  "evidence": {
    "path": ["orders", "customers"],
    "cardinalityProof": ["orders → customers: MANY_TO_ONE（不放大）"],
    "aggregation": "订单粒度上 SUM(amount)，与 customers 的 join 不放大行数",
    "checks": ["无未声明基数", "无脱敏字段参与", "指标可加"]
  }
}
```

**这是 Cairn 独有的一层。** Datus 给 SQL 和结果；Cairn 给
「**为什么这个 SQL 的结果是对的**」。

**验收**：`evidence` 里的每条 `checks` 都能对应到编译期的一个真实判定，
不能是模板话术。有测试：人为制造一个不满足的条件，对应 check 必须消失
或变成 false。

**状态：已完成。** 但顺着它的「可信」思路去验另一条硬承诺时，
挖出了三个更基础的问题 —— 见 L3.4。

### L3.4 `get_dimensions` 的承诺验一遍

**为什么**：`get_dimensions` 对 agent 说的是「直接用返回的维度做 groupBy
**一定能编译通过**」。实现是**逐个**验的。承诺的是任意组合。

**做了什么**：在三份示例模型上把安全维度的两两 + 三三组合、四种时间粒度
全排了一遍（1416 个组合），逐个真编译。

**结果**：组合本身没事（规划器本来就整体判定）。但同一批探针挖出三处真失败，
都能生成数据库直接拒绝的 SQL 却当成编译成功：

| 问题 | 真库表现 |
|---|---|
| 别的表里的同名列也算「已分组」 | `ERROR 1055 ... 't1.d' is not in GROUP BY` |
| 窗口里写物理列名，按字段名匹配不到 | `ERROR 1140 ... only_full_group_by` |
| 按月/年汇总时窗口里的时间列没截断 | `ERROR 1055` |

三处都修了，见 [ADR-0032](decisions/0032-window-groupby-aliasing.md)。
`get_dimensions` 的承诺现在有测试守着（零售模型上全部组合真编译一遍）。

### L3.3 拒绝的「教学」价值

**为什么**：agent 反复被同一个原因拒绝时，说明**模型该改了**。

**做法**：审计记录里已有 `Outcome.REJECTED` + `reason`。做一个
`rejection_stats(days)` —— 按 reason 聚合：

```json
{
  "period": "7d",
  "byReason": [
    {"reason": "MISSING_CARDINALITY", "count": 42,
     "hint": "有 42 次查询因为缺基数被拒。这通常是模型配置问题，不是查询问题。",
     "affectedRelationships": ["items_to_orders"]}
  ]
}
```

这直接把「模型该改哪里」告诉人，**是把 Cairn 的拒绝变成生产力**。

**状态：已完成。** 实现为 `GET /api/v1/audit/rejection-stats?days=7`（审计页拒绝统计面板）与 MCP 工具
`rejection_stats`：按原因聚合，附带 `fixableBy`、`hint`、`suggestion`，并把模型体检发现对应到
`affectedRelationships`（如缺基数的那条 relationship）。

---

## L4：协作与制品 —— 将来

**前提**：出现真实的多用户协作场景后再做，避免为想象中的需求过度设计。

如果真到了那一步，优先级：

1. **指标契约**：给一个指标打「已审阅」标记，agent 只在已审阅的指标里选
2. **查询模板**：把 agent 成功查过的查询存成模板（Datus 的 `reference_sql`）
3. **按模型的本体绑定**：现在本体是全局单例（ADR-0020），
   多团队时应该按模型/业务域绑定 —— 这是 Datus 的做法，值得借鉴

---

## 排序理由

为什么是这个顺序：

1. **L2.1 → L2.2 → L2.3**：都改 `Toolbox`/`RejectionReason`，同一批文件，
   可以一次重构完
2. **L2 全部完成再做 L3**：L3 的 `evidence` 要引用 L2 的 `provenSafe`，
   反过来会返工
3. **L3.1 血缘先于 L3.2 证据包**：证据包里要展示路径，血缘提供了
   跨指标的反查能力
4. **L4 卡在「有真实用户」**：没有第二个用户，做协作功能是猜测

> L1–L3 已完成（2026-12-22）。L4 仍按原计划等真实多用户场景。

---

## 明确不做的

写下来，防止将来被「别人都有」诱惑：

| 不做 | 理由 |
|---|---|
| Chat UI / Web 对话 | agent 客户端已经有了。Cairn 做 UI 是重复劳动 |
| 上下文引擎 / 向量召回 | 那是 Datus 的护城河，且与 Cairn 的「证明」哲学无关 |
| BI 集成（图表、看板） | 消费方是 BI 工具和 agent，不是人类 |
| 工具数量扩张 | 5 个 → 10 个是能力，10 个 → 130 个是失控 |
| 递归派生关系 | ADR-0013 的理由仍然成立（三方言语义不一致） |

---

## 一个判断标准，写在这里供将来用

每当想加一个 agent 相关功能，问一句：

> **这个功能让 agent 更不容易问错，还是让它能问更多？**

- 前者：做。这是尺子的方向。
- 后者：先想清楚它是不是平台的活，再决定。

Datus 的 131 个工具里有 100 个属于后者。Cairn 要守住的，是前面那一小撮。
