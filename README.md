# Cairn

**一个只输出可证明正确的数字的语义层。**

Cairn（石堆路标）是登山者在没有路的地方堆起来的方向标记。每一堆都是一个人放上去的，
后来的人靠它判断哪条路走得通。它的反面是：另一条看起来一模一样的岔路，尽头是悬崖。

这个项目处理的就是语义层里那条「看起来一样、尽头是错数字」的岔路。

> **第一次使用？** 直接看 [上手指南](docs/getting-started.md)：五分钟把服务跑起来
> （Docker Compose 或本地构建）、技术栈、Web 控制台每个页面的操作 SOP、HTTP API 与 MCP 速查。
> 更详细的从零步骤见 [SOP](docs/sop.md)。

---

## 为什么再做一个语义层

2026 年，语义层已经不是新概念。MetricFlow 开源（Apache 2.0）、Cube Core 开源、
Apache Ossie（原 OSI）进入 Apache 孵化并被 Snowflake / dbt / AtScale / Databricks 共同维护。
**重新发明一套 DSL 格式没有任何价值。**

但开源生态里有一个位置是空的：

> 大多数语义层在**做不到**的时候，会给一个看起来合理的数字。

这不是实现质量问题，是设计取向问题。fan trap 的经典例子：

```sql
-- 合法 SQL，错误数字，没有任何报错
SELECT c.name, SUM(o.amount)
FROM customers c
JOIN orders o      ON o.customer_id = c.id
JOIN order_items i ON i.order_id = o.id   -- 这里让 o.amount 按明细行数复制
GROUP BY 1
```

`orders` 一行对应 `order_items` 多行，join 之后 `SUM(o.amount)` 把同一张订单的金额
加了 N 次。SQL 引擎完全接受，查询正常返回，数字大一倍。Snowflake 工程团队专门写了
博客解释这个机制，因为它是 BI 与 Text-to-SQL 出错的头号原因。

Cairn 的立场只有一句话：

> **证明不了正确的查询，返回错误，不返回一个猜的数字。**

---

## 它和已有项目的关系

| | Cairn 做什么 | 为什么不重做 |
|---|---|---|
| **模型格式** | 直接读写 **Apache Ossie** 文档 | 已是行业标准，自造格式等于自绝于生态 |
| **指标语义** | 遵循 Ossie 的 model / dataset / metric / field 抽象 | 与 MetricFlow、Cube、AtScale 的字段可互转 |
| **本体层** | 实现 Ossie 第四层（ontology）的**可执行**部分 | Ossie 定义了本体格式但**没有参考引擎**，这是真空 |
| **Agent 接入** | MCP server，9 个工具（`list_metrics` / `describe_metric` / `get_dimensions` / `query_metrics` / `explain_rejection` / `rejection_stats` / `lineage` / `field_impact` / `join_paths`） | MCP 已是 agent 接语义层的事实标准 |
| **正确性** | 基数感知的 join 规划 + fan/chasm trap 判定 | **这是 Cairn 的核心差异，也是唯一值得重写的部分** |

Cairn 不打算替代 MetricFlow 或 Cube。它瞄准的是：**当有人需要一个能对数字负责的
执行引擎时，有一个用 Java 写、可以嵌进 JVM 服务、且默认拒绝不确定性的选择。**

---

## 设计上的三个硬约束

### 1. 每个关系必须声明基数

很多现有实现里，表关联只记 `LEFT JOIN` / `INNER JOIN`，
**不记一对多还是多对一**。BFS 找最短路径把表接起来，然后就聚合 —— 这正是 fan trap 的成因。

Cairn 的 join 边必须带基数：

```yaml
relationships:
  - name: order_to_items
    from: order_items   # 多
    to: orders          # 一
    from_columns: [order_id]
    to_columns: [id]
```

Ossie 的 `relationships` 里 `from` 是「多」的一侧、`to` 是「一」的一侧，这个方向本身就是基数信息。
Cairn 把它显式化并用于规划。

### 2. 跨事实表的指标，各自聚合后再合并

两个事实表共享一个维度（chasm trap）时，先 join 再聚合会让两边互相乘。
Cairn 的规划器识别出这种情况后，**为每个事实分别在自己的粒度上预聚合，最后再 join 结果**。

这条规则不写在文档里靠人记得，而是编码在 IR 里 —— 每个 measure 记住它属于哪个 dataset，
规划阶段检查：一个查询里出现的 measure 如果来自多个 dataset，就必须走 aggregate-locality 路径。

### 3. 本体层用来**推理**，不只用来描述

Ossie 的本体层有 `extends`（子类型）、`identify_by`（标识）、`requires`（约束）、
`derived_by`（派生，支持递归）。

Cairn **这一版只做能证明对的那部分**（ADR-0013）：

- **维度继承** ✅：`研发部 extends 技术体系`，按「技术体系」筛选时自动包含研发部
  （子类型闭包，编译成 `IN (...)`）

