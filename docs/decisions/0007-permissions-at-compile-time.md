# ADR 0007：权限在编译期生效，拒绝是默认值

- 状态：接受
- 日期：2026-12-05

## 背景

服务层要回答一个语义层特有的问题：**权限在哪一层生效？**

三种可能：

1. **查询之后过滤**：查出来再删行/打码
2. **编译时注入**：把行级谓词拼进 WHERE，把敏感列渲染成 NULL
3. **拒绝编译**：没权限的查询根本不给 SQL

## 决策

**2 + 3。权限是编译的一部分，不是后处理。**

- 对象级（能不能用这个指标/这张表）→ **拒绝编译**，返回 `FORBIDDEN`
- 行级（能看哪些行）→ 注入 `WHERE` 谓词
- 列级（能不能看某列）→ 渲染成 `NULL` 或直接从 SELECT 移除

**默认拒绝。** 策略不表态的，视为没有权限。

## 理由

### 1. 查询后过滤，数据已经出库了

查出来再删行意味着：敏感数据经过了数据库连接、网络、JVM 堆内存。
审计上说不清「这行数据有没有被别的代码读到」。

编译期注入则相反：**数据根本不出现**。`WHERE region = ?` 是 SQL 的一部分，
数据库只返回该看的行。

这是 ADR-0001 的延伸 —— 不只「证明不了就不给数字」，
还有「没权限就不给数据」。

### 2. 对象级拒绝必须在编译期，因为要拦住的是「能不能查」

如果先编译出 SQL 再检查对象权限，那个 SQL 已经存在了，
它可能被日志、被异常信息、被监控系统看到。**存在即泄露。**

### 3. 默认拒绝，因为默认允许的代价不可逆

策略忘了一条规则，两种默认值的结果完全不同：

| 默认 | 后果 |
|---|---|
| 允许 | 某个员工看到了不该看的行。**没人知道发生了** |
| 拒绝 | 某个查询报错。**用户会来问，一次就能修** |

拒绝是**可见、可修复**的失败；放行是**不可见、不可逆**的失败。
这和 ADR-0001 的判断标准完全一致。

## 具体设计

### 三个类型

```java
record Principal(String userId, Set<String> roles, Map<String, String> attrs)

sealed interface RowScope {
    record Unrestricted() implements RowScope {}
    record Restricted(List<Filter> filters) implements RowScope {}
    record Denied() implements RowScope {}
}

sealed interface AccessPolicy {
    Verdict canUseMetric(Principal p, SemanticModel m, Metric metric);
    Verdict canUseDataset(Principal p, SemanticModel m, Dataset dataset);
    RowScope rowScope(Principal p, SemanticModel m, Dataset dataset);
    Set<String> maskedFields(Principal p, SemanticModel m, Dataset dataset);
}
```

`Verdict` 只有 `ALLOW` / `DENY`（不带理由 —— 理由会泄露资源是否存在，
见下节）。

### 拒绝不能泄露「存在性」

用户没有权限的指标，返回 `FORBIDDEN`；指标根本不存在，返回 `UNKNOWN_REFERENCE`。
**这两种响应必须看起来一样。**

否则攻击者可以用响应差异枚举出系统里有哪些指标。

具体做法：诊断消息统一成「无权访问或不存在」，`related` 字段留空
（正常的 `UNKNOWN_REFERENCE` 会附上相近名字 —— 那也是一种泄露，所以
有权限过滤的场景下不给建议）。

### 行级作用域与既有查询条件的关系

`RowScope.Restricted(filters)` 的谓词与用户自己的 `WHERE` 是 **AND** 关系。
用户不能通过构造查询绕过它 —— 因为它在编译期拼进去，用户看不到、也改不了。

### 脱敏列不能当分组维度

把敏感列替换成 `NULL` 之后如果还按它 `GROUP BY`，
所有行会塌成一组 —— 那等于告诉调用方「这批数据一共多少行」。
所以：**用脱敏列做维度 → 拒绝**，而不是静默塌成一行。

## 后果

### 好的

- 数据不出库，审计可追溯
- 拒绝与不存在不区分，无法枚举
- 默认拒绝，漏配的代价是可见的报错

### 不好的

- **策略实现成本高。** 每个接入方都要写一个 `AccessPolicy`
- **默认拒绝在开发时很烦。** 本地跑测试要先配策略
- 行级谓词注入需要知道「按哪个字段过滤」，而那个字段必须存在于模型里

### 缓解

1. 提供 `OpenPolicy`（全放行，仅用于测试与本地开发），命名上明确标出用途
2. 提供 `DenyAllPolicy` 作为默认 —— 忘了配就是全拒，不会误放
3. 行级谓词的字段绑定失败时给出明确诊断（「策略要求按 customers.region 过滤，
   但模型里没有这个字段」），指向配置问题

## 被否决的替代方案

### 替代方案 A：数据库原生行级安全（RLS）

否决理由：需要每个接入库都支持并配置 RLS，而 Cairn 要对接多种方言。
而且 RLS 的规则不在模型里，语义层看不到、无法审计。
（不排除将来作为优化路径 —— 但语义层的策略仍是权威来源。）

### 替代方案 B：查询后打码

否决理由：见 §1。数据已经出库，审计不可信。

### 替代方案 C：默认放行，靠显式配置收紧

否决理由：见 §3。漏配的后果不可见。
