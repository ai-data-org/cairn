# ADR-0038：接入 iam-platform 用户/组织/角色/账号体系

- 状态：已采纳（阶段 1–5 全部完成）
- 日期：2026-12-18（2026-12-19 补齐阶段 5 文档、CI 与配置说明）
- 关联：[iam-platform](https://github.com/ai-data-org/iam-platform)（OAuth 2.1 不透明令牌 + `/iam/principal` 富内省）

## 背景

Cairn 此前不做认证：`CairnQueryController.principalFrom` 直接信任
`X-Cairn-User` / `X-Cairn-Roles` / `X-Cairn-Attr-*`，配置台 `/api/v1/**` 与 `/console/**`
无登录，`/api/v1/try` 连身份都由请求体自填。部署时只能依赖内网或反向代理认证，
且每个接入方还要各自维护一套账号与权限。

自建用户体系（登录页、密码、角色管理、组织树）没有差异化价值，且容易出错。
iam-platform 已提供统一的用户、组织（物化路径）、角色、功能权限与数据范围，
Cairn 只需作为接入方复用它的身份来源。

## 决策

### 1. 可关闭：`cairn.iam.enabled=false`（默认）

- 默认关闭时 `CairnSecurityConfig` 提供一条 `anyRequest().permitAll()` 的 SecurityFilterChain，
  行为与旧版完全一致（`X-Cairn-*` 头模式、无登录配置台），现有 639 个 web 测试与
  离线嵌入/MCP 不受影响。
- 同时通过 `spring.autoconfigure.exclude` 排除默认安全/Redis/OAuth2 自动配置，
  避免生成默认内存用户或尝试连接 Redis。
- 部署在 IAM 之外时仍需内网/反向代理认证（启动日志 WARN 提醒）。开启 IAM 后不再打该 WARN，
  改为「IAM 认证已启用：…」。

### 2. 开启后的两条认证路径（同一套权限视图）

- **浏览器 BFF**：`oauth2Login` 授权码 + PKCE（`client_secret_basic` +
  `authorization_code` + S256），四个端点全部写字面量（`/oauth2/authorize`、
  `/oauth2/token`、`/iam/principal`），不用 `issuer-uri` discovery，IAM 未启动时
  Cairn 仍可启动。令牌只留服务端；浏览器只有会话 Cookie `CAIRN_SESSION`
  （`HttpOnly`、`SameSite=Lax`、`Path=/`，30 分钟空闲过期）。
- **脚本/服务**：`Authorization: Bearer <opaque token>` 经 `IamIntrospector` 内省
  `/iam/principal`（Redis 缓存 30 秒，key 用令牌 SHA-256）。
- 两条路径都把 IAM `roles`/`permissions`/`scope` 映射为
  `ROLE_*`/`PERM_*`/`SCOPE_*` authorities（`IamAuthorities`），并从同一份
  attributes 构造 Cairn `Principal`（`IamPrincipalMapper`），避免「同一用户不同接口权限不同」。

### 3. 身份映射（`IamPrincipalMapper`）

| Cairn `Principal` | IAM 字段 |
|---|---|
| `userId` | `username`（审计记录用；真实、稳定） |
| `roles` | `roles` |
| `attrs.org_id` / `org_code` / `org_path` / `org_code_path` | 同名 |
| `attrs.org_paths` / `org_code_paths` | 多组织路径先按英文逗号拼接（阶段 4 规范化） |
| `attrs.display_name` / `tenant` | `displayName` / `tenant` |

- `cairn.iam.enabled=true` 时 `CairnQueryController` 与 `CatalogService.tryQuery`
  **完全忽略** `X-Cairn-*` 头与请求体里的 `user/roles/attrs`，只认已认证主体；
  未认证/无主体映射为 `Principal.anonymous()`（无角色无属性，策略 fail-closed）。
- IAM 不可用（`introspection_unavailable`）映射为 HTTP 503 `iam_unavailable`；
  无效令牌为 401 `unauthenticated`；绝不透传为 200。

### 4. 会话存储

- 显式 `@EnableRedisHttpSession`（`redisNamespace = "cairn:session"`，30 分钟），
  因为 Boot 4 把 Spring Session 自动配置拆成独立模块，仅 classpath 有
  `spring-session-data-redis` 不会让会话落 Redis。
- 提供 `ConfigureRedisAction.NO_OP`，避免托管 Redis 禁用 `CONFIG` 命令时启动失败。
- `cairn.iam.session-store=memory` 用 `MapSessionRepository`（测试/单机无 Redis）；
  默认 `redis`。
- 登出：`POST /bff/logout`（带 CSRF）→ 204，清会话并删除 `CAIRN_SESSION`/`XSRF-TOKEN`。
  登录成功后回跳 `/bff/login?returnTo=/console/...` 记下的站内深链接
  （`CairnIamSupport.safeReturnTo` 只接受 `/console/...`）；退出时 `IamLogoutRelay`
  若请求携带 `IAM_SESSION`+`IAM-XSRF-TOKEN`（Cairn 与 IAM 同主机反代时）会代转
  `POST /iam/auth/logout` 清 IAM SSO 会话，否则只清本地会话并打 INFO。

### 5. CSRF 与错误分流

- Cookie 会话路径启用 CSRF：`CookieCsrfTokenRepository.withHttpOnlyFalse()`
  （Cookie `XSRF-TOKEN`、头 `X-XSRF-TOKEN`、`Path=/`），`CsrfTokenRequestAttributeHandler`
  关闭 Xor 使前端拿到的 token 与后端校验一致；一个 `OncePerRequestFilter` 在首个 GET
  时触发 Cookie 下发。
- Bearer 调用自动豁免 CSRF（`OAuth2ResourceServerConfigurer` 内建）并显式忽略
  `/compile`、`/query`。
- 错误分流（`CairnSecurityJson`）：API/XHR 路径（`/api/**`、`/bff/me`、`/compile`、
  `/query`、`/models`、`Accept: application/json`）返回 JSON 封套；页面导航才 302 到
  `/bff/login`。CSRF 失败 → 403 `csrf`；无权限 → 403 `forbidden`。

### 6. 配置项（全部可由环境变量注入，不提交密钥）

`cairn.iam.enabled`（`CAIRN_IAM_ENABLED`）、`base-url`（`IAM_BASE_URL`）、
`app-code`（`CAIRN_IAM_APP_CODE=cairn`）、
`service-client-id/secret`（`IAM_RESOURCE_ID/ IAM_RESOURCE_SECRET`）、
`web-client-id/secret`（`IAM_BFF_ID / IAM_BFF_SECRET`）、`redirect-uri`
（`IAM_BFF_REDIRECT_URI`）、`introspect-cache-seconds`、`session-store`；
Redis 用 `spring.data.redis.*`（`REDIS_HOST/REDIS_PORT/REDIS_PASSWORD`）。

### 7. 功能权限（阶段 3）

- **权限清单 `CairnPermissions`（后端）+ `cairn-console/src/permissions.ts`（前端）**
  - 8 个页面码 `cairn.page.*`（models / ontologies / lineage / try / policy / audit /
    governance / datasources），与 `App.vue` 的 `NAV_GROUPS` 一一对应；
  - 9 个操作码 `cairn.action.*`：
    - `model.edit` / `model.delete`、`ontology.edit` / `ontology.delete`
    - `policy.edit`（sensitive：策略决定谁能查什么）
    - `governance.edit`、`health.run`
    - `datasource.manage`、`datasource.test`（sensitive：会真实探测业务库）
  - 两个分组模块节点 `cairn.semantic`、`cairn.governance`（不可勾选）；
  - `CairnPermissionCatalogTest` 扫描 `@PreAuthorize` 与前端 `permissions.ts`，
    保证「代码里用的有登记、清单里的都被用、前后端一致」。
- **启动上报 `CairnPermissionReporter`（`ApplicationRunner`）**
  - `cairn.iam.enabled=true` 且配了 `IAM_RESOURCE_ID/IAM_RESOURCE_SECRET` 时创建
    `IamPermissionReporter`（scope `iam.permission.report`，2s/5s 超时），把清单与
    导航（路径带 `/console/` 前缀）POST 到 `/iam/permissions/cairn/report`；
  - 新码进 IAM「权限审核」待审核，管理员通过后才能分配给角色；
  - 失败只打 WARN，**绝不拦启动**；缺少密钥时只打 INFO 跳过。
- **接口拦截 `@PreAuthorize("@perm.has('cairn.…')")` + `PermissionChecker`（bean 名 `perm`）**
  - `@EnableMethodSecurity` 只加在 `CairnIamConfig`（`iam.enabled=true`）上：IAM 关闭时
    方法级注解完全惰性，行为与旧版一致；
  - `PermissionChecker.has(code)` 读内省注入的 `PERM_*` authority（与 `/iam/principal`
    同源），另外两条放行规则与 IAM 侧一致：`ROLE_super_admin` 角色、`PERM_cairn.*`
    通配（只覆盖 `cairn.` 前缀）；未认证/无权限一律拒绝（fail-closed）；
  - 被多个页面共用的读接口（`/models`、`/models/{name}/versions`、`/versions/{id}` 的
    structure/lint/preview 等）用 `@perm.hasAny(...)` 接受任一相关页面码，避免
    「导航有入口、点进去 403」；
  - `/compile`、`/query`、`/health`、`/models` 与 `/api/v1/meta` **不要求功能权限**：
    查询是否放行由数据策略与 IAM 角色决定；`/api/v1/try` 要求 `cairn.page.try`；
  - 方法级拒绝的 `AccessDeniedException`（`AuthorizationDeniedException` 的父类）在
    `GlobalExceptionHandler` 中映射为 **403 `{code:"forbidden", message:"没有权限执行此操作"}`**，
    而不是落到兜底变成 500。
- **控制台**
  - `useSession.can(code)` / `canAny()`：IAM 关闭恒为 true；IAM 开启与后端同一判据
    （`permissions`、`super_admin` 角色、`cairn.*` 通配），身份未就绪时 false；
  - `App.vue` 左侧导航按页面码过滤；`router.ts` 给路由加 `meta.permission`，
    无页面权限的深链接回落到第一个有权限的页面；
  - 按钮显隐：模型/本体（新建、新草稿、保存、发布、删除、概念归属只读）、
    权限策略（新增/编辑/排序/YAML，只读用户仍可「查看」）、数据源（登记/编辑/删除/试连）、
    治理（立即体检、责任人编辑/删除/指派、发表评论）。
- **本地使用**：新环境启动后到 IAM 管理台「权限审核」通过 `cairn.*` 权限码，再在
  角色配置里给角色勾选；`super_admin` 角色自动拥有全部已审核权限（无需逐条勾选）。

### 8. 策略编辑器识别 IAM 目录 + 数据范围对齐（阶段 4）

- **目录端点**（`IamDirectoryController`）：
  - `GET /api/v1/iam/roles` → `IamRoleDirectoryClient.roles()`，60 秒进程内缓存
    （`IamDirectoryService`）；`GET /api/v1/iam/users?keyword=&limit=` →
    `IamUserDirectoryClient.users(...)`（limit 夹到 1–50，不缓存）；
  - 需要 `cairn.action.policy.edit` 权限（用户列表等于账号枚举接口，只给能配策略的人）；
  - IAM 未启用或缺少 `IAM_RESOURCE_ID/IAM_RESOURCE_SECRET` → 200 `{enabled:false, roles/users:[]}`，
    前端回退为纯文本输入；IAM 失败 → **503 `iam_unavailable`**（不返回空列表冒充「没有角色」）。
- **控制台选择器**：
  - `RolePicker.vue`（可搜索下拉 + 已选标签）用于 `PolicyEditView` 的角色字段；
  - `UserPicker.vue`（带关键词搜索）用于 `GovernanceView` 的责任人 / 备用责任人；
  - `PolicyMatrix.vue` 列头按 IAM 目录补显示名（`角色码 · 显示名`，拿不到就只显示角色码）；
  - 所有选择器在 IAM 关闭 / 无权限 / 目录故障时都回退为原来的纯文本输入，编辑器不会因目录挂掉而不可用。
- **数据范围对齐（多值属性 + 前缀匹配）**：
  - `Filter.Operator.STARTS_WITH`：SQL 渲染为 `col LIKE ? ESCAPE '!'`，值里的 `%`/`_`/`!` 先转义再
    绑定参数（为什么不转义：`/HQ/50%_区/` 会误配 `/HQ/50XY区/`）；多值渲染成带括号的 `OR`；
    `ESCAPE '!'` 而非反斜杠，因为反斜杠字面量在 MySQL / PostgreSQL 写法不一致；
  - `RuleBasedPolicy.RowFilter.resolve`：`IN`/`NOT_IN` 遇到 `$attr.xxx` 按英文逗号拆成
    `Filter.Value.List`（单值也是 1 元素列表；属性缺失/空串/拆完为空 → 返回 null → 整表
    `RowScope.Denied`，fail-closed）；`STARTS_WITH` + `$attr.xxx` 单值→文本、多值→文本列表；
    属性值一律按文本比较（不做数字转换）；字面量 `IN` 同样按逗号拆；
  - `PolicyLoader` / `PolicyService` / `PolicyStore` 通过 `Filter.Operator.valueOf` 自动接受
    `starts_with`（大小写不敏感），错误提示补上 `STARTS_WITH`；MCP 工具描述同步。
  - 策略 YAML 示例（IAM 组织编码路径多值）：`field: orders.org_code_path, operator: STARTS_WITH,
    value: $attr.org_code_paths`（IAM `IamPrincipalMapper` 已把 `orgCodePaths`/`orgPaths`
    以逗号拼接写入 `Principal.attrs`）。
- **可选：IAM DATA 维度桥接（默认关闭）**：
  - 配置 `cairn.iam.data-sources`（模型数据集名 → IAM DATA 维度码，如
    `orders: order.data.orgScope`）；仅当 IAM 启用且配了服务客户端密钥时由 `CairnIamConfig`
    创建 `IamDataScopeGate`（`IamDataScopeClient`，scope `iam.data.scope`）。
    YAML 里写 `data-sources:
  orders: order.data.orgScope`；环境变量写法为
    `CAIRN_IAM_DATASOURCES_ORDERS=order.data.orgScope`（Spring 把下划线换成点，
    所以环境变量里不能写成 `CAIRN_IAM_DATA_SOURCES_ORDERS`，那样会被绑定成
    `cairn.iam.data.sources.orders` 而静默不生效——本地联调踩过）；另外
    `application.yml` 里不要把 `data-sources:` 写成空 `{}`（会被当成字符串导致启动绑定失败）；
  - 查询前闸门（`CairnQueryService.setQueryGate`）：本次查询触及的映射数据集逐个向 IAM 问
    `scope(dimension, username)`；IAM 403（不持有维度/无组织）、5xx、超时、空范围、
    未知操作符或字段不在模型里 → **403 `scope_denied`**，不进入编译（fail-closed）；
  - 策略包装（`setPolicyDecorator`）：把 IAM 范围（`starts_with`→`STARTS_WITH` 列表、`eq`→`EQ`、
    `in`→`IN` 列表）与原策略的 `RowScope` 取交集（AND），字段按名称或表达式匹配业务列名
    （如 `org_code_path`）；配置台保存策略走 `swapPolicy` 时包装器自动重新应用；
  - 启用与否都不影响既有策略行为：未配置 `data-sources` 时闸门与包装器都不存在。

### 9. MCP（cairn-app-mcp）

- **本次不改 MCP 代码**：MCP server 走 stdio，没有浏览器，也不在 OAuth 授权码流程内。
  （后续 [ADR-0040](0040-mcp-http-transport.md) 增加的 HTTP/SSE 传输在 Web 进程内，走 Spring
  Security 链与 IAM 主体，与本 ADR 的 Bearer/会话语义一致；stdio 部分仍按本节描述。）
  它当前用 `Principal.anonymous()`（`CairnMcpServer.principal` 返回匿名主体），
  权限由部署方在客户端配置里用 `--open` 或库里的策略决定。
- 若未来需要把 IAM 身份带进 MCP：由 MCP 宿主注入 `Principal`（`CairnTools` 的每个方法
  已经接受 `Principal` 参数），或在 `bin/cairn mcp` 之外增加一层使用 IAM opaque token
  的 HTTP 入口透传 `Authorization: Bearer`，届时再新增 ADR。
- 因此开启 IAM 不会让 MCP 突然失去权限或报错：MCP 不经过 `/bff/**` 与 Spring Security 链。

### 10. 构建前置与 CI

- `iam-client` 由上游 `iam-platform` 仓库构建，未发布到 Maven 中央仓库。
  本地新机器 / CI 首次构建前需先装一次（匿名 clone，不需要凭据）：
  ```bash
  git clone --depth 1 https://github.com/ai-data-org/iam-platform.git /tmp/iam-platform
  cd /tmp/iam-platform && mvn -B -q -DskipTests install -pl iam-client -am
  ```
- `.github/workflows/ci.yml` 在 `mvn verify` 之前执行同一段安装步骤；不需要任何 secret。
- 运行时所有密钥（`IAM_BFF_SECRET`、`IAM_RESOURCE_SECRET`、`CAIRN_MASTER_KEY` 等）
  只从环境变量注入，仓库内不提交真实值；根目录 `.env.example` 只列变量名与占位符。


## IAM 侧登记（本地已执行一次）

通过 IAM 管理台/接口登记：

1. 应用 `cairn`（WEB_APP，clientId `cairn-app`，redirectUri
   `http://127.0.0.1:18090/bff/callback`，scopes 空，PKCE 强制）。
2. 服务客户端 `cairn-resource-server`（appCode `cairn_rs`，SERVICE，scopes
   `iam.permission.report`、`iam.principal`、`iam.data.scope`）。密钥只放环境变量。

## 本地联调步骤

> 以下以本机 `127.0.0.1` 为例：Redis 6379、MySQL 3306、IAM 9000、Cairn 18090。
> 端口可按需调整；`IAM_BFF_REDIRECT_URI` 必须与 IAM 登记一致。

1. **前置**：Redis 6379、MySQL 8 3306、Java 21。IAM 侧建库并灌本地种子
   （完整步骤见 iam-platform 仓库的 `docs/local-dev.md`）：
   ```bash
   cd /tmp/iam-platform
   cp .env.example .env && set -a && . ./.env && set +a   # 填数据库密码；IAM_ISSUER=http://127.0.0.1:9000
   mysql -uroot -p -e "CREATE DATABASE IF NOT EXISTS iam_platform DEFAULT CHARSET utf8mb4"
   for f in sql/*.sql; do mysql -uroot -p iam_platform < "$f"; done  # 02-seed-dev.sql 建 admin/admin123，仅本地
   mvn -DskipTests package
   java -jar iam-server/target/iam-server-0.1.0-SNAPSHOT.jar        # 9000
   ```
   管理台 <http://127.0.0.1:9000/iam/app/>（admin / admin123）。
2. **IAM 侧登记**（管理台「应用」页，只需一次；密钥只在响应里出现一次，立刻存进环境变量）：
   - 网页应用：appCode `cairn`，类型 `WEB_APP`，clientId `cairn-app`，
     redirectUri `http://127.0.0.1:18090/bff/callback`，scopes 留空，要求 PKCE；
     记下 `client_secret` → `IAM_BFF_SECRET`。
   - 服务客户端：appCode `cairn_rs`，类型 `SERVICE`，clientId `cairn-resource-server`，
     scopes `iam.permission.report`、`iam.principal`、`iam.data.scope`；
     记下 `client_secret` → `IAM_RESOURCE_SECRET`。
3. **先装 `iam-client`**（只需一次，见上文「构建前置与 CI」），然后启动 Cairn：
   ```bash
   CAIRN_IAM_ENABLED=true IAM_BASE_URL=http://127.0.0.1:9000 \
   IAM_BFF_ID=cairn-app IAM_BFF_SECRET=... IAM_BFF_REDIRECT_URI=http://127.0.0.1:18090/bff/callback \
   IAM_RESOURCE_ID=cairn-resource-server IAM_RESOURCE_SECRET=... \
   CAIRN_MASTER_KEY=... SPRING_DATASOURCE_URL=jdbc:mysql://127.0.0.1:3306/cairn \
   bin/cairn serve --port 18090
   ```
   - 会话默认存 Redis（`REDIS_HOST`/`REDIS_PORT`/`REDIS_PASSWORD`）；没有 Redis 时
     可临时用 `CAIRN_IAM_SESSION_STORE=memory`（仅单机/本地）。
   - `bin/cairn serve` 首次会编译并生成 `cairn-app-web/target/cp.txt`；改动
     `pom.xml` 后要删除 `cairn-app-web/target/cp.txt` 让它重新生成，否则 classpath 里
     还是旧依赖（缺 `iam-client` / Spring Security 时会报 `NoClassDefFoundError`）。
   - 权限上报 `CairnPermissionReporter` 启动后异步把权限码上报到 IAM；新环境需到
     IAM 管理台「权限审核」通过 `cairn.*` 权限码，再给角色勾选（`super_admin` 自动拥有）。
   - 可选：`CAIRN_IAM_DATASOURCES_ORDERS=order.data.orgScope` 开启 IAM DATA 维度桥接
     （注意变量名去掉连字符，见 `application.yml` 注释）。
4. **浏览器验收**：打开 `http://127.0.0.1:18090/console/` → 未登录 302 到 `/bff/login`
   → IAM 登录页（admin/admin123 + 验证码）→ 回调 `/bff/callback` → 控制台顶栏显示
   「管理员」与角色；试查使用登录身份、审计记录 IAM 用户名；退出后回到 `/console/login`。
5. **Bearer 验收**：用 IAM 签发的 opaque token 调 `POST /api/v1/meta`、`/compile` 成功；
   伪造 `X-Cairn-*` 头被忽略；无效令牌 401 `unauthenticated`；IAM 停掉时 503
   `iam_unavailable`（不返回数据）。

## 回滚

把 `CAIRN_IAM_ENABLED=false`（或删除）即可恢复旧头模式（`X-Cairn-*` 头 + 无登录配置台）；
无需回滚数据库结构，也不需要撤销 IAM 侧的应用/客户端登记（不启用时不会被调用）。
前端在 IAM 关闭时检测 `/bff/me` 404 自动退回无登录模式。

## 验证记录（2026-12-18）

- 全反应堆离线测试：spec 348 / exec 173 / ontology 42 / web 648 / mcp 47，0 失败。
- 前端 `vue-tsc --noEmit && vite build` 通过；产物拷入 `cairn-app-web/src/main/resources/console/`。
- 本地真实联调（IAM 9000 + Redis + MySQL + Cairn 18090）：
  - 未认证 `/api/v1/meta`、`/compile`、`/bff/me` → 401 JSON；伪造头被忽略。
  - `/bff/login` → IAM 登录 → PKCE 回调 → `CAIRN_SESSION` + `/bff/me` 返回 `admin` 身份。
  - 无 CSRF 写请求 403 `csrf`；带 `X-XSRF-TOKEN` 创建模型 201。
  - 会话试查 `asUser=admin`（请求体自填 `hacker/ admin` 被忽略）。
  - 真实 Bearer opaque token 内省成功；无效 Bearer 401；登出后 `/bff/me` 401。

## 用户流程走查修复（2026-12-18）

以用户视角在浏览器里走查控制台（IAM 9000 + Cairn 18090），发现并修复：

1. **深链接登录后回跳错误**：`/bff/login` 记下 `returnTo` 但 Spring Security 的
   `defaultSuccessUrl` 只跳固定页，登录后永远落到 `/console/models`；路由守卫传的
   `to.fullPath` 还不带 `/console` base（会跳到 404）。
   修复：`CairnIamConfig` 登录成功处理器读取会话里的 `cairn.bff.returnTo` 并跳转；
   `CairnIamSupport.safeReturnTo` 只接受 `/console/...` 站内路径（拒绝 `//host`、反斜杠）；
   路由守卫/401 跳转都带 `/console` 前缀的 `returnTo`；`LoginView` 兼容旧的不带 base 的链接。
2. **退出后无法真正退出**：控制台只清本地 BFF 会话，IAM 的 SSO 会话仍在，回登录页点登录
   被 IAM 静默重新登录。修复：`IamLogoutRelay` 作为 `/bff/logout` 的 LogoutHandler，
   带浏览器上的 `IAM_SESSION`+`IAM-XSRF-TOKEN` 代转 `POST /iam/auth/logout`
   （去掉 Servlet 容器可能加的引号，失败只告警不阻断本地登出）；控制台退出后落本地
   `/console/login` 页，视觉上明确已退出。
3. **操作人身份被前端硬编码/自填**：IAM 登录后版本 `createdBy`、策略 `updatedBy`、
   评论作者仍是 `anonymous`/`console`（或可自填伪造）。修复：服务端统一走
   `CairnIamSupport.actorOr(requested, fallback)`——IAM 已认证时以登录用户名为准，
   忽略客户端 `by`/`author`；前端模型/本体/治理页在 IAM 登录时只显示登录身份、
   不再提供可编辑的操作人/作者输入框，策略/数据源/治理写操作用当前登录用户名。
4. **本体列表按钮未按权限显隐**：无 `cairn.action.ontology.edit/delete` 权限的用户仍看到
   「新建本体」「删除」按钮（点击 403）。修复：`OntologyListView` 按 `can()` 显隐。
5. **只读用户仍可编辑策略表单**：`PolicyEditView` 表单输入与 YAML 文本域未禁用。
   修复：无 `cairn.action.policy.edit` 时禁用输入/只读文本域并拦截 `save/remove`。

对应测试：`IamLoginFlowTest`（深链接回跳、非法 `returnTo` 忽略、登出代转 IAM SSO）、
`IamPermissionEndpointTest.actorComesFromAuthenticatedPrincipal`（伪造 `by`/`author` 被忽略）。
全反应堆 `mvn -o test` 通过；浏览器复验：深链接 `/console/policy` 登录后回到 `/console/policy`；
退出后 IAM `/iam/me` 返回 `staleSession:true`；新建草稿 `created_by=admin`；
只读用户（`cairn_demo_reader`）仅见模型/本体/血缘/试查导航，本体页无新建/删除按钮。
