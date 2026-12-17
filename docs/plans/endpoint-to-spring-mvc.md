# 端点迁移到 Spring MVC：分阶段计划

- 状态：已完成（阶段 0–5，含阶段 4 单应用单端口合并；2026-12-16 移除 `AdminContext`；阶段 5 收尾后配置类已归并到 `CairnSpringConfig`）
- 日期：2026-12-14（阶段 0 于 2026-12-15 完成，最终收尾于 2026-12-16）
- 关联：[ADR-0033](../decisions/0033-spring-boot-migration.md)

## 一、现状与差距

`feat/spring-boot-migration` 把 Cairn 迁到了 Spring Boot 4.1.0，但**只换了外壳**：
`ModelAdminServer` 的 27 个路径模式（18 个 `equals` + 7 个 `matches` +
2 个 `startsWith`，底下还有一层 `switch(action)` 子操作）仍然走手写的分派，
Spring 在这里只承担「起一个 Tomcat + 把一个通配 `@RequestMapping("/admin/**")`
转给老 handler」。真正的 Spring MVC 能力一样没用上：

| 能力 | 现状 | 迁移后 |
|------|------|--------|
| 路径参数 | `path.split("/")[3]` | `@PathVariable String name` |
| 请求体 | `JSON.readTree(req.body())` + `textOr(...)` | `@RequestBody CreateModelRequest` |
| 校验 | handler 里手写 if | `@Valid` + Bean Validation |
| 状态码 | 每个 handler 自己 `respond(res, 422, ...)` | `@ResponseStatus` / `ResponseEntity` / 异常映射 |
| 405 | 每条路由各写一遍 `error("method", "只支持 GET / POST")` | Spring 按 `@GetMapping` 自动判定 |
| 错误封套 | `error(code, message, details)` 手拼 | `@RestControllerAdvice` 统一产出 |
| 文档 | 无 | springdoc 自动生成 |

同时项目跑着**两个独立的 Spring 上下文**（查询 18090 / 配置台 18091），
而参考项目 chatdata-agent 是单一应用。这次一并合并。

## 二、两条已确认的决策

**决策 1：合并成单一 Spring 应用。**

收益是真实的：一个上下文、一套 actuator、一处认证、一份错误处理、
一处 Jackson 配置。现在是两份各自配，改一处漏一处。

风险也真实：**端口语义变了**。目前运维/网关按「18090 查、18091 配」
分流，合并后两个功能落在同一端口上，靠路径区分。所以合并**放在最后一步**，
前面所有阶段都保持两端口不变 —— 迁移过程中任何一步出问题都能独立回滚。

**决策 2：按 REST 惯例重排路径，不做原地保留。**

这是更贵的选择：前端 `cairn-console` 的 `api/admin.ts`、文档、以及任何
外部调用方都要同步改。既然选了它，就必须**同一提交里改完两侧**，
不留「后端换了、前端还发老路径」的中间态。

## 三、目标契约

### 路径

| 现在 | 迁移后 |
|------|--------|
| `GET /admin/meta` | `GET /api/v1/meta` |
| `GET/POST /admin/models` | `GET/POST /api/v1/models` |
| `DELETE /admin/models/{n}` | `DELETE /api/v1/models/{name}` |
| `GET/POST /admin/models/{n}/versions` | `GET/POST /api/v1/models/{name}/versions` |
| `GET/PUT /admin/versions/{id}` | `GET/PUT /api/v1/versions/{id}` |
| `POST /admin/versions/{id}/publish` | `POST /api/v1/versions/{id}/publish` |
| `POST /admin/versions/{id}/preview` | `POST /api/v1/versions/{id}/preview` |
| `GET/POST /admin/versions/{id}/structure` | `GET/POST /api/v1/versions/{id}/structure` |
| `POST /admin/versions/{id}/lint` | `POST /api/v1/versions/{id}/lint` |
| `POST /admin/versions/{id}/impact` | `POST /api/v1/versions/{id}/impact` |
| `POST /admin/versions/{id}/concepts` | `POST /api/v1/versions/{id}/concepts` |
| `GET /admin/versions/{id}/lineage` | `GET /api/v1/versions/{id}/lineage` |
| `GET /admin/lineage` | `GET /api/v1/lineage` |
| `GET/POST /admin/ontologies` | `GET/POST /api/v1/ontologies` |
| …（本体、数据源、策略、审计、健康、治理同理，`/admin` → `/api/v1`） | |

