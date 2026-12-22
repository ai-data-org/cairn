# ADR 0040：MCP 的 HTTP / SSE 传输（运维与工程接入）

- 状态：接受
- 日期：2026-12-22
- 相关：[ADR-0016](0016-mcp-layer.md)（MCP 工具层）、
  [ADR-0038](0038-iam-integration.md)（IAM 身份）、
  [ADR-0039](0039-multi-instance-consistency.md)（多实例运行态同步）

## 背景

ADR-0016 的 MCP server 只做了 **stdio**：`./bin/cairn mcp` 由本地宿主（Claude Desktop /
Claude Code）拉起一个子进程，读环境变量里的单通配业务库 `CAIRN_JDBC_URL`，不读配置台的
数据源注册表，不经过 IAM，也不复用配置台的热更新与拒绝统计。问题：

1. **运维/工程接入**：远程 agent、平台方编排的 agent 无法拉起本地进程；只能 stdio
   的 MCP 不能挂在网络边界后面，也不能按部署环境走网关。
2. **两套数据源与两套身份**：stdio 读 `CAIRN_JDBC_URL`，与配置台登记的数据源、
   权限策略、审计不是同一份现实。生产里 agent 查的数与配置台查的数可能不是同一套口径配置。
3. **审计**：stdio 的调用要么记到本地 stdout/stderr，要么根本不落 `cairn_audit`，
   运维看不到 agent 查了什么。

## 决策

在 Web 进程（`cairn-app-web`）里内建 MCP 端点，复用同一套 9 个工具与全部运行时对象；
stdio 保持原样不破坏本地开发。

### 端点与协议

| 传输 | 端点 | MCP 协议版本 | 客户端 |
|---|---|---|---|
| Streamable HTTP | `/mcp`（POST/GET/DELETE 单端点） | 2025-03-26 起 | Claude Code / SDK / 现代 agent |
| HTTP+SSE（旧版） | `/sse`（事件流）+ `/mcp/message`（消息 POST） | 2024-11-05 | 旧客户端 |
| stdio | 子进程 stdin/stdout | 全部 | Claude Desktop / 本地 |

由 MCP Java SDK 0.17.2 的 `HttpServletStreamableServerTransportProvider` 与
`HttpServletSseServerTransportProvider` 提供协议实现，Cairn 只提供 Servlet 注册与身份上下文。

### 模块布局

- `CairnTools`、`CairnMcpServer`、`CairnMcpJson` 及对应测试从 `cairn-app-mcp` 移到
  `cairn-app-web`（同包 `com.liusongbo.cairn.mcp`）。原因：HTTP 传输需要 Spring 的
  Servlet 注册、`CairnQueryService`、`ModelProvider`、`AuditSink`、IAM 上下文，而这些都在
  web 模块；`cairn-app-mcp` 反向依赖 web 会成环。
- `cairn-app-mcp` 只保留 stdio 启动入口 `Main` 与环境相关测试，通过依赖 web 传递拿到 SDK。
- `cairn-app-web` 直接引入 MCP SDK（`io.modelcontextprotocol.sdk:mcp` + `mcp-json-jackson3`）。

### 运行时快照：每次工具调用读取最新状态

`McpHttpSupport.tools()` 在**每次工具调用**时构造 `CairnTools`：

- 模型：`ModelProvider.current("default")` 的已发布版本（与 `/query` 一致；没有已发布
  版本时工具返回 `isError` 文本「模型「default」没有已发布的版本…」而不是让服务起不来）。
  这与其他 HTTP 端点都可以在不重启的情况下看到新发布版本。
- 数据源：`CairnQueryService.runner()` —— 数据源注册表热更新（ADR-0039）对 MCP 同样生效。
- 策略与本体：`CairnQueryService.policy()` / `ontology()` —— 多实例同步后的查询侧策略。
- 拒绝统计：`RejectionStatsService`。

### 身份

- **IAM 开启**：`CairnIamSupport.currentPrincipal()` 取已认证主体（Bearer opaque token
  内省而来，与 `/query` 相同）。`X-Cairn-*` 头被忽略，未认证由 Security 过滤器返回
  401 JSON（`unauthenticated`）。
- **IAM 关闭**：`CairnIamSupport.fromCairnHeaders(request)` 解析 `X-Cairn-*` 头，
  与 `/query`、`/compile` 相同；部署在可信网关/反代之后（ADR-0038 的既有前提）。
- 身份通过 `McpTransportContext`（`cairn.principal` 键）传入工具调用，`CairnMcpServer`
  的 `PrincipalResolver` 读取；兜底为 `Principal.anonymous()`。
