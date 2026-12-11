# Cairn

**一个只输出可证明正确的数字的语义层。**

Cairn（石堆路标）是登山者在没有路的地方堆起来的方向标记。每一堆都是一个人放上去的，
后来的人靠它判断哪条路走得通。它的反面是：另一条看起来一模一样的岔路，尽头是悬崖。

这个项目处理的就是语义层里那条「看起来一样、尽头是错数字」的岔路。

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
| **Agent 接入** | MCP server（`list_metrics` / `describe_metric` / `get_dimensions` / `query_metrics` / `explain_rejection`） | MCP 已是 agent 接语义层的事实标准 |
| **正确性** | 基数感知的 join 规划 + fan/chasm trap 判定 | **这是 Cairn 的核心差异，也是唯一值得重写的部分** |

Cairn 不打算替代 MetricFlow 或 Cube。它瞄准的是：**当有人需要一个能对数字负责的
执行引擎时，有一个用 Java 写、可以嵌进 JVM 服务、且默认拒绝不确定性的选择。**

---

## 设计上的三个硬约束

### 1. 每个关系必须声明基数

现有实现（包括作者之前的项目）里，表关联只记 `LEFT JOIN` / `INNER JOIN`，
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
- **归因路径** ❌：`derived_by` 的递归展开**未实现**。三方言的递归 CTE 语义不一致，
  做一半会在某个库上静默返回错误的闭包。这一版明确报「不支持」，而不是给半成品

---

## 项目结构

```
cairn/
├── cairn-spec/        Ossie 文档 → 校验 → 语义图 → 查询 IR → 多方言 SQL
│                      （纯库，无 Spring，可嵌入任何 JVM 服务）
├── cairn-runtime/     服务层：HTTP / JDBC 接口、行列级权限、审计
├── cairn-ontology/    本体推理：子类型闭包（递归派生推迟，见 ADR-0013）
└── cairn-mcp/         MCP server（stdio）：list_metrics / describe_metric /
                       get_dimensions / query_metrics / explain_rejection
```

第一版覆盖全部四个模块，但**深度递进**：spec 的内核要能过正确性测试，
runtime、配置台与 MCP 已可用，本体只做子类型闭包。

---

## 状态

**M0–M5 + 本体子类型闭包 + 配置台** 已完成：

- 加载 → 权限 → 规划 → 生成 SQL，带 HTTP 服务
- 配置管理台（模型/本体编辑、体检、预览、发布、影响面回放）
- 本体子类型闭包（`extends`），按父概念筛选自动展开
- MCP server（stdio），5 个工具，`get_dimensions` 只返回安全维度

**未完成**：M7 递归派生（ADR-0013 主动推迟）。

```bash
./bin/cairn load examples/tpcds.yaml          # 打印结构摘要
./bin/cairn lint examples/tpcds.yaml          # 找出会让查询被拒的配置缺失
./bin/cairn plan examples/tpcds.yaml \
  --metrics total_sales --by customer.c_customer_id \
  --sql --dialect postgresql                  # 规划 + 生成 SQL
```

`plan` 的退出码：0 规划成功，2 被拒（会打印原因与替代方案）。

HTTP 服务。`/compile` 只生成 SQL，`/query` 连库执行并返回数据。

数据源从环境变量读（**密码不要进命令行**）：

```bash
export CAIRN_JDBC_URL='jdbc:mysql://127.0.0.1:3306/mydb'
export CAIRN_JDBC_DIALECT=mysql      # mysql / postgresql / doris
export CAIRN_JDBC_USER=root
export CAIRN_JDBC_PASSWORD=...
./bin/cairn serve examples/minimal.yaml --port 8080 --open
```

`/query` **只接受指标 + 维度 + 筛选，不接受任意 SQL** ——
留一个 SQL 旁路会让基数判定与行级权限同时失效（ADR-0008）。

连接用 HikariCP 池化。审计可选，配了就写库：

```bash
export CAIRN_AUDIT_JDBC_URL='jdbc:mysql://127.0.0.1:3306/cairn_audit'  # 不要与业务库同一个
export CAIRN_AUDIT_JDBC_USER=root CAIRN_AUDIT_JDBC_PASSWORD=...
export CAIRN_AUDIT_SENSITIVE_FIELDS=phone,id_card   # 这些字段的筛选值在审计里脱敏
```

