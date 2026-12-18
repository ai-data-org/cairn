# ADR-0038：接入 iam-platform 用户/组织/角色/账号体系（阶段 1 & 2）

- 状态：已采纳（阶段 1/2 已实现；阶段 3–5 见后续）
- 日期：2026-12-18
- 关联：`~/selfProjects/iam-platform`（OAuth 2.1 不透明令牌 + `/iam/principal` 富内省）、
  `~/selfProjects/guarddata-agent`（参考接入）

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

## IAM 侧登记（本地已执行一次）

通过 IAM 管理台/接口登记：

1. 应用 `cairn`（WEB_APP，clientId `cairn-app`，redirectUri
   `http://127.0.0.1:18090/bff/callback`，scopes 空，PKCE 强制）。
2. 服务客户端 `cairn-resource-server`（appCode `cairn_rs`，SERVICE，scopes
   `iam.permission.report`、`iam.principal`、`iam.data.scope`）。密钥只放环境变量。

## 本地联调步骤

1. Redis 6379、MySQL 3306（`cairn` 库，root/root）、IAM 9000 启动：
   `cd ~/selfProjects/iam-platform && set -a; . ./.env; set +a; java -jar iam-server/target/iam-server-0.1.0-SNAPSHOT.jar`
2. 启动 Cairn（18090）：
   ```
   CAIRN_IAM_ENABLED=true IAM_BASE_URL=http://127.0.0.1:9000 \
   IAM_BFF_ID=cairn-app IAM_BFF_SECRET=... IAM_BFF_REDIRECT_URI=http://127.0.0.1:18090/bff/callback \
   IAM_RESOURCE_ID=cairn-resource-server IAM_RESOURCE_SECRET=... \
   bin/cairn serve --port 18090
   ```
   （需先 `mvn -pl cairn-app-web -am install -DskipTests` 并在 pom 变更后删除
   `cairn-app-web/target/cp.txt` 重新生成 classpath。）
3. 浏览器打开 `http://127.0.0.1:18090/console/` → 未登录跳 `/bff/login` → IAM 登录页
   （admin/admin123 + 验证码）→ 回调 `/bff/callback` → 控制台顶栏显示「管理员」与角色，
   试查使用登录身份、审计记录 IAM 用户名。
4. Bearer 验证：用 IAM 签发的 opaque token 调 `/api/v1/meta`、`/compile` 成功；
   伪造 `X-Cairn-*` 头被忽略；无效令牌 401；IAM 停掉时 503 `iam_unavailable`。

## 回滚

把 `CAIRN_IAM_ENABLED=false`（或删除）即可恢复旧头模式；无需回滚数据库结构。
未来阶段 3（权限上报与 `@perm.has`）、阶段 4（IAM 目录选择器、数据范围多值与
`STARTS_WITH`）、阶段 5（更多文档）在此基础之上增量实现。

## 验证记录（2026-12-18）

- 全反应堆离线测试：spec 348 / exec 173 / ontology 42 / web 648 / mcp 47，0 失败。
- 前端 `vue-tsc --noEmit && vite build` 通过；产物拷入 `cairn-app-web/src/main/resources/console/`。
- 本地真实联调（IAM 9000 + Redis + MySQL + Cairn 18090）：
  - 未认证 `/api/v1/meta`、`/compile`、`/bff/me` → 401 JSON；伪造头被忽略。
  - `/bff/login` → IAM 登录 → PKCE 回调 → `CAIRN_SESSION` + `/bff/me` 返回 `admin` 身份。
  - 无 CSRF 写请求 403 `csrf`；带 `X-XSRF-TOKEN` 创建模型 201。
  - 会话试查 `asUser=admin`（请求体自填 `hacker/ admin` 被忽略）。
  - 真实 Bearer opaque token 内省成功；无效 Bearer 401；登出后 `/bff/me` 401。
