# 本地开发

## 差分测试需要真库

`cairn-exec` 的差分测试跑真实数据库，不用 H2 —— 原因见
[ADR-0005](decisions/0005-differential-testing-on-real-mysql.md)。

### MySQL

```bash
# 任何有 chatdata_eval（或任意可建表的库）的 MySQL 8 都行
mvn test -Dcairn.test.mysql.jdbc='jdbc:mysql://127.0.0.1:3306/chatdata_eval' \
         -Dcairn.test.mysql.user=root -Dcairn.test.mysql.password=root
```

默认连 `127.0.0.1:3306/chatdata_eval`，`root/root`。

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
`cairn-exec` 一个测试都不跑，但会明确告诉你为什么。