两件**刻意不做**的，理由都是同一条 —— 不做一半，也不用「看起来对」糊弄：

- **约束前移** ❌：`requires: [0 < Amount]` **不会**自动变成 WHERE 条件。
  自动拼接会**静默过滤掉数据** —— 用户问「总额」拿到的是排除负数的数字，却不知道
  有负数被排除。那正是这个项目在防的失败模式。这一版只把约束**读出来**（`Ontology.constraintsOf`），
  由调用方决定用不用；将来应当做成显式的「约束校验」步骤，而不是静默过滤
- **归因路径** ✅（部分）：按层级筛选 —— `IN_SUBTREE` / `IN_ANCESTORS` 展开成递归 CTE。
  层级**声明在关系上**（不是解析 `derived_by` 字符串），环靠 `UNION` 去重自然终止，
  不需要深度上限（见 ADR-0029）。Doris 不支持递归 CTE，**编译期明确拒绝**而不是降级

---

## 项目结构

```
cairn/
├── cairn-common-spec/        Ossie 文档 → 校验 → 语义图 → 查询 IR → 多方言 SQL
│                             （纯库，无 Spring，可嵌入任何 JVM 服务）
├── cairn-common-ontology/    本体推理：子类型闭包（层级递归见 ADR-0029）
├── cairn-common-exec/        SQL 执行、连接池、差分测试。内核不依赖数据库驱动，
│                             驱动只在这个模块里
├── cairn-app-web/            Spring Boot 应用：查询端点、配置台、静态资源、MCP HTTP/SSE 端点（/mcp、/sse）
├── cairn-app-mcp/            MCP server（stdio 启动入口）：9 个工具，含 lineage / field_impact / rejection_stats /
│                             join_paths；query_metrics 带回证据包（工具实现与 web 共用）
├── cairn-console/            配置台前端（Vue 3 + Vite + TypeScript）
├── examples/                 可运行示例：零售、便利店（建表/种子/本体/模型/校验）、TPC-DS
├── docs/                     设计文档、SOP、本地开发指南与 ADR
├── bin/                      启动与辅助脚本（cairn / doris-up / check-docs）
└── scripts/                  旧版审计库迁移 SQL
```

**模块命名**：`common-*` 是可以被别的服务直接依赖的库，`app-*` 是应用入口。
这条边界是硬的 —— `common-*` 不引 Spring Web，所以嵌进别人的 Spring 应用时
不会带进第二个内嵌容器。

**技术栈**：

| 组件 | 版本 |
|------|------|
| Java | 21 |
| Spring Boot | 4.1.0（`spring-boot-starter-web`，MVC） |
| Jackson | 3.1.x（`tools.jackson`，跟随 Boot 管理；注解仍用 `com.fasterxml.jackson.annotation`） |
| 测试 | JUnit 5 + AssertJ + JaCoCo |

**单一 Spring 应用、单一端口、单一 Cairn 库**：`CairnApplication` 是唯一入口，查询端点
（`/compile`、`/query`、`/health`、`/models`）与配置台（`/api/v1/**`、`/console/**`）
在同一个 Spring 上下文里，默认都跑在 8080。模型、本体、策略、数据源注册表与审计
都存放在同一个 Cairn 库（`spring.datasource.*`，由 `spring-boot-starter-jdbc` 自动配置
Hikari 连接池）；不再有文件模型模式与独立审计库（ADR-0035）。所有 `/api/v1/**` 都是
真正的 `@RestController` + 强类型 record DTO + `Result<T>` 封套。

第一版覆盖全部五个模块，但**深度递进**：spec 的内核要能过正确性测试，
web（查询 + 配置台）与 MCP 已可用，本体只做子类型闭包。

---

## 状态

**M0–M5 + 本体子类型闭包 + 配置台** 已完成：

- 加载 → 权限 → 规划 → 生成 SQL，带 HTTP 服务
- 配置管理台（模型/本体编辑、体检、预览、发布、影响面回放）
- 本体子类型闭包（`extends`），按父概念筛选自动展开
- MCP server（stdio 与 Web 进程内置的 HTTP/SSE 两种传输），9 个工具，`get_dimensions` 只返回安全维度

**M6（能交给运维）已完成**：权限策略（声明式 YAML + 配置界面 + 试算）、
审计查询界面、数据源注册（密码加密落库、连接池可配、热更新无需重启）、Dockerfile + compose。

**M7（能规模用）已完成**：跨模型搜索（⌘K，只搜已发布）、带身份与审计的
试查入口、服务端分页与搜索、拒绝统计看板。

**M8（能治理）已完成**：确定性健康度评分（七项加权，每项都指得出具体位置）、
体检（`POST /api/v1/health/run` 手动触发或由外部 cron 定时调用）与「只在结论变化时通知」
（返回通知消息，不内置送达；由调用方转发）、指标责任人与 SLA（孤儿会被显式列出）、
追加式协作评论。

