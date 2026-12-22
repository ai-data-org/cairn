# Cairn 上手指南

> 面向**第一次接触 Cairn 的使用者**：用最短的时间把服务跑起来、把模型发布出去、
> 在浏览器里走完一遍核心流程，并且知道每一步「为什么」。
>
> 读完这一篇，你应该能独立完成：**建模型 → 体检 → 预览 → 发布 → 建本体 →
> 配概念归属 → 配权限策略 → 试查 → 看审计与治理**。
> 更深入的从零步骤见 [SOP](sop.md)，完整设计取舍见 [设计稿](design.md) 与 [ADR 索引](decisions/README.md)。

---

## 目录

1. [Cairn 是什么（30 秒版）](#1-cairn-是什么30-秒版)
2. [核心概念](#2-核心概念)
3. [技术栈与模块](#3-技术栈与模块)
4. [五分钟跑起来](#4-五分钟跑起来)
5. [第一个端到端示例（retail）](#5-第一个端到端示例retail)
6. [Web 控制台操作 SOP](#6-web-控制台操作-sop)
7. [HTTP 查询 API 速查](#7-http-查询-api-速查)
8. [CLI 与 MCP 速查](#8-cli-与-mcp-速查)
9. [配置速查（环境变量）](#9-配置速查环境变量)
10. [可选：接入 IAM 登录](#10-可选接入-iam-登录)
11. [常见问题与排错](#11-常见问题与排错)
12. [上线前检查清单](#12-上线前检查清单)

---

## 1. Cairn 是什么（30 秒版）

Cairn 是一个**语义层**：把业务表 + 指标定义 + 关系基数编译成 SQL，并且
**只返回它能证明正确的数字**。

它的核心承诺只有一句：

> **证明不了正确的查询，返回错误（HTTP 422），不返回一个猜的数字。**

所以你会经常看到「被拒」——那**不是故障**，是它在替你挡住一个「数字看着对、实际错」
的结果。典型被拦住的错误：fan trap（一对多 join 把金额乘了 N 倍）、
chasm trap（两个事实表直接 join 互相乘）、跨粒度聚合不可加指标、
用了权限不允许的字段、脱敏列被拿来做分组/筛选。

它做的事：

| 能力 | 说明 |
|---|---|
| 模型加载与校验 | 直接读写 **Apache Ossie** 文档（`datasets` / `fields` / `relationships` / `metrics`） |
| 正确性规划 | 基数感知 join 规划、fan/chasm trap 判定、分治聚合（多个事实表各自汇总再合并） |
| 本体层 | 概念子类型闭包（筛父概念自动含子概念）+ 层级筛选（`IN_SUBTREE` / `IN_ANCESTORS`） |
| 权限策略 | 声明式 YAML，默认拒绝，按角色/表/指标/行级/脱敏判定，保存即生效 |
| 审计 | 记录谁在什么时候查了什么、结果如何（只记意图与事实，不记返回数据） |
| 证据包 | 每次成功的查询都附带「这个数字凭什么对」的逐条判定 |
| 配置管理台 | Vue 3 网页：模型、本体、血缘、试查、策略、审计、治理、数据源 |
| MCP 接入 | 9 个工具给 AI Agent 用；stdio 与 Web 进程内置的 HTTP/SSE（`/mcp`）两种传输 |

---

## 2. 核心概念

先记住这几个词，后面所有页面和接口都围绕它们：

| 概念 | 一句话 | 在哪里 |
|---|---|---|
| **模型（Model）** | 一份 Ossie 文档：数据集、字段、关系、指标。编辑产生版本，**发布后查询才用它** | 控制台「模型」页 |
| **草稿 / 发布** | 草稿可随便改、可体检、可预览 SQL（不执行）；发布切换查询端使用的版本 | 模型详情页 |
| **体检（Lint）** | 找出「会让查询被拒」的配置缺失（缺基数、悬挂概念等）。只建议，不自动改 | CLI `lint`、模型页「体检」 |
| **预览（Preview）** | 只编译出 SQL，不连业务库、不返回数据 | 模型详情页「预览」 |
| **本体（Ontology）** | 业务概念及父子关系（`extends`）。字段可归属到一个概念 | 控制台「本体」页 |
| **概念归属** | 给字段挂一个概念。筛父概念（`EQ 华东大区`）会自动展开成子概念值 | 模型详情页「概念归属」面板 |
| **层级关系** | 关系上声明 `hierarchy: Dept`，支持 `IN_SUBTREE` / `IN_ANCESTORS` | 模型 YAML 的关系定义 |
| **权限策略（Policy）** | YAML 规则：`default` + 有序 `rules`，第一条命中生效 | 控制台「权限策略」页 |
| **数据源（Datasource）** | 业务库连接。按模型 `source` 的**前缀**匹配（`cairn_retail.orders` → 前缀 `cairn_retail`） | 控制台「数据源」页 |
| **审计（Audit）** | 每次 `/compile`、`/query`、试查都留一条记录 | 控制台「审计」页、`cairn_audit` 表 |
| **证据包（Evidence）** | 成功查询附带的证明：哪些判定成立、是否被行级收窄、层级展开读了哪棵树 | `/query` 响应与试查页 |

一个关键规则：**同一个部署里，查询端和配置台共用一个 Spring 应用、一个端口、一个
Cairn 库**（默认 8080）。Cairn 库（模型、本体、策略、数据源注册表、审计）由
`spring.datasource.*` 指定，启动时自动建表。

---

## 3. 技术栈与模块

### 3.1 技术栈

| 层 | 选型 | 说明 |
|---|---|---|
| 语言 / 运行时 | **Java 21** | |
| 应用框架 | **Spring Boot 4.1.0**（Spring MVC，`spring-boot-starter-web`） | 单应用、单端口；含 validation、JDBC/HikariCP、actuator |
| JSON | **Jackson 3.1.x**（`tools.jackson`，注解仍为 `com.fasterxml.jackson.annotation`） | YAML 用 `jackson-dataformat-yaml` |
| 持久层 | **MyBatis-Plus 3.5.17**（`mybatis-plus-spring-boot4-starter`）+ HikariCP | 统一走 `@Mapper` + `BaseMapper` |
| 工具 | Lombok 1.18.44、SnakeYAML 2.6 | |
| 日志 | SLF4J 2.0.17 + Logback 1.5.34 | 级别用 `CAIRN_LOG_LEVEL` 调 |
| 认证（可选） | Spring Security + OAuth2 Resource Server/Client + Spring Data Redis + Spring Session Redis | 仅在 `CAIRN_IAM_ENABLED=true` 时启用 |
| IAM SDK | `com.liusongboyy.iam:iam-client:0.1.0-SNAPSHOT`（来自 [iam-platform](https://github.com/ai-data-org/iam-platform)，未发布到 Maven 中央仓库） | 构建前需先装一次，见 §4.2 |
| SQL 方言 | MySQL 8 / PostgreSQL 17 / Apache Doris | 业务库方言按 JDBC URL 推断，也可显式配置 |
| 驱动 | MySQL Connector/J、PostgreSQL JDBC（`cairn-common-exec` 运行时依赖） | 内核模块不依赖驱动 |
| 测试 | JUnit 5.11.4 + AssertJ 3.27 + JaCoCo（`mvn verify` 查覆盖率门禁） | 差分测试跑真实 MySQL / PostgreSQL |
| 控制台前端 | **Vue 3.5 + vue-router 4.5 + Vite 6 + TypeScript 5.7** | 产物打进 `cairn-app-web` 静态资源，访问 `/console/` |
| MCP | MCP Java SDK 0.17.2（`mcp-json-jackson3`） | stdio + Streamable HTTP（`/mcp`）+ 旧版 HTTP+SSE（`/sse`），9 个工具 |
| 容器 | 多阶段 Dockerfile：`node:22-alpine` → `maven:3.9-eclipse-temurin-21` → `eclipse-temurin:21-jre` | 非 root 运行，自带 `HEALTHCHECK` |

### 3.2 模块结构

```
cairn/
├── cairn-common-spec/        Ossie 文档 → 校验 → 语义图 → 查询 IR → 多方言 SQL
│                             （纯库，无 Spring，可嵌入任何 JVM 服务）
├── cairn-common-ontology/    本体推理：子类型闭包（层级递归见 ADR-0029）
├── cairn-common-exec/        SQL 执行、连接池、差分测试；数据库驱动只在这个模块里
├── cairn-app-web/            Spring Boot 应用：查询端点 + 配置台 + 静态资源 + MCP HTTP/SSE 端点
├── cairn-app-mcp/            MCP server（stdio 启动入口；工具实现在 cairn-app-web 共用）：
│                             list_metrics / describe_metric / get_dimensions / query_metrics /
│                             explain_rejection / rejection_stats / lineage / field_impact / join_paths
├── cairn-console/            配置台前端（Vue 3 + Vite + TypeScript）
├── examples/                 可运行示例：retail、c-store（便利店）、TPC-DS、minimal
├── docs/                     设计文档、SOP、本地开发、ADR
├── bin/                      启动脚本（cairn / doris-up / check-docs）
└── scripts/                  旧版审计库迁移 SQL
```

**边界是硬的**：`common-*` 不引 Spring Web，嵌进别人的 Spring 应用不会带进第二个内嵌容器；
`app-*` 是应用入口。

---

## 4. 五分钟跑起来

有两条路：**Docker Compose**（最省事，带演示数据）和**本地构建**（适合开发）。
两条路都只要求你有一个浏览器。

### 4.1 路线 A：Docker Compose（推荐第一次使用）

前置：Docker（含 compose 插件）。

```bash
git clone https://github.com/ai-data-org/cairn.git
cd cairn
docker compose up -d --build
```

它起两个容器：

| 容器 | 内容 |
|---|---|
| `cairn-mysql` | MySQL 8.4；建 `cairn`（Cairn 统一库，表结构由服务启动时幂等创建）和 `cairn_retail`（零售演示业务库，`examples/retail/01-demo-tables.sql` 灌好 5 张表） |
| `cairn` | Cairn 应用；`8080` 端口；镜像构建时会自动构建前端产物；`CAIRN_JDBC_URL` 兜底指向 `cairn_retail` |

等待就绪（首次要构建镜像，耐心一点）：

```bash
docker compose logs -f cairn
# 看到：Cairn 监听 :8080（查询 /compile /query /health 与配置台 /api/v1/** /console/**）
curl -s http://localhost:8080/health
# {"status":"ok"}
```

然后打开 **<http://localhost:8080/console/>**。

> ⚠️ **首次启动什么都不能查**。compose 没有加 `--open`，库是空的：
> 没有已发布模型、没有权限策略（默认全拒）。
> 按 [§5 第一个端到端示例](#5-第一个端到端示例retail) 在页面上发布 `retail` 模型、
> 配一条放行策略，就能查到数据了。
>
> compose 里的 `CAIRN_MASTER_KEY` 是一个固定的**演示密钥**，`MYSQL_ROOT_PASSWORD`
> 默认 `cairn`。生产部署一定要换掉：`openssl rand -base64 32` 生成主密钥，通过环境变量注入。

停止与清理：

```bash
docker compose down          # 停容器，保留数据卷
docker compose down -v       # 连数据卷一起删（会清空 Cairn 库与业务库）
```

### 4.2 路线 B：本地构建运行

#### 需要什么

| 依赖 | 版本 | 用途 |
|---|---|---|
| JDK | **21** | 编译与运行 |
| Maven | 3.9+ | 构建 |
| MySQL | **8.x**（8.4 验证） | Cairn 统一库 + 业务库（可以是同一实例的不同库） |
| Node.js | 20+（Docker 里用 22） | 只在需要重新构建控制台前端时 |
| Git | 任意 | 拉取 `iam-client` 上游源码（一次性） |

#### 第 1 步：装一次 `iam-client`

`cairn-app-web` 依赖 `iam-platform` 的 `iam-client`，它**不在 Maven 中央仓库**，
首次构建前必须从公开上游仓库装进本地 `~/.m2`（CI 和 Dockerfile 都是这么做的）：

```bash
git clone --depth 1 https://github.com/ai-data-org/iam-platform.git /tmp/iam-platform
cd /tmp/iam-platform && mvn -B -q -DskipTests install -pl iam-client -am
```

不需要任何凭据。装过一次后，除非清空 `~/.m2` 否则不用再跑。

#### 第 2 步：建库

```sql
CREATE DATABASE cairn       DEFAULT CHARSET utf8mb4;  -- Cairn 统一库（表结构启动时自动建）
CREATE DATABASE cairn_retail DEFAULT CHARSET utf8mb4; -- 演示业务库
```

```bash
# 业务演示表（建 cairn_retail 的 5 张表并灌数据）
mysql -uroot -p < examples/retail/01-demo-tables.sql
```

#### 第 3 步：构建

```bash
cd cairn
mvn -q clean install -DskipTests          # 编译后端全部模块
```

控制台前端产物不进版本库（`.gitignore` 忽略），需要构建并拷进 `cairn-app-web` 的资源目录：

```bash
cd cairn-console
npm ci
npm run build
# 产物文件名带内容哈希（index-<hash>.js）：不清空旧文件会让旧资源一直被打进 jar
rm -rf ../cairn-app-web/src/main/resources/console
mkdir -p ../cairn-app-web/src/main/resources/console
cp -r dist/* ../cairn-app-web/src/main/resources/console/
cd ..
mvn -q -pl cairn-app-web clean install -DskipTests   # 把前端产物打进 web 模块
```

> 只改后端不碰前端时不用重复构建前端；但**首次本地运行必须先构建前端**，
> 否则打开 `/console/` 会得到 503 `no_console`。

#### 第 4 步：启动

```bash
export SPRING_DATASOURCE_URL='jdbc:mysql://127.0.0.1:3306/cairn?allowPublicKeyRetrieval=true&useSSL=false'
export SPRING_DATASOURCE_USERNAME=root
export SPRING_DATASOURCE_PASSWORD='<你的密码>'
export CAIRN_MASTER_KEY="$(openssl rand -base64 32)"     # 或 CAIRN_MASTER_KEY_FILE

export CAIRN_JDBC_URL='jdbc:mysql://127.0.0.1:3306/cairn_retail?allowPublicKeyRetrieval=true&useSSL=false'
export CAIRN_JDBC_USER=root
export CAIRN_JDBC_PASSWORD='<你的密码>'
# 方言可不配，按 JDBC URL 推断：jdbc:mysql: → mysql / jdbc:postgresql: → postgresql / doris

./bin/cairn serve --port 8080
```

> **关于 `--open`**：`./bin/cairn serve --open` 使用全放行策略，**忽略库里保存的权限策略**，
> 只适用于本地开发。不加 `--open` 时按库里的策略判定；库是空的 → 全拒。
> 第一次想立刻看到数据，可以临时加 `--open`，或者在配置台配一条放行策略（§6.5）。
> 启动日志会打一条 WARN 提醒 `--open` 的风险。

`bin/cairn` 首次运行会自动用 Maven 编译所需模块并生成 `target/cp.txt` 类路径缓存。
**改过 `pom.xml` 后要先删掉旧缓存**：`rm -f cairn-app-web/target/cp.txt`。

#### 第 5 步：确认

```bash
curl -s http://127.0.0.1:8080/health              # {"status":"ok"}
curl -s http://127.0.0.1:8080/api/v1/meta         # {"code":200,...,"data":{"dialect":"mysql","iamEnabled":false}}
curl -s http://127.0.0.1:8080/models              # {"dynamic":true,"models":[]}  ← 还没发布任何模型
```

浏览器打开 **<http://127.0.0.1:8080/console/>**。

> 期望看到的启动日志（关键几行，措辞以实际输出为准）：
>
> ```
> Cairn 库表结构已就绪
> 权限策略：未配置（全拒）                ← 不加 --open 时；加了会打 WARN「--open 使用全放行策略…」
> 数据源来自注册表：[...]                 ← 注册表里有记录时；否则「数据源：[*]（mysql，池 10）」
> Cairn 监听 :8080（查询 /compile /query /health 与配置台 /api/v1/** /console/**）
> 本服务不做认证，配置台亦无登录。必须部署在内网或反向代理认证之后。
> ```
>
> 没有配业务库时会看到 `未配置数据源（cairn.jdbc.url / CAIRN_JDBC_URL …）`，
> 之后 `/query` 返回 503，只能用 `/compile`。

### 4.3 前端开发模式（可选）

改了 `cairn-console` 的代码想热更新时，可以不构建进后端，直接跑 Vite 开发服务器
（端口 5180，`base=/console/`，把 `/api/v1` 代理到 8080，`/bff`、`/oauth2` 代理到 18090）：

```bash
# 终端 1：启动后端（如上面第 4 步）
# 终端 2：
cd cairn-console
npm install
npm run dev
# 打开 http://127.0.0.1:5180/console/
```

类型检查与生产构建：`cd cairn-console && npm run build`（等价 `vue-tsc --noEmit && vite build`）。

---

## 5. 第一个端到端示例（retail）

这是一个 5 张表、4 个指标的零售案例，刻意包含三种经典错误场景：

1. `orders ↔ order_items` 一对多 → fan trap；
2. `orders` 与 `returns` 两个事实表共用客户维度 → chasm trap（Cairn 用分治聚合解决）；
3. `region` 挂在大区概念上 → 筛大区自动展开子区域。

数据已由 §4 准备好（`cairn_retail`）。**推荐的页面上操作顺序**：

### 5.1 建本体（先本体，后模型）

1. 打开 <http://127.0.0.1:8080/console/ontologies>；
2. 点右上角 **「新建本体」**，名字填 `retail_org`，说明填「零售业务的概念层级」，点 **「创建」**；
3. 进详情页，点 **「＋ 新草稿」**（或「创建第一个草稿」）；新建草稿默认是表单模式；
4. 切到 **YAML 模式**，把编辑器内容全选替换成 `examples/retail/02-ontology.yaml` 的内容；
5. 点 **「保存」**，再点 **「发布」** → 确认。

发布后标题旁出现绿色的 **「生效中」** 标签。这份本体声明了：

```
SuperRegion
├── 华东大区 ── 华东、华南
└── 北方大区 ── 华北
Category
├── 电子、家居、食品
```

### 5.2 建模型并发布

1. 打开 <http://127.0.0.1:8080/console/models>；
2. 点 **「新建模型」**，名字填 `retail`（规则：字母开头，字母/数字/下划线/短横，最长 64），说明随意，点创建；
3. 进详情页，点 **「＋ 新草稿」**，切到 **YAML 模式**，替换成 `examples/retail/03-model.yaml`；
4. 点 **「保存」**；
5. 点 **「体检」** → 应显示「没有会让查询被拒的问题。」（`ok: true`）；
6. 点 **「发布」** → 弹窗里确认（首次发布影响面显示「无法分析影响面」，正常）→ **「确认发布」**。

发布时服务端会做三项校验，不通过会返回明确错误码：

| 错误码 | 含义 | 修法 |
|---|---|---|
| `dangling_concept`（422） | 字段挂的概念在生效本体里不存在 | 先发布本体，或改概念名 |
| `missing_table`（422） | `source` 指向的表在业务库里不存在 | 检查库名/schema/表名，或先跑建表脚本 |
| `closure_table_broken`（422） | 层级关系声明的闭包表不完整 | 重跑闭包刷新作业，或去掉 closure 声明改走递归 |

没配业务库时表存在性校验会**跳过**并在提示里明说（不会假装校验过）。

### 5.3 查数据（用 curl 或控制台「试查」页）

```bash
curl -s -X POST http://127.0.0.1:8080/query \
  -H 'Content-Type: application/json' \
  -d '{"model":"retail","metrics":["revenue"],"groupBy":["customers.region"]}'
```

> `model` 不传时默认是字面量 `default`（启动时自动建的空占位模型），
> 所以查 `retail` **必须写 `"model":"retail"`**。

期望结果（`status: "executed"`）：

```
华东  1620.00
华南  1450.00
华北   150.00
```

**对着源表手算一遍**（`cairn_retail`）：

```sql
SELECT c.region, SUM(o.amount)
FROM cairn_retail.orders o
JOIN cairn_retail.customers c ON c.customer_id = o.customer_id
GROUP BY c.region;
```

三个进阶查询（都按 `"model":"retail"`）：

**① 分治聚合**（两个事实表各汇总再合并，`plan.aggregateLocality=true`）：

```bash
curl -s -X POST http://127.0.0.1:8080/query -H 'Content-Type: application/json' \
  -d '{"model":"retail","metrics":["revenue","units_sold"],"groupBy":["customers.region"]}'
```

**② 会被拒绝的查询**（HTTP 422，`status:"rejected"`, `reason:"UNSAFE_FANOUT"`）：

```bash
curl -s -X POST http://127.0.0.1:8080/query -H 'Content-Type: application/json' \
  -d '{"model":"retail","metrics":["revenue"],"groupBy":["order_items.quantity"]}'
```

响应里还有 `diagnostics`（为什么）、`alternatives`（可重试的替代查询）、
`fixableBy`（`AGENT` / `MODEL_AUTHOR` / `ADMIN`——谁来修）。
**被拒不是错误，是引擎拒绝了一个它证明不了正确的查询。**

**③ 本体闭包展开**（筛「华东大区」→ 自动展开成 `华东大区 / 华东 / 华南`）：

```bash
curl -s -X POST http://127.0.0.1:8080/query -H 'Content-Type: application/json' \
  -d '{"model":"retail","metrics":["revenue"],"groupBy":["customers.region"],
       "filters":[{"field":"customers.region","operator":"EQ","value":"华东大区"}]}'
```

期望只剩 华东 1620 / 华南 1450，SQL 的 `WHERE` 变成 `IN (?, ?, ?)`。
把值换成 `华东` 则只展开成 `IN (?)=('华东')`，**不含兄弟分支**。

### 5.4 配一条放行策略（不加 `--open` 时）

§4 的 compose/本地启动默认是「未配置策略 → 全拒」。在控制台 **权限策略** 页点
**「新增规则」** 新增一条：规则名随意、角色留空（所有人）、表 `customers`… 实际上要放行
查询用到的表；最简单的做法是点 **「编辑 YAML」**，粘贴：

```yaml
default: deny
rules:
  - name: 所有人可查零售模型
    dataset: orders
    effect: allow
  - name: 可查明细
    dataset: order_items
    effect: allow
  - name: 可查客户维度
    dataset: customers
    effect: allow
  - name: 可查退货
    dataset: returns
    effect: allow
  - name: 可查商品维度
    dataset: products
    effect: allow
```

保存后**立即生效，不需要重启**。或者你在本地只是试用，重启时加 `--open`。

> 策略匹配规则是「**第一条命中的规则生效**」；规则可以按 `roles`、`dataset`、`metric` 限定，
> `deny` 可以精确拒绝某个指标/表。详见 §6.5。

---

## 6. Web 控制台操作 SOP

### 6.0 界面总览

- 地址：`http://<host>:8080/console/`（`/console` 会 302 到 `/console/`）。
- **左侧导航**分两组：
  - 语义层：**模型**、**本体**、**血缘**、**试查**
  - 治理：**权限策略**、**审计**、**治理**、**数据源**
- **顶栏**：面包屑 `Cairn / <当前区块>`；全局搜索 **⌘K / Ctrl+K**
  （只搜**已发布**模型的指标/表/字段/概念，命中类型 `METRIC 指标 / DATASET 表 / FIELD 字段 / CONCEPT 概念`，
  点击跳到 `/models/:name`）；右上角是登录身份（IAM 模式）或「退出」按钮。
- **未启用 IAM 时**（默认）：侧栏底部显示「未启用登录 · 部署在内网之后」，**控制台无登录**，
  所有按钮可见。**不要把它暴露到公网**；需要认证就按 §10 开启 IAM 或把整个服务放在反代认证之后。
- **IAM 模式**：顶栏显示显示名与角色，侧栏按 `cairn.page.*` 权限显隐（没权限的页面深链接会被
  重定向到第一个有权限的页面），写操作按钮按 `cairn.action.*` 显隐。
- 多个编辑页右上角有 **「操作人」** 输入框（非 IAM 模式可填，会记入审计；IAM 模式下只显示登录身份）。

---

### 6.1 模型列表页 `/console/models`

**这一页回答「有哪些模型、哪个能查」。**

- 顶部四张统计卡（点击即筛选，再点取消）：**模型总数 / 已发布（可查询）/ 未发布（查询端用不了）/ 有草稿待发布**。
- 工具栏：按模型名或说明搜索、按状态筛选、清空筛选、计数；分页默认每页 10 条（服务端筛选与分页）。
- **新建模型**：右上角「新建模型」→ 填名字与说明 → 创建。创建时会自动生成一个占位草稿
  （`source: your_schema.your_table`——**不改就发布会被拒 `missing_table`**）；创建后列表会刷新，点「打开」进入详情页。
- **删除**：软删除，不可撤销。弹窗会提示后果：**已发布过的模型删掉后，`/query` 会开始返回
  `409 model_not_published`**，发布历史仍留在数据库里。
- 列表列：名称、说明、状态（`已发布 vN` / `未发布` / `N 个草稿`）、版本数、最后发布、最后改动、操作（打开、血缘〔仅已发布〕、删除）。

### 6.2 模型详情页 `/console/models/:name`

这是最核心的编辑页。布局：**左侧版本列表**（v1、v2…，每条带状态标签 草稿/已发布/已归档 与作者），
**右侧编辑区**。右上角有快捷入口「血缘」「试查」和「操作人」。

**打开时的默认行为**：默认打开**已发布的版本**（没有则最新草稿）——不会让你误以为
草稿内容就是线上内容。草稿在左侧单独点开。

#### 版本与编辑

- **「＋ 新草稿」**：以当前版本（通常是已发布版本）为起点创建一个新草稿并立刻打开。
  没有版本时会显示「创建第一个草稿」。
- 已发布/已归档版本只读，要改内容请新建草稿；每次「＋ 新草稿」都会生成一个新版本号（v2、v3…），
  草稿再次发布后旧版本变为已归档。
- 编辑模式可在 **表单** 与 **YAML** 之间切换（右上角标签页）：
  - **YAML 模式**：完整编辑整份 Ossie 文档（推荐首次粘贴示例时使用）。
  - **表单模式**：数据集（可展开字段表：字段名/表达式/类型/说明/时间字段）、关系（from/to、
    连接列、基数 `MANY_TO_ONE` 等、层级概念）、指标（只读展示，改指标表达式请回 YAML）。
    表单**不碰概念归属**——概念归属有独立面板（见下）。
  - 表单里改完点 **「写回编辑器」**，内容会回填到 YAML 编辑器并提示「已把表单改动写进编辑器——
    检查后点『保存』才会写入版本」。如果期间你在 YAML 里手改过，它会拦住并要求先保存或撤销，
    避免覆盖你的改动。**表单写回会重排 YAML 格式并丢掉行间注释**（`ai_context` 等字段原样保留）。
- **「保存」**：写入当前草稿（带乐观锁 `rev`，被别人先保存会冲突提示）。有未保存改动时显示红色
  「未保存」标签，**未保存时不能发布**（发布按钮禁用，提示「先保存再发布」）。

#### 体检（Lint）

点 **「体检」**：调用 lint 列出会让查询被拒的配置缺失。没问题显示「没有会让查询被拒的问题。」；
有问题逐条列出问题与建议。**体检只建议，不修改**（推断的基数可能是错的，自动写回等于制造静默错误）。
典型发现：

- 关系没声明 `cardinality` → 所有依赖它的查询会被拒（`MISSING_CARDINALITY`）；
- 字段挂了概念但生效本体里没有 → 提示先建本体（发布时也会被 `dangling_concept` 拦住）；
- 字段挂在叶子概念上 → 闭包永远不展开。

#### 概念归属面板

页面下方面板列出每个字段当前挂的概念（`customers.region → 华东大区`），每行一个下拉：

- 下拉里只列**生效本体**中的概念；带「（含 N 个子概念）」的是有子类型的概念（推荐挂在这种父概念上，
  这样按它筛选才会展开）；
- 选完状态显示 **「生效」** 或 **「不生效」**（概念不在生效本体里）；选空白「（无）」即清除；
- 改动只更新编辑器内容，**必须再点「保存」**才写入版本（提示「已改 `x.y` 的概念为 …，记得保存」）。

#### 预览（只生成 SQL，不执行）

面板里填：**指标**（逗号分隔）、**分组**（逗号分隔，可留空）、**方言**（默认取服务端方言）、
点 **「编译」**。不知道填什么可点「用示例填一下」。结果：
- 成功 → 显示 SQL（`status: compiled`），**不返回数据**；
- 被拒 → 显示 `会被拒绝：<reason>` 与诊断信息；
- 文档无法加载 → 显示原因。

> 预览用的是编辑器里的当前文档（草稿也能预览），验证「这么配能不能编译」；
> **真正的数据只在发布后通过 `/query` 或「试查」页才出**。

#### 发布

点 **「发布」** 打开确认弹窗：

1. 自动计算**影响面**：用最近 7 天历史查询回放新版本，列出哪些查询会从能查变成被拒
   （`regressions`）以及被修复的（`fixes`）。首次发布没有历史样本时显示「无法分析影响面」——
   这**不代表没有影响**，只代表查不出来，需要你自己确认。
2. 可填「发布说明（可选）」，会记入版本。
3. 点 **「确认发布」**（有回归时按钮显示「确认发布（N 次查询会失败）」）。
4. 成功提示：`已发布，所有后续查询将使用这个版本。表存在性已校验。`
   （未配业务库时提示「已发布，但**没有**校验表是否存在（原因）」。）

发布是一个**破坏性动作**：它立刻切换所有查询使用的版本，不需要重启。

### 6.3 本体列表 `/console/ontologies` 与详情 `/console/ontologies/:name`

**本体回答「业务概念的层级是什么」。** 生效的本体是**最近一次发布**的那个；
同一时间只有一个本体生效。

#### 列表页

- 展示所有本体：名字、说明、状态（生效中 / 未发布 / 未生效）、概念数、操作（打开/删除）。
- **新建本体**：填名字与说明创建；新建后还没有版本，需要进详情创建草稿。
- **删除**：软删除；**生效中的本体删除按钮被禁用**（删掉会让按概念筛选静默不展开），
  后端也会以 409 拒绝。

#### 详情页

- 标题旁标签：**生效中** / **未生效**（已发布但不是最新）/ **未发布**。
- 左侧版本列表 + 编辑器，操作与模型页一致：**「＋ 新草稿」/「创建第一个草稿」**、**表单 / YAML 切换**、
  **「保存」**、**「发布」**、右上角「操作人」。
- 本体文档格式（`examples/retail/02-ontology.yaml`）：

  ```yaml
  name: retail_org
  description: 零售业务的概念层级
  ontology:
    - concept: SuperRegion
      type: EntityType
      description: 大区
    - concept: 华东大区
      type: EntityType
      extends: [SuperRegion]
    - concept: 华东
      type: EntityType
      extends: [华东大区]
  ```

- **表单模式**列：概念 / 类型 / 父概念（逗号分隔）/ 说明；「＋ 新增概念」加行；
  改完点「写回编辑器」再「保存」。`extends` 是有向无环图，不能成环。
- **发布**弹窗会提示影响：如果新本体少了某些概念，**「仍然发布（N 个字段会失效）」**——
  引用这些概念的已发布模型会变成悬挂概念。
- 页面下方「生效状态」面板说明当前生效的是哪个版本、哪些已发布模型引用了它的概念、
  删概念会影响谁。发布后查询侧立即生效（不需要重启）。

### 6.4 血缘 `/models/:name/lineage` 与跨模型血缘 `/lineage`

**它回答「改一个指标/字段会影响谁」。** 页面按模型名打开时取该模型**已发布**版本；
没有已发布版本则取最新草稿，再没有取最新归档（接口同样支持按版本 id 查看草稿血缘）。

#### 单模型血缘 `/models/:name/lineage`

- **血缘图谱**：节点从事实表/维度表到指标。可选 **「聚焦指标」** 下拉只看某个指标的子图。
- 左栏 **「读到哪些列」**：这个模型读了哪些物理表与字段。
- 右栏 **「改这个会影响谁」**：每个指标/字段被哪些地方用到，有复选框 **「只看有血缘的字段」**。
- 图、左栏、右栏是同一份字段的三种视图，互相联动。
- 页内链接到 **跨模型血缘**；跨模型牵连只在已发布版本上计算（草稿还没生效）。

#### 跨模型血缘 `/lineage`

- 统计：模型数 / 可证明的连接数 / 弱信号数；点「刷新」重算。
- 图：已发布模型之间的连接关系，点一个模型跳到它的血缘页；没有连接时明确说明「改动不会跨模型传导」。
- **可证明的连接**（强信号，可信）：
  - **共享表**：两个模型引用了同一张物理表（`source` 相同）；
  - **共享概念**：两个模型用到了生效本体里的同一个概念——改本体会同时影响它们。
- **弱信号**（仅字段同名）：两个模型里字段名相同，但**同名不代表同一列**，可能是巧合；
  不要把弱信号当成强血缘去做联动回归。

### 6.5 权限策略 `/console/policy`

**回答「谁能查什么」。默认拒绝**：没有被规则放行的指标与表，查询返回 `FORBIDDEN`。
保存后**立即对查询侧生效，无需重启**。

#### 规则列表（默认标签页）

- 横幅提示（按情况出现）：
  - **`--open` 提示**：服务是全放行，策略会保存但**不会生效**；
  - **还没有配置策略**：当前所有查询都会被拒绝；
  - **解析失败**：库里的策略坏了，查询侧已回退全拒 → 点链接去 YAML 修；
  - **有 N 条规则永远不会生效**：规则按顺序匹配、第一条命中即生效，这些被前面的规则完全挡住——
    把它们合并进前一条，或收紧前一条的角色范围。
- 工具栏：搜索（规则名/表/指标/角色）、按效果（allow/deny）、按角色、按资源类型（按表 / 按指标）、
  排序依据（生效顺序/规则名/效果/角色）、升序/降序、匹配计数。
- 表格列：`#`（生效顺序）/ 规则名 / 角色 / 资源 / 效果 / 行级 / 脱敏 / 操作（↑ ↓ 排序、编辑、复制、删除）。
- 右上角 **「＋ 新增规则」**；工具栏 **「编辑 YAML」** 进入整份策略的文本编辑。

#### 新增 / 编辑规则页 `/console/policy/rules/:index`

`index` 为 `new`（新增，追加到列表末尾）、`yaml`（编辑整份 YAML）或规则 id（编辑已有规则）。

- **表单字段**：规则名、角色（留空 = 所有人；IAM 开启时是带搜索的角色选择器）、表（dataset）、指标（metric）、
  效果 `allow（放行）` / `deny（拒绝）`；**行级条件与脱敏列只从 YAML 里改**（规则已有行级/脱敏时
  表单下方只读展示并给出「去 YAML 里改」链接，保存时原样保留）。按钮：**「保存并生效」** /
  **「删除这条规则」**（仅已有规则） / **「取消」**。
- **YAML 模式**（`/policy/rules/yaml`）：直接编辑完整策略文档，保存前会校验格式，
  保存带乐观锁 `rev`（被别人先保存会冲突）。

策略 YAML 形状：

```yaml
default: deny                 # 省略时也是 deny；default: allow 必须显式写出
rules:                        # 按顺序匹配，第一条命中生效
  - name: 销售看 orders
    roles: [sales]            # 省略 = 所有人
    dataset: orders           # 表级规则
    effect: allow
    mask: [orders.amount]     # 脱敏列（dataset.field）

  - name: 销售只看本区域客户
    roles: [sales]
    dataset: customers
    effect: allow
    rows:                     # 行级条件；不写 rows = 不限
      - field: customers.region
        operator: EQ
        value: $attr.region   # 从调用方身份属性取；取不到 → 拒绝（不退化成看全部）
```

要点：

- `dataset` 与 `metric` **至少写一个**（都不写匹配所有资源，多半是笔误，加载时报错）；
- **指标判定顺序**：先找按指标写的规则，没有再找它所属表的规则，最后 `default`；
  表只看表级规则；
- 支持的操作符：`EQ NE GT GTE LT LTE IN NOT_IN IS_NULL STARTS_WITH`；
- 行级条件是 **fail-closed**：`$attr.x` 缺失 → 该表判定为拒绝；
- 接入 IAM 后可用 `STARTS_WITH` + `$attr.org_code_paths`（多值按逗号拆开）做组织范围；
  `IN` / `NOT_IN` + `$attr` 也支持多值；
- 写错行级字段（如 `dataset: orders` 却用 `customers.region`）→ 查询报 `POLICY_MISCONFIGURED`；
- 脱敏列被用来做分组/筛选 → `MASKED_DIMENSION` / `MASKED_FILTER`（拒绝，防止侧信道泄露）。

#### 权限矩阵（第二个标签页）

只读视图：每个已发布模型 → 角色 × 资源（表 / 指标）→ 最终判定 `ALLOW` / `DENY`，
并标出**命中的规则**；另有「无角色」列表示不带角色时的结果。模型标题旁注明
`未命中规则时按 default: <allow|deny> 处理`。用来快速核对「某个角色到底能不能查这张表/这个指标」。

### 6.6 试查 `/try`

**回答「这么配能查出来吗、这个身份能看到什么」。** 它转发到查询服务，走完整链路
（权限 → 规划 → 执行 → 审计）——所以你看到的结果就是业务方会看到的，**这次查询会留下审计记录**。

左栏：

- **以谁的身份**：
  - 非 IAM：用户（默认 `alice`）、角色（逗号分隔，如 `sales, analyst`）、属性（一行一个 `k=v`，如 `region=华东`）。
    行级条件里的 `$attr.region` 就是从这里取的。
  - IAM 模式：显示当前登录身份（用户名/角色/组织），**不能手填**。
- **查什么**：
  - **模型**：下拉只列已发布模型（`name（vN）`）；没有已发布模型会提示先去发布；
  - **指标**：逗号分隔（输入框下方提示该模型的指标清单）；
  - **维度**：逗号分隔（可留空）；
  - **筛选**：一行一条，格式 `字段 操作符 值`，例如 `customers.region EQ 华东`；
    层级筛选 `costs.dept_id IN_SUBTREE d2 @Dept`（`@概念名` 指定展开哪棵树）；
  - **行数上限**：可留空（默认上限 1000 行 / 30 秒查询超时）。
- 点 **「试查」**。

右栏结果：

- **被拒**：显示 `status: rejected`、`reason`、`explain`、诊断列表、`谁来修`（如「改查询 / 找模型作者 / 找管理员」），
  以及脚注「被拒不是错误 —— 是引擎拒绝了一个它证明不了正确的查询」。
- **已执行**：
  - 实际执行的 SQL（点「展开」看 SQL、耗时、绑定参数、notes）；
  - 返回数据表格（行数、是否「已截断」——截断了说明不是全部数据）；
  - **「这个数字凭什么对」证据包**：`N / M 条成立` 的逐条检查；若被行级权限收窄，置顶提示
    「你看到的是子集，不是全量」并列出收窄的表与条件；事实表、聚合单元数（>1 时标注分治聚合）、
    层级展开读了哪棵树。
- **没有任意 SQL 入口**：只接受指标 + 维度 + 筛选。

### 6.7 审计 `/audit`

**回答「谁在什么时候查了什么、结果如何」。** 副标题：只记意图与事实，不记返回数据；
筛选条件的**字段名**会记，**值不记**。

- 筛选栏：搜索、按用户精确筛选、按结论（全部 / 已执行 / 被拒 / 只编译 / 失败）、
  时间范围（最近 1 / 7 / 30 / 90 天，默认 7）、**清空**。
- 审计表不可用/接口失败时页面明确报错提示，不会显示空列表误导成「没人查过」。
- 统计卡：结论分布、高频拒绝原因、被拒最多的形状（指标+维度组合）、最常被查的指标、最活跃的用户。
- **拒绝统计面板**（`GET /api/v1/audit/rejection-stats?days=7`）：按原因聚合最近 N 天的被拒查询，
  每条原因带「谁来修」（`fixableBy`：AGENT 自己能改 / MODEL_AUTHOR 改模型 / ADMIN 给权限）、
  一句话结论、修复建议，以及模型体检里对应的受影响关系名（如缺基数的那条 relationship）——
  把拒绝变成一份可执行的模型修复清单。MCP 工具 `rejection_stats` 返回同一结构（MCP 未接审计库时
  `available=false` 并说明原因，不显示成「没有拒绝」）。
- 明细表：时间 / 用户 / 结论 / 指标 / 维度 / 筛选字段 / 行数 / 耗时 / 详情
  （展开可看 SQL、错误信息、trace id、是否截断）；每页 50 条。
- 接口不返回筛选条件的参数值（`params` 原值），敏感字段名由 `CAIRN_AUDIT_SENSITIVE_FIELDS` 控制脱敏。

### 6.8 治理 `/governance`

**回答「这些数还有人管着吗」。** 一页四块：模型健康度 + 体检通知、指标责任人、协作评论。

- 顶部 **「刷新」** 与 **「立即体检」**（写快照，不是只读操作；结论没变时提示「体检完成，结论没有变化」，
  有变化时提示「有 N 条值得播报的变化」）。
- 摘要卡：**已发布模型数 / 不可用（查询会被拒）/ 平均健康度 / 孤儿责任人**。
- 若有孤儿责任人（责任人记录挂在已删除/改名的指标上），顶部黄色横幅明确列出，可去下方删掉或改挂。
- **模型健康度卡**（只对已发布模型）：分数环、`可用` / `不可用 · N 个阻断问题`、责任人 `x/y`、
  失败检查项（区分 **阻断 BLOCKING** 与 **质量 QUALITY**）、为什么、逐项详情、通过数。
  常见检查项：`cardinality`(35, 阻断)、`concept_dangling`(15, 阻断)、`hierarchy_anchor`(13, 阻断)、
  `concept_leaf`(5)、`dataset_description`(8)、`primary_key`(5)、`metric_expression`(12)、
  `metric_description`(4)、`hierarchy_anchor_unverified`(3)。**分数不是主产品，先看失败项。**
- **指标责任人**（与模型版本解耦，换责任人不产生新版本）：已指派列表（编辑/删除）；
  「全部指标（N）」清单里每行点「指派」/「编辑」设置：责任人、备用责任人、SLA、复核周期（天）、备注
  （这会写一条责任人记录，操作人跟随当前身份；IAM 模式下操作人固定为登录用户）。
- **协作评论**（追加式）：选「评论哪个模型」、作者（IAM 下固定）、输入内容、点 **「发表」**。
  **评论发表后不可编辑、不可删除**。

### 6.9 数据源 `/datasources`

**回答「连哪里、连接池多大、密码在哪」。** 模型 `source` 的**前缀**必须与这里登记的名字一致
（`source: cairn_retail.orders` → 前缀 `cairn_retail`，**不是模型名**）。

页面上的提示横幅：

- 红色：**有模型引用了没有登记的数据源前缀** → 这些模型查询会报 `datasource_missing`；
- 黄色：**N 个数据源还没有保存密码** → 引用它们的模型查询会失败；
- 「模型引用的前缀」标签：绿色 = 已登记或走通配兜底，红色 = 未登记；
  若服务在用环境变量里的通配数据源（`CAIRN_JDBC_URL`），会提示「未登记的前缀也能查」。

数据源卡片：名字、方言标签、`密码已保存` / `未设置密码`、JDBC URL、用户名、
连接池参数、说明；操作：**试连**（显示 `连接成功（Nms）` 或驱动错误原文）、**编辑**、**删除**（软删除）。

**登记 / 编辑弹窗**（「登记数据源」）：

| 字段 | 说明 |
|---|---|
| 名字 | 必须以字母开头，只含字母数字下划线短横；对应模型 `source` 前缀；编辑时可改名（不影响已保存密码与连接池） |
| JDBC URL | 如 `jdbc:mysql://db.internal:3306/warehouse`（Doris 必须带库名） |
| 用户名 / 方言 | 方言三选一：MySQL / PostgreSQL / Doris |
| 说明 | 可选 |
| 密码 | 编辑时留空 = 保持原密码；可勾选「清除已保存的密码」。**服务端用主密钥 `CAIRN_MASTER_KEY` 做 AES-256-GCM 加密后落库，页面与接口永不回显明文或密文** |
| 连接池 | 最大连接数 / 最小空闲 / 取连接超时(ms) / 空闲回收(ms) / 最大存活(ms)，留空用 `cairn.pool.*` 默认值 |

> **重要**：
> 1. 没有配置主密钥（`CAIRN_MASTER_KEY` / `CAIRN_MASTER_KEY_FILE`）时注册表只读，
>    保存带密码的数据源会失败并提示「未配置主密钥…」；
> 2. **热更新**：登记、修改、改名、删除数据源后，服务会立即按注册表重建连接池并原子替换
>    （新池建好后切换，再关闭旧池）—— `/query` 执行与发布前表/闭包表校验**无需重启**即可使用新配置。
>    页面顶部会显示当前已生效的数据源列表与方言；若新配置建池失败，旧连接池保留并显示错误原因；
>    「试连」仍是当场直连验证配置是否正确；
>    **多实例部署时**：其他实例也会在下一个请求前/轮询间隔内自动重建连接池（见 §9.3），无需重启；
> 3. 注册表里有数据源时优先用注册表；**注册表为空**时才回落到环境变量里的单通配数据源 `CAIRN_JDBC_URL`
>    （那时未登记的前缀也能查）。这个切换也是动态的：删掉最后一个登记的数据源后立刻回落到环境变量配置；
>    反过来登记后立刻以注册表为准；
> 4. 删除数据源是软删除；引用它的模型会立刻查询失败（热更新生效），历史审计记录仍可回溯名字。

### 6.10 登录页 `/login`（仅 IAM 模式）

- 只有开启 IAM 时才会出现（未开启时 `/bff/me` 返回 404，控制台直接进入无登录模式）。
- 页面：「登录配置台」+「使用 IAM 账号登录」按钮；点击跳转 IAM 登录页，登录成功后回到原页面
  （`returnTo` 只接受 `/console/...` 站内路径）。
- 登录后浏览器只持有服务端会话的 `HttpOnly` Cookie（`CAIRN_SESSION`），**浏览器不保存任何令牌**。
- 顶栏显示显示名/角色与「退出」。退出清本地会话（同主机反代时会同时注销 IAM SSO）。

### 6.11 权限码一览（IAM 模式下控制台显隐与后端校验共用）

| 页面码 | 页面 |
|---|---|
| `cairn.page.models` | 模型 |
| `cairn.page.ontologies` | 本体 |
| `cairn.page.lineage` | 血缘（含跨模型） |
| `cairn.page.try` | 试查 |
| `cairn.page.policy` | 权限策略 |
| `cairn.page.audit` | 审计 |
| `cairn.page.governance` | 治理 |
| `cairn.page.datasources` | 数据源 |

| 操作码 | 操作 |
|---|---|
| `cairn.action.model.edit` / `cairn.action.model.delete` | 模型编辑 / 删除 |
| `cairn.action.ontology.edit` / `cairn.action.ontology.delete` | 本体编辑 / 删除 |
| `cairn.action.policy.edit` | 策略编辑 |
| `cairn.action.governance.edit` / `cairn.action.health.run` | 责任人/评论 / 立即体检 |
| `cairn.action.datasource.manage` / `cairn.action.datasource.test` | 数据源管理 / 试连 |

`super_admin` 角色自动拥有全部权限；`cairn.*` 通配权限放行所有 `cairn.` 前缀码；
**IAM 关闭时控制台 `can()` 恒为 true**（界面全部可见）。

---

## 7. HTTP 查询 API 速查

查询端和配置台同端口。查询端点不套 `{code,message,data}` 封套；
`/api/v1/**` 配置接口统一返回 `{code:200, message:"success", data}` 或错误 `{code:"<语义码>", message, details}`。

### 7.1 端点一览

| 端点 | 方法 | 说明 |
|---|---|---|
| `/health` | GET | 存活检查 → `{"status":"ok"}`（IAM 模式下免认证） |
| `/models` | GET | 已发布模型名列表 |
| `/compile` | POST | 只编译、不执行（不碰业务库，没配数据源也能用） |
| `/query` | POST | 编译并执行，返回数据 |
| `/mcp` | POST/GET/DELETE | MCP Streamable HTTP 端点（9 个工具，见 §8.2；`CAIRN_MCP_ENABLED=false` 可关） |
| `/sse` + `/mcp/message` | GET / POST | MCP 旧版 HTTP+SSE 传输（`CAIRN_MCP_SSE_ENABLED=false` 可关） |
| `/api/v1/meta` | GET | `{dialect, iamEnabled}` |
| `/api/v1/cluster/status` | GET | 多实例同步状态：`{syncCount, lastSyncAt, syncIntervalMs, syncOnRequest, lastError}` |
| `/api/v1/audit/rejection-stats` | GET | 拒绝统计（`days` 默认 7）：按原因聚合、`fixableBy`、建议、受影响关系 |
| `/api/v1/concepts` | GET | 生效本体的概念树 |
| `/api/v1/search` | GET | 跨模型搜索（`q`、`kind`、`limit`） |
| `/api/v1/try` | POST | 试查（`{user, roles, attrs, query}`；IAM 下忽略身份字段） |
| `/api/v1/**` | 多种 | 模型/本体/策略/审计/治理/数据源管理接口（控制台使用） |

### 7.2 请求体契约（`/compile`、`/query`）

**未知的键一律 400**——防「以为筛了、其实没筛」。允许的顶层键：

| 键 | 必填 | 说明 |
|---|---|---|
| `metrics` | 是 | 指标名数组 |
| `groupBy` | 否 | 分组字段数组，`dataset.field` 或 `field` |
| `filters` | 否 | 筛选条件数组 |
| `grain` | 否 | `day` / `month` / `year`，默认 `day` |
| `timeRange` | 否 | 时间范围筛选 `{field, from, to}`；半开区间 `[from, to)`，`from`/`to` 至少给一个，`from < to` |
| `orderBy` | 否 | 排序数组；每项 `{field, direction}`（`direction` 可省略，默认 `asc`），或字符串 `"revenue"` / `"revenue desc"` |
| `limit` | 否 | 行数上限（全局默认 1000 行 / 30 秒超时） |
| `model` | 否 | 模型名，**默认 `"default"`**——查别的模型必须显式传 |
| `dialect` | 否 | 不传用服务端配置的方言；多数据源方言不一致时请求必须显式指定 |

`timeRange.field` 必须是模型里的**时间字段**（不是分组/指标），时间也支持 ISO 日期 `2026-01-01` 或本地时间戳
`2026-01-01T00:00:00`；日期边界按日期列处理，时间戳边界按时间戳处理。`from`/`to` 全缺、格式不认识、
或 `from >= to` 属请求体不合法（400）；字段不是时间字段属编译拒绝（422 `INVALID_TIME_RANGE`）。
`orderBy.field` 必须是**本次查询选中的指标或分组字段**（按全名或分组名引用），方向接受
`asc`/`ascending`/`升序`、`desc`/`descending`/`降序`（大小写不敏感）。排序字段不在
本次查询的指标/分组里会被编译拒绝（422 `INVALID_ORDER_BY`），方向写法不合法则 400。
排序只能作用在聚合后的结果上，不能按未选中的字段排序。

筛选条件的允许键：`field`、`operator`、`value`、`hierarchyConcept`。
操作符：`EQ`、`NE`、`GT`、`GTE`、`LT`、`LTE`、`IN`、`NOT_IN`、`IS_NULL`、`STARTS_WITH`、
`IN_SUBTREE`、`IN_ANCESTORS`。`IN_SUBTREE` / `IN_ANCESTORS` 必须同时给 `hierarchyConcept`。
`value` 写成**概念名**会触发本体闭包展开（不是靠额外的 `concept` 键）。

### 7.3 响应

**成功（HTTP 200）**：

```json
{
  "status": "executed",
  "sql": "SELECT ... WHERE ... IN (?, ?, ?)",
  "params": ["华东", "华东大区", "华南"],
  "plan": {"aggregateLocality": false, "grain": "DAY", "joins": []},
  "elapsedMs": 14,
  "columns": ["customers.region", "revenue"],
  "rows": [["华东", 1620.00], ["华南", 1450.00]],
  "truncated": false,
  "rowLimit": 1000,
  "evidence": {
    "allOk": true,
    "checks": [{"name": "...", "ok": true, "detail": "..."}],
    "path": {"metrics": ["revenue"], "factDatasets": ["orders"], "joins": []},
    "rowScopes": [],
    "aggregation": {"units": 1, "aggregateLocality": false},
    "hierarchies": []
  },
  "notes": []
}
```

`/compile` 返回 `status: "compiled"` 与 `sql` / `params` / `plan` / `evidence` / `notes`。

**被拒（HTTP 422，正常结果不是故障）**：

```json
{
  "status": "rejected",
  "reason": "UNSAFE_FANOUT",
  "fixableBy": "AGENT",
  "recoverable": true,
  "explain": "...",
  "diagnostics": [{"reason": "...", "severity": "ERROR", "message": "...", "related": [...]}],
  "alternatives": [...]
}
```

**HTTP 状态码速查**：

| 状态 | 码 | 何时 |
|---|---|---|
| 400 | `bad_request` / `unsupported` | 请求体格式/未知键/跨库等不支持 |
| 401 | `unauthenticated` | IAM 模式下无令牌或无效令牌 |
| 403 | `forbidden` / `SCOPE_DENIED` | 无功能权限 / IAM 数据范围拒绝 |
| 409 | `model_not_published` | 模型没有已发布版本（草稿不算，不回落到草稿） |
| 422 | （见下方拒绝原因） | 编译拒绝 |
| 500 | `datasource_missing` | 模型引用了未配置的数据源前缀（登记后热更新生效；仍未登记/未配通配时） |
| 500 | `execution_failed` | 执行 SQL 失败（不暴露驱动原始错误） |
| 503 | `no_datasource` | 服务没有可用的业务数据源，只能 `/compile` |
| 503 | `iam_unavailable` | IAM 不可用（查询失败绝不降级为放行） |

**拒绝原因（`reason`）**：

| reason | 含义 | fixableBy |
|---|---|---|
| `UNKNOWN_REFERENCE` | 引用了不存在的指标/字段（附最相近名字） | AGENT |
| `AMBIGUOUS_FIELD` | 同名多处定义，需用全名消歧 | AGENT |
| `UNSAFE_FANOUT` | 聚合经过一对多 join 会放大行数（fan trap） | AGENT |
| `CHASM_TRAP` | 两个事实表无法构造安全共享粒度 | AGENT |
| `NON_ADDITIVE_MEASURE` | 不可加指标被要求跨粒度合并（如 `COUNT(DISTINCT …)`） | AGENT |
| `CONSTRAINT_VIOLATED` | 本体约束与查询条件冲突 | AGENT |
| `MISSING_WINDOW_GROUP_BY` | 窗口函数的排序列不在 GROUP BY 里 | AGENT |
| `INVALID_ORDER_BY` | 排序字段不在本次查询的指标/分组里，或方向不合法 | AGENT |
| `INVALID_TIME_RANGE` | `timeRange` 的字段不是时间字段或不存在 | AGENT |
| `INVALID_QUERY` | 查询本身不合法 | AGENT |
| `MISSING_CARDINALITY` | 关系没声明基数 → 无法证明 join 不放大 | MODEL_AUTHOR |
| `UNREACHABLE` | 关系图里连不到目标数据集 | MODEL_AUTHOR |
| `HIERARCHY_UNBOUND` / `HIERARCHY_ANCHOR` | 层级筛选引用的层级/锚点不对 | MODEL_AUTHOR |
| `FORBIDDEN` | 权限策略不允许（默认拒绝） | ADMIN |
| `ROW_SCOPE_DENIED` | 策略判定没有可见行（含 `$attr` 缺失） | ADMIN |
| `POLICY_MISCONFIGURED` | 策略行级字段在模型里不存在 | ADMIN |
| `MASKED_DIMENSION` / `MASKED_FILTER` | 用脱敏列分组/筛选 | ADMIN |
| `RECURSION_UNSUPPORTED` | 方言不支持递归查询（可改用闭包表） | ADMIN |

### 7.4 身份

- **默认（IAM 关闭）**：服务不做认证，信任调用方身份头：
  `X-Cairn-User: alice`、`X-Cairn-Roles: sales,analyst`、`X-Cairn-Attr-<name>: <URL 编码值>`
  （HTTP 头只能是 ASCII，中文等要 URL 编码，如 `%E5%8D%8E%E4%B8%9C`）。
  **必须把服务部署在可信网关/反向代理之后**，否则任何人伪造这些头就是越权。
- **IAM 模式**：`X-Cairn-*` 头被完全忽略，只认 `Authorization: Bearer <IAM opaque token>`
  （经 IAM 内省）。无令牌 401、无权限 403、IAM 不可用 503 `iam_unavailable`。

---

## 8. CLI 与 MCP 速查

### 8.1 CLI：`./bin/cairn`

| 命令 | 作用 | 退出码 |
|---|---|---|
| `./bin/cairn load <model.yaml>` | 校验并打印模型结构摘要 | 0 成功 / 1 加载失败 / 64 用法错误 |
| `./bin/cairn lint <model.yaml>` | 找出会让查询被拒的配置缺失 | 0 无发现 / 2 发现问题 |
| `./bin/cairn plan <model.yaml> --metrics a,b [--by x,y] [--grain month] [--sql] [--dialect postgresql]` | 不起服务直接规划：打印计划/SQL 或拒绝原因 | 0 成功 / 2 被拒 |
| `./bin/cairn serve [--port 8080] [--open]` | 启动 HTTP 服务 + 配置台 | |
| `./bin/cairn mcp [--open]` | 启动 stdio MCP server | |

```bash
./bin/cairn load examples/tpcds.yaml
./bin/cairn lint examples/tpcds.yaml
./bin/cairn plan examples/tpcds.yaml --metrics total_sales --by customer.c_customer_id --sql --dialect postgresql
```

### 8.2 MCP server

MCP 有两种接入方式，工具与语义完全相同（9 个工具）：

| 方式 | 入口 | 身份 | 数据源 |
|---|---|---|---|
| **HTTP / SSE**（Web 进程内置） | `POST /mcp`（Streamable HTTP，2025-03-26）或 `GET /sse` + `POST /mcp/message`（旧版 2024-11-05） | 随 `/query`：IAM 模式要 Bearer；关闭时信任 `X-Cairn-*` 头 | 配置台登记的数据源（热更新），模型取名为 `default` 的已发布版本 |
| **stdio**（本地子进程） | `./bin/cairn mcp` | 无认证（`Principal.anonymous()`） | 环境变量里的单通配 `CAIRN_JDBC_URL` |

HTTP 方式与配置台同端口，**不需要单独起进程**；工具调用读的是当前发布的模型/策略/本体/数据源，
发布与热更新后下一次调用即生效，并写入 `cairn_audit`（与 `/query` 同一张表）。
9 个工具都带 MCP 注解 `annotations.readOnlyHint=true`、`destructiveHint=false`、
`idempotentHint=true`、`openWorldHint=false`（只读、不改任何配置或业务库）——
支持注解的客户端（如 agentscope 的 `McpClientManager`）会据此把工具判为只读、不经人工确认即可调用。
`CAIRN_MCP_ENABLED=false` 可完全关闭 HTTP 端点；`CAIRN_MCP_SSE_ENABLED=false` 只保留 Streamable HTTP。
细节与取舍见 [ADR-0040](decisions/0040-mcp-http-transport.md)。

**远程客户端接入（Streamable HTTP，推荐）**：

```bash
# IAM 关闭（默认）：身份头随请求带；必须部署在可信网关之后
# IAM 开启：Authorization: Bearer <IAM opaque token>
```

Claude Code / 支持 Streamable HTTP 的客户端配置示例（URL 指向 `http://<host>:8080/mcp`，
IAM 模式加 `Authorization: Bearer …` 头）。旧客户端用 `http://<host>:8080/sse`。
MCP 端点与 `/query` 使用同一套模型与策略：**需要先在配置台把模型发布为 `default`**，
否则工具返回「模型『default』没有已发布的版本…」的 `isError` 结果（服务本身不报错）。

**stdio 方式**：Claude Desktop / Claude Code 可直接接。它与配置台读同一个
Cairn 统一库，但**只服务名为 `default` 的已发布模型**——启动时会读 `default` 的当前发布版本，
没有就会失败退出（提示「模型『default』没有已发布的版本…请在配置台发布一个版本」）。
**所以要让 MCP 工作，请把你要服务的模型命名为 `default` 并发布**（或把模型内容发布到 `default`）。

```bash
export SPRING_DATASOURCE_URL='jdbc:mysql://127.0.0.1:3306/cairn?allowPublicKeyRetrieval=true&useSSL=false'
export SPRING_DATASOURCE_USERNAME=root
export SPRING_DATASOURCE_PASSWORD='<密码>'
export CAIRN_JDBC_URL='jdbc:mysql://127.0.0.1:3306/cairn_retail?allowPublicKeyRetrieval=true&useSSL=false'
export CAIRN_JDBC_USER=root
export CAIRN_JDBC_PASSWORD='<密码>'
./bin/cairn mcp --open
```

客户端配置（Claude Desktop `claude_desktop_config.json` 或 Claude Code 的 MCP 配置）：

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
        "CAIRN_JDBC_URL": "jdbc:mysql://127.0.0.1:3306/cairn_retail",
        "CAIRN_JDBC_USER": "root",
        "CAIRN_JDBC_PASSWORD": "..."
      }
    }
  }
}
```

注意（以下仅指 **stdio** 方式）：

- stdio MCP **只认环境变量里的单通配业务库 `CAIRN_JDBC_URL`**，不读配置台的数据源注册表；
- stdio MCP 不经过 IAM（stdio 不在浏览器 OAuth 范围内），默认用库里的权限策略，`--open` 仅本地开发；
  HTTP/SSE 方式则与 `/query` 一样受 IAM 认证与数据范围闸门约束；
- 没配业务库时 MCP 仍可启动：`query_metrics` 只编译返回 SQL、不执行；
- stdout 是协议通道，所有日志走 stderr（不要自己往 stdout 打印东西）。

九个工具：

| 工具 | 作用 |
|---|---|
| `list_metrics` | 列出指标（所属表、可加性、是否无权限） |
| `describe_metric` | 单个指标的完整说明（安全/不安全的维度及原因） |
| `get_dimensions` | 某指标能安全组合的维度（**只返回真编译通过的**） |
| `query_metrics` | 执行查询；拒绝时返回可重试替代方案，结果带证据包 |
| `explain_rejection` | 解释上一次为什么被拒 |
| `rejection_stats` | 最近 N 天被拒查询按原因聚合：次数、谁来修（AGENT/MODEL_AUTHOR/ADMIN）、怎么修、受影响的 relationship |
| `lineage` | 指标从哪里来（物理表、语义数据集、字段） |
| `field_impact` | 改一个字段会影响谁（受影响指标 + 字段用在哪些关系） |
| `join_paths` | 两张表之间有哪些 join 路径、是否放大行数与安全证明 |

---

## 9. 配置速查（环境变量）

所有变量都有默认值（`cairn-app-web/src/main/resources/application.yml`），
完整模板见 [`.env.example`](../.env.example)——复制成 `.env`（已被 gitignore）后填真实值：
`set -a; . ./.env; set +a`。**密钥没有默认值，永远不要写进仓库或命令行历史。**

优先级（高 → 低）：命令行参数 > 环境变量 > 外部 `application.yml`（`./config/`、`./`）> 内置 `application.yml`。

### 9.1 核心

| 环境变量 | 默认 | 说明 |
|---|---|---|
| `SPRING_DATASOURCE_URL` | `jdbc:mysql://127.0.0.1:3306/cairn?allowPublicKeyRetrieval=true&useSSL=false` | Cairn 统一库（模型/本体/策略/数据源注册表/审计），表结构启动时幂等初始化 |
| `SPRING_DATASOURCE_USERNAME` / `_PASSWORD` | `root` / 空 | Cairn 库账号 |
| `CAIRN_MASTER_KEY` 或 `CAIRN_MASTER_KEY_FILE` | 无 | Base64 编码的 32 字节主密钥（`openssl rand -base64 32`），加密数据源密码。**丢失后旧密文解不开** |
| `CAIRN_JDBC_URL` | 空 | 业务库兜底（数据源注册表为空时使用的通配数据源） |
| `CAIRN_JDBC_USER` / `_PASSWORD` | 空 | 业务库账号 |
| `CAIRN_JDBC_DIALECT` | 空（按 URL 推断） | `mysql` / `postgresql` / `doris`；推断不出来启动报错 |
| `CAIRN_POOL_SIZE` / `_MIN_IDLE` / `_CONNECTION_TIMEOUT_MS` / `_IDLE_TIMEOUT_MS` / `_MAX_LIFETIME_MS` | 10 / 2 / 10000 / 600000 / 1800000 | 业务库连接池默认值（注册表数据源可单独覆写） |
| `CAIRN_AUDIT_SENSITIVE_FIELDS` | 空 | 逗号分隔；这些字段的筛选值在审计里脱敏 |
| `CAIRN_ONTOLOGY_FILE` | 空 | 库里没有已发布本体时使用的本体文件；库里已发布的本体优先 |
| `CAIRN_CLUSTER_SYNC_INTERVAL_MS` | `2000` | 多实例运行态同步的后台轮询间隔（毫秒）；`<=0` 关闭定时轮询，只按请求同步 |
| `CAIRN_CLUSTER_SYNC_ON_REQUEST` | `true` | 每个 `/query`、`/compile`、`/models`、`/api/v1/*`、`/mcp`、`/sse`、`/mcp/message` 请求前先比较库里状态并热替换 |
| `CAIRN_MCP_ENABLED` | `true` | 是否挂载 MCP HTTP/SSE 端点（`/mcp`、`/sse`、`/mcp/message`） |
| `CAIRN_MCP_SSE_ENABLED` | `true` | 是否挂旧版 HTTP+SSE 传输（`/sse`、`/mcp/message`） |
| `CAIRN_MCP_KEEP_ALIVE_MS` | `0` | SSE 心跳间隔（毫秒），0 关闭 |
| `CAIRN_LOG_LEVEL` | `INFO` | `DEBUG` / `INFO` / `WARN` / `ERROR` |
| `CAIRN_LEGACY_AUDIT_JDBC_URL`（及 `_USER` / `_PASSWORD`） | 空 | 旧独立审计库自动迁移（按 trace_id 幂等），迁完移除 |

Cairn 库连接池用 Spring Boot 原生变量：`SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` 等。

### 9.2 IAM（可选，默认关闭）

| 环境变量 | 默认 | 说明 |
|---|---|---|
| `CAIRN_IAM_ENABLED` | `false` | `true` 开启 Bearer 内省 + 浏览器 OAuth2(PKCE) 登录 |
| `IAM_BASE_URL` | `http://127.0.0.1:9000` | IAM 地址 |
| `CAIRN_IAM_APP_CODE` | `cairn` | Cairn 在 IAM 的应用码（权限上报用） |
| `IAM_RESOURCE_ID` / `IAM_RESOURCE_SECRET` | 空 | 服务客户端（SERVICE，client_credentials；scopes `iam.permission.report`、`iam.principal`、`iam.data.scope`） |
| `IAM_BFF_ID` / `IAM_BFF_SECRET` | `cairn-app` / 空 | 网页应用（WEB_APP，authorization_code + PKCE） |
| `IAM_BFF_REDIRECT_URI` | `http://127.0.0.1:18090/bff/callback` | 必须与 IAM 登记的回调地址一致 |
| `CAIRN_IAM_INTROSPECT_CACHE_SECONDS` | `30` | 令牌内省缓存秒数 |
| `CAIRN_IAM_SESSION_STORE` | `redis` | `redis`（需 Redis）或 `memory`（仅测试/单机无 Redis） |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | `127.0.0.1` / `6379` / 空 | 会话与内省缓存 |
| `CAIRN_IAM_DATASOURCES_<数据集>` | 无 | 可选 DATA 权限维度桥接，如 `CAIRN_IAM_DATASOURCES_ORDERS=order.data.orgScope`。**键名去掉连字符**；写成 `CAIRN_IAM_DATA_SOURCES_ORDERS` 会静默不生效 |

### 9.3 多实例部署（共享同一个 Cairn 统一库）

多个 Cairn 实例可以同时连同一个 Cairn 库与业务库（负载均衡/高可用），**不需要 Redis 或消息队列，
实例之间也不需要互相可达**。每个实例都以库为唯一真相来源自动收敛（[ADR-0039](decisions/0039-multi-instance-consistency.md)）：

| 配置变更 | 收敛方式 | 生效时机 |
|---|---|---|
| 数据源注册表（登记/修改/删除/密码/池参数/方言） | 比较注册表状态指纹（含软删除与密文摘要）；有变化才重建连接池并原子替换、同步默认方言 | 下一个请求前 / 后台轮询（默认 2s） |
| 权限策略（整份保存或单条规则增删改、重排） | 比较 `cairn_access_policy.rev`；有变化才重新编译并热替换。**策略内容解析失败时查询侧 fail-closed 为全拒，不保留旧策略** | 同上 |
| 本体发布 | 比较库里「最近发布」的本体版本（与 ADR-0020 同规则）；有变化才解析并让查询侧生效 | 同上 |
| 模型发布新版本 | `StoreBackedProvider` 每次从库里读当前 PUBLISHED 版本（缓存键含 versionId） | 无需同步，天然一致 |

- 触发点：① 每个 `/query`、`/compile`、`/models`、`/api/v1/*` 请求进入前（`CAIRN_CLUSTER_SYNC_ON_REQUEST`，
  默认开）；② 后台定时轮询（`CAIRN_CLUSTER_SYNC_INTERVAL_MS`，默认 `2000`ms）。无变化时只做轻量 SELECT，
  不重建池、不重新解析模型。单实例部署也照常工作。
- 连接数估算：每个实例各自持有业务库连接池，总连接数 ≈ 实例数 × 池大小（`CAIRN_POOL_SIZE` 或注册表里单数据源配置）。
- 同步状态：`GET /api/v1/cluster/status` 查看 `syncCount` / `lastSyncAt` / `lastError`；
  日志里出现 `多实例运行态同步已启动：间隔 Nms`、`权限策略已同步到 rev=N`、`生效本体已同步：vN`、
  `数据源已热更新为注册表配置：[...]` 说明收敛发生。
- 运维注意：
  - 所有实例必须使用**同一个 `CAIRN_MASTER_KEY`**（数据源密码密文由主密钥加密，换密钥实例解不开）；
  - 所有实例的 `SPRING_DATASOURCE_*` 指向同一个 Cairn 库；`CAIRN_JDBC_*`/注册表指向同一批业务库；
  - 若把 `CAIRN_CLUSTER_SYNC_ON_REQUEST` 关掉（只靠轮询），实例看到新配置的最大延迟是 `CAIRN_CLUSTER_SYNC_INTERVAL_MS`；
  - IAM 会话（开启 IAM 时）仍需共享 Redis 存储（`CAIRN_IAM_SESSION_STORE=redis`），否则浏览器会话只在本实例有效。

---

## 10. 可选：接入 IAM 登录

默认 `CAIRN_IAM_ENABLED=false` 时不需要 IAM：控制台无登录、查询端靠头传递身份（§7.4）。
如果你已经有 [iam-platform](https://github.com/ai-data-org/iam-platform)（统一用户/组织/角色/权限），
可以开启它获得完整的登录、功能权限与数据范围：

**开启后的变化**

- 浏览器：`/console/**` 未登录跳 `/bff/login` → IAM 授权码 + PKCE 登录 → 回调 `/bff/callback`；
  令牌只留服务端，浏览器只有会话 Cookie；顶栏显示显示名/角色；退出清本地会话。
- 脚本/服务：只认 `Authorization: Bearer <IAM opaque token>`；`X-Cairn-*` 头与试查请求体
  里的 `user/roles/attrs` 被**完全忽略**。
- 功能权限：8 个页面码 + 9 个操作码（§6.11）启动时上报 IAM，审核后分配给角色；
  接口 `@PreAuthorize("@perm.has(...)")` fail-closed 校验，控制台按权限显隐。
- 数据范围：IAM 组织属性（`org_code_path`、`org_code_paths` 等）进入主体 `attrs`，策略可写
  `operator: STARTS_WITH, value: $attr.org_code_paths`；可选 `CAIRN_IAM_DATASOURCES_<dataset>`
  把数据集映射到 IAM DATA 维度（IAM 返回 403/异常时拒绝查询，绝不退化成不过滤）。
- 失败绝不降级为放行：无令牌 401、无权限 403、IAM 不可用 503 `iam_unavailable`。

**快速开始**（完整步骤见 [ADR-0038](decisions/0038-iam-integration.md) 与 [本地开发](local-dev.md)）：

1. 准备 Redis（6379）、MySQL 的 `iam_platform` 库、按上游文档启动 iam-server（9000）；
2. 在 IAM 管理台登记两个客户端（secret 只在响应里出现一次，只放环境变量）：
   - `cairn`（WEB_APP）clientId `cairn-app`，redirectUri `http://127.0.0.1:18090/bff/callback`，PKCE，scopes 留空；
   - `cairn_rs`（SERVICE）clientId `cairn-resource-server`，scopes `iam.permission.report`、`iam.principal`、`iam.data.scope`；
3. 启动 Cairn（示例端口 18090）：

   ```bash
   CAIRN_IAM_ENABLED=true IAM_BASE_URL=http://127.0.0.1:9000 \
   IAM_BFF_ID=cairn-app IAM_BFF_SECRET=... \
   IAM_RESOURCE_ID=cairn-resource-server IAM_RESOURCE_SECRET=... \
   ./bin/cairn serve --port 18090
   ```

4. 打开 <http://127.0.0.1:18090/console/> → 跳 IAM 登录 → 回控制台；
   首次启动后到 IAM「权限审核」通过 `cairn.*` 权限码并分配给角色（`super_admin` 自动拥有全部已审核权限）。
5. 验收：未登录访问 `/console/` 跳登录；带 Bearer 调 `/compile` 成功；伪造 `X-Cairn-*` 被忽略；
   无效令牌 401；IAM 停掉 503 `iam_unavailable`。

> 容器/生产接入 IAM 时：容器要能访问 `IAM_BASE_URL` 与 Redis，并把 `IAM_BFF_REDIRECT_URI`
> 改成浏览器实际访问的地址（同时与 IAM 登记的 redirectUri 一致）。

---

## 11. 常见问题与排错

| 现象 | 原因 | 处理 |
|---|---|---|
| 启动报 `找不到 com.liusongboyy.iam` / 找不到 `iam-client` | 没先装 `iam-client` | 按 §4.2 第 1 步从 iam-platform 安装（Docker/CI 已自动做） |
| 打开 `/console/` 得到 503 `no_console` | 前端未构建 | `cd cairn-console && npm ci && npm run build`，清空并拷贝 `dist/*` 到 `cairn-app-web/src/main/resources/console/`，重新构建 web 模块 |
| 改了后端/`pom.xml` 后行为没变 | `bin/cairn` 复用了旧的 `target/cp.txt` | `rm -f cairn-app-web/target/cp.txt` 后重启 |
| 所有查询 422 `FORBIDDEN`，控制台「权限策略」页提示「还没有配置策略」 | 默认全拒；库是空的 | 在策略页加放行规则（保存即生效），或本地临时 `--open` |
| 策略保存后不生效 | 服务以 `--open` 运行（页面有提示）；或规则被前面的规则挡住 | 去掉 `--open` 重启；看「有 N 条规则永远不会生效」横幅并按提示合并/调整顺序 |
| 查询返回 409 `model_not_published` | 模型没发布，或传的 `model` 不是已发布模型（不传默认 `default`） | 在模型页发布；请求里显式传 `"model":"<名字>"` |
| 查询返回 503 `no_datasource` | 没配业务库 | 配 `CAIRN_JDBC_URL`，或在数据源页登记（保存后立即生效，无需重启） |
| 查询返回 500 `datasource_missing` | 模型 `source` 前缀没有对应的已登记数据源，且没有通配兜底 | 在数据源页登记同名数据源（名字 = `source` 点号前缀，保存后立即生效）；或配 `CAIRN_JDBC_URL` |
| 发布报 `missing_table` | `source` 指向的表在业务库不存在（占位模板 `your_schema.your_table` 最常见） | 改成真实表；确认 `CAIRN_JDBC_URL` 或登记的数据源指向正确的库 |
| 发布报 `dangling_concept` | 字段挂的概念在生效本体里不存在 | 先发布本体（或改概念名/清除归属）再发布模型 |
| 发布报 `closure_table_broken` | 闭包表缺表/缺自反行/漏节点 | 刷新闭包表，或去掉关系上的 `closure` 声明改走递归 |
| 查询被拒 `UNSAFE_FANOUT` | 按明细粒度分组/聚合订单级指标 | 这是正确行为；换成各自粒度的查询（参考 §5.3） |
| 查询被拒 `ROW_SCOPE_DENIED` | 行级策略的 `$attr` 没取到或条件不满足 | 调用方补身份属性；管理方检查策略 |
| 查询被拒 `POLICY_MISCONFIGURED` | 策略行级字段不在该表上 | 修正策略里的字段（如 `dataset: orders` 的 rows 只能用 orders 的字段） |
| 查询被拒 `MASKED_DIMENSION` / `MASKED_FILTER` | 用脱敏列做了分组或筛选 | 换一列，或为需要的角色放行该列 |
| 试查结果 `truncated: true` | 达到行数上限（默认 1000） | 调高上限或加筛选 |
| 数据源页提示「未配置主密钥…」保存密码失败 | 没有 `CAIRN_MASTER_KEY` / `CAIRN_MASTER_KEY_FILE` | 配置主密钥后重启（已有密文必须用同一个密钥解） |
| 登记数据源后在页面上仍查不到 / 报 `datasource_missing` | 名字与 `source` 前缀不一致；或该数据源缺密码/密码解不开/方言不认识被跳过 | 核对名字与 `source` 点号前缀；看数据源页顶部「已生效」列表与日志里的跳过原因；「试连」可先验证连通性（保存即热更新，无需重启） |
| 数据源页提示「数据源热更新失败，服务仍在用之前的连接池」 | 新配置建池失败（如 JDBC URL 非法、驱动缺失） | 修正数据源配置并保存即可重试；期间查询仍使用旧连接池 |
| 多实例部署时，在实例 A 改了策略/数据源/本体，实例 B 还是旧状态 | 实例 B 还没同步（`sync-on-request` 被关掉，或实例 B 没收到请求且轮询未到） | 默认下一个请求前就会同步；查 `GET /api/v1/cluster/status` 看 `lastSyncAt` 与 `lastError`；确认实例 B 连的是同一个 Cairn 库 |
| 多实例里实例 B 报 `数据源「…」的密码无法解密` 或查不到数据源 | 各实例 `CAIRN_MASTER_KEY` 不一致 | 所有实例统一用同一个主密钥；密文由主密钥加密，不同密钥解不开 |
| 某实例策略同步后所有查询返回 422 `FORBIDDEN`，日志有「策略 rev=… 解析失败，查询侧切换为全拒」 | 库里的策略规则被改坏（如直接改库），其他实例按 fail-closed 切全拒 | 在配置台修正策略并保存（rev+1），下一个同步自动恢复 |
| 表单改完切到 YAML，注释没了 | 表单写回会重排 YAML 并丢注释 | 保留注释就只在 YAML 模式下编辑 |
| 发布按钮灰色 | 有未保存改动（「未保存」标签）或当前是只读的已发布版本 | 先「保存」；要改已发布版本请先「＋ 新草稿」 |
| 用 MCP（stdio 或 HTTP）报「模型『default』没有已发布的版本」 | MCP 只服务 `default` 的已发布版本 | 在配置台发布一个名为 `default` 的模型 |
| stdio MCP 查不到数据 / 报数据源缺失 | stdio MCP 只读环境变量 `CAIRN_JDBC_URL`，不读数据源注册表 | 在 MCP 的环境变量里配 `CAIRN_JDBC_*`；或用 HTTP/SSE 端点（读注册表） |
| HTTP MCP 调不通（401/404） | IAM 模式下没带 Bearer；或 `CAIRN_MCP_ENABLED=false`；或旧客户端只支持 `/sse` | 带 `Authorization: Bearer <token>`；检查 `CAIRN_MCP_ENABLED`/`CAIRN_MCP_SSE_ENABLED`；新客户端用 `/mcp` |
| IAM 模式登录后跳转报 redirect_uri 不匹配 | `IAM_BFF_REDIRECT_URI` 与 IAM 登记的不一致 | 两者改成同一个浏览器可访问地址 |
| IAM 模式接口返回 503 `iam_unavailable` | 连不上 IAM（地址/网络/客户端凭据/Redis） | 检查 `IAM_BASE_URL`、网络、`IAM_RESOURCE_ID/SECRET`、Redis |
| 数据源密码存了但连不上 | 账号/URL/网络/驱动问题 | 点「试连」看驱动原始错误；Doris 的 JDBC URL 必须带库名 |
| 本地 `mvn verify` 差分测试被跳过 | 本地没起 MySQL / PostgreSQL | 按 [本地开发](local-dev.md) 起库并传 `-Dcairn.test.mysql.jdbc=...`；CI 会检查不能跳过 |

---

## 12. 上线前检查清单

- [ ] 去掉 `--open`，在配置台配好自己的权限策略（默认 `deny`，按角色/表/指标放行）
- [ ] 配好 `CAIRN_MASTER_KEY`（或 `CAIRN_MASTER_KEY_FILE`）并妥善保管（丢了旧密文解不开）
- [ ] 业务库方言显式配置（`CAIRN_JDBC_DIALECT` 或登记数据源的方言），不依赖推断
- [ ] 数据源密码通过配置台填写（加密落库），不要写进配置文件或仓库
- [ ] 服务端口（8080）**不暴露公网**：不加认证就部署在可信内网/反向代理认证之后
- [ ] 启用 IAM 时：`CAIRN_IAM_ENABLED=true`，`IAM_BASE_URL`、`IAM_BFF_ID/SECRET`、`IAM_RESOURCE_ID/SECRET`、
      `IAM_BFF_REDIRECT_URI`、Redis 均通过环境变量注入；IAM 侧已登记应用与服务客户端，
      `cairn.*` 权限码已审核并分配到角色
- [ ] 不启用 IAM 时：明确知道控制台无登录，仅部署在可信内网/反向代理认证之后
- [ ] `CAIRN_POOL_SIZE` 按「实例数 × 并发」估算，不是越大越好
- [ ] 多实例部署：所有实例连同一个 Cairn 库、使用同一个 `CAIRN_MASTER_KEY`；确认 `GET /api/v1/cluster/status` 有同步记录
- [ ] 治理页确认：所有已发布模型「可用」、没有阻断问题、孤儿责任人为 0
- [ ] 定时调 `POST /api/v1/health/run`（cron），把 `notifications` 转到通知渠道
- [ ] 用「试查」或 curl 对每个关键指标手算一遍源表数字，确认结果一致

### 消息里应该看的日志

| 日志 | 含义 |
|---|---|
| `Cairn 库表结构已就绪` | Cairn 库表已初始化（幂等） |
| `权限策略：未配置（全拒）` / `权限策略：N 条规则` | 当前生效的策略状态 |
| `数据源来自注册表：[...]` / `数据源：[*]（mysql，池 10）` | 业务库来源 |
| `未配置数据源（cairn.jdbc.url / CAIRN_JDBC_URL …）` | 只能 `/compile` |
| `--open 使用全放行策略，忽略库里的权限策略。仅适用于本地开发。` | 记得上线前去掉 `--open` |
| `Cairn 监听 :8080（…）` | 服务就绪 |
| `本服务不做认证，配置台亦无登录。必须部署在内网或反向代理认证之后。` | 非 IAM 模式的风险提醒 |
| `IAM 认证已启用：Bearer 内省 + 浏览器 OAuth2(PKCE) 会话（/bff/login）` | IAM 模式已开启 |
| `多实例运行态同步已启动：间隔 Nms` | 后台轮询已启动（`cairn.cluster.sync-interval-ms`） |
| `权限策略已同步到 rev=N（M 条规则）` / `生效本体已同步：vN（M 个概念）` | 本实例从库里拉到了其他实例保存的配置并热替换 |
| `读取策略 rev=… 失败，查询侧暂切全拒（fail-closed）` | 读策略瞬间失败（如库连接抖动）；下次同步自动重试恢复 |

---

## 下一步读什么

- [SOP](sop.md) —— 从零建一个自己的语义模型（不用示例数据）
- [示例：零售](../examples/retail/README.md) —— 本指南用到的完整案例与每一个期望数字
- [示例：便利店](../examples/c-store/README.md) —— 组织/品类层级、日快照、退款负数行、口径校验
- [设计稿](design.md) / [Apache Ossie 入门](ossie-primer.html) —— 理解模型格式与取舍
- [本地开发](local-dev.md) —— 真库差分测试、Doris、IAM 联调、CI
- [决策记录（ADR）](decisions/README.md) —— 40 条设计决策的「为什么」
