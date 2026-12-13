# ADR 0029：递归派生 —— 只做「闭包筛选」，Doris 明确拒绝

- 状态：接受
- 日期：2026-12-13
- 取代：[ADR-0013](0013-ontology-scope.md) 中「`derived_by` 递归推迟」那一行的实施判断

## 背景

ADR-0013 把 `derived_by` 的递归展开推迟了，三条理由：三方言语义差异、
递归正确性验证成本高、它是锦上添花。推迟的同时说明「将来做的时候要先解决这三条」。

现在做 M7，第一件事是**把那三条理由拿去实测**，而不是照抄。实测结果如下。

### 实测记录（MySQL 8.4.8 / PostgreSQL 17 / Doris 2.1.7）

| 实验 | MySQL 8 | PG 17 | Doris 2.1.7 |
|---|---|---|---|
| `WITH RECURSIVE h(id) AS (... JOIN h ...)` | ✅ | ✅ | ❌ `Syntax error ... Encountered: IDENTIFIER` |
| 去掉 `RECURSIVE`，写成自引用 `WITH h AS (... JOIN h ...)` | ✅ | ✅ | ❌ `Unknown table 'h'` |
| 环（1→2→3→1）+ `UNION` 去重 + 只输出 id 列 | 自然终止 | 自然终止 | — |
| 环 + `UNION ALL` | 不终止，靠 `cte_max_recursion_depth` 报 3636 | 不终止 | — |
| 带深度计数列 `d` + `UNION` 去重 + 环 | **不终止**（每轮 `d` 都不同，去重失效） | 同样 | — |
| 深链 + `d < N` 截断 | **静默截断，无任何提示** | 同样 | — |
| 深链超 `cte_max_recursion_depth`（默认 1000） | 报错 3636 | 报错 | — |

三方言差异这条**今天依然成立**，而且比 ADR-0013 写的更硬：Doris 不是「支持得不一致」，
是**完全不支持**。

但第二条与第三条的理由被实验推翻了一半：

- **深度上限可以不要。** 只要递归项只输出 id 列且用 `UNION`（去重），
  环会自然终止 —— 不需要深度计数列。而带深度计数列的写法**反而**不会终止，
  也不想靠 `d < N` 截断，因为那会静默截断（实测：7 层的树配 `d < 3`，
  只返回 4 行，没有任何提示）。那正是 ADR-0013 点名要防的失败模式。
- **真正的深链**（超过库的递归上限）会让库**报错**。报错是诚实的失败，
  不是错的数字。所以「深度受限」的正确实现是**信任库的上限并让它报错**，
  不是自己在 SQL 里截断。

## 决策

### 1. 只做「按层级筛选」，不做「派生即关系」

Ossie 的 `derived_by` 语义很宽：它既能表达「这个实体的属性怎么算」
（`Delay == AVG[Flight.departure_delay ...]`），也能表达「这个子类型的人群怎么界定」
（`EXISTS (BusinessPartner.customer_nr)`），还能表达传递闭包。

这一版只做**第三种**的可用形态：用户筛选时能说「这棵树往下 / 往上」。

理由：前两种在 Cairn 里根本上不了台面。第一种是**指标的表达式** ——
Cairn 已经有 metric 了，用 `derived_by` 再表达一遍等于两个来源同一个数字，
而它们迟早会不一致。第二种是**人群界定**，它需要知道「这个实体的行在物理上怎么认」，
而那是 `identify_by` 的活，ADR-0013 明确不做。

所以 Cairn 不做 `derived_by` 字符串的解析。**层级从关系上声明**：

```yaml
relationships:
  - name: dept_parent
    from: depts            # 子节点
    to: depts              # 父节点（自关联）
    from_columns: [parent_id]
    to_columns: [dept_id]
    cardinality: ManyToOne
    nonportable_extensions:
      - vendor_name: cairn
        data: {hierarchy: Dept}
```

这与字段的概念归属用同一套扩展约定（`vendor_name: cairn` + `data`）。

### 2. 用两个新操作符，而不是给 `IN` 加语法