审计记录**查询意图与执行事实，不记录返回数据**（ADR-0009）。

**发布前的影响面分析**：用最近 N 天的历史查询回放新版本，看哪些从「能查」
变成「被拒」（ADR-0011）。只编译不执行 —— 关心的是「能不能查」，不是「查出什么」。

```
POST /admin/versions/{id}/impact?days=7&limit=200
→ {"regressions":[{"shape":"revenue | customers.region","count":12,
                   "reason":"MISSING_CARDINALITY"}], "fixes":[...]}
```

日志用 slf4j + logback（ADR-0012）。级别用环境变量调：

```bash
export CAIRN_LOG_LEVEL=DEBUG   # 默认 INFO
```

连接池大小可配 —— 合适的值取决于「几个实例 × 数据库能承受多少连接」：

```bash
export CAIRN_POOL_SIZE=10                    # 业务库
export CAIRN_POOL_MIN_IDLE=2
export CAIRN_POOL_CONNECTION_TIMEOUT_MS=10000
export CAIRN_POOL_IDLE_TIMEOUT_MS=600000
export CAIRN_POOL_MAX_LIFETIME_MS=1800000
export CAIRN_AUDIT_CONNECTION_TIMEOUT_MS=5000  # 审计库（池 4）
```

本地开发用 `--open`，生产需自己实现策略：

```bash
./bin/cairn serve examples/minimal.yaml --port 8080 --open

curl -X POST localhost:8080/compile \
  -H 'Content-Type: application/json' \
  -H 'X-Cairn-User: u1' -H 'X-Cairn-Attr-region: %E5%8D%8E%E4%B8%9C' \
  -d '{"metrics":["revenue"],"groupBy":["customers.region"]}'
```

返回 `{"status":"compiled","sql":...,"params":[...]}` 或
`{"status":"rejected","reason":...,"diagnostics":[...],"alternatives":[...]}`。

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

- [设计稿](docs/design.md) —— 完整架构与取舍
- [与 Datus-agent 的对比](docs/datus-comparison.md) —— 同一条赛道，两种正确性立场
- [Agent 路线](docs/agent-roadmap.md) —— 从「能对数字负责」到「agent 用得对」
- [ADR 0001](docs/decisions/0001-correctness-first.md) —— 为什么正确性优先于覆盖率
- [ADR 0002](docs/decisions/0002-ossie-as-model-format.md) —— 为什么用 Ossie 而不是自造格式
- [ADR 0003](docs/decisions/0003-cardinality-as-precondition.md) —— 缺基数为什么拒绝而不是默认
- [ADR 0004](docs/decisions/0004-planner-before-renderer.md) —— 为什么先做规划器再做渲染
- [ADR 0005](docs/decisions/0005-differential-testing-on-real-mysql.md) —— 差分测试为什么跑真库而不是 H2
- [ADR 0006](docs/decisions/0006-self-join-roles.md) —— 自关联为什么按「关系角色」分别名
- [ADR 0007](docs/decisions/0007-permissions-at-compile-time.md) —— 权限为什么在编译期生效、默认拒绝
- [ADR 0008](docs/decisions/0008-execute-compiled-only.md) —— /query 为什么只执行编译产物
- [ADR 0009](docs/decisions/0009-audit-intent-not-results.md) —— 审计为什么只记意图不记数据
- [ADR 0010](docs/decisions/0010-web-config-store.md) —— 配置存库、版本不可变、草稿不出数据
- [ADR 0011](docs/decisions/0011-release-impact-analysis.md) —— 发布影响面 = 用历史查询回放新版本
- [ADR 0012](docs/decisions/0012-use-slf4j-logback.md) —— 日志为什么换成 slf4j + logback
- [ADR 0013](docs/decisions/0013-ontology-scope.md) —— 本体层这版做子类型闭包，递归推迟
- [ADR 0014](docs/decisions/0014-ontology-in-store.md) —— 本体与模型同库存储，各自独立版本
- [ADR 0016](docs/decisions/0016-mcp-layer.md) —— MCP：安全判定靠真编译、stdout 纪律、无数据源也能接
- [ADR 0017](docs/decisions/0017-coverage-gate-and-ci.md) —— 覆盖率门禁按模块设，CI 必须真跑差分测试
- [ADR 0018](docs/decisions/0018-concept-references.md) —— 概念归属发布时校验，引用计数用扫描不存表
- [ADR 0019](docs/decisions/0019-ontology-publish-impact.md) —— 本体发布只报告影响面，不拦截
- [ADR 0020](docs/decisions/0020-active-ontology-selection.md) —— 多个本体并存时，最近发布的那个生效
- [ADR 0021](docs/decisions/0021-form-and-yaml-dual-mode.md) —— 表单与 YAML 双模式编辑，接受注释损失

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