**M9（能沿层级查）已完成**：`IN_SUBTREE` / `IN_ANCESTORS` —— 按模型里声明的父子关系
展开成递归 CTE。环（含自环）在真库上验证过能终止；Doris 上编译期拒绝（ADR-0029）。
也可以在关系上声明一张**预先展开好的闭包表**，让层级筛选退化成一次普通子查询 ——
那样连不支持递归的库（Doris）也能用。闭包表内容不完整不会报错、只会让数字偏小，
所以发布前会拿真库探一次（表在不在、有没有自反行、节点有没有漏进表），
三种都拦（ADR-0030）。

**M10（说清凭什么对）已完成**：每次查询成功都带一份**证据包** ——
逐条列出编译期真跑过的判定（join 不放大、基数齐全、指标可加、分治聚合、无警告），
每条都带依据。同时披露两件最容易被误解的事：**行级收窄过**（你看到的是子集，
不是全量）与**层级展开读了哪张树**（那张表不完整时不会报错，只会让数字偏小）。
三条出口同一结构：`/query` 的 `evidence`、MCP 的 `query_metrics`、试查页的
「这个数字凭什么对」面板（ADR-0031）。

**账号与权限体系对接 iam-platform（可选，默认关闭）**：开启 `CAIRN_IAM_ENABLED=true` 后，
浏览器走 IAM 授权码 + PKCE（BFF 会话，令牌不出服务端），脚本/服务走
`Authorization: Bearer` 不透明令牌内省；IAM 的角色/组织/权限映射为 Cairn 的权限码、
行级策略 `$attr` 与审计身份。权限码与导航启动时上报 IAM，控制台按权限显隐。
关闭时保持旧的头模式与无登录配置台（ADR-0038）。

**多实例部署的运行态一致性**：多个实例共享同一个 Cairn 库时，不需要 Redis 或消息队列 ——
每个实例比较库里的数据源注册表指纹、策略 rev、生效本体版本，有变化才热替换；
触发点是每个请求进入前与后台轮询（默认 2 秒），`GET /api/v1/cluster/status` 可查同步状态（ADR-0039）。

**查询的排序与时间范围**：`/compile`、`/query` 与 MCP 的 `query_metrics` / `explain_rejection`
都接受 `orderBy`（`[{field, direction}]`，字段必须是本次查询选中的指标或维度）与
`timeRange`（`{field, from, to}`，半开区间，字段必须是时间维度）。不合法的排序/时间
分别以 `INVALID_ORDER_BY` / `INVALID_TIME_RANGE` 拒绝，不会悄悄忽略。

**`AGG(...)` 组合指标校验**：模型里的 `AGG(dataset.metric)`（把另一个数据集上的指标聚合过来）
在加载与编译时校验引用、跨数据集与循环依赖，并在规划时展开为可证明的聚合单元；
写错会被拒绝，不会生成错误数字。

**MCP 的 HTTP/SSE 传输**：除了 stdio，Web 进程也内置 MCP 端点 ——
Streamable HTTP（`/mcp`）与旧版 HTTP+SSE（`/sse` + `/mcp/message`），与 stdio 共用 9 个工具，
并复用配置台的模型/策略/数据源/审计与 IAM 身份（ADR-0040）。

```bash
./bin/cairn load examples/tpcds.yaml          # 打印结构摘要
./bin/cairn lint examples/tpcds.yaml          # 找出会让查询被拒的配置缺失
./bin/cairn plan examples/tpcds.yaml \
  --metrics total_sales --by customer.c_customer_id \
  --sql --dialect postgresql                  # 规划 + 生成 SQL
```

`plan` 的退出码：0 规划成功，2 被拒（会打印原因与替代方案）。

HTTP 服务。`/compile` 只生成 SQL，`/query` 连库执行并返回数据。

运行时配置在 `cairn-app-web/src/main/resources/application.yml` 里
（也可放外部 `application.yml` 或用环境变量覆盖；环境变量优先）。
Cairn 统一库用 `spring.datasource.*`；业务库兜底用 `cairn.jdbc.*`
（**密码不要进命令行，也不建议写进配置文件**）：

```bash
export SPRING_DATASOURCE_URL='jdbc:mysql://127.0.0.1:3306/cairn'  # Cairn 统一库
export SPRING_DATASOURCE_USERNAME=root
export SPRING_DATASOURCE_PASSWORD=...
export CAIRN_MASTER_KEY='<Base64 32 字节>'   # 或 CAIRN_MASTER_KEY_FILE

export CAIRN_JDBC_URL='jdbc:mysql://127.0.0.1:3306/mydb'   # cairn.jdbc.url（业务库兜底）
export CAIRN_JDBC_DIALECT=mysql      # cairn.jdbc.dialect：mysql / postgresql / doris
export CAIRN_JDBC_USER=root          # cairn.jdbc.user
export CAIRN_JDBC_PASSWORD=...       # cairn.jdbc.password
./bin/cairn serve --port 8080 --open
```