```
{"field": "costs.dept_id", "operator": "IN_SUBTREE",   "value": "d2", "hierarchyConcept": "Dept"}
{"field": "costs.dept_id", "operator": "IN_ANCESTORS", "value": "d5", "hierarchyConcept": "Dept"}
```

`IN_SUBTREE` 是「这个值以及它下面所有的」，`IN_ANCESTORS` 是「这个值以及它所有上级」。

**为什么是操作符而不是值的新写法**：两者生成的 SQL 形状完全不同
（后者是一段递归 CTE），而语义也不同（`IN ('d2')` 只匹配 d2 自己）。
把它们塞进同一个操作符、靠值的形状来区分，等于把语义藏进字符串 ——
客户端看不出自己拿到的是「一个值」还是「一棵树」。

**为什么起点与概念名分开给**：`value` 是起点，`hierarchyConcept` 是「哪棵树」。
只给起点的话，没人知道该展开哪一棵 —— 按名字猜会展开另一棵树，
而那返回的是**另一批实体的数据**。所以两个都要，缺一个就拒绝。

### 3. 方言：能力位 + 明确拒绝

`SqlDialect.supportsRecursiveCte()`：MySQL / PG 为真，Doris 为假。

Doris 上的层级筛选在**编译期**被拒绝为 `RECURSION_UNSUPPORTED`
（`fixableBy = ADMIN`，`recoverable = false`），而不是生成一段让库报语法错的 SQL。
用户要看到的是「这个库做不到，要么换库、要么把层级预先展开成一张表」，
不是 `errCode = 2, detailMessage = Syntax error`。

### 4. 锚点必须是节点的主键

递归展开拿「标识列」（关系的 `to_columns`）当**节点身份**。那一列不唯一时，
两个不同的节点在树里被并成一个 —— 展开出来的是**另一棵树**：

```
id  label  parent_label
a   x      NULL
b   x      NULL          ← 两个节点共用一个 label
c   y      x

层级边写成 parent_label → label 时，从 x 出发会连到 y，
但它其实是「c 的父是 x」，而 a 与 b 谁是谁分不出来。
```

这类错误不会让 SQL 失败，只会让数字错。所以两处都拦：

- **发布前体检**：`hierarchy_anchor`（阻断，权重 13）+ `hierarchy_anchor_unverified`
  （质量，权重 3 —— 没声明主键时只是没法核对，不构成断言）
- **查询编译时**：`HIERARCHY_ANCHOR` 拒绝，`fixableBy = MODEL_AUTHOR`

两处都要，因为有人会跳过体检直接发布，而一旦发出去，错的数字就没有任何地方会拦它。

### 5. 环终止靠 `UNION`，不靠深度上限

生成的递归项只输出节点标识列，用 `UNION`（去重）。环在第二轮就被去掉。

生成形状（子树方向）：

```sql
col IN (
  WITH RECURSIVE `cairn_tree_0`(`cairn_key`) AS (
    SELECT `cairn_n`.`dept_id` FROM `dw`.`dim_depts` `cairn_n`
    WHERE `cairn_n`.`dept_id` = ?
    UNION
    SELECT `cairn_c`.`dept_id` FROM `dw`.`dim_depts` `cairn_c`
    JOIN `cairn_tree_0` `cairn_t` ON `cairn_c`.`parent_id` = `cairn_t`.`cairn_key`
  )
  SELECT `cairn_key` FROM `cairn_tree_0`
)
```

祖先方向需要带两列（标识列 + 上轮的父指针），因为「往上走」要知道下一步从谁的父出发。

### 6. 锚点**包含种子自己**

「技术体系下面所有部门」按常理包含技术体系自己。不含的话，筛一个叶子节点
会返回空集 —— 而「这个部门下面没花钱」与「这个部门自己花了 10 元」是两个结论。

## 编译期拒绝的四种情况

