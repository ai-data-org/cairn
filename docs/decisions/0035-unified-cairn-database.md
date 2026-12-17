# ADR 0035：Cairn 统一库 —— 配置、审计与业务数据源注册合库，密码加密落库

- 状态：接受
- 日期：2026-12-16
- 关联：[ADR-0009](0009-audit-intent-not-results.md)（审计分库）、
  [ADR-0026](0026-datasource-registry.md)（数据源注册：密码不落库）、
  [ADR-0033](0033-spring-boot-migration.md)（Spring Boot 迁移）

## 背景

此前 Cairn 有三套独立的数据库连接配置：

- 配置库 `cairn.store.jdbc.*`（`CAIRN_STORE_JDBC_URL`）——模型、本体、策略、数据源注册表、治理表
- 审计库 `cairn.audit.jdbc.*`（`CAIRN_AUDIT_JDBC_URL`）——`cairn_audit` 写入，外加一条独立的
  只读连接给影响面分析与审计查询
- 业务库 `cairn.jdbc.*`（`CAIRN_JDBC_URL`）——执行查询的单通配数据源，密码在环境变量里

同时存在文件模型模式（`cairn serve model.yaml`）与配置库模式（`cairn serve --store`），
MCP 也有 `--model` / `--store` 两种入口。数据源注册表的密码只从
`CAIRN_DS_<NAME>_PASSWORD` 环境变量读，连接池参数是全局一份。

运维要配三组 URL、三组账号密码、多个开关；换一个环境就要改启动命令；
数据源密码不能从界面配置，连接池也不能按数据源调整。

## 决策

1. **统一成一个 Cairn 库**：用 `spring-boot-starter-jdbc` + Spring Boot 的
   `spring.datasource.*` 自动配置（HikariCP）管理 Cairn 自己的库。模型、本体、策略、
   数据源注册表、治理表与审计表 `cairn_audit` 全部在同一个库里，schema 由
   `cairn-schema.sql` 在启动时幂等初始化。
2. **移除独立审计配置**：`cairn.store.jdbc.*` 与 `cairn.audit.jdbc.*`（及对应环境变量）
   删除；`AuditReadConnection` 与独立审计连接池删除；审计写入、审计查询、影响面样本
   全部复用同一个 `DataSource`。`cairn.audit.sensitive-fields` 保留。
3. **单一运行模式**：删除 `cairn serve <model.yaml>`、`--store`、`cairn.admin.enabled`、
   `Config.ofModel` 的文件模式；删除 MCP 的 `--model` / `--store`。模型一律来自
   `StoreBackedProvider`（Cairn 库里已发布的版本）。
4. **数据源密码加密落库**：新增 `SecretCipher` SPI 与本地主密钥实现
   `LocalMasterKeyCipher`（AES-256-GCM，12 字节随机 IV，128 位 tag）。主密钥来自
   `CAIRN_MASTER_KEY`（Base64 的 32 字节）或 `CAIRN_MASTER_KEY_FILE`。
   密文封装 `v1:local:<keyId>:<base64(iv||ct||tag)>`，AAD 绑定数据源行 id
   （`datasource:<id>`），防止密文被挪到另一行。`cairn_datasource` 新增
   `password_enc / password_alg / password_key_id / password_updated_at`；
   旧的 `password_env` 列保留为历史列但不再读取；`CAIRN_DS_<NAME>_PASSWORD` 环境变量移除。
   接口与页面永远不返回明文或密文，只返回 `passwordSet`。
5. **连接池参数进注册表**：`cairn_datasource` 新增 `pool_max_size / pool_min_idle /
   pool_connection_timeout_ms / pool_idle_timeout_ms / pool_max_lifetime_ms`，
   在配置台登记/编辑数据源时一起配置；空值回落到 `cairn.pool.*` 默认值。
6. **保留** `cairn.jdbc.*`（单通配业务数据源兜底）、`cairn.pool.*`（业务库连接池默认值）、
   `cairn.audit.sensitive-fields`、`cairn.ontology.file`。
7. **旧 `cairn_audit` 数据直接迁移**：启动时若配置了 `CAIRN_LEGACY_AUDIT_JDBC_URL`
   （及可选 `_USER` / `_PASSWORD`），按 `trace_id` 幂等复制到统一库，不删源数据；
   另提供 `scripts/migrate-legacy-audit.sql` 供离线迁移。
8. **DAO 不再持长连接**：持久化改由 MyBatis-Plus 承载（见
   [ADR-0036](0036-mybatis-plus-persistence.md)），Mapper 通过 Spring 事务边界
   与 `SqlSessionTemplate` 每次操作借还连接；不再有手写 JDBC 的 Store。

## 合库后的审计隔离风险（接受）

ADR-0009 原先把审计单独分库，理由是「审计表本身不该因为配置库的读写权限被改」。
合库后配置与审计**同库同账号**，接受以下风险并明确记录：

- **能读写 Cairn 库的人可以改/删审计记录**。数据库层无法再靠分库隔离；
  补偿措施是数据库账号权限收敛、审计表定期导出到只追加的存储（如对象存储/WORM）、
  以及对 `cairn_audit` 的变更做数据库层审计日志。
- **应用连接串泄露的影响面变大**：拿到 Cairn 库连接串就能读审计。
  应用账号只授予 DML（不含 DROP/TRUNCATE），并限制来源网段。
- **配置与审计互相影响**：Cairn 库不可用时，查询的审计写入会失败
  （`MybatisAuditSink.record` 吞异常并报警，不阻断查询），审计查询页也不可用。
  这是可用性上的耦合，换来的是部署与运维复杂度的显著下降。
- **备份策略**：备份 Cairn 库等于同时备份配置与审计；恢复时一并回滚。
  如果合规要求审计不可回滚，需要单独的归档通道。

如果将来合规要求恢复物理隔离，`SecretCipher` 与 `DataSource` 注入点已经收口，
可以把审计表切回独立 `DataSource`（在 `CairnSpringConfig#auditSink` 里换 bean 即可），
不需要再改各个 Store。

## 后果

- 运维只需要配置一个 `spring.datasource.*` 与一个主密钥
- 数据源注册表可完全在界面维护：URL、方言、用户名、密码、连接池参数
- 启动时多一步 schema 初始化（幂等）与可选旧审计迁移
- 主密钥丢失意味着已保存的数据源密码无法解密，需要在配置台重新录入；
  主密钥轮换需要重新保存各数据源密码（当前版本未实现自动重加密）
- ADR-0026 的「密码不落库」决定被本 ADR 取代（改为密文落库 + 主密钥）
- ADR-0009 的「审计分库」决定被本 ADR 取代（见上「审计隔离风险」）
