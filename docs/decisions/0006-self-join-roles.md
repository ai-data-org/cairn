# ADR 0006：自关联用「关系角色」区分别名，而不是 dataset

- 状态：接受
- 日期：2026-12-05

## 背景

自关联（self-join）是最常见的一类关系：`Dept.parent`、`Employee.manager`、
`Item.bundle_parent`。Ossie 的 relationship 允许 `from == to`，
所以这类模型是合法的。

第一版直接拒绝了它（`Relationship` 的构造器抛异常），理由写在代码里：

> 自关联在 Ossie 里是合法的（例如 Dept.parent），但第一版不支持：
> 它需要按角色别名区分两侧，而这会牵动整个别名分配逻辑。

那个判断是对的。要支持它，必须解决一个根本问题：

**SQL 里同一张表要出现两次，必须用两个别名区分。而现有的别名分配是
「dataset 名 → t1/t2/…」的一对一映射 —— 一个 dataset 只能有一个别名。**

## 决策

**别名的键从「dataset」改成「(dataset, 角色)」，角色由关系名推导。**

具体规则：

| 场景 | 别名 |
|---|---|
| dataset 只出现一次 | `t1`（保持不变） |
| dataset 在自关联里出现两侧 | `t1`（起始侧）、`t2`（另一侧） |

角色不是新概念——它从**关系名**推导。一条自关联 `dept_parent`
在 SQL 里产生两个角色：`dept_parent.from` 与 `dept_parent.to`。

## 为什么不用「自动生成别名」的简单做法

最省事的做法是：只要 dataset 出现第二次，就分配新别名。

但那会失去可审计性。审计时看到 `t1 JOIN t2 ON t1.parent_id = t2.id`，
必须能回答「t2 是什么角色」。如果别名是纯递增序号，
这个问题只能靠翻 SQL 上下文猜。

用关系名推导角色，别名就有了语义：

```
t1 (dept_parent.from) JOIN t2 (dept_parent.to)
```

## 为什么角色不写进 Ossie 文档

Ossie 的 relationship 没有 `role` 字段（ontology 层有 `roles`，logical 层没有）。
我们**不扩展 Ossie 格式** —— 那会破坏互操作。

角色是**编译期的内部概念**，从关系名派生。这样：

- Ossie 文档保持标准格式，其他工具照常读
- Cairn 内部有足够信息生成正确的 SQL
- 关系名成为「角色名」的天然来源 —— 前提是模型作者给它起了有意义的名字

## 后果

### 好的

- 自关联终于可用，覆盖 `Dept.parent` / `Employee.manager` 这类常见建模
- 别名带语义，审计时看得懂
- Ossie 文档不需要任何扩展

### 不好的

- **别名分配逻辑要重写。** `AliasMap` 现在是 `Map<String, String>`，
  要变成 `Map<RoleRef, String>`。这牵动渲染器的每一处
- **关系名变得重要。** 如果模型作者把自关联命名为 `rel1`，
  角色名就是 `rel1.from` / `rel1.to` —— 能用，但审计时不友好。
  可以在 lint 里提示
- **规划器要能识别「同一个 dataset 需要出现两次」。**
  现在 `groups` 按 dataset 分组，自关联的两侧会合并成一组，
  丢失了「需要两次 join」的信息

### 缓解

1. `cairn lint` 增加一条：自关联的关系名如果过于笼统，给个提示
2. 规划阶段记录「这一步是自关联」，渲染时按角色分配别名
3. 差分测试必须覆盖「同一张表 join 两次，数字不翻倍」

## 被否决的替代方案

### 替代方案 A：给 dataset 加「实例」概念（dataset#1, dataset#2）

否决理由：那会把 `SemanticModel.datasets()` 的键变得不稳定，
而它被 `lookupField`、`QueryBinder`、`ModelLint` 到处用。
改一个键的语义，等于改所有地方。

### 替代方案 B：只支持「向上取一层」的简单自关联

否决理由：`Dept.parent` 一旦支持，用户马上会问「取两层呢」。
限制在固定层数会让这个功能看起来像个半成品，
而递归的支持成本主要在 SQL 生成（`WITH RECURSIVE`），不在别名。

第一版先做**单层自关联**（join 一次），递归留到 M3 ——
但那是因为递归查询的复杂度，不是因为别名。

### 替代方案 C：把自关联展开成两张虚拟 dataset

否决理由：那要求模型作者手写两份 dataset 定义，
等于把问题推给用户。而且两份定义之间的同步无法保证。