**版本资源下面还有一层子操作**（`publish` / `preview` / `lint` / `impact` /
`concepts` / `structure` / `lineage`），现在是靠 `path.split("/")[4]` 取出来的
字符串再 `switch`。迁移后每个子操作是独立的 `@PostMapping("/{id}/publish")`
方法 —— 路径里没有的 action 由 Spring 自然 404，不用手写。

**查询端点保持原路径**：`/compile`、`/query`、`/health`。它们是**面向
数据消费者的公开接口**，改路径会打破所有调用方（MCP、报表、BI 工具）。
只把它们从 `com.sun.net.httpserver` 风格迁到标准 MVC 控制器（已完成一半）。

### 错误封套

现在：`{status:"error", code:"conflict", message:"...", details:{...}}`
目标：`{code:"conflict", message:"...", details:{...}}`

**去掉 `status` 字段**。它永远等于 `"error"`，是冗余；HTTP 状态码已经
表达了成功/失败。前端 `http.ts` 目前只看 `code`/`message`/`details`，
去掉它不用改前端逻辑 —— 但既然已经在改路径，顺手把这一处也改干净。

`code` 的**取值全部保留**（`conflict`、`missing_table`、`bad_request` …），
因为前端有基于 code 的分支判断（`isConflict`、`missing_table` 高亮缺失表）。

### 校验

DTO 上 `@NotBlank` / `@Size` / `@Pattern`，由 `@RestControllerAdvice` 翻译成
`{code:"bad_request", message:"模型名不能为空"}`。**不引 Lombok** ——
Cairn 目前没有这个依赖，为几个 DTO 引一个注解处理器不值得；
用 record + 显式构造。

## 完成情况（2026-12-15，终态）

所有 `/api/v1/**` 端点已迁为真正的 Spring MVC 控制器，旧手写分派已删除：

- 控制器在 `com.liusongbo.cairn.web.controller`：`MetaController`、`ModelController`、
  `VersionController`、`OntologyController`、`LineageController`、`CatalogController`、
  `GovernanceController`、`AuditController`、`PolicyController`、`ConsoleController`
  （静态资源 + SPA 回退）
- 业务在 `com.liusongbo.cairn.web.service`：`ModelService`、`OntologyService`、
  `GovernanceService`、`AuditService`、`PolicyService`、`CatalogService`、`MetaService`，
  以及按职责拆分的运行时 bean（`OntologyRuntime`、`PolicyRuntime`、`PublishedModels`、
  `BusinessDataSource`）；各领域存储（`OntologyStore`、`AccessPolicyStore` 等）由
  `CairnSpringConfig` 统一声明为 Spring bean，不再有共享状态对象
- 请求体是强类型 record DTO（`com.liusongbo.cairn.web.dto`），响应是 `Result<T>` 或
  `Result<Map<String,Object>>`，由 Jackson 3 直接序列化；错误统一走
  `GlobalExceptionHandler`（`{code, message, details}`，无 `status`）
- `CairnApplication` 是唯一 Spring 应用与启动入口（`start(Config)` 返回运行句柄）；
  `AdminServer` / `CairnServer` / `ModelAdminServer` / `AdminRequest` / `AdminResponse` /
  `AdminController` / `JsonResponse` 均已删除
- 查询端 `CairnQueryController` 直接在响应体里返回 Jackson 3 `JsonNode`，由 Spring MVC 序列化
- MCP 侧改用 `CairnMcpJson.mapper()`（Jackson 3，MCP SDK 0.17.2）
- 前端 `cairn-console` 全程走 `/api/v1`，`npm run build` 通过
- 测试：`AdminRouteContractTest`、`AdminApiTest`、`MetaConceptsApiTest`、
  `QueryHttpTest`、`WebFoundationTest`、`GlobalExceptionHandlerMvcTest` 全部迁到新路径/封套/`CairnApplication`
