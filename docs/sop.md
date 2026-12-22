# Cairn SOP：从零到一个能查的语义模型

> 这份手册写给**第一次用 Cairn 的人**。跟着做一遍，你会得到一个
> 能编辑、能体检、能预览、能发布、能用 HTTP 查的语义模型。
>
> 全程不需要写 Java，只需要一个 MySQL 和浏览器。

---

## 0. 先理解一件事：这个产品拒绝你，是正常工作

Cairn 的核心承诺是「**只输出可证明正确的数字**」。所以它有一半时间在拒绝：

| 你会看到 | 意思 | 该怎么办 |
|---|---|---|
| `422 MISSING_CARDINALITY` | 你声明了两个表的关系，但没说「join 之后行数会不会放大」 | 在关系上补 `cardinality` |
| `422 FORBIDDEN` | 当前策略不允许用这个指标/字段 | 本地加 `--open`；生产写自己的权限策略 |
| `422 MASKED_DIMENSION` / `MASKED_FILTER` | 拿被脱敏的列做分组或筛选会泄露它的内容 | 换一列，或申请该列的完整访问权限 |
| `422 ROW_SCOPE_DENIED` | 策略判定你在这张表上没有可见行 | 联系管理员申请数据权限 |
| `409 model_not_published` | 模型还没有已发布版本 | 在配置台点「发布」 |
| `503 no_datasource` | 服务没配业务库 | 设置 `cairn.jdbc.url` 或 `CAIRN_JDBC_URL`，或在数据源页登记（热更新立即生效） |

**这些都是正确行为。** 它们出现时，Cairn 没有给你一个猜出来的数字。
看到拒绝不要绕着走 —— 那是它在替你挡住一个「数字看着对、实际错」的结果。

---

## 1. 准备

### 1.1 你需要

- JDK 21
- Maven 3.9+
- MySQL 8（Cairn 统一库和业务库可以用同一个实例、不同的库）
- Node 20+（只在要重新构建配置台前端时需要）

### 1.2 建两个库

```sql
CREATE DATABASE cairn      DEFAULT CHARSET utf8mb4;  -- Cairn 统一库：模型/本体/策略/数据源注册表/审计
CREATE DATABASE cairn_demo DEFAULT CHARSET utf8mb4;  -- 业务数据（演示用）
```

> 表结构由服务启动时按 `cairn-schema.sql` 幂等创建（含审计表 `cairn_audit`），
> 不需要手工建表。合库后审计表与配置表同库同账号 —— 风险与补偿措施见 ADR-0035。

### 1.3 造一张演示表

```sql
USE cairn_demo;
CREATE TABLE orders (
  order_id INT PRIMARY KEY,
  region   VARCHAR(32),
  amount   DECIMAL(12,2)
);
INSERT INTO orders VALUES
  (1,'华东',100.00), (2,'华东',200.50), (3,'华南',50.00), (4,'华北',300.00);
```

### 1.4 构建

```bash
cd /path/to/cairn   # 换成你的 Cairn 仓库目录
mvn -q clean install -DskipTests

# 配置台前端（只有改了前端才需要重跑）
cd cairn-console && npm install && npm run build
# 产物是 index-<hash>.js，不清空会累积旧文件并被打进 jar
rm -rf ../cairn-app-web/src/main/resources/console
mkdir -p ../cairn-app-web/src/main/resources/console
cp -r dist/* ../cairn-app-web/src/main/resources/console/
cd .. && mvn -q -pl cairn-app-web clean install -DskipTests
```

---

## 2. 启动

