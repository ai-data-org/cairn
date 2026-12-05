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

### 跳过行为

连不上的库会**整组跳过**并打印原因，不会假装通过。两个库都没起时
`cairn-exec` 一个测试都不跑，但会明确告诉你为什么。