`/query` **只接受指标 + 维度 + 筛选，不接受任意 SQL** ——
留一个 SQL 旁路会让基数判定与行级权限同时失效（ADR-0008）。

连接用 HikariCP 池化。审计表 `cairn_audit` 就在 Cairn 统一库里，启动时自动建表；
脱敏字段可配：

```bash
export CAIRN_AUDIT_SENSITIVE_FIELDS=phone,id_card   # cairn.audit.sensitive-fields；这些字段的筛选值在审计里脱敏
```

审计记录**查询意图与执行事实，不记录返回数据**（ADR-0009）。

**发布前的影响面分析**：用最近 N 天的历史查询回放新版本，看哪些从「能查」
变成「被拒」（ADR-0011）。只编译不执行 —— 关心的是「能不能查」，不是「查出什么」。

```
POST /api/v1/versions/{id}/impact?days=7&limit=200
→ {"regressions":[{"shape":"revenue | customers.region","count":12,
                   "reason":"MISSING_CARDINALITY"}], "fixes":[...]}
```

日志用 slf4j + logback（ADR-0012）。级别用环境变量调：

```bash
export CAIRN_LOG_LEVEL=DEBUG   # 默认 INFO
```

连接池大小可配 —— 合适的值取决于「几个实例 × 数据库能承受多少连接」。
Cairn 统一库用 `spring.datasource.hikari.*`；业务库默认值用 `cairn.pool.*`，
每个已登记数据源还可以在配置台里单独覆写：

```bash
export CAIRN_POOL_SIZE=10                    # cairn.pool.size（业务库默认）
export CAIRN_POOL_MIN_IDLE=2                 # cairn.pool.min-idle
export CAIRN_POOL_CONNECTION_TIMEOUT_MS=10000
export CAIRN_POOL_IDLE_TIMEOUT_MS=600000
export CAIRN_POOL_MAX_LIFETIME_MS=1800000
```

本地开发用 `--open`，生产需自己实现策略：

```bash
./bin/cairn serve --port 8080 --open

curl -X POST localhost:8080/compile \
  -H 'Content-Type: application/json' \
  -H 'X-Cairn-User: u1' -H 'X-Cairn-Attr-region: %E5%8D%8E%E4%B8%9C' \
  -d '{"metrics":["revenue"],"groupBy":["customers.region"]}'

# 排序 + 时间范围（同为允许的顶层键）
curl -X POST localhost:8080/compile \
  -H 'Content-Type: application/json' \
  -d '{"metrics":["revenue"],"groupBy":["customers.region"],
       "timeRange":{"field":"orders.order_date","from":"2026-01-01","to":"2026-02-01"},
       "orderBy":[{"field":"revenue","direction":"desc"}],"limit":5}'
```

返回 `{"status":"compiled","sql":...,"params":[...],"plan":{...}}` 或
`{"status":"rejected","reason":...,"diagnostics":[...],"alternatives":[...]}`。
未知的请求键一律 400 —— 防止「以为筛了、其实没筛」。

**差分测试**在真实 MySQL / PostgreSQL 上跑，把生成的 SQL 与手写的正确 SQL 对照：

```bash
mvn verify   # 跑测试 + 覆盖率门禁。没有真库时差分测试自动跳过并打印原因
mvn test     # 只跑测试，不查覆盖率
```

连接参数用 `-Dcairn.test.mysql.jdbc=...` / `-Dcairn.test.pg.jdbc=...` 覆盖，
见 [docs/local-dev.md](docs/local-dev.md)。

CI 起 MySQL 与 PostgreSQL 的 service container，**并检查差分测试没被跳过** ——
「绿着什么都没验」是这里要防的事（ADR-0017）。

需要 Java 21。首次运行会自动编译。

文档入口：

- [文档索引](docs/README.md) —— 按读者角色整理的全部文档
- [上手指南](docs/getting-started.md) —— 快速上手：技术栈、运行方式、Web 控制台操作 SOP、API/MCP 速查
- [设计稿](docs/design.md) —— 完整架构与取舍
- [Apache Ossie 入门](docs/ossie-primer.html) —— 模型格式导读
- [SOP](docs/sop.md) —— 从零到一个能查的语义模型
- [本地开发](docs/local-dev.md) —— 真库差分测试、IAM 联调与 CI
- [示例](examples/) —— 零售、便利店 Demo 与 TPC-DS 模型
- [决策记录（ADR）](docs/decisions/README.md) —— 40 条设计决策的索引

## 本体层

Ossie 的本体层实现了**子类型闭包**：按父概念筛选自动含子概念。

