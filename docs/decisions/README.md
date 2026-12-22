# 架构决策记录（ADR）索引

每条 ADR 记录一个影响架构或契约的决定，包含背景、决策与后果。
状态为「被取代」的条目保留历史，阅读时请以引用它的新 ADR 为准。

| 编号 | 标题 | 状态 |
|---|---|---|
| [ADR-0001](0001-correctness-first.md) | ADR 0001：正确性优先于覆盖率 | 接受 |
| [ADR-0002](0002-ossie-as-model-format.md) | ADR 0002：采用 Apache Ossie 作为模型格式 | 接受 |
| [ADR-0003](0003-cardinality-as-precondition.md) | ADR 0003：Ossie 的 cardinality 是「信息」,Cairn 把它当「前提」 | 接受 |
| [ADR-0004](0004-planner-before-renderer.md) | ADR 0004：先做规划器，再做 SQL 渲染 | 接受 |
| [ADR-0005](0005-differential-testing-on-real-mysql.md) | ADR 0005：差分测试跑真库，不用 H2 冒充 | 接受 |
| [ADR-0006](0006-self-join-roles.md) | ADR 0006：自关联用「关系角色」区分别名，而不是 dataset | 接受 |
| [ADR-0007](0007-permissions-at-compile-time.md) | ADR 0007：权限在编译期生效，拒绝是默认值 | 接受 |
| [ADR-0008](0008-execute-compiled-only.md) | ADR 0008：/query 只执行编译产物，不执行任意 SQL | 接受 |
| [ADR-0009](0009-audit-intent-not-results.md) | ADR 0009：审计记录「问过什么」，不记录「看到了什么」 | 接受；审计分库部分被 [ADR-0035](0035-unified-cairn-database.md) 取代（审计表并入 Cairn 统一库，风险见该 ADR） |
| [ADR-0010](0010-web-config-store.md) | ADR 0010：配置存库，模型按版本不可变，编辑走「草稿 → 发布」 | 接受 |
| [ADR-0011](0011-release-impact-analysis.md) | ADR 0011：发布影响面 = 用历史查询回放新版本 | 接受 |
| [ADR-0012](0012-use-slf4j-logback.md) | ADR 0012：日志用 SLF4J + Logback，不用 System.err | 接受 |
| [ADR-0013](0013-ontology-scope.md) | ADR 0013：本体层先做「子类型闭包 + 约束」，递归派生推迟 | 接受 |
| [ADR-0014](0014-ontology-in-store.md) | ADR 0014：本体与模型同库存储，各自独立版本 | 接受 |
| [ADR-0015](0015-surgical-yaml-edit.md) | ADR 0015：概念归属用「外科手术式文本编辑」，不重新序列化 YAML | **部分被取代** —— 见 [ADR-0021](0021-form-and-yaml-dual-mode.md) |
| [ADR-0016](0016-mcp-layer.md) | ADR 0016：MCP 层的三个决定 | 接受 |
| [ADR-0017](0017-coverage-gate-and-ci.md) | ADR 0017：覆盖率门禁按模块设，CI 必须真跑差分测试 | 接受 |
| [ADR-0018](0018-concept-references.md) | ADR 0018：概念归属在发布时校验，引用计数用扫描而非存表 | 接受 |
| [ADR-0019](0019-ontology-publish-impact.md) | ADR 0019：本体发布只报告影响面，不拦截 | 接受 |
| [ADR-0020](0020-active-ontology-selection.md) | ADR 0020：多个本体并存时，生效的那个 = 最近发布的 | 接受 |
| [ADR-0021](0021-form-and-yaml-dual-mode.md) | ADR 0021：表单与 YAML 双模式编辑，取代 ADR-0015 的单向约束 | 接受 |
| [ADR-0022](0022-preview-metric-defaults.md) | ADR 0022：预览的指标输入默认填上，不让用户先猜 | 接受 |
| [ADR-0023](0023-lineage-in-console.md) | ADR 0023：血缘进 Web 配置台 —— 子图 + 列表 | 接受 |
| [ADR-0024](0024-cross-model-lineage.md) | ADR 0024：跨模型血缘 —— 三类连接，强弱分明 | 接受 |
| [ADR-0025](0025-policy-as-data.md) | ADR 0025：权限策略是数据，不是代码 | 接受 |
| [ADR-0026](0026-datasource-registry.md) | ADR 0026：数据源注册 —— 密码不落库 | 被 [ADR-0035](0035-unified-cairn-database.md) 部分取代（密码改为主密钥加密落库、连接池参数进表） |
| [ADR-0027](0027-scale-search-try-paging.md) | ADR 0027：M7 规模化的三件事 —— 搜索、试查、服务端分页 | 接受 |
| [ADR-0028](0028-governance-m8.md) | ADR 0028：M8 治理 —— 分数、通知、责任人、评论 | 接受 |
| [ADR-0029](0029-recursive-derivation.md) | ADR 0029：递归派生 —— 只做「闭包筛选」，Doris 明确拒绝 | 接受 |
| [ADR-0030](0030-closure-table.md) | ADR 0030：预先物化的层级闭包表 | 接受 |
| [ADR-0031](0031-evidence-pack.md) | ADR 0031：数字的证据包 —— 「凭什么对」要能核对 | 接受 |
| [ADR-0032](0032-window-groupby-aliasing.md) | ADR 0032：窗口函数与 GROUP BY 的三处对不上 | 接受 |
| [ADR-0033](0033-spring-boot-migration.md) | ADR-0033：迁到 Spring Boot，模块改三段式命名 | 接受 |
| [ADR-0034](0034-lineage-full-graph.md) | ADR 0034：血缘图画全模型，字段按数据集收起 | 接受 |
| [ADR-0035](0035-unified-cairn-database.md) | ADR 0035：Cairn 统一库 —— 配置、审计与业务数据源注册合库，密码加密落库 | 接受 |
| [ADR-0036](0036-mybatis-plus-persistence.md) | ADR 0036：持久化改用 MyBatis-Plus + Lombok（取代手写 JDBC Store） | 接受 |
| [ADR-0037](0037-policy-rules-table.md) | ADR 0037：权限策略规则拆表存储，YAML 作为导入/导出 | 接受 |
| [ADR-0038](0038-iam-integration.md) | ADR-0038：接入 iam-platform 用户/组织/角色/账号体系 | 已采纳（阶段 1–5 全部完成） |
| [ADR-0039](0039-multi-instance-consistency.md) | ADR-0039：多实例部署的运行态一致性 | 接受 |
| [ADR-0040](0040-mcp-http-transport.md) | ADR 0040：MCP 的 HTTP / SSE 传输（运维与工程接入） | 接受 |

## 新增 ADR

按编号递增创建 `docs/decisions/NNNN-short-title.md`，标题格式 `# ADR-NNNN：…`，
并在头部写明状态与日期；同时把新文件加入本索引。