```bash
export SPRING_DATASOURCE_URL='jdbc:mysql://127.0.0.1:3306/cairn?allowPublicKeyRetrieval=true&useSSL=false'
export SPRING_DATASOURCE_USERNAME=root SPRING_DATASOURCE_PASSWORD=root
# 主密钥：加密数据源注册表里的密码（32 字节 Base64），例如 openssl rand -base64 32
export CAIRN_MASTER_KEY='<Base64 32 字节>'

export CAIRN_JDBC_URL='jdbc:mysql://127.0.0.1:3306/cairn_demo?allowPublicKeyRetrieval=true&useSSL=false'
export CAIRN_JDBC_USER=root CAIRN_JDBC_PASSWORD=root

./bin/cairn serve --port 8080 --open
```

- `--open` = 全放行策略，**只能用于本地**。不加的话所有查询都返回 `FORBIDDEN`。
- 业务库方言**不用配**：按 JDBC URL 自动推断（`jdbc:mysql:` → mysql）。
  推断不出来时会报错退出，不会猜一个默认值。
- 以上配置也可以写进 `cairn-app-web/src/main/resources/application.yml`（或外部
  `application.yml`）：Cairn 统一库用 `spring.datasource.*`，业务库用 `cairn.jdbc.*`；
  环境变量优先级更高。密码建议仍只走环境变量。

**期望看到的启动日志**（关键几行；顺序与措辞以实际输出为准）：

```
Cairn 库表结构已就绪
本体从配置库加载：<name> v1（N 个概念）
权限策略：未配置（全拒）           （不加 --open 时）
数据源：[*]（mysql，池 10）
审计写入 Cairn 统一库，脱敏字段：[]
--open 使用全放行策略，忽略库里的权限策略。仅适用于本地开发。
Cairn 监听 :8080（查询 /compile /query /health 与配置台 /api/v1/** /console/**）
本服务不做认证，配置台亦无登录。必须部署在内网或反向代理认证之后。
```
（开启 `CAIRN_IAM_ENABLED=true` 时最后一行换成 `IAM 认证已启用：Bearer 内省 + 浏览器 OAuth2(PKCE) 会话（/bff/login）`，详见下文 5.3 与 ADR-0038。）

查询端点与配置台是**同一个 Spring 应用、同一个上下文、同一个端口**（默认 8080）：
`/compile`、`/query`、`/health`、`/models` 是数据面，`/api/v1/**`、`/console/**`
是配置台。数据源注册表里有记录时用注册表（每个数据源可带自己的方言）；
注册表为空时回落到配置里的单通配数据源（`cairn.jdbc.url` / `CAIRN_JDBC_URL`）。

如果看到 `未配置数据源（cairn.jdbc.url / CAIRN_JDBC_URL）`，说明业务库没配上 ——
之后 `/query` 会返回 503，只能用 `/compile`。

---

## 3. 配置台：建模型

打开 <http://127.0.0.1:8080/console/models>。

> **这一章不带概念归属。** 想用本体（按父概念筛自动含子概念），
> 先做完第 4 章建本体、发布，再回来发一个带归属的新版本。
> 反过来的话，体检会提示「这个概念归属在生效的本体里找不到」——
> 不是配错了，是本体还没建。

### 3.1 首次进入

系统会有一个 `default` 模型，状态「未发布」。点进去。

### 3.2 新建草稿

点「＋ 新草稿」。编辑器里会出现一份**能直接跑的模板**：

```yaml
version: "0.3.0.dev0"
name: default
datasets:
  - name: orders
    source: cairn_demo.orders
    primary_key: [order_id]
    fields:
      - name: order_id
        expression: {sql: order_id}
      - name: region
        expression: {sql: region}
      - name: amount
        expression: {sql: amount}
        datatype: Decimal
    metrics:
      - name: revenue
        expression: {sql: SUM(amount)}
        datatype: Decimal
```

> **指标要写在它所属的 dataset 下。** 写在顶层（`metrics:` 与 `datasets:`
> 同级）的指标没有归属表，编译时会报
> 「这些指标无法确定读哪张表，无法规划」。

### 3.3 体检

点「体检」。没有问题时显示通过。有问题的两种典型输出：

