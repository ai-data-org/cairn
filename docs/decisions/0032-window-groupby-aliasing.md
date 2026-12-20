# ADR 0032：窗口函数与 GROUP BY 的三处对不上

- 状态：接受
- 日期：2026-12-13
- 关联：[ADR-0001](0001-correctness-first.md)（拒绝是正常结果）、
  [ADR-0031](0031-evidence-pack.md)（证据包）、[ADR-0006](0006-self-join-roles.md)（自关联角色）

## 背景

`get_dimensions` 对 agent 的承诺是一句硬话：

> 这里不含会 fan-out、会泄露或被策略拒绝的维度 ——
> **直接用返回的维度做 groupBy 一定能编译通过。**

它的实现（`Toolbox.scanDimensions`）是**每个维度单独编译一次**。
承诺的是任意组合，验证的却是单个。这中间有个缝。

这一轮就是去量这个缝：在 `examples/retail`、`examples/tpcds`、`examples/minimal`
三份模型上，把所有安全维度的两两与三三组合、四种时间粒度全排了一遍
（1416 个组合），逐个真编译。

**组合本身没问题** —— 规划器对多维度是整体判定的，两个各自安全的维度
放在一起不会互相破坏。0 个组合失效。

但顺着这条线查下去，发现了另外三处真失败：都不是「组合」的问题，
而是**规划器与渲染器对「同一列」的理解不一致**。三处都能生成
数据库直接拒绝的 SQL，而 Cairn 当时把它当成编译成功返回。

## 决策

### 1. 窗口排序依据按 (dataset, 字段) 判定，不按裸名

`Planner.windowColumnProblem` 早先把所有维度字段的**裸名**也收进「已分组」集合。
于是别的表里恰好同名的列也算数：

```sql
-- 按 orders 的 d 排序的窗口，但 groupBy 里放的是 customers.d
GROUP BY t2.d
... OVER (ORDER BY t1.d ...)
```

真库实测（MySQL 8.4）：

```
ERROR 1055 (42000): Expression #1 of PARTITION BY or ORDER BY clause
of window '<unnamed window>' is not in GROUP BY clause and contains
nonaggregated column 'cairn_probe.t1.d' ... is incompatible with
sql_mode=only_full_group_by
```

后果不只是「编译过了」，而是 **`get_dimensions` 把 `customers.d` 标成
「安全」且「必须」** —— 那是这个工具最不该给出的东西。

修法：只认「指标所属 dataset 上、且不带角色」的维度。带角色的维度
落在另一个别名上（ADR-0006），同样解不了这个窗口。

### 2. 字段名与物理列名是两回事，两样都要认

`ExpressionInspector.windowOrderByColumns` 拿**字段名**去匹配表达式里的列引用，
而归一化后的 SQL 写的是字段的 `expression`（物理列名）。两者可以不同：

```yaml
- name: sold_at
  expression: {sql: sold_date}
metrics:
  - name: cum
    expression: {sql: SUM(SUM(amount)) OVER (ORDER BY sold_date ...)}
```

按 `sold_at` 一个都匹配不上，于是**裸查（不带任何维度）被判成能编译**。
真库实测 `ERROR 1140 ... incompatible with sql_mode=only_full_group_by`。

修法：把字段名与物理列名一起作为候选，匹配到物理列名后**映射回字段名**
再判定 —— 这样报错信息里指向的是 `orders.sold_at`（agent 能用的名字），
而不是物理列名。

### 3. 时间粒度也作用在窗口子句上

按月汇总时，维度渲染成 `DATE_FORMAT(d, '%Y-%m-01')` 并进 GROUP BY，
而窗口仍写着 `OVER (ORDER BY d)` —— 原始列既没分组也不是聚合值。
真库实测 `ERROR 1055`（同上）。

修法：`SqlRenderer.qualifyMetric` 在**别名替换之前**，把窗口子句里的时间列
套上同一个截断：

```sql
GROUP BY DATE_FORMAT(t1.d, '%Y-%m-01')
... OVER (ORDER BY DATE_FORMAT(t1.d, '%Y-%m-01') ...)
```

语义上也更对：按月的累计本来就该按月排序。聚合调用实参内部不动 ——
`SUM(DATE_FORMAT(x))` 和 `SUM(x)` 不是一回事。

顺序很关键：放在别名替换之后会生成 `t1.DATE_FORMAT(...)` 这种废 SQL
（把表别名当成了函数名）。测试里专门有一条断言守着它。

## 为什么这三处能同时存在

它们的共同形状是：**规划/渲染流水线里有两处各自理解「这一列是谁」，
而两处的理解没有共享同一个判据**。

- 规划器按裸名判断分组，渲染器按 `(dataset, 角色)` 分配别名
- 规划器按字段名找窗口列，渲染器按物理列名写 SQL
- 规划器只检查「有没有进 GROUP BY」，没检查「进的是不是同一个表达式」

这类洞不会在单测里暴露，因为单测通常用「字段名 == 列名、单表、按天」
这种最顺的模型。它们只在真库 + 稍微真实一点的模型上出现。

所以每条修复都配了一条**用真库错误码做注释**的回归测试，
模型也刻意写成会触发它的形状（跨表同名列、名≠列名、月度粒度）。

## 留下的边界

`get_dimensions` 承诺「任意组合都能编译」，现在的实现**仍然是逐个验证**。
这轮实测 1416 个组合没发现失效，但那是**测出来的**，不是**证明出来的**。

不把承诺改成「已实测常见组合」，是因为当前规划器确实是整体判定的
（`planSingle` / `planAggregateLocality` 都拿全量维度集合做一次路径判定），
组合不成立的情形需要新的判定维度引入。等真出现这种情形再说，
届时承诺与实现一起改。

已加进 `ToolboxTest` 的一条测试把这件事钉住：零售模型上，
每个指标的安全维度两两 + 三三组合都真编译一遍。