- `mvn -o verify` BUILD SUCCESS
- 2026-12-16 补充：彻底去掉共享状态对象 `AdminContext`，改为标准 Spring DI
  （`OntologyRuntime` / `PolicyRuntime` / `PublishedModels` / `BusinessDataSource` /
  `MetaService` / `CairnSpringConfig` / `AuditReadConnection`）；`/api/v1/try` 直接调用
  `CairnQueryService`（不再回环 HTTP）；`/models` 在配置库模式返回已发布模型名；
  前端修复概念归属解析（支持 `data: {concept: 中文}` 写法）；真实 MySQL 环境
  走完模型/本体/试查/策略/数据源/治理/审计全流程

> 阶段 4 已完成：查询端点与配置台合并为单一 Spring 应用、单一端口（默认 8080），
> 配置台仅在有配置库（`--store`）时装配；试查直接调用 `CairnQueryService`，不再回环 HTTP。

## 四、分阶段执行

每个阶段独立可发布、独立可回滚。**顺序不能乱** —— 后面依赖前面的地基。

### 阶段 0：地基（不改任何端点）

1. `Result<T>` 统一响应体：`{code, message, data}`，放在 `cairn-app-web`
   的 `com.liusongbo.cairn.web` 包。
2. `GlobalExceptionHandler`（`@RestControllerAdvice`），把现有五类异常
   映到封套：
   - `ModelStore.ConflictException` → 409 `conflict`（带 `expectedRev`/`actualRev`）
   - `IllegalArgumentException` → 400 `bad_request`
   - `IllegalStateException` → 409 `invalid_state`
   - `SQLException` → 500 `db_error`（日志记详情，响应不泄内部信息）
   - `MethodArgumentNotValidException` → 400 `bad_request`
   - 兜底 `Exception` → 500
3. `RequestValidationException`（自定义）用于 handler 里需要报
   `422 missing_table` 这类**不能靠注解表达**的业务错误。
4. 一条 `ContractTest`：对现有 27 个路径模式 × 各自支持的 HTTP 方法
   逐个断言「状态码 + code 字段」，**作为迁移期间的回归护栏**。
   这份测试是这次迁移最重要的产物 —— 它让「机械搬运」变成「有证据的搬运」。

**验收**：阶段 0 之后 `/admin/*` 行为完全不变（老分派仍在），
但 `Result`、异常映射、契约测试已就位。

**完成情况（2026-12-15）**：

- `com.liusongbo.cairn.web` 包：`Result`（`{code,message,data|details}`）、
  `RequestValidationException`、`GlobalExceptionHandler`
- `GlobalExceptionHandler` 已接入两个 Spring 上下文（`AdminSpringConfig` /
  `CairnSpringConfig` 的扫描范围）
- `AdminRouteContractTest`：35 个用例，覆盖 41 条路径的 4 种 HTTP 方法
  （状态码 + code 基线）
- `WebFoundationTest`（11）+ `GlobalExceptionHandlerMvcTest`（12）：
  验证封套形状与 MVC 链路上的异常映射
- 补充：`MethodArgumentTypeMismatchException` → 400 `bad_request`
  （路径参数类型不对，如 `/versions/abc`）—— 不加会落到兜底 500
- `mvn -o verify` BUILD SUCCESS（349 个 app-web 测试，覆盖率门禁通过）

**契约测试记录下的「现状怪癖」**（搬运时原样保留，不要顺手改）：

- `/admin/versions/{id}` 的 PUT 先读 body 再查版本 → 不存在时是
  `400 bad_request`（不是 404）；POST/DELETE 是 405
- `/admin/versions/{id}/publish` 不存在时同样是 `400 bad_request`
  （`IllegalArgumentException("版本不存在")`）
- `/admin/versions/{id}/lint|preview|impact|structure|lineage` 任一方法
  先查版本 → 不存在时所有方法都是 404