```json
{
  "ok": false,
  "findings": [{
    "relationship": "orders.region",
    "problem": "这个概念归属「SalesDept」没有子类型，所以按它筛选时不会展开。",
    "suggested": "如果本意是「筛父概念时自动含子类型」，把归属改成它的祖先；…"
  }]
}
```

```json
{
  "ok": false,
  "findings": [{
    "relationship": "o2c",
    "problem": "没有声明 cardinality。所有依赖这条关系的查询都会被拒绝 —— 引擎无法证明 join 之后行数不会放大。",
    "suggested": "to_columns [customer_id] 覆盖了 customers 的主键 [customer_id]…建议写 cardinality: ManyToOne"
  }]
}
```

**体检只建议，不修改。** 推断出来的基数可能错，错着写进文档就是一次静默错误。

> **顺序很重要：概念归属要等本体发布之后再配。**
> 模型里写了 `data: {concept: Dept}` 但本体里还没有 `Dept` 时，
> 体检会报「这个概念归属在生效的本体里找不到」—— 那不是配错了，
> 是本体还没建。先做第 4 章，再回来配归属。

### 3.4 预览（只有 SQL，没有数据）

在「编译预览」里填：

- 指标：`revenue`
- 分组：`orders.region`
- 方言：会自动填成服务端的实际方言

点「编译」，得到：

```sql
SELECT `t1`.`region` AS `orders.region`, SUM(`t1`.`amount`) AS `revenue`
FROM cairn_demo.orders `t1`
GROUP BY `t1`.`region`
```

> 草稿**不返回数据**是刻意的（ADR-0010）。数据只在发布后、通过 `/query` 出。

### 3.5 发布

点「发布」。弹窗会先做**影响面分析**，然后告诉你：

- 有多少条历史查询会因为这个版本而**回归**（原本能跑，现在被拒）
- 有多少条会**修好**

首次发布会显示「影响面只能参考」—— 没有旧版本可对照。
如果服务端没接审计库，弹窗会明确写「**无法分析影响面**」，
而不是「没有问题」。这两种情况必须分清楚。

发布成功后所有后续查询立即使用这个版本。

---

## 4. 本体：让「筛父概念」自动含子概念

本体是可选的一步。不做的话概念闭包恒等，查询行为不变。

### 4.1 建本体

左侧导航「本体」→ 新建，名字用 ASCII（它进 URL）。

### 4.2 新草稿

空本体点「＋ 新草稿」，得到一份**两级**模板：

```yaml
name: org
ontology:
  - concept: Dept
    type: EntityType
    description: 部门（父概念）
  - concept: TechDept
    type: EntityType
    extends: [Dept]
  - concept: RndDept
    type: EntityType
    extends: [TechDept]
  - concept: SalesDept
    type: EntityType
    extends: [Dept]
```

两条硬规则：

1. **`extends` 必须是数组**：`extends: [Dept]`，不是 `extends: Dept`。
2. **不能有环**：`A extends B` 且 `B extends A` 保存时会被拒绝。

### 4.3 发布本体

发布后：

- `/api/v1/concepts` 立即返回新的概念树，模型页的概念下拉能选到
- **查询服务也立即生效，不用重启**（同一个 Spring 应用里 `OntologyRuntime` 直接把新本体
  同步给 `CairnQueryService`）。日志里会看到一行：
  `本体已生效：v1（N 个概念，M 个有子类型），…`

有已发布模型因此变成悬空引用时，日志会改打 WARN 并列出受影响的模型与字段数。

### 4.4 给字段配概念归属（表单）

> 本节是**回到第 3 章的模型草稿**上继续改，然后重新发布一版。

回到模型页 → 打开草稿 → 「概念归属」区域找到字段，在下拉里选中一个概念
（选「（无）」即清除）。

改动**立刻写进编辑器的文档文本，但不保存** —— 你还要点「保存」。
这样「试一下下拉」不会变成一次版本写入。

生成的 YAML 长这样（其余字节和注释一个不动）：

