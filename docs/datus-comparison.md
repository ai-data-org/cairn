# 与 Datus-agent 的对比：同一条赛道，两种正确性立场

> 调研日期：2026-12-11
> 对象：[Datus-ai/Datus-agent](https://github.com/Datus-ai/Datus-agent) v0.4.7
> 方式：浅克隆仓库，读源码与配置，未运行其服务

## 为什么看这个项目

它是**同一赛道里最接近现成对手的开源项目**：

- 同样用 **OSI/Ossie** 作为语义模型格式（`osi-core-0.3.0.dev0.spec.yaml`）
- 同样定位「语义层 + 本体 + Agent 接入」
- 2025-07 开源，到调研时 **1968 star / 295 fork / 1787 个 PR**
- Apache 2.0，Python 3.12+

规模：710 个 Python 源文件，784 个测试文件，131 个注册工具。

**这不是一个层级的项目** —— 它是十余人团队的产品，Cairn 是独立项目。
所以这份对比不看体量，只看**设计选择**：哪些是 Cairn 该学的，哪些是
Cairn 必须坚持不学的。

---

## 核心分歧：正确性交给「证明」还是交给「上下文」

这是两个产品最根本的差别，其余差异都由它派生。

### Datus 的做法：用上下文与采样推断

Datus README 的主线是「**每一次执行与修正都会沉淀为上下文，持续提升
后续输出的准确性**」。它的存储层有 14 个子目录：

```
datus/storage/
├── feedback/          用户反馈
├── reference_sql/     参考 SQL
├── kb_retrieval/      知识检索
├── subject_tree/      业务域树
├── vector/            向量召回
├── lineage/           血缘
├── metric/  semantic_model/  semantic_dataset/  schema_metadata/
└── ...
```

正确性来自「见得多」：更多参考 SQL、更多反馈、更多血缘。

### 关于 fan trap 的实际状况（一处需要澄清的事实）

初看容易得出「Datus 完全不处理基数」的结论，**这不准确**。实际情况更微妙：

1. **格式层面有字段**：OSI spec 的 `relationships` 有 `cardinality: string`。
   但规范写的是 **Optional**，且 **「omitted means ManyToOne」**。
   也就是说：**没写 = 多对一**。

2. **执行层面不据此拒绝**：Datus 有 `join_cardinality_hint`，但它是
   **从数据采样推断**的，不是从声明读出来的：

   ```python
   fanout_ratio = matched_rows / non_null_rows
   if fanout_ratio <= 1.01:
       profile["join_cardinality_hint"] = "many_to_one_or_one_to_one"
   elif ...:
       profile["join_cardinality_hint"] = "possible_one_to_many_or_non_unique_target"
   ```

   注意 `possible_` 这个前缀 —— **它提示，不拒绝**。

3. **代码库里没有 fan trap 的判定逻辑**（全仓 grep 无匹配）。

### Cairn 的做法：用证明

ADR-0003 已经把这件事说清楚了：

| | Ossie 规范 | Cairn |
|---|---|---|
| `cardinality` 缺失时 | 默认 `ManyToOne` | **记为 `UNKNOWN`** |
| `cardinality` 的性质 | 「信息性的」 | **规划的前提** |
| 证明不了时 | 照常执行 | **拒绝编译** |

**两种立场都自洽**，但后果不同：

- Datus：LLM 见过足够多的 SQL，大多数时候能写对；写错时用户看不出来
- Cairn：能证明的才给数字；证明不了的给一个可行动的拒绝

> **这不是谁更先进的问题，是产品选择。** Datus 要的是「聪明的助手」，
> Cairn 要的是「不会骗人的尺子」。前者的市场大得多，后者护城河更清楚。

---

## 逐块对比

### 1. 语义层

| 维度 | Cairn | Datus / Dosi |
|---|---|---|
| 模型格式 | Ossie | **OSI**（同一规范的不同实现） |
| 引擎实现 | 纯 Java，进程内 | **Rust 编译的 native**，Python binding |
| 代码规模 | 5 个模块 | `dosi/runtime.py` 单文件 79.6K |
| 查询入口 | `Cairn.compile` → SQL 或拒绝 | `query_metrics` / `compile_for_sql_execution` |
| 校验 | 编译即校验 | 独立的 `validate_semantic` API |

**同一点**：都用 Ossie/OSI。这印证了 ADR-0002 的格式选择是对的。

**它有而 Cairn 没有的**：

| 能力 | 说明 | Cairn 是否该做 |
|---|---|---|
| `lineage_graph` | 四层血缘 DAG（物理表 → dataset → 原子指标 → 派生指标），7 种边 | **值得做**，见下方规划 |
| `validate_semantic` | 独立校验，不进查询路径 | 已有 lint，可复用 |
| 指标源码编辑 | `authoring.py` 原生校验的 OSI YAML 编辑 | Cairn 已用 `ConceptEditor` 的同类思路 |
| 分页/限制参数 | `list_metrics(limit, offset)` | 小改动 |

### 2. 本体层 —— 差距最大的一块

| 维度 | Cairn | Dosi |
|---|---|---|
| 绑定方式 | **全局单例**，最近发布的生效（ADR-0020） | **与模型文件配对**，一个模型一个本体 |
| 概念目录 | `conceptInfos()` | `describe()` 全集 / 单概念详情 |
| 概念间路径 | **没有** | **`concept_paths(source, target)`** —— 所有命名路径 + 角色 + 等价关系 |
| 多本体路由 | 未定义 | `_first_answer` 按 catalog 顺序问，第一个认识的答 |
| 递归 | 明确不做（ADR-0013） | 通过引擎原生能力支持 |

**`concept_paths` 是真正的能力缺口。** Cairn 的本体只能回答
「这个概念的子类型有哪些」，它回答「**A 到 B 怎么走、经过哪些角色**」。

这在业务上对应真实问题：
- 「从订单汇总到区域，要经过哪些表？」
- 「这个指标和那个维度之间有几条路径，哪条安全？」

而它**与 Cairn 的正确性哲学是相容的** —— 路径判定本身就是要证明的东西，
不是推测。

另一个值得借鉴的是 `DimensionInfo` 的元数据粒度：

```python
required              # 这个指标是否必须带这个维度
recommended           # 是否推荐用于分组
time_axis_required    # 时间轴是否必须带粒度
time_granularities    # 可选粒度，从细到粗
is_primary_time       # 是否是规范时间维度
is_primary_key
```

Cairn 的 `get_dimensions` 现在只有「安全 / 不安全」两态。这些字段能让
agent 少走弯路，**且不改变拒绝逻辑** —— 只是让安全集合多一层信息。

### 3. Agent 接入

| 维度 | Cairn MCP | Datus |
|---|---|---|
| 工具数 | 9 | **131** |
| 传输 | stdio + HTTP/SSE（`/mcp`、`/sse`，ADR-0040） | REST / MCP / Web / **Slack、飞书** / VS Code |
| 上下文闭环 | **无** | 有（反馈、参考 SQL、血缘、向量召回、业务域树） |
| 打包机制 | 无 | **Subagent**（按业务域打包上下文+工具+规则）、**Skill**、**Plugin** |
| 权限 | 编译期注入 | `policy_runtime.py` 30K、`permission/`、`sql_guard.py` |

它的 131 个工具分几类：

```
semantic_tools.*        32 个（含 describe_concept / find_concept_paths /
                               validate_semantic / query_metrics / 指标增删改）
context_search_tools.*   5 个（search_metrics / search_semantic_objects /
                               list_subject_tree / get_reference_sql）
db_tools.*              19 个（DDL 校验、导入、迁移能力探测…）
bi_tools.*              20 个（图表、看板、数据集 CRUD）
artifact_tools.*         7 个（报告、看板、查询模板）
filesystem_tools.*       …（文件读写搜索）
bash_tools.*             …
```

**Cairn 不该追这个数量。** 它 131 个工具是因为它要做一个
「数据工程 Agent 平台」；Cairn 的价值是**被别的 agent 调用**，作它们
的语义层，不是自己当 agent。

---

## 结论

### 必须坚持不学的

**上下文引擎那一整套。** 784 个测试文件的一大半在测它。Cairn 学它
会失去焦点：从「能对数字负责的执行引擎」变成「又一个 agent 平台」，
而在那个赛道上 Datus 已经跑了 1787 个 PR。

**工具数量竞赛。** 参见上。

### 值得学的（见下方路线）

1. `concept_paths` —— 本体从「子类型展开」升级到「路径推理」
2. `DimensionInfo` 的 `required` / `recommended` —— 让安全维度更可操作
3. `lineage_graph` —— Cairn 已有审计与影响面，血缘是它们的延伸

### 一句判断

Datus README 通篇讲**准确性如何靠上下文提升**，没有一句讲「证明」。
它用 LLM 与采样兜底，Cairn 用编译期判定兜底。

这个差异不是营销话术，是两个产品的根本分野。**Cairn 要在文档和代码里
一直守住它** —— 只要守住，「证明」这个位置就没人跟它抢。