- `/admin/models/ghost` 的 GET/POST/PUT 落到末尾兜底 404 `not_found`
  （「未知路径」），只有 DELETE 进 handler
- `/admin/datasources/{name}` 的 GET/POST 是 405 `method`（只支持 PUT/DELETE）
- 错误封套目前仍带 `status:"error"`（阶段 1 之后统一去掉）

### 阶段 1：主干三组（模型 / 版本 / 本体）

按 **改动量从大到小** 做，先啃硬骨头 —— 后面的组会复用前面踩出来的模式。

| 组 | 端点 | 难度 | 说明 |
|----|------|------|------|
| A ✅ | `/meta`、`/concepts` | 低 | 只读，无 body。用来验证地基 |
| B | `/models` 全部 | 中 | 9 个 handler，含 `createDraft`/`publish` |
| C | `/versions` 全部 | **高** | `preview`（2384 行起）最长，含编译与 SQL 生成 |
| D | `/ontologies` + `/ontology-versions` | 中 | 结构与 B 同形，可照抄 |

**组 A 完成情况（2026-12-15）**：

- 新路径 `GET /api/v1/meta`、`GET /api/v1/concepts` 由 `MetaController`
  （`com.liusongbo.cairn.web.controller`）处理，返回统一封套
  `{code:200, message:"success", data}`；DTO 在 `com.liusongbo.cairn.web.dto`
  （`MetaResponse`、`ConceptView`、`DanglingRef`、`ConceptListResponse`）
- 老路径 `/admin/meta`、`/admin/concepts` 双通道保留：`route()` 里那段改成
  调用 `MetaController.metaData()` / `conceptsData()`（同一个 `ModelAdminServer.conceptList()`），
  仍输出无封套的老响应，阶段 5 删除
- `AdminController` 新增 `@RequestMapping` 逐组列出还没迁移的 `/api/v1/**`
  路径，定时转发回老分派（`/api/v1/models` 等先兜底）；已迁移路径的方法错误
  由 Spring 自己抛 405（走新封套，不带 `status`）
- 契约测试 `expect()` 改为对每条路径同时跑 `/admin` 与 `/api/v1` 两个前缀，
  新增 4 条 `/api/v1` 封套断言；`MetaConceptsApiTest`（2）验证新封套 data
  与老路径逐字段一致
- 前端同提交切到 `/api/v1`：`http.ts` 改基础路径 + 过渡期解包统一封套
  （`code===200 && message==="success"` 取 `data`）；`vite.config.ts` proxy、
  `Dockerfile` 健康检查、`README.md`、`docs/sop.md` 同步
- `mvn -o verify` BUILD SUCCESS（app-web 355 测试，+6）

分组边界按**聚合根**切，不按文件位置 —— 一次迁移一个资源的完整 CRUD，
迁完就能删干净对应那段 `if (path.equals(...))`。

每组的完成定义：
- 新控制器 `XxxController` + DTO 就位
- 老 handler 标记 `@Deprecated`，`route()` 里那段改成调用新控制器的方法
  （**双通道并行**，不是直接删）
- 契约测试绿
- 一周后（或下一个阶段完成后）删老段

**为什么双通道而不是直接删**：`preview`、`publish` 这些 handler 里有
大量踩出来的边界（fan trap 拦截、闭包表自反行、乐观锁冲突处理），
注释密度极高。直接重写等于把这些教训重新踩一遍。双通道让新老实现
对同一请求同时跑，**比对响应** —— 差异就是搬运时丢掉的逻辑。

### 阶段 2：查询与治理

| 组 | 端点 |
|----|------|
| E | `/datasources`、`/policy`、`/audit` |
| F | `/health`、`/owners`、`/comments` |
| G | `/search`、`/try`、`/lineage`（跨模型） |

`/try` 是**试查**，会真连数据源跑 SQL —— 这一组要做**超时与并发限制**
的显式配置（Spring MVC 里没有现成的，得用 `DeferredResult` 或
线程池隔离）。现在靠 handler 自己的超时，迁移时顺手把它变成可配置项。