```yaml
      - name: region
        expression: {sql: region}
        nonportable_extensions:
          - vendor_name: cairn
            data: {concept: Dept}
```

> **字段要挂到「有子类型的父概念」上。** 挂到叶子（比如 SalesDept）时，
> 它的闭包只有自己 —— 用户筛任何父概念都不会展开，
> SQL 直接是 `region = 'Dept'`，返回零行。体检会提示这一点。

### 4.5 效果

发布后，查询里筛 `Dept`：

```
filter: {field: orders.region, operator: EQ, value: Dept}
→ WHERE `t1`.`region` IN (?, ?, ?)   params: [Dept, RndDept, SalesDept, TechDept]
```

筛中间层 `TechDept` 只展开到 `{TechDept, RndDept}` —— **不包含兄弟 SalesDept**。
筛普通值 `华东` 原样不展开。

> 概念闭包靠 **`value` 写成概念名**触发。请求体里没有 `concept` 这个键 ——
> 传了会被 400 拒绝（见 §6 的「未知键」）。

---

## 5. 用 HTTP 查

### 5.1 查询

```bash
curl -s -X POST http://127.0.0.1:8080/query -H 'Content-Type: application/json' -d '{
  "metrics": ["revenue"],
  "groupBy": ["orders.region"]
}'
```

```json
{
  "status": "executed",
  "sql": "SELECT `t1`.`region` AS `orders.region`, SUM(`t1`.`amount`) AS `revenue` ...",
  "params": [],
  "plan": {"aggregateLocality": false, "grain": "DAY", "joins": []},
  "elapsedMs": 14,
  "columns": ["orders.region", "revenue"],
  "rows": [["华东", 300.5], ["华南", 50.0], ["华北", 300.0]],
  "truncated": false
}
```

### 5.2 只编译不执行

用 `/compile`。它不碰业务库，没配数据源也能用。

### 5.3 带权限身份

**默认模式（`CAIRN_IAM_ENABLED=false`）**：服务本身不做认证，信任网关注入的头：

```bash
curl -X POST http://127.0.0.1:8080/query \
  -H 'X-Cairn-User: alice' \
  -H 'X-Cairn-Roles: analyst' \
  -H 'X-Cairn-Attr-region: %E5%8D%8E%E4%B8%9C' \
  -d '{"metrics":["revenue"],"groupBy":["orders.region"]}'
```

> 属性值要用 URL 编码：HTTP 头只能是 ASCII。
> **必须把这个服务放在可信网关后面** —— 否则任何人伪造 `X-Cairn-*` 就是越权。

**IAM 模式（`CAIRN_IAM_ENABLED=true`）**：`X-Cairn-*` 头被完全忽略，只认
`Authorization: Bearer <IAM opaque token>`（经 IAM `/iam/principal` 内省）：

```bash
curl -X POST http://127.0.0.1:18090/query \
  -H 'Authorization: Bearer <IAM opaque token>' \
  -H 'Content-Type: application/json' \
  -d '{"metrics":["revenue"],"groupBy":["orders.region"]}'
```

- 无令牌/无效令牌 → 401；无功能权限 → 403；IAM 不可用 → 503 `iam_unavailable`（不返回数据）。
- 浏览器打开 `/console/` 会跳 IAM 登录页（授权码 + PKCE），登录身份自动用于试查与审计。
- 权限码清单、应用/客户端登记与本地联调步骤见 [ADR-0038](decisions/0038-iam-integration.md)。

### 5.4 拒绝长什么样

```json
{
  "status": "rejected",
  "reason": "MISSING_CARDINALITY",
  "diagnostics": [{
    "reason": "MISSING_CARDINALITY",
    "severity": "ERROR",
    "message": "关系「orders → customers」没有声明基数，无法证明 join 之后 orders 的行不会被复制",
    "related": ["orders → customers"]
  }],
  "alternatives": []
}
```

