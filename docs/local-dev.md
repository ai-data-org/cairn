# 本地开发

## 差分测试需要真库

`cairn-common-exec` 的差分测试跑真实数据库，不用 H2 —— 原因见
[ADR-0005](decisions/0005-differential-testing-on-real-mysql.md)。

### MySQL

```bash
# 任意可建表的 MySQL 8 库都行；本地可先建一个专用测试库
# mysql -uroot -p -e "CREATE DATABASE IF NOT EXISTS cairn_test DEFAULT CHARSET utf8mb4"
mvn test -Dcairn.test.mysql.jdbc='jdbc:mysql://127.0.0.1:3306/cairn_test' \
         -Dcairn.test.mysql.user=root -Dcairn.test.mysql.password=root
```

默认连 `127.0.0.1:3306/cairn_test`，`root/root`（测试会自行建表/清理）。

### PostgreSQL

```bash
docker run -d --name cairn-pg -e POSTGRES_PASSWORD=postgres -p 5433:5432 postgres:17
```

默认连 `127.0.0.1:5433/postgres`，`postgres/postgres`。用 5433 是为了不和本机
可能存在的 PG 冲突。

### Apache Doris

```bash
./bin/doris-up.sh
```

脚本会起 FE + BE 并等到能建表。**它的参数都是踩出来的**：

| BE 的检查 | 过不了的表现 | 解法 |
|---|---|---|
| `vm.max_map_count >= 2000000` | `Please set vm.max_map_count…` | 特权容器内 `sysctl -w` |
| 不能有 swap | `Please disable swap memory…` | 特权容器内 `swapoff -a` |
| `nofile >= 655350` | `Set max number of open file descriptors…` | `--ulimit nofile=655350:655350` |

前两项在 macOS 上改不了宿主（没有 `vm.max_map_count` 这个 oid），
但 `--privileged` 容器内可以，且只影响容器。

另外两点容易踩：

- JDBC URL **必须带库名**（`jdbc:mysql://127.0.0.1:9030/cairn_test`），
  Doris 不像 MySQL 那样有默认库，否则报 `No database selected`
- 建表必须写 `UNIQUE KEY`/`DUPLICATE KEY` + `DISTRIBUTED BY HASH`
  + `replication_num=1`，且 DDL 异步 —— 见 `Fixture.createSchemaForDoris`

### 跳过行为

连不上的库会**整组跳过**并打印原因，不会假装通过。两个库都没起时
`cairn-common-exec` 一个测试都不跑，但会明确告诉你为什么。

## 接入 IAM（可选）

默认 `CAIRN_IAM_ENABLED=false`，本地开发不需要 IAM。要联调 iam-platform 登录 +
功能权限 + Bearer 时，按下面步骤起一套本地环境（细节与验收项见
[ADR-0038](decisions/0038-iam-integration.md)）：

### 1. 前置依赖

| 依赖 | 说明 |
|---|---|
| Redis 6379 | IAM 的会话/令牌存储，也是 Cairn 的会话与内省缓存 |
| MySQL 3306 | IAM 库 `iam_platform`（与 Cairn 的 `cairn` 库可同实例） |
| iam-platform | 上游仓库 `https://github.com/ai-data-org/iam-platform.git` |
| `iam-client` | 先装进本地 `~/.m2`，见下 |

```bash
# 只需一次（CI 也跑这一步；匿名 clone，不需要凭据）
git clone --depth 1 https://github.com/ai-data-org/iam-platform.git /tmp/iam-platform
cd /tmp/iam-platform && mvn -B -q -DskipTests install -pl iam-client -am
```

### 2. 启动 IAM（9000）

完整步骤见 iam-platform 的 `docs/local-dev.md`，最小步骤：

