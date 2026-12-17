# ADR-0033：迁到 Spring Boot，模块改三段式命名

**日期**：2026-12-14
**状态**：已采纳

## 背景

Cairn 原先用 JDK 自带的 `com.sun.net.httpserver`，模块是 `cairn-spec` /
`cairn-exec` / `cairn-ontology` / `cairn-runtime` / `cairn-mcp`。

两个问题在真实落地时暴露出来：

1. **接入成本**。企业里部署一个 Java 服务，运维期待的是外部化配置、
   actuator 健康检查、优雅停机、可执行 jar。一个裸 `HttpServer` 的进程
   在运维眼里是黑盒 —— 无法用既有监控接入，也无法用既有的
   滚动发布脚本管理。

2. **路由与序列化的维护成本**。配置台长到 27 条路由、50 个 handler，
   每个都要手写「判方法 → 读 body → 写响应头」。而项目里已经有一套
   Spring Boot 的实践（`chatdata-agent`），维护两套心智模型是不必要的。

## 决策

### 一、技术栈对齐 `chatdata-agent`

| 组件 | 版本 |
|------|------|
| Java | 21 |
| Spring Boot | 4.1.0 |
| Jackson 3 | 跟随 Spring Boot 4 管理（`tools.jackson`） |

### 二、模块改三段式命名

| 旧 | 新 | 性质 |
|----|----|------|
| `cairn-spec` | `cairn-common-spec` | 库 |
| `cairn-ontology` | `cairn-common-ontology` | 库 |
| `cairn-exec` | `cairn-common-exec` | 库 |
| `cairn-runtime` | `cairn-app-web` | 应用 |
| `cairn-mcp` | `cairn-app-mcp` | 应用 |

`common-*` 可以被别的服务直接依赖；`app-*` 是入口。

**这条边界是硬的**：`common-*` 不引 `spring-boot-starter-web`。否则嵌进
别人的 Spring 应用时，会带进第二个内嵌 Tomcat —— 表现为端口冲突或者
「容器起来了但我的 controller 不见了」。

### 三、配置台用适配器而不是重写

`ModelAdminServer` 的 50 个 handler 是四年迭代里被真实问题磨出来的，
每一条注释背后都是一次「看起来对、其实错了」的事故。

所以只换最外面那层 HTTP 交换对象：

```java
// 之前
private void publish(HttpExchange ex) { ... }
// 现在
private void publish(AdminRequest req, AdminResponse res) { ... }
```

`AdminRequest` / `AdminResponse` 是三个方法的极简接口，由
`AdminSpringConfig` 从 `HttpServletRequest` 适配。业务方法体一行没动。

一个通配 `@RequestMapping("/admin/**")` 把所有请求交给现有的
`ModelAdminServer.handle()` —— 27 条路由、404 与 405 的区分、
错误响应格式（`{status,code,message,details}`）全部保留，
前端与调用方的契约不变。

## 踩到的三个坑

### 1. Spring Boot 4 的包路径变了

`ServletWebServerApplicationContext` 从
`org.springframework.boot.web.servlet.context` 挪到了
`org.springframework.boot.web.server.context`。编译错误是「找不到符号」，
但真正的信息是「这个版本重组了 web 相关的包」。

### 2. Jackson 2 与 Jackson 3 并存

Boot 4 的 web 层用 Jackson 3（`tools.jackson`），Cairn 的代码用 Jackson 2
（`com.fasterxml.jackson`）。两处冲突：

- **版本**：Jackson 3.1.4 要求 `jackson-annotations >= 2.21`，而根 pom
  写死 2.18.2，启动时抛 `NoClassDefFoundError: JsonSerializeAs` ——
  错误指向一个「不存在的类」，真实原因是注解包版本太低。改成跟随
  Boot 管理的 2.21.4 后解决。

- **序列化**：把 Jackson 2 的 `JsonNode` 交给 Spring 的 Jackson 3 序列化，
  返回的是这个节点的**类型元数据**：
  ```json
  {"containerNode":true,"nodeType":"OBJECT","object":true,...}
  ```
  一个 200 响应，body 完全不对。控制器因此返回**已序列化的字符串**
  而不是 `JsonNode`。

### 3. 热更新断在 Spring 边界

`CairnServer.swapPolicy()` 只改了它自己的字段，而查询请求走的是 Spring
容器里的 `CairnQueryService` —— 两个不同的对象。

表现：配置台显示「已保存 15 条规则」，查询侧用的还是启动时那份全拒。
日志说更新了，行为说没更新 —— 这类不一致查起来极费劲。

修法：`swapPolicy` / `swapOntology` 同时更新 Spring 里那份。

## 后果

**好的**：

- 企业部署路径打通：actuator、外部化配置、优雅停机、可执行 jar
- 与 `chatdata-agent` 共享运维经验与部署脚本
- 配置台的 27 条路由与错误契约一行未改，测试全部沿用

**代价**：