```yaml
# 本体
ontology:
  - {concept: Dept, type: EntityType}
  - {concept: TechDept, type: EntityType, extends: [Dept]}
  - {concept: RndDept, type: EntityType, extends: [TechDept]}

# 模型里给字段声明概念归属（用 nonportable_extensions，不改 core spec）
fields:
  - name: category
    expression: {sql: category}
    nonportable_extensions:
      - vendor_name: cairn
        data: {concept: Dept}
```

```bash
export CAIRN_ONTOLOGY_FILE=/path/to/ontology.yaml
```

筛选 `category = 'TechDept'` 会编译成 `category IN ('TechDept', 'RndDept')` ——
**只含 TechDept 的子类型，不含兄弟分支**。

**不做** `derived_by` 字符串解析与 `identify_by`：前者表达的东西 Cairn 已经用
metric 与关系表达了，做出来会是第二个真相来源（ADR-0029）。

层级递归是另一回事，它做：在关系上声明 `data: {hierarchy: Dept}`，然后

```json
{"field": "costs.dept_id", "operator": "IN_SUBTREE", "value": "d2", "hierarchyConcept": "Dept"}
```

展开成一段递归 CTE。环靠 `UNION` 去重终止，不需要深度上限；Doris 不支持递归 CTE，
所以在**编译期**被拒绝为 `RECURSION_UNSUPPORTED`，而不是让库报语法错。

要在这类库上用层级，就在同一条关系上再声明一张**预先展开好的闭包表**：

```yaml
nonportable_extensions:
  - vendor_name: cairn
    data:
      hierarchy: Dept
      closure: dw.dept_closure        # 列名默认 ancestor / descendant
```

声明了就改走它（`SELECT descendant FROM dw.dept_closure WHERE ancestor = ?`），
一次普通子查询，与方言无关 —— 即使在支持递归的库上也不递归，那样两条路径
才能互相对照。表里每行 `(ancestor, descendant)` 表示「前者是后者的祖先**或自己**」，
所以每个节点都要有自反行，并且要存任意深度的祖孙关系。
这三条在发布前用真库验，缺了会拦下发布（ADR-0030）。

本体可以在配置台的「本体」页编辑、按版本发布（ADR-0014）。发布后：
- 模型详情页显示每个声明概念的字段**是否真的生效**
- 「声明了但本体里没有」会标红 —— 那是静默失效，比没声明更危险
- **发布模型时**会拦：有字段挂在生效本体里不存在的概念上就返回 422
  `dangling_concept`（ADR-0018）
  - 只在**本体能力已启用**时检查：库里发布过本体版本，或配了
    `CAIRN_ONTOLOGY_FILE`
  - 从未用过本体的部署不受影响 —— 模型可以声明概念而不报错
- 概念列表带 `refCount` / `refs` —— 删概念前能看到被哪些字段引用
- **本体发布只报告影响面，不拦截**（ADR-0019）：响应里的
  `affectedModels` / `affectedFieldCount` 列出这次发布会破坏哪些已发布模型；
  有影响时还会打 WARN 日志
- 已产生的悬空引用（模型发布后本体删了概念）在 `/api/v1/concepts` 的
  `dangling` 里逐字段可查：哪个模型的哪个字段挂在哪个不存在的概念上
- **多个本体并存时，最近发布的那个生效**（ADR-0020）。列表页标「生效中」
  / 「未生效」，详情页在未生效时告诉你去哪儿看。
  重启不会切换生效本体 —— 发布时与重启后用的是同一条规则

> 为什么模型侧拦、本体侧不拦：模型声明了不存在的概念，是模型自己的文档
> 不自洽；而本体删一个被引用的概念，本体自己是对的，只是和别人不一致。
> 反向拦截会让一个不再维护的模型永久锁死某个概念 —— 代价远高于收益。

> 为什么发布时要拦：拼错概念名不会有任何报错。编译期闭包退化成
> 恒等变换，查询照跑，只是「筛父概念自动含子类型」悄悄失效 ——
> 用户拿到「只筛了一个值」的结果，却以为是整棵子树。

## 配置管理台

模型可以存在库里，用 Web 界面编辑、体检、预览、发布：

```bash
# Cairn 统一库（模型、本体、策略、数据源注册表、审计）—— spring.datasource.*
export SPRING_DATASOURCE_URL='jdbc:mysql://127.0.0.1:3306/cairn'
export SPRING_DATASOURCE_USERNAME=root SPRING_DATASOURCE_PASSWORD=...
export CAIRN_MASTER_KEY='<Base64 32 字节>'   # 加密数据源密码
# 业务库（/query 执行）—— 等价于 application.yml 的 cairn.jdbc.*
export CAIRN_JDBC_URL='jdbc:mysql://127.0.0.1:3306/mydb'
export CAIRN_JDBC_DIALECT=mysql

# 前端产物用内容哈希命名（index-abc123.js）。不清空就再拷贝，
# 旧文件会一起留在 resources 里、被打进 jar —— 每次构建多一份。
cd cairn-console && npm run build
rm -rf ../cairn-app-web/src/main/resources/console
mkdir -p ../cairn-app-web/src/main/resources/console
cp -r dist/* ../cairn-app-web/src/main/resources/console/

# 按 JDBC URL 推断方言；MySQL / PostgreSQL / Doris 都支持
./bin/cairn serve --port 8080
# 配置台 http://127.0.0.1:8080/console/models
# 查询端点同端口：POST http://127.0.0.1:8080/query
```

