# ADR 0039：多实例部署的运行态一致性

- 状态：接受
- 日期：2026-12-21
- 相关：[ADR-0010](0010-web-config-store.md)（配置存库、模型版本不可变）、
  [ADR-0020](0020-active-ontology-selection.md)（生效本体 = 最近发布的）、
  [ADR-0035](0035-unified-cairn-database.md)（Cairn 统一库）、
  [ADR-0037](0037-policy-rules-table.md)（策略规则拆表）

## 背景

Cairn 支持多个实例共享同一个 Cairn 统一库（负载均衡 / 高可用）。
配置台（模型、本体、策略、数据源注册表）都写在库里，但运行态对象在进程内存里：

| 运行态 | 持有者 | 依赖的库内状态 |
|---|---|---|
| 业务数据源连接池、默认方言 | `DataSourceRuntime` | `cairn_datasource`（含软删除、密文、池参数） |
| 查询侧权限策略 | `PolicyRuntime` → `CairnQueryService` | `cairn_access_policy.rev` + `cairn_policy_rule` |
| 生效本体与概念校验开关 | `OntologyRuntime` → `CairnQueryService` | `cairn_ontology_version`（PUBLISHED、`published_at`） |
| 已发布模型 | `StoreBackedProvider` | `cairn_model` + `cairn_model_version`（PUBLISHED） |

单实例时，配置台保存后由本实例的监听器/Service 直接热更新（数据源热更新）。多实例时，
实例 A 上的保存不会通知实例 B：

1. **数据源**：实例 B 仍用旧连接池、旧方言，直到重启。
2. **策略**：实例 B 仍用旧策略。若管理员在 A 上收紧策略，B 可能继续放行（安全问题）。
3. **本体**：实例 B 仍用旧本体，概念列表/概念展开与配置台不一致。
4. **模型**：`StoreBackedProvider` 每次从库里读当前 PUBLISHED 版本，缓存键是
   `name@versionId`，发布新版本后自然取到新版本 —— 这一项本来就跨实例一致。

## 决策

**不引入额外的消息中间件/缓存（Redis 等）。以数据库为唯一真相来源，每个实例通过
「比较库内状态指纹/版本号 → 有变化才热替换」收敛，收敛触发点有两个：**

1. **后台定时轮询**：`cairn.cluster.sync-interval-ms`（默认 2000ms，`<=0` 关闭）。
2. **按请求同步**：`cairn.cluster.sync-on-request`（默认 `true`）。一个 Servlet Filter
   （`ClusterSyncFilter`）在 `/query`、`/compile`、`/models`、`/api/v1/*` 进入前调用
   `ClusterSync.syncOnRequest()`。

这样：
- 配置变更后的**下一个请求**在**任何实例**上都立即看到新状态（不依赖轮询间隔的运气）；
- 后台轮询覆盖没有请求进入的实例；
- 每次同步只读轻量元数据，无变化时不重建池、不重新解析模型、不打断连接。

### 各状态的比较键与替换语义

| 状态 | 比较键 | 有变化时 | 失败时 |
|---|---|---|---|
| 数据源注册表 | `DataSourceService.stateFingerprint()`：按 id 排序的全部行（含 `deleted_at`、密码密文摘要、池参数、rev…）的 SHA-256 | 重建连接池、原子交换 `SwappableDataSources`、关闭旧池、触发方言监听器 | 建池失败保留旧池并记 `lastError`/`reloadError` |
| 权限策略 | `cairn_access_policy.rev`（单行 id=1） | 重新编译 `PolicyStore.load`，`PolicyRuntime.applySaved` 语义替换；`--open` 时只换试算策略 | 内容解析失败 → 查询侧**全拒**（fail-closed）；读库瞬时失败 → 全拒并下次重试 |
| 生效本体 | 最近发布的本体版本键 `id@rev@publishedAt`（规则同 ADR-0020） | 解析文档并 `activatePublished`（同时开启概念校验） | 解析失败保持当前本体并记日志（只记一次该坏版本）；读库失败保持当前 |
| 已发布模型 | 无需同步 | `StoreBackedProvider` 每次查当前 PUBLISHED 版本，缓存键含 versionId | 同单实例 |