```bash
cd /tmp/iam-platform
cp .env.example .env && set -a && . ./.env && set +a   # 填 MySQL 密码；IAM_ISSUER=http://127.0.0.1:9000
mysql -uroot -p -e "CREATE DATABASE IF NOT EXISTS iam_platform DEFAULT CHARSET utf8mb4"
for f in sql/*.sql; do mysql -uroot -p iam_platform < "$f"; done  # 02-seed-dev.sql 建 admin/admin123，仅本地
mvn -DskipTests package
java -jar iam-server/target/iam-server-0.1.0-SNAPSHOT.jar
```

管理台 <http://127.0.0.1:9000/iam/app/>。

### 3. 在 IAM 登记 Cairn（只需一次）

在管理台「应用」页新建两个客户端，**`client_secret` 只在响应里出现一次**：

| 用途 | appCode / 类型 | clientId | 配置 |
|---|---|---|---|
| 网页应用（BFF） | `cairn` / `WEB_APP` | `cairn-app` | redirectUri `http://127.0.0.1:18090/bff/callback`，PKCE，scopes 留空 |
| 服务客户端 | `cairn_rs` / `SERVICE` | `cairn-resource-server` | scopes `iam.permission.report`、`iam.principal`、`iam.data.scope` |

记下两个 secret，在 shell 里 `export`（不要写进仓库）。首次启动后到「权限审核」通过
`cairn.*` 权限码，再给角色勾选（`super_admin` 自动拥有全部已审核权限）。

### 4. 启动 Cairn（18090）

```bash
# 复制变量名模板；.env 已被 .gitignore 忽略，填入真实密钥后 source
cp .env.example .env
set -a; . ./.env; set +a

# 改过 pom.xml 后先删掉旧的 classpath 缓存
rm -f cairn-app-web/target/cp.txt
bin/cairn serve --port 18090
```

> 示例端口用 18090；`IAM_BFF_REDIRECT_URI` 必须与 IAM 登记的回调地址一致。
> 没有 Redis 时可以临时 `CAIRN_IAM_SESSION_STORE=memory`（仅单机/本地，生产用默认 `redis`）。

### 5. 验收

- 浏览器打开 <http://127.0.0.1:18090/console/> → 跳 IAM 登录（admin / admin123 + 验证码）
  → 回控制台，顶栏显示「管理员」与角色；试查使用登录身份，审计记录 IAM 用户名；
  退出后回到 `/console/login`。
- Bearer：用 IAM 签发的 opaque token 调 `POST /api/v1/meta`、`/compile` 成功；
  伪造 `X-Cairn-*` 头被忽略；无效令牌 401 `unauthenticated`；IAM 停掉时 503 `iam_unavailable`。
- 数据范围桥接（可选）：启动时加 `CAIRN_IAM_DATASOURCES_ORDERS=order.data.orgScope`
  （注意环境变量名**去掉连字符**，写成 `CAIRN_IAM_DATA_SOURCES_ORDERS` 会静默不生效）。

## CI

`.github/workflows/ci.yml` 在 push / PR 时跑 `mvn verify`，
起 MySQL 8.4 与 PostgreSQL 17 的 service container，让差分测试真跑。

它比本地多做的几件事：

0. **先安装 `iam-client`**：`iam-client` 没有发布到 Maven 中央仓库，CI 在
   `mvn verify` 之前做一次匿名 clone（`https://github.com/ai-data-org/iam-platform.git`）
   + `mvn -B -q -DskipTests install -pl iam-client -am`。本地首次构建也要做同样的事
   （见上文「接入 IAM」）。CI 里不需要任何 secret。
1. **覆盖率门禁**（`mvn verify`，不是 `mvn test`）—— 见 ADR-0017
2. **检查差分测试没被跳过**：库在 CI 里一定在，若还是跳过说明连接配置坏了。
   只查依赖真库的四个类，Doris 例外（见下）

Doris 不进 CI：集群要 `--privileged` 改内核参数、跑 8–15 分钟、
失败多半是环境问题。合并涉及方言渲染的改动前，本地跑一次：

```bash
./bin/doris-up.sh
mvn -pl cairn-common-exec test
```