HTTP 状态是 **422**，不是 5xx —— 拒绝是正常结果，不是服务器故障。

---

## 6. 请求体契约

**未知的键一律 400。** 这不是苛刻，是防「以为筛了、其实没筛」：
传一个 `concept` 键进筛选条件，如果被静默丢弃，条件照常生效但不会做
闭包展开 —— 用户拿到全量数据，还以为筛过了。

### 顶层键

| 键 | 必填 | 说明 |
|---|---|---|
| `metrics` | 是 | 指标名数组 |
| `groupBy` | 否 | 分组字段数组，`dataset.field` 或 `field` |
| `filters` | 否 | 筛选条件数组 |
| `grain` | 否 | `day`/`month`/`year`，默认 `day` |
| `limit` | 否 | 行数上限 |
| `model` | 否 | 模型名，默认 `default` |
| `dialect` | 否 | 不传则用服务端配置的方言 |

### 筛选条件的键

| 键 | 说明 |
|---|---|
| `field` | 字段引用 |
| `operator` | `EQ` / `NE` / `GT` / `GTE` / `LT` / `LTE` / `IN` / `NOT_IN` / `IS_NULL` |
| `value` | 值。**写成概念名会触发闭包展开** |

---

## 7. 运维检查清单

上线前：

- [ ] 去掉 `--open`，换成自己的 `AccessPolicy`
- [ ] `CAIRN_JDBC_DIALECT` 显式配置（不依赖推断）
- [ ] 已配置 `CAIRN_MASTER_KEY`（或 `CAIRN_MASTER_KEY_FILE`），并妥善保管（丢了旧密文解不开）
- [ ] 审计表与业务数据不在同一个业务库（合库后审计在 Cairn 统一库里，见 ADR-0035）
- [ ] 服务端口（8080）不暴露公网、或加反向代理认证
- [ ] 查询服务（8080）放在可信网关之后
- [ ] 启用 IAM 时：`CAIRN_IAM_ENABLED=true`，`IAM_BASE_URL`、`IAM_BFF_ID/SECRET`、
      `IAM_RESOURCE_ID/SECRET`、`IAM_BFF_REDIRECT_URI`、Redis 均通过环境变量注入
      （不写进配置文件/仓库）；IAM 侧已登记 `cairn` 应用与 `cairn-resource-server`
      服务客户端，且 `cairn.*` 权限码已审核并分配到角色
- [ ] 不启用 IAM 时：明确知道配置台无登录，仅部署在可信内网/反代认证之后
- [ ] `CAIRN_POOL_SIZE` 按「实例数 × 并发」算，不是越大越好
- [ ] 多实例部署：所有实例连同一个 Cairn 库、使用同一个 `CAIRN_MASTER_KEY`；配置变更在任一实例保存后，
      其他实例在下一个请求前自动收敛（`GET /api/v1/cluster/status`），无需重启

日常：

| 想知道 | 怎么做 |
|---|---|
| 谁查了什么 | 查 Cairn 统一库的 `cairn_audit` 表；`CAIRN_AUDIT_SENSITIVE_FIELDS` 里的字段值已脱敏 |
| 发布会不会打断别人 | 发布弹窗的影响面，或 `GET /api/v1/versions/{id}/impact?days=7` |
| 模型哪里配错了 | 配置台「体检」 |
| 为什么查不了 | 看 422 的 `reason` 与 `diagnostics` |
| 多个实例是不是都拿到最新配置 | `GET /api/v1/cluster/status` 看 `lastSyncAt` / `lastError` / `syncCount` |

---

## 8. 已知限制

说清楚比藏着强：

- **配置台认证取决于 `CAIRN_IAM_ENABLED`**：默认关闭时没有认证、定位是内网工具；
  开启后走 IAM 登录与功能权限（ADR-0038）。MCP 的 HTTP/SSE 端点（`/mcp`、`/sse`、`/mcp/message`）
  与 `/query` 同样受认证与数据范围闸门约束；stdio MCP 不在 IAM 认证范围内。