### 阶段 3：查询端点的 DTO 化

`/compile`、`/query` 已经是 `@RestController`，但仍收 `byte[]` 自己解析。
改成强类型 DTO：

```java
public record QueryRequest(
    @NotBlank String model,
    @NotEmpty List<String> metrics,
    List<String> groupBy,
    List<Filter> filters,
    String dialect) { }
```

**风险**：查询请求的形状比配置台复杂（filters 是嵌套结构，还有
`IN_SUBTREE` 这类语义），DTO 化时容易把某个可选字段变成必填。
必须先有**请求快照测试**：从审计表里捞真实的历史查询，逐个断言
DTO 能解析且编译结果一致。

### 阶段 4：合并成单一应用

已完成：`CairnApplication` 作为唯一 Spring 应用，查询端点与配置台共用
同一上下文与同一端口（默认 8080）；`CairnServer` 与 `AdminServer` 兼容入口
已删除，测试直接启动 `CairnApplication`。

### 阶段 5：收尾（已完成）

- 删 `ModelAdminServer`（4005 行）与 `AdminRequest`/`AdminResponse` —— 已完成，
  连同 `CairnServer` / `AdminServer` / `AdminContext` 一起删除
- 删双通道的老段（`/admin/*`）—— 已完成
- 更新 `docs/local-dev.md`、`README.md`、`docs/sop.md`、`Dockerfile`、
  `docker-compose.yml`、`examples/retail/README.md` 的端口与路径 —— 已完成
  （单端口 8080，前端 `vite.config.ts` proxy 同步）
- 最终契约记录在 [ADR-0033](../decisions/0033-spring-boot-migration.md) 的
  「后续修订」与本文档「完成情况」里（ADR-0034 已被血缘全图占用）
- **未做**：springdoc（`/v3/api-docs` + `/swagger-ui`）—— 端点契约目前由
  `AdminRouteContractTest` 守着，未引入 springdoc 依赖

## 五、前端同步

因为选了「按 REST 惯例重排」，每一步后端改动都要同步前端。
**把前端改动放在同一提交里**，否则 `cairn-console` 会在中间态完全不可用。

改动面很小，因为前端已经收敛在 `http.ts` 一处：

```ts
// 现在
fetch(`/admin${path}`)
// 迁移后
fetch(`/api/v1${path}`)
```

路径拼接在一处，其余调用点写的是相对路径（`/models`、`/versions/12`），
**只要 http.ts 改一行，所有调用点自动跟上**。真正要改的是：
- 少数几处直接写死 `/admin` 的地方（搜一遍 `'/admin'`）
- `lineageVersionByName` 这类**跨端点编排**的辅助函数，路径语义变了要重看
- 测试里 mock 的 URL（若有）

## 六、验收标准

阶段 0 完成后，加一个 CI 检查：**契约测试必须在老分派和新控制器上都跑**。
迁移期间任何一条路由的行为漂移都会红。

最终验收：
1. `grep -r "path.equals(\"/admin"` 为 0
2. `grep -r "AdminRequest"` 只出现在待删文件里
3. 27 个配置台路径模式 + 3 个查询端点全部有 `@GetMapping`/`@PostMapping` 注解
4. 前端 `npm run build` 通过，端到端走查一遍（模型/本体/血缘/试查/策略）
5. 一个端口能同时响应 `/api/v1/**` 与 `/query`

## 七、明确不做

- **不改响应体形状**（除去掉冗余的 `status` 字段）。`Result<T>` 只承载
  `{code,message,data}`，但现有端点的 data 部分照旧 —— 前端解析逻辑不动，
  降低一次性风险。
- **不引 Lombok / MapStruct**。Cairn 没这些依赖，DTO 用手写 record 就够。
- **不做 GraphQL / gRPC**。网关、报表、BI 工具都走 HTTP JSON，没有需求。
- **不在这次迁移里改业务逻辑**。任何「顺手改一下」都会让契约测试的分辨率
  下降 —— 那时你分不清是搬运错了还是业务变了。