这版**不做**递归派生（`derived_by`）与 `identify_by`：三方言的递归 CTE 语义不一致，
做一半会在某个库上静默返回错误闭包（ADR-0013）。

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
- 已产生的悬空引用（模型发布后本体删了概念）在 `/admin/concepts` 的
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
# 配置库（模型与版本）
export CAIRN_STORE_JDBC_URL='jdbc:mysql://127.0.0.1:3306/cairn_store'
export CAIRN_STORE_JDBC_USER=root CAIRN_STORE_JDBC_PASSWORD=...
# 业务库（/query 执行）
export CAIRN_JDBC_URL='jdbc:mysql://127.0.0.1:3306/mydb'
export CAIRN_JDBC_DIALECT=mysql

# 前端产物用内容哈希命名（index-abc123.js）。不清空就再拷贝，
# 旧文件会一起留在 resources 里、被打进 jar —— 每次构建多一份。
cd cairn-console && npm run build
rm -rf ../cairn-runtime/src/main/resources/console
mkdir -p ../cairn-runtime/src/main/resources/console
cp -r dist/* ../cairn-runtime/src/main/resources/console/

./bin/cairn serve --store --port 8080 --console-port 8081
# 配置台 http://127.0.0.1:8081/console/models
```

**关键约束**：编辑产生新版本，**发布后查询才会用它**。草稿不能查询，
预览只返回 SQL 不返回数据（ADR-0010）。

从零走一遍完整流程（建模型 → 体检 → 预览 → 发布 → 本体 → 概念归属 → 查询），
见 [docs/sop.md](docs/sop.md)。

## Agent 接入（MCP）

MCP server 走 stdio，Claude Desktop / Claude Code 可直接接：

```bash
# 从文件加载模型
./bin/cairn mcp --model examples/minimal.yaml --open

# 或与配置台同一份（从配置库取「default」当前发布的版本）
export CAIRN_STORE_JDBC_URL='jdbc:mysql://127.0.0.1:3306/cairn_store'
./bin/cairn mcp --store --open
```

客户端配置（Claude Desktop 的 `claude_desktop_config.json`）：

```json
{
  "mcpServers": {
    "cairn": {
      "command": "/path/to/cairn/bin/cairn",
      "args": ["mcp", "--model", "/path/to/model.yaml", "--open"],
      "env": {
        "CAIRN_JDBC_URL": "jdbc:mysql://127.0.0.1:3306/mydb",
        "CAIRN_JDBC_USER": "root",
        "CAIRN_JDBC_PASSWORD": "..."
      }
    }
  }
}
```

五个工具：

| 工具 | 作用 | 与「只有 REST」的差异 |
|---|---|---|
| `list_metrics` | 列出指标 | 带所属表、可加性、是否无权限 |
| `describe_metric` | 单个指标的完整说明 | 同时给出安全/不安全的维度与原因 |
| `get_dimensions` | 某指标能安全组合的维度 | **只返回能编译通过的** —— 把不确定性挡在 agent 决策之前 |
| `query_metrics` | 执行 | 拒绝时返回可重试的替代方案 |
| `explain_rejection` | 解释上一次为什么拒绝 | Cairn 独有 |

`get_dimensions` 的「安全」是**逐个维度真编译一次**得出的，
不是另写一套判定 —— 两条规则迟早会分歧，而分歧的表现是
「agent 被告知安全、真查却被拒绝」。

`query_metrics` **不接受任意 SQL**，只有指标 + 维度 + 筛选（ADR-0008）。

> stdio 模式下 stdout 是协议通道。本模块的 logback 配置把所有日志（含
> logback 自身的状态输出）转到 stderr —— 一行日志混进去客户端就报 parse error。
> 有一条回归测试守着这个行为。

## 许可

Apache License 2.0