| 情况 | 原因 | 谁修 |
|---|---|---|
| 方言不支持递归 | `RECURSION_UNSUPPORTED` | 运维：换库 / 预展开 |
| 概念上没有层级声明 | `HIERARCHY_UNBOUND` | 模型作者：在关系上补声明 |
| 标识列不是节点主键 | `HIERARCHY_ANCHOR` | 模型作者：把 `to_columns` 改成主键列 |
| 起点与标识列类型不符 | `HIERARCHY_UNBOUND` | 调用方：改起点值 |

四者都**不能降级**成「只匹配这一个值」：用户说的是「一整片」，只筛一个值
会得到一个偏小的、看起来正常的数字。

## 后果

### 好的

- 「张三属于哪些上层组织」「技术体系下面所有部门」这类问题能回答了
- 环、自环、深链的行为都有真库测试锁住（见 `HierarchyDifferentialTest`）
- Doris 的失败是**编译期一条可读的拒绝**，不是运行期一条库的语法错
- 不需要深度上限，于是没有「悄悄截断」这个失败模式

### 不好的

- Doris 上完全不可用（库的限制，不是我们的）
- 复合键的层级不支持（加载即拒）—— 那需要额外元数据说明「哪一列是键、哪一列是父指针」
- 每条层级筛选多一次递归 CTE 扫描。一个查询里有 k 条层级筛选就是 k 段递归
- 只支持单列父子边；`derived_by` 字符串本身仍然不解析

## 被否决的替代方案

### A. 解析 Ossie 的 `derived_by` 表达式

否决理由：`derived_by` 是一门小语言（`AVG[...]`、`EXISTS`、`GROUP BY`），
要正确解析它需要一整套求值器，而它表达的东西 Cairn 已经用 metric 与关系表达了。
做出来的会是**第二个真相来源**。

### B. 深度上限 + 计数列

否决理由：实测表明带深度计数列 + `UNION` 去重在环上**不会终止**（每轮 `d` 都不同），
必须靠 `d < N` 截断；而那会静默截断。ADR-0013 当初担心的失败模式会**恰好被这个方案引入**。

### C. Doris 上降级成「只筛一个值」

否决理由：这是把「做不到」伪装成「做到了」。用户拿到一个偏小的数字，
没有任何提示。宁可拒绝。

### D. 预先物化层级闭包表

这条没有否决，只是**这一版不做**：它需要额外的 DDL、刷新调度与一致性保证。
在 Doris 上是推荐的绕法，写在了拒绝文案里。

## 验收走查中发现的问题（2026-12-13）

每一项都是**在真库 + 真浏览器上点出来的**，不是推测：

| 问题 | 表现 | 修法 |
|---|---|---|
| 表单写回只能做一次 | 第二次点「写回编辑器」报「YAML 已被改过」，用户被锁死 | 守卫拿「表单基准文档」比，不再拿版本原文比；写回 / 改概念 / 保存后都更新基准 |
| 拒绝面板不说「谁来修」 | 用户对着同一个红色反复改查询，而 `HIERARCHY_UNBOUND` 根本改不出来 | HTTP 拒绝响应补 `fixableBy` / `recoverable` / `explain`；试查页显示「谁来修」一栏 |
| 窄屏页头横向溢出 | 375px 下整页 `scrollWidth` 到 488px，「操作人」输入框被撑成 351px | `.head-actions` 加 `flex-wrap`，操作人输入框 `flex: 0 1 200px` |
| 窄屏版本列表溢出 | 版本按钮把列表撑出 100px+，长用户名直接顶破 | `grid-template-columns: auto minmax(0, 1fr)` + `.version-by` 省略号（`title` 保全名） |
| 层级锚点没有任何检查 | 把 `to_columns` 改成非主键列，体检照样说「没问题」，查询照样能发出去 | 新增体检项 `hierarchy_anchor`（阻断）/ `hierarchy_anchor_unverified`（质量），以及编译期 `HIERARCHY_ANCHOR` 拒绝 |

最后一条是本轮**最重要的发现**。它说明了「有功能」与「有保证」的差别：
递归展开本身在五种场景下数字都对，但任何一个写错的模型都能让它
安静地算错另一棵树 —— 而这个项目存在的理由就是把这类错误变成拒绝。