**关键约束**：编辑产生新版本，**发布后查询才会用它**。草稿不能查询，
预览只返回 SQL 不返回数据（ADR-0010）。

配置台有八页，分两组：

**语义层** —— 模型、本体、血缘、试查
**治理** —— 权限策略、审计、治理、数据源

「治理」页回答的是「这些数还有人管着吗」：每个已发布模型的健康度、体检
变化通知、指标责任人、协作评论。

```bash
# 跑一轮体检（cron 里定时调它，把 notifications 转到你的通知渠道）
curl -s -X POST http://127.0.0.1:8080/api/v1/health/run

# 当前健康度
curl -s http://127.0.0.1:8080/api/v1/health
```
顶栏的 **⌘K / Ctrl+K** 跨模型搜指标、表、字段。

| 页 | 回答的问题 |
|---|---|
| 模型 | 有哪些模型、哪个能查、改一版会怎样 |
| 本体 | 业务概念的层级，按父概念筛选自动展开 |
| 血缘 | 改一列会影响谁（单模型 + 跨模型） |
| 试查 | 这么配能查出来吗、这个身份能看到什么 |
| 权限策略 | 谁能查什么。默认拒绝，保存即生效，带**试算** |
| 审计 | 谁在什么时候查了什么、结果如何 |
| 治理 | 健康度、体检通知、指标责任人、协作评论 |
| 数据源 | 连哪里、连接池参数、密码（主密钥加密后落库） |

从零走一遍完整流程（建模型 → 体检 → 预览 → 发布 → 本体 → 概念归属 → 查询），
见 [docs/sop.md](docs/sop.md)。

### 权限策略

策略是一份 YAML（或 JSON），存在配置库里，界面上可改、可试算、保存后热生效：

```yaml
default: deny          # 默认拒绝：没被放行的，一律看不到

rules:
  - name: 销售看 orders
    roles: [sales]
    dataset: orders
    effect: allow
    mask: [orders.amount]        # 金额脱敏

  - name: 销售只看本区域客户
    roles: [sales]
    dataset: customers
    effect: allow
    rows:
      - field: customers.region
        operator: EQ
        value: $attr.region      # 从调用方身份取，取不到就拒绝
```

两条容易踩的坑，界面会当场指出来：

- **规则按顺序匹配，第一条命中即生效。** 把「脱敏」写成第二条会被前一条挡住 ——
  结果是金额没被遮，而写的人以为遮了。配置台会把这种「永远不会生效」的规则报出来。
- **行级条件的字段必须属于那条规则的表。** 写 `dataset: orders` 却用
  `customers.region` 过滤，查询会报 `POLICY_MISCONFIGURED`。试算会直接告诉你
  哪个字段不存在。

### 数据源

数据源可以从环境变量搬到配置库（`/console/datasources`）。每个数据源可以有
**自己的方言**，一个部署里同时连 MySQL 与 PG 时用得上。

**密码在配置台填写，由服务端用主密钥（`CAIRN_MASTER_KEY`）AES-256-GCM 加密后落库**
（`cairn_datasource.password_enc`）；接口与页面永不回显明文或密文，只返回是否已设置。
每个数据源的连接池参数（最大连接数、最小空闲、超时等）也在登记/编辑时一起配置。
旧的 `CAIRN_DS_<NAME>_PASSWORD` 环境变量已移除。

名字必须与模型里 `source` 的**前缀**一致（`source: cairn_retail.orders`
的前缀是 `cairn_retail`，不是模型名）。对不上时查询报 `datasource_missing`，
配置台会把未登记的前缀列出来。

登记、修改、改名、删除数据源后，连接池立即按注册表重建并原子替换（新池建好后切旧池），
`/query`、发布前表/闭包表校验**无需重启**即可使用新配置；多实例时其他实例在
下一个请求前/轮询间隔内自动重建（ADR-0039）。

### 审计

`/console/audit` 回答「谁在什么时候查了什么」。只记意图与事实，
不记返回数据；筛选条件的**字段名**会记，**值不记**。

审计表不可用时页面会明确说「查不到」，而不是显示一个空列表 ——
后者在合规场景下会得出「这段时间没人查过」这种错误结论。

审计页还带**拒绝统计面板**（`GET /api/v1/audit/rejection-stats?days=7`，同一结构也可通过
MCP 工具 `rejection_stats` 获取）：按拒绝原因聚合最近 N 天的被拒查询，带上 `fixableBy`
（谁来修）、修复建议与受影响的 relationship —— 把拒绝变成模型修复清单。