- `CairnHttpMcpConfig` 复用 Spring Security 链：CSRF 忽略 `/mcp`、`/sse`、`/mcp/message`；
  `CairnSecurityJson.isApiRequest` 把这几个路径当作 API（未认证返回 401 JSON，不 302 到登录页）；
  `ClusterSyncFilter` 也覆盖这三个路径（与 `/query` 一致，请求前同步运行态）。
- **会话粘滞**：Streamable HTTP 的会话状态（`mcp-session-id` 对应的 SSE 流等）保存在单个进程
  内存里，多实例部署且开启了负载均衡时，同一会话的后续请求必须路由到同一实例（或客户端
  每次重新 initialize 走无状态调用）；本 ADR 不做跨实例会话共享。
- 数据范围门禁：`CairnTools.QueryGate` 调用 `CairnQueryService.checkGate`（IAM 数据范围），
  拒绝时审计记 `REJECTED / SCOPE_DENIED` 并返回拒绝结构。

### 审计

`CairnTools` 在每个工具的关键路径上通过 `AuditHook` 写 `AuditSink`：
`COMPILED` / `REJECTED`（含 `reason`）/ `EXECUTED`（含行数、是否截断、耗时）/
`FAILED`（含 `UNSUPPORTED` 等）。审计身份即上面的解析主体，与 `/query` 写入同一张
`cairn_audit` 表。stdio 模式保持原样（不接 `AuditSink`）。

### 配置

| 配置 | 默认 | 说明 |
|---|---|---|
| `cairn.mcp.enabled` / `CAIRN_MCP_ENABLED` | `true` | false 不注册任何 HTTP MCP 端点 |
| `cairn.mcp.sse-enabled` / `CAIRN_MCP_SSE_ENABLED` | `true` | 是否挂旧版 `/sse` + `/mcp/message` |
| `cairn.mcp.keep-alive-ms` / `CAIRN_MCP_KEEP_ALIVE_MS` | `0` | SSE 心跳间隔，0 关闭；SDK 的 keep-alive 对 Streamable HTTP 会话流支持不完整，默认关 |

### 不做的事

- 不做独立的 MCP 网关进程；MCP 挂在 Web 端口上，与 REST 共享认证、限流与部署边界。
- 不让 stdio MCP 读配置台数据源注册表/Web 统一库的写路径（stdio 仍直连其环境变量
  中的业务库），保持离线嵌入路径不变。
- 不引入新的身份协议（OAuth 资源服务器元数据/动态注册）；身份沿用 ADR-0038。

## 取舍

### 好的

- 远程 agent 一个 URL 接入；与 REST 共享同一份模型、策略、数据源、审计；
- IAM 开启即自动获得与 `/query` 一致的认证/拒绝语义，不存在「MCP 绕过认证」；
- 不改变 stdio 行为，已有客户端配置无需迁移；
- 多实例部署时 `ClusterSyncFilter` 同样覆盖 MCP 路径。

### 代价

- MCP SDK 依赖进入 web 模块，web 运行时会多加载几个 transitively 的库（MCP SDK/Jackson3）；
- IAM 关闭时 `/mcp` 仍信任 `X-Cairn-*` 头，需要与配置台同样的"可信网关之后"部署前提；
- 每次工具调用构造一次 `CairnTools`（对象本身轻量；模型/策略/数据源对象从运行时缓存取）；
- 流式 SSE 连接占用 Servlet 异步线程：优雅停机时会等待已打开的 SSE 连接关闭
  （Tomcat 默认优雅阶段 30 秒），生产停服请配合 `server.shutdown=immediate` 或等待连接结束。

## 被否决的替代方案

### A. 把 `cairn-app-mcp` 改成独立 Spring 服务

否决理由：又一份配置库/数据源注册/策略/审计/AuditSink 的启动与生命周期，部署与运维成本
翻倍；且身份、策略热更新、多实例同步需要重新实现一遍，容易漂移。

### B. 用 Spring AI 的 MCP Server Starter

否决理由：工具层已经是 MCP SDK 的 `SyncToolSpecification`，引入 Spring AI 需要改写工具
描述与调用方式；且 SDK 的传输实现（Streamable + 旧 SSE）已够用。只引入 MCP SDK 的
servlet transport，保持依赖面小。

### C. 只在前面放一个 stdio→HTTP 代理

否决理由：仍然存在「MCP 读不到配置台数据源/策略」的两套现实问题；代理进程还要自行处理
认证透传与审计，等价于把服务端问题挪到外部。
