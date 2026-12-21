# ADR 0025：权限策略是数据，不是代码

- 状态：接受
- 日期：2026-12-13
- 相关：[ADR-0007](0007-permissions-at-compile-time.md)（默认拒绝）、[ADR-0009](0009-audit-intent-not-results.md)（审计）

## 背景

ADR-0007 定下了「默认拒绝」：策略没说放行的，一律看不到。但那个 ADR
只定义了接口 `AccessPolicy`，实现留给接入方。实际结果是：

- 全仓库只有两个实现：`Policies.open()`（全放行）与 `Policies.denyAll()`（全拒）
- 生产环境要用，必须写 Java 类、重新打包、重新部署
- 于是「默认拒绝」在真实部署里变成了「谁都没配 → 所有人都被拒」

一个为了安全而全拒、却没有配置入口的系统，实际是一个没人能用的系统。

## 决策

**策略是一份声明式文档（YAML 或 JSON），存配置库，界面上可改、可试算、
保存后热生效。**

### 文档形状

```yaml
default: deny
rules:
  - name: 销售看 orders
    roles: [sales]
    dataset: orders
    effect: allow
    mask: [orders.amount]
  - name: 销售只看本区域客户
    roles: [sales]
    dataset: customers
    effect: allow
    rows:
      - field: customers.region
        operator: EQ
        value: $attr.region
```

- `roles` 空 = 所有人。最常见的规则是「这张表所有人都只能看本区域」，
  不该要求写一遍所有角色
- `$attr.xxx` 从 `Principal.attrs()` 取。**取不到就拒绝**，不是跳过条件 ——
  跳过等于放宽范围，而用户会以为过滤生效了
- 规则**按顺序匹配，第一条命中即生效**。不做「最具体优先」：
  那种规则在某些组合下会反直觉，而权限配错的代价不可逆

### 存储形态的演进（见 ADR-0037）

初版把规则存在 `cairn_access_policy.doc` 一份 YAML 里。规则变多后，改一条要重写整份
文档、并发冲突面大、也不便按规则检索。ADR-0037 把规则拆到 `cairn_policy_rule` 按行存，
运行时仍按顺序编译成同一个 `RuleBasedPolicy`；YAML 退化为导入/导出格式。上面关于
语义与诊断的约定不变。

### 为什么不做成表格化的权限矩阵

「角色 × 表 × 列」的矩阵在只有两三个角色时好用，一旦有行级条件就崩了：
同一张表、同一个角色，可见行取决于**指标的属性**与**调用方属性**。
矩阵表达不了这个，硬塞进去会变成一堆例外列。

文本形态还能复制、能进 Git、能 code review —— 而权限改动是最该被 review 的。

### 为什么必须带「试算」

策略写完，运维没法确认「华东销售到底能不能看 orders」—— 只能让销售真的
去查一次，看报不报错。那既慢又要打扰业务方。

试算端点（`POST /admin/policy/check`）让运维当场验证：填身份、填资源，
看命中哪条规则、行级条件解析成了什么、哪些列被脱敏。它不执行查询。

## 两个必须报出来的配置陷阱

这两个都是**静默越权**：策略看起来配了，实际没生效。靠试算也发现不了，
因为它们不改变单条规则的结果。

### 1. 被挡住的规则

```yaml
- name: 销售能看 orders
  roles: [sales]
  dataset: orders
  effect: allow          # ← 这条已经把 (sales, orders) 吃掉了
- name: 销售看不到金额
  roles: [sales]
  dataset: orders
  effect: allow
  mask: [amount]         # ← 永远轮不到，金额根本没被遮
```

配置台会算出「被前面规则完全挡住」的规则并报出来。判定保守：
同通道、角色是超集、资源范围覆盖才算，宁可漏报不误报 ——
误报会让人开始无视这个警告。

### 2. 行级条件的字段不属于那条规则的表

```yaml
- name: 销售只看本区域
  dataset: orders
  rows:
    - field: customers.region    # ← orders 里没有 region
      operator: EQ
      value: $attr.region
```

查询会在规划期报 `POLICY_MISCONFIGURED`，看起来像引擎坏了，其实是策略写错。
试算会直接指出「表 orders 里没有字段 region」。

## 按表放行也放行它的指标

规则写 `dataset: orders, effect: allow` 时，orders 上的 `revenue` 也可用。
否则会出现「表能查、表上的指标不能查」这种没人能解释的状态。

顺序是：先找按指标写的规则（更具体），没有再看它所属的表。
所以「表全开、但某个指标单独拒掉」仍然可表达。

## 库里的策略坏了怎么办

**回退到全拒**，不是回退到上次成功的那份。

理由：上次成功的那份可能已经不再反映意图（有人正在改），
而「用一份来路不明的旧策略放行」比「全拒」危险得多。全拒是可见的失败，
用户会来问；用旧策略是静默的错误授权。

界面在这种情况下会**返回原文**并显示解析错误 —— 运维要看着原文才能修，
只报错不返回原文等于让他去翻数据库。

## 后果

- 权限改动不需要重新部署
- 策略进得了 code review
- 试算让「配了但没生效」当场可见
- 代价：策略文档的解析要足够健壮（错误必须指到规则名与字段名），
  且每次保存都要先解析再写 —— 存进去的一定能用