旧版独立审计库里的 `cairn_audit` 数据：给服务端配置
`CAIRN_LEGACY_AUDIT_JDBC_URL`（及可选 `_USER` / `_PASSWORD`）启动时会按 `trace_id`
幂等迁移；也可用 `scripts/migrate-legacy-audit.sql` 手工迁移。确认迁完后移除这些变量。

### 接入 IAM（iam-platform，可选）

默认 `cairn.iam.enabled=false`：行为与旧版一致 —— `X-Cairn-*` 身份头、配置台无登录，
**必须部署在内网/反向代理认证之后**。开启后：

- **浏览器**：`/console/**` 未登录跳 `/bff/login` → IAM 登录（授权码 + PKCE）→
  回调 `/bff/callback`，令牌只留服务端，浏览器只有 `CAIRN_SESSION` 会话 Cookie
  （存 Redis）；顶栏显示 IAM 显示名/角色，退出会清本地会话（同主机反代时同时注销 IAM SSO）。
- **脚本/服务**：`Authorization: Bearer <IAM opaque token>` 经 `IAM /iam/principal` 内省；
  `X-Cairn-*` 头与试查请求体里的 `user/roles/attrs` 被**完全忽略**。
- **权限**：8 个页面码与 9 个操作码（`cairn.page.*` / `cairn.action.*`）启动时上报 IAM，
  审核后分配给角色；`super_admin` 角色与 `PERM_cairn.*` 通配自动放行。
  接口用 `@PreAuthorize("@perm.has(...)")` 做 fail-closed 校验，控制台按权限显隐导航与按钮。
- **数据范围**：`org_code_paths` 等组织属性进入 `Principal.attrs`，策略可用
  `operator: STARTS_WITH, value: $attr.org_code_paths`；可选 `cairn.iam.data-sources`
  把模型数据集映射到 IAM DATA 维度（IAM 返回 403/异常时拒绝查询，不退化成不过滤）。
- **失败绝不降级为放行**：无令牌 401、无权限 403、IAM 不可用 503 `iam_unavailable`。

前置：`iam-client` 不在 Maven 中央仓库，首次构建先从上游仓库安装（CI 已自动执行）：

```bash
git clone --depth 1 https://github.com/ai-data-org/iam-platform.git /tmp/iam-platform
cd /tmp/iam-platform && mvn -B -q -DskipTests install -pl iam-client -am
```

在 IAM 管理台登记两个客户端后，用环境变量启动（**密钥不要写进仓库或命令行历史**）：

| 环境变量 | 说明 |
|---|---|
| `CAIRN_IAM_ENABLED` | `true` 开启；默认 `false` |
| `IAM_BASE_URL` | IAM 地址，默认 `http://127.0.0.1:9000` |
| `IAM_BFF_ID` / `IAM_BFF_SECRET` | 网页应用（`cairn-app`，WEB_APP，PKCE）的 clientId / secret |
| `IAM_BFF_REDIRECT_URI` | 默认 `http://127.0.0.1:18090/bff/callback`（需与 IAM 登记一致） |
| `IAM_RESOURCE_ID` / `IAM_RESOURCE_SECRET` | 服务客户端（`cairn-resource-server`，SERVICE，scopes `iam.permission.report`、`iam.principal`、`iam.data.scope`） |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | 会话与内省缓存；无 Redis 可临时 `CAIRN_IAM_SESSION_STORE=memory` |

```bash
CAIRN_IAM_ENABLED=true IAM_BASE_URL=http://127.0.0.1:9000 \
IAM_BFF_ID=cairn-app IAM_BFF_SECRET=... IAM_RESOURCE_ID=cairn-resource-server IAM_RESOURCE_SECRET=... \
bin/cairn serve --port 18090
```

完整的本地联调步骤（Redis + IAM 9000 + 登记 + 启动 + 浏览器登录 + Bearer 验收）见
[ADR-0038](docs/decisions/0038-iam-integration.md) 与 [docs/local-dev.md](docs/local-dev.md)。
仓库根目录的 [`.env.example`](.env.example) 只列变量名与占位符，可复制到被 gitignore 的
`.env` 后填入真实值。MCP 的 HTTP/SSE 端点与 `/query` 共用 IAM 认证与数据范围闸门；
stdio MCP 不经过 IAM，见 ADR-0038「MCP」一节与 [ADR-0040](docs/decisions/0040-mcp-http-transport.md)。

### Docker

```bash
docker compose up -d
# 配置台 http://localhost:8080/console/
```

compose 起一个 MySQL（Cairn 统一库 `cairn` + 零售演示库 `cairn_retail`）加一个 Cairn。
compose 里 IAM 默认关闭（配置台无登录，仅限本地）；要接 IAM 时按上文「接入 IAM」注入环境变量
（容器内需能访问 `IAM_BASE_URL` 与 Redis，并把 `IAM_BFF_REDIRECT_URI` 改成浏览器实际访问的地址）。
首次启动**什么都不能查** —— 没有已发布模型，也没有权限策略。去配置台
发布一个模型、配一条策略，然后才查得到。

