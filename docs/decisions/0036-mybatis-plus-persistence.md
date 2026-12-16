# ADR 0036：持久化改用 MyBatis-Plus + Lombok（取代手写 JDBC Store）

- 状态：接受
- 日期：2026-12-17
- 关联：[ADR-0035](0035-unified-cairn-database.md)（统一 Cairn 库）、
  [ADR-0010](0010-versioned-model-store.md)（模型版本与乐观锁）

## 背景

合并成统一 Cairn 库后，`com.liusongbo.cairn.web.config` 下出现了一批
`xxxStore`：`ModelStore`、`OntologyStore`、`AccessPolicyStore`、`DataSourceStore`、
`MetricOwnerStore`、`CommentStore`、`JdbcAuditSink`、`AuditQuery`、`AuditSamples`、
`HealthWatch`。它们都是手写 JDBC（`PreparedStatement` / `ResultSet` / SQL 字符串）的
样板代码：每个实体一套增删改查、聚合统计靠手写 SQL、事务靠 `Jdbc.inTransaction`，
字段增减要同时改 SQL、读取、映射三处。

## 决策

1. **引入 MyBatis-Plus**：`com.baomidou:mybatis-plus-spring-boot4-starter:3.5.17`
   （与 chatdata-agent 一致，Spring Boot 4 starter）。
2. **实体与 Mapper**：`com.liusongbo.cairn.web.entity` 下每张表一个实体
   （`@Data` + `@TableName` + `@TableId`，Lombok 生成 getter/setter）；
   `com.liusongbo.cairn.web.mapper` 下每个实体一个 `BaseMapper<T>` 接口（`@Mapper`）。
   `CairnSpringConfig` 上 `@MapperScan("com.liusongbo.cairn.web.mapper")`，
   只扫 mapper 子包，避免把 service 接口误注册成 Mapper。
3. **引入 Lombok**：只用于实体（编译期注解处理，`optional` 依赖不传递到打包产物）。
4. **Repository 取代 Store**：原 `xxxStore` 的 public 接口不保留，业务改为调用
   `CairnModelRepository`、`CairnOntologyRepository`、`CairnPolicyRepository`、
   `CairnDataSourceRepository`、`CairnMetricOwnerRepository`、`CairnCommentRepository`
   等 Repository。查询用 `LambdaQueryWrapper` / `LambdaUpdateWrapper`；
   列表统计与审计聚合在内存里完成（先按时间窗/条件 `selectList`，再按 key 聚合），
   不写手写 SQL；多语句写操作（发布、数据源创建/更新、策略保存、责任人保存）
   使用 Spring `@Transactional`。
5. **审计写入**：`MybatisAuditSink`（实现 `AuditSink`）通过 `CairnAuditMapper` 写入；
   脱敏、截断、吞异常报警语义不变。`AuditQuery` / `AuditSamples` 改为
   `CairnAuditMapper` 查询 + 内存聚合。
6. **旧审计迁移**：`LegacyAuditMigration` 源库与目标库都通过 MyBatis-Plus 的
   `CairnAuditMapper` 读写（源库用临时 `DriverManagerDataSource`），按 `trace_id`
   去重，语义不变。
7. **容器外启动**：web `Main`、MCP `Main` 与测试用 `CairnDatabase` 手工构建
   `MybatisConfiguration` + `MybatisSqlSessionFactoryBuilder` + `SqlSessionTemplate`，
   与 Spring 自动配置使用同一套实体与 Mapper。
8. **建表**：`SchemaInitializer` 用 MyBatis-Plus `DdlScript` 执行
   `cairn-schema.sql`（静默 ScriptRunner 的 stdout，避免污染 MCP stdio），
   老库补列用 JDBC `DatabaseMetaData` 判断；迁移脚本由启动期
   `SchemaInitializer` 调用。
9. **错误映射**：`GlobalExceptionHandler` 额外映射 Spring `DataAccessException`
   → 500 `db_error`（不暴露 SQL 原文）；乐观锁冲突统一为
   `OptimisticLockConflictException` → 409 `conflict`（带 `expectedRev`/`actualRev`）。

## 明确不做

- 不引入 `mybatis-plus-jsqlparser` 分页插件（本地离线仓库不可解析，且现有列表
  规模小，内存分页足够；将来需要时再引入）。
- 不保留 `ModelStore` 等旧 Store 的 public 方法签名，也不保留手写 SQL / JDBC
  的 Store 实现。
- 对外 HTTP API 形状与错误码保持不变，仅内部持久化实现替换。

## 后果

- 实体/Mapper/Repository 分层清晰，新增列只改实体与必要的映射。
- 仍需注意：`update*` 默认不写 null，清空列（数据源密码、策略文档等）必须用
  `LambdaUpdateWrapper.set(..., null)`；时间戳在 Repository 里显式赋值，
  不再依赖数据库 `ON UPDATE CURRENT_TIMESTAMP`。
- 列表统计与审计聚合是内存计算，数据量很大时需要再评估是否下推 SQL。
