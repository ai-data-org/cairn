-- 旧版独立审计库 cairn_audit → Cairn 统一库 cairn_audit 迁移脚本（ADR-0035）
--
-- 用法（在同一个 MySQL 实例上、或先导出导入旧库后执行）：
--   mysql -h <host> -u <user> -p <cairn_db> < scripts/migrate-legacy-audit.sql
--
-- 前提：旧审计库的表已导入到当前库的临时名 cairn_audit_legacy
-- （例如 mysqldump cairn_audit | mysql cairn_db 后 RENAME TABLE）。
-- 幂等：INSERT IGNORE 按 trace_id 去重，可重复执行。
--
-- 也可以不手工执行：给服务端配置环境变量
--   CAIRN_LEGACY_AUDIT_JDBC_URL / CAIRN_LEGACY_AUDIT_JDBC_USER / CAIRN_LEGACY_AUDIT_JDBC_PASSWORD
-- 启动时会自动按 trace_id 幂等迁移。

CREATE TABLE IF NOT EXISTS cairn_audit (
  trace_id      VARCHAR(64)  NOT NULL COMMENT '请求标识。重放时用它定位',
  at_time       TIMESTAMP    NOT NULL COMMENT '发生时间',
  user_id       VARCHAR(128) NOT NULL COMMENT '主体',
  roles         VARCHAR(512) NULL     COMMENT '角色，逗号分隔',
  outcome       VARCHAR(16)  NOT NULL COMMENT '结论。COMPILED / REJECTED / EXECUTED / FAILED',
  reason        VARCHAR(48)  NULL     COMMENT '拒绝原因。仅 outcome=REJECTED 时有值',
  metrics       TEXT         NULL     COMMENT '查询的指标，逗号分隔',
  group_by      TEXT         NULL     COMMENT '查询的维度，逗号分隔',
  filter_fields TEXT         NULL     COMMENT '筛选字段名，逗号分隔。不含值',
  grain         VARCHAR(16)  NULL     COMMENT '时间粒度',
  sql_text      TEXT         NULL     COMMENT '编译产出的 SQL',
  params        TEXT         NULL     COMMENT '绑定参数。敏感字段的值已替换成 ***',
  row_count     INT          NULL     COMMENT '返回行数。仅 outcome=EXECUTED 时有值',
  truncated     BOOLEAN      NULL     COMMENT '是否因行数上限被截断',
  elapsed_ms    BIGINT       NULL     COMMENT '耗时（毫秒）',
  error_msg     VARCHAR(512) NULL     COMMENT '内部错误摘要。不含堆栈',
  PRIMARY KEY (trace_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='查询审计。只记意图与事实，不记返回数据（ADR-0009）';

INSERT IGNORE INTO cairn_audit
  (trace_id, at_time, user_id, roles, outcome, reason,
   metrics, group_by, filter_fields, grain,
   sql_text, params, row_count, truncated, elapsed_ms, error_msg)
SELECT trace_id, at_time, user_id, roles, outcome, reason,
       metrics, group_by, filter_fields, grain,
       sql_text, params, row_count, truncated, elapsed_ms, error_msg
FROM cairn_audit_legacy;