### Fail-closed 原则

策略同步的失败路径**绝不能保留旧的（可能更宽松的）策略**。只要发现 rev 变了
但新策略加载/解析失败，查询侧立即换成 `Policies.denyAll()` 并打 ERROR 日志；
管理员修好策略（rev 再变）或瞬时故障恢复后的下一次同步自动恢复正常。

### 不做的事

- **不做跨实例连接池共享**：每个实例各自持有业务库连接池（连接数按「实例数 × 池大小」估算）。
- **不做主动广播/HTTP 回调**：多实例之间不需要互相可达，只需要都能访问 Cairn 库。
- **不放宽安全边界**：IAM 数据范围包装（`policyDecorator`）、`queryGate` 与无需同步的
  `StoreBackedProvider` 不变；`PolicyRuntime.applySaved` 的装饰器重应用逻辑保持不变。
- **`--open` 的热语义不变**：`--open` 实例不把库里的策略应用到查询侧，但同步仍会更新
  试算策略（`checkPolicy`），控制台试算与库里一致。

### 可观测性

- 启动日志：`多实例运行态同步已启动：间隔 Nms`；
- 替换日志：`权限策略已同步到 rev=N（M 条规则）`、`生效本体已同步：vN（M 个概念）`、
  `数据源已热更新为注册表配置：[...]`；
- `GET /api/v1/cluster/status`（需要 `cairn.page.datasources` 权限码，IAM 关闭时开放）：
  返回 `syncCount`、`lastSyncAt`、`syncIntervalMs`、`syncOnRequest`、`lastError`。

## 取舍

### 好的

- 不需要部署 Redis / 消息队列，单实例部署也无需额外组件；
- 按请求同步保证强「下一个请求可见」，轮询兜底「无请求实例」；
- 库为唯一真相，重启天然收敛，不存在缓存不一致；
- 复用既有库内字段（rev、published_at、软删除），不新增同步表/序列表；
- 失败路径明确且 fail-closed。

### 代价

- 每个受保护路径的请求都会多一到几条轻量 SELECT（策略 rev、本体版本、数据源指纹）；
  单实例/低并发可忽略，极高并发可关闭 `cairn.cluster.sync-on-request` 仅靠轮询；
- 数据源指纹需要读取 `password_enc` 列（只在本进程内计算 SHA-256，不回显、不记日志）；
- 策略内容损坏时实例会 fail-closed 为全拒直到策略修复（这是刻意的安全取向）；
- 同步是最终一致的：`sync-on-request` 为 false 时延迟上限为 `sync-interval-ms`。

## 被否决的替代方案

### A. Redis pub/sub 或外部消息队列广播失效

否决理由：新增外部依赖与运维成本（Redis 已在 IAM 会话场景可选，但单实例/非 IAM 部署
不应被迫需要它）；广播还会丢消息（订阅者离线），仍需轮询兜底。数据库比较键已经把
「什么变了」表达清楚。

### B. 每次请求都从库里重新加载全部状态

否决理由：模型解析、策略编译、连接池重建都太重，且会让每个查询的延迟和库负载不可控。
比较键/指纹保证只读轻量元数据、有变化才做重活。

### C. 只有一个实例做配置台写入，其他实例只读

否决理由：Cairn 的控制台和查询端点在同一端口、同一应用里，无法在部署层面自然拆分；
且运维希望任意实例都可被负载均衡到，配置变更也不应依赖「必须打到某个实例」。

### D. 使用数据库触发器/事件表

否决理由：多一种库内机制，MySQL/PostgreSQL/H2 兼容性与迁移负担更大；现有 rev 列、
published_at 与软删除已经足够表达变化。