- 依赖体积增加（Spring Boot + Tomcat 约 30MB）
- Jackson 2 / 3 并存是持续的心智负担 —— 新写端点时要想清楚用哪个
- 配置台还没享受到参数绑定与 Bean Validation。那是**下一步**：
  逐步把 handler 改成强类型 DTO，一次一个端点，每次有测试守着

## 不做什么

**不一次性重写 50 个 handler 成 `@RestController`**。

重写的风险不是「写得慢」，是**把那些被注释记录下来的教训丢掉**。
那 4000 行里每一段注释都对应一次真实事故（fan trap 的拦截、闭包表的
自反行、乐观锁的冲突处理……）。用「看起来更整齐」换掉「已经验证过的」，
在正确性优先的项目里不是好交易。

## 后续修订（2026-12-15）：完全 Spring MVC + Jackson 3

后续把「适配器」一步走完（见 `docs/plans/endpoint-to-spring-mvc.md`）：

- `ModelAdminServer`（手写分派 + 手拼 JSON）与 `AdminRequest`/`AdminResponse` 已删除；
  所有配置台端点都是 `@RestController` + 强类型 record DTO，响应体是 `Result<T>`，
  错误由 `GlobalExceptionHandler` 统一映射为 `{code, message, details}`（无 `status`）
- 全栈（web、mcp、common 模块）统一使用 Spring Boot 4 的 Jackson 3（`tools.jackson`），
  不再使用 Jackson 2 的 `ObjectMapper`；注解仍来自 `com.fasterxml.jackson.annotation`
- MCP SDK 0.17.2 通过 `CairnMcpJson` 接入 Jackson 3（`mcp-json-jackson3`）
- 基础包名按模块统一为 `com.liusongbo.cairn.<module>`（`spec` / `ontology` / `exec` / `web` / `mcp`）
- **单一应用、单一端口**（2026-12-16）：`CairnApplication.start(Config)` 是唯一启动入口，
  查询端点与配置台共用一个 Spring 上下文、一个内嵌 Tomcat、一个端口（默认 8080）；
  文件模式（`serve model.yaml`）不装配配置台，配置库模式（`serve --store`）才装配
  （阶段 5 收尾后已统一为单应用：`CairnSpringConfig` 直接声明持久化 bean，
  `AdminSpringConfig` / `AdminBeans` 配置类已删除）
- **包结构整理**（2026-12-17）：`web` 根目录只保留 `CairnApplication` 与启动类
  （启动类移到 `bootstrap.Main`）；`Result` / `GlobalExceptionHandler` /
  `RequestValidationException` / `OptimisticLockConflictException` 移到 `http`；
  `secret` 与 `support` 合并进 `util`（`SecretCipher`、`LocalMasterKeyCipher`、
  `AdminSupport` 及文档校验、检查工具）；业务 Service 直接调用 Mapper，不再有 `repository` 层；
  `config` 只保留配置绑定与装配（`CairnProperties`、`CairnConfig`、
  `CairnSpringConfig`）；`AuditQuery` / `AuditSamples` 归入 `audit`；
  `HealthWatch` / `CatalogSearch` / `ModelProvider` / `StoreBackedProvider` 归入 `service`
- **去掉共享上下文对象 `AdminContext`**：原先由它持有的状态拆成标准 Spring bean ——
  `OntologyRuntime`、`PolicyRuntime`、`PublishedModels`、`BusinessDataSource`、
  `MetaService`，以及注入到服务里的 `AuditReadConnection`；服务与控制器只通过构造器注入
  依赖，不再读取静态共享对象
- `CairnServer` / `AdminServer` 兼容入口已删除；`/api/v1/try` 直接调用 `CairnQueryService`
  （不再回环 HTTP）；`/models` 在配置库模式返回已发布模型名
- 端口配置统一到单端口：`Dockerfile`、`docker-compose.yml`、`vite.config.ts` proxy、
  `README.md`、`docs/sop.md`、`examples/retail/README.md` 同步去掉 `--console-port` 与 8081
- **配置迁到 `application.yml`**（2026-12-16）：删除 `RuntimeConfig` 及散落的
  `System.getenv` 读取；新增 `cairn-app-web/src/main/resources/application.yml` 的
  `cairn.*` 配置项与 `CairnProperties`（`@ConfigurationProperties` 嵌套 record）。
  `CairnConfig` 在容器启动前用 Spring Boot 的 `ConfigDataEnvironmentPostProcessor` +
  `Binder` 加载同一份配置，供 `Main`（web / mcp）造连接池与配置库；环境变量仍通过
  宽松绑定覆盖 yml（`CAIRN_JDBC_URL` → `cairn.jdbc.url`），既有部署方式不变
- **审计查询 DTO 化**（2026-12-16）：`GET /api/v1/audit` 返回强类型
  `AuditPageResponse` / `AuditEntryView` / `AuditStatsView` / `AuditCountView`，
  `AuditQuery` 与 `AuditSamples` 改为 Spring bean（`CairnSpringConfig`），不再由服务里
  `new` 出来；`AuditSamples.availableCount` 等未使用方法已删除
