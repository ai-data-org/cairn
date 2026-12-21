# ADR 0037：权限策略规则拆表存储，YAML 作为导入/导出

- 状态：接受
- 日期：2026-12-17
- 相关：[ADR-0025](0025-policy-as-data.md)（权限策略是数据）、[ADR-0036](0036-mybatis-plus-persistence.md)（Mapper + Service）

## 背景

ADR-0025 把策略做成一份声明式 YAML 文档，存在 `cairn_access_policy` 单行表的 `doc` 列。
策略一多（几十上百条规则）后暴露三个问题：

1. 改一条规则要重写整份 YAML，并发编辑冲突面大（整份文档一个 `rev`）。
2. 没法按规则检索/统计；界面上的筛选、排序都只能在前端对全量解析结果做。
3. 写错一条规则会影响整份文档的解析；「被挡住的规则」这类诊断也只能整份算。

## 决策

**规则按行存 `cairn_policy_rule`，元数据留在 `cairn_access_policy`；运行时把规则行按
`position` 排序后编译成同一个 `RuleBasedPolicy`，YAML 退化为导入/导出（以及兼容旧接口）的交换格式。**

### 表结构

- `cairn_access_policy`（单行，id=1）：`fallback`（`deny`/`allow`）、`rev`、`updated_by`、
  `updated_at`，以及 `doc` 作为最近一次导出/导入的 YAML 快照（不参与运行时判定）。
- `cairn_policy_rule`：`id`、`position`、`name`、`roles_json`、`metric`、`dataset`、
  `effect`、`rows_json`、`mask_json`。

`roles/rows/mask` 存 JSON 文本而不拆子表：规则数量级小、按整条读写，拆表只会增加
连接与事务成本。`position` 用间隔 1000 的整数，重排时重写受影响行；姓名字段保持
可读，便于 SQL 排障。

### 接口

- 保留 `GET /api/v1/policy`（返回 `doc` 导出视图 + `parsed` + 带 id/position 的 `rules`）
  与 `PUT /api/v1/policy`（整份 YAML 导入/替换，仍然先校验再落库）。
- 新增单条规则 CRUD：
  - `GET /api/v1/policy/rules` 列表
  - `POST /api/v1/policy/rules` 新建（追加末尾）
  - `PUT /api/v1/policy/rules/{id}` 修改
  - `DELETE /api/v1/policy/rules/{id}?rev=&by=` 删除
  - `POST /api/v1/policy/rules/reorder` 按 `ids` 重排
- 所有写操作校验 `rev`，成功后 `rev+1` 并调用 `PolicyRuntime.applySaved` 热更新；
  同时刷新 `doc` 快照，保证导出视图与规则表一致。

### 迁移

老库只有 `cairn_access_policy.doc` 时，`PolicyStore.migrateLegacyDocIfNeeded` 在首次读取
/保存时解析 doc、把规则逐条写入 `cairn_policy_rule` 并补 `fallback`（幂等）。规则表非空后
以规则表为准；`doc` 列保留作快照，不再作为判定依据。若旧 doc 解析失败，保留原样并在
`GET /api/v1/policy` 返回 `parseError`，不静默覆盖。

### 语义不变

- 匹配仍然是「按 `position` 顺序、第一条命中生效」，默认拒绝，`roles` 空 = 所有人。
- 行级条件、脱敏列、`$attr` 引用、`shadowedRules` 诊断都从编译后的同一个
  `RuleBasedPolicy` 得出，不引入第二套判定逻辑。
- 角色权限矩阵（`GET /api/v1/policy/matrix`）只读地摊开 `canUseDataset` /
  `canUseMetric` 的结果，不改变存储与判定。

## 取舍

- 拆表后单条改动的冲突面从「整份文档」降到「单条规则 + 策略 rev」；仍然保留全局 rev
  乐观锁，因为规则顺序与角色集合是全 policy 级的。
- `GET /policy` 每次按规则表重新渲染 `doc`：导出视图永远是最新的，YAML 页编辑保存仍可
  整份替换。
- 规则行里存的 JSON 字段解析失败时会由 `PolicyStore.toRule` 抛出
  `PolicyFormatException`，读路径返回 `parseError` 而不是 500。

## 后果

- 规则可按 id 增删改，前端列表页能够直接上下移动、复制；YAML 用于批量导入/导出。
- 依赖 Mapper 的启动路径（web `Main`、MCP）改为 `CairnSeed.loadPolicy(metaMapper, ruleMapper)`。
- 测试与文档同步更新：`PolicyServiceTest`、`AdminApiTest`、`AdminRouteContractTest`。