## Agent 接入（MCP）

MCP 有两种接入方式，9 个工具相同：

- **HTTP / SSE（Web 进程内置，推荐远程接入）**：Streamable HTTP 端点 `http://<host>:8080/mcp`
  （2025-03-26），旧客户端用 `http://<host>:8080/sse` + `/mcp/message`（2024-11-05）。
  服务名为 `default` 的已发布模型，复用配置台的数据源、策略与审计，工具调用写入
  `cairn_audit`；身份随 `/query`（IAM 模式 `Authorization: Bearer …`，关闭时 `X-Cairn-*` 头）。
  `CAIRN_MCP_ENABLED=false` 可关闭，`CAIRN_MCP_SSE_ENABLED=false` 只保留 `/mcp`。
  详见 [docs/getting-started.md §8.2](docs/getting-started.md) 与 [ADR-0040](docs/decisions/0040-mcp-http-transport.md)。

  客户端（Claude Code / 支持 Streamable HTTP 的 MCP 客户端）配置示例：

  ```json
  {
    "mcpServers": {
      "cairn": {
        "type": "http",
        "url": "http://127.0.0.1:8080/mcp",
        "headers": { "Authorization": "Bearer <IAM opaque token>" }
      }
    }
  }
  ```

- **stdio（本地子进程）**：Claude Desktop / Claude Code 可直接接：

```bash
# 与配置台同一份（从 Cairn 统一库取「default」当前发布的版本）
export SPRING_DATASOURCE_URL='jdbc:mysql://127.0.0.1:3306/cairn'
export SPRING_DATASOURCE_USERNAME=root SPRING_DATASOURCE_PASSWORD=...
./bin/cairn mcp --open
```

客户端配置（Claude Desktop 的 `claude_desktop_config.json`）：

```json
{
  "mcpServers": {
    "cairn": {
      "command": "/path/to/cairn/bin/cairn",
      "args": ["mcp", "--open"],
      "env": {
        "SPRING_DATASOURCE_URL": "jdbc:mysql://127.0.0.1:3306/cairn",
        "SPRING_DATASOURCE_USERNAME": "root",
        "SPRING_DATASOURCE_PASSWORD": "...",
        "CAIRN_JDBC_URL": "jdbc:mysql://127.0.0.1:3306/mydb",
        "CAIRN_JDBC_USER": "root",
        "CAIRN_JDBC_PASSWORD": "..."
      }
    }
  }
}
```

九个工具：

| 工具 | 作用 | 与「只有 REST」的差异 |
|---|---|---|
| `list_metrics` | 列出指标 | 带所属表、可加性、是否无权限 |
| `describe_metric` | 单个指标的完整说明 | 同时给出安全/不安全的维度与原因 |
| `get_dimensions` | 某指标能安全组合的维度 | **只返回能编译通过的** —— 把不确定性挡在 agent 决策之前 |
| `query_metrics` | 执行 | 拒绝时返回可重试的替代方案，结果带证据包 |
| `explain_rejection` | 解释上一次为什么拒绝 | Cairn 独有 |
| `rejection_stats` | 最近 N 天拒绝按原因聚合（fixableBy / 修复建议 / 受影响关系） | 把拒绝变成模型修复清单 |
| `lineage` | 指标从哪里来 | 读哪些物理表、语义 dataset、字段 |
| `field_impact` | 改一个字段会影响谁 | 受影响指标 + 字段用在哪些关系 |
| `join_paths` | 两张表之间有哪些 join 路径 | 每条路径是否放大行数与安全证明 |

`get_dimensions` 的「安全」是**逐个维度真编译一次**得出的，
不是另写一套判定 —— 两条规则迟早会分歧，而分歧的表现是
「agent 被告知安全、真查却被拒绝」。

`query_metrics` **不接受任意 SQL**，只有指标 + 维度 + 筛选（ADR-0008），
并支持 `timeRange`（时间范围 `{field, from, to}`）与 `orderBy`（`[{field, direction}]`）——
两个端点（`/compile`、`/query`）同样支持这两个键。

> stdio 模式下 stdout 是协议通道。本模块的 logback 配置把所有日志（含
> logback 自身的状态输出）转到 stderr —— 一行日志混进去客户端就报 parse error。
> 有一条回归测试守着这个行为。

## 许可

本项目采用 [Apache License 2.0](LICENSE) 许可。你可以自由使用、修改和分发，
包括商业用途；分发时请保留版权与许可声明，并参见 [NOTICE](NOTICE) 中的第三方归属说明。

提交 Pull Request 即表示你同意以 Apache License 2.0 许可贡献你的代码（inbound = outbound）。
