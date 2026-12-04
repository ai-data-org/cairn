# ADR 0003：Ossie 的 cardinality 是「信息」,Cairn 把它当「前提」

- 状态：接受
- 日期：2026-12-05
- 修正：ADR-0002 曾断言「Ossie 的 relationships 里没有显式基数字段」。这是错的。
  Ossie 0.3.0 已有 `cardinality`（见 `core-spec/spec.md` §Relationships）。

## 背景

Ossie 规范里写得很清楚:

> `cardinality` describes the maximum number of matching rows on each side of a relationship.
> The default is `ManyToOne`. **Cardinality is informational** and does not imply
> referential integrity, join type, or filter propagation. Many-to-many cardinality is unsupported.

两件事需要注意:

1. **有默认值 `ManyToOne`。** 没写 = 多对一。
2. **规范明确说它是「信息性的」。** 也就是说,符合 Ossie 的实现可以忽略它,
   或者只在文档里展示,不据此改变查询行为。

## 决策

Cairn **接受 Ossie 的格式,但拒绝它的语义**:

| | Ossie 规范 | Cairn |
|---|---|---|
| 字段名 | `cardinality` | 同一个字段 |
| 取值 | `ManyToOne` / `OneToMany` / `OneToOne` | 同样三个 + 内部 `UNKNOWN` |
| 缺失时 | 默认 `ManyToOne` | **记为 `UNKNOWN`,不默认成 `ManyToOne`** |
| 作用 | informational | **正确性前提**:缺基数即拒绝编译 |

## 理由

### 1. 默认成 ManyToOne 是危险的

`ManyToOne` 恰好是「不会放大行数」的那个值 —— 也就是**对聚合最安全**的假设。
一个模型作者忘了写 cardinality,引擎就自动假设为安全,于是 fan trap 检测形同虚设。

这与 ADR-0001 直接冲突:**证明不了就不给数字**。而「没写」是一种典型的证明不了。

### 2. 「informational」意味着别的实现不保证正确性

规范说它不 imply referential integrity。这是合理的 —— Ossie 是**交换格式**,
它要能被 BI 工具、目录、血缘系统共同读取,这些消费者不做聚合规划。
但 Cairn 是**执行引擎**,聚合规划是它的本职。对它来说这个字段不是元数据,是输入。

### 3. 与 Ossie 的互操作不受影响

Cairn 读的是同一个 `cardinality` 字段,写出的文档也带这个字段。
差异只在**缺失时如何解释**:

- Ossie 消费者:缺失 → 当作 ManyToOne(它们的规范)
- Cairn:缺失 → 无法证明 → 拒绝编译,并提示「关系 X 缺 cardinality」

这不会让 Cairn 生成别的工具读不懂的文档。它只是**对自己更严格**。

## 后果

### 好的

- fan trap 检测真正生效:不能靠「作者忘了写」蒙混过关
- 拒绝信息能精确指向哪条关系缺字段 —— 这是一条可执行的修复指令
- 与 Ossie 生态的互操作完全保留

### 不好的

- **导入已有 Ossie 文档时会更常被拒。** 多数示例(包括官方 TPCDS)不写 cardinality
- 用户可能觉得「别的工具能跑,你的不行」

### 缓解

1. 提供 `cairn lint` 命令:扫描模型,列出所有缺 cardinality 的关系,
   **并给出基于主键的推测建议**(例如 `to_columns` 覆盖了 `to` 的 primary_key → 建议 `ManyToOne`)。
   建议只是建议,不自动写入 —— 写进去的责任在模型作者。
2. 错误信息里说明:这不是 Cairn 的 bug,而是这个模型在「能被证明正确」这件事上还缺信息。
3. 提供一个显式开关 `--assume-many-to-one`(默认关闭)。打开后按 Ossie 默认值处理,
   并在计划里标注「本查询的正确性依赖假设」。**默认不打开。**

## 被否决的替代方案

### 替代方案 A：跟随 Ossie 默认成 ManyToOne

否决理由：见上。最安全的默认值恰好是最危险的默认值。

### 替代方案 B：拒绝加载任何缺 cardinality 的文档

否决理由：太粗暴。一个 20 张表的模型缺了一条边的基数,不该让整个模型不可用 ——
应该只让**依赖那条边**的查询失败,其余照常。所以判定放在编译期,不是加载期。

### 替代方案 C：从主键自动推断基数

否决理由：推断会出错,而错了就是静默错误。可以**建议**,不能**采纳**。
`cairn lint` 做的事是后者。