- **概念归属的表单只做「设置/清除一个字段的归属」**。改指标表达式、加字段还是手写 YAML。
- **`derived_by` 字符串不解析**（ADR-0029）：层级从关系上的
  `nonportable_extensions: {hierarchy: Dept}` 声明，用 `IN_SUBTREE` /
  `IN_ANCESTORS` 筛选；`requires` 只暴露不自动应用。
- **闭包表要自己建、自己刷**（ADR-0030）：Cairn 只读它，不建也不维护。
  内容不完整不会报错、只会让层级查询的数字偏小，所以发布前会探一次
  （表在不在 / 有没有自反行 / 节点有没有漏进表）。连不上业务库时跳过并明说没验。
- **可加性要自己声明**（ADR-0031）：Ossie 没有这个概念，默认 `true`。
  `COUNT(DISTINCT …)` / `MEDIAN` 这类指标请在扩展块里写
  `data: {additive: false}` —— 不写的话，证据包里的 `additive` 判定
  永远为真，而那是一条恒真的判定，等于没有。
- **证据包解释的是「这条 SQL 为什么对」**，不解释「模型的定义对不对」。
  后者靠体检（健康度 / lint）。另外 `join_safe` 只覆盖事实表到维度那一段，
  不是全图分析。
- **MCP 的 HTTP/SSE 端点挂在 Web 进程同端口**（默认开启，ADR-0040）：`/mcp`（Streamable HTTP）
  与 `/sse` + `/mcp/message`（旧版）；服务名为 `default` 的已发布模型。没有独立的 MCP 网关进程，
  也没有做 Streamable HTTP 的会话持久化（多实例间不共享会话；负载均衡需按会话粘滞或只用
  无状态调用）。SSE 长连接在优雅停机时会等待关闭（Tomcat 默认 30 秒），停服请提前断连或配
  `server.shutdown=immediate`。
- **多数据源**：可以在「数据源」页登记多个（各自 JDBC URL、用户名、方言、连接池参数、
  加密保存的密码），按模型里 `source` 的**前缀**匹配。没有登记记录时回落到环境变量里的
  单通配数据源 `CAIRN_JDBC_URL`。
- **审计清理/回放没有 CLI**，需要自己写 SQL。

---

## 9. 一次完整的自检（5 分钟）

> `/api/v1/**` 的响应统一是 `{code, message, data}`（成功 `code=200`），
> 错误是 `{code, message, details}`（字符串语义码，无 `status` 字段）。
> `/health`、`/compile`、`/query`、`/models` 是查询端点的既有形状，不套这个封套。
> 开启 IAM 时，除 `/health` 外的请求都要带 `Authorization: Bearer <token>` 或浏览器会话，
> 未认证会返回 401 JSON（不是上面的业务码）。

```bash
# 1. 服务活着
curl -s http://127.0.0.1:8080/health

# 2. 有已发布模型
curl -s http://127.0.0.1:8080/api/v1/models

# 3. 服务端方言正确
curl -s http://127.0.0.1:8080/api/v1/meta        # data.dialect = "mysql"

# 4. 概念树对
curl -s http://127.0.0.1:8080/api/v1/concepts

# 5. 编译能过
curl -s -X POST http://127.0.0.1:8080/compile -H 'Content-Type: application/json' \
  -d '{"metrics":["revenue"],"groupBy":["orders.region"]}'

# 6. 查询能出数，且数字和源表一致
curl -s -X POST http://127.0.0.1:8080/query -H 'Content-Type: application/json' \
  -d '{"metrics":["revenue"],"groupBy":["orders.region"]}'

# 7. 审计有记录
curl -s "http://127.0.0.1:8080/api/v1/versions/1/impact?days=7"
```

第 6 步最关键：**把返回的数字和直接查源表的数字对一遍**。
对不上就是有 bug，别往下一步走。
