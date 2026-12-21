-- =====================================================================
-- Cairn 统一库 schema（模型、本体、策略、数据源注册表、治理、审计）
--
-- 设计原则见 ADR-0010 / ADR-0014 / ADR-0035：
--   · 版本不可变 —— 改内容产生新版本，发布是切 PUBLISHED 指针
--   · 乐观锁 —— rev 列，保存时提交读到的值，不匹配即 409 冲突
--   · 内容存原文 —— doc 列存 Ossie YAML，不做结构化拆解
--     （规范还是 0.3.0.dev0，拆字段会在规范变更时被迫迁移）
-- =====================================================================

-- ---------------------------------------------------------------------
-- 模型。一个模型是一份 Ossie 文档的容器，本身不带内容。
-- 内容在 cairn_model_version 里，一个模型有多个版本。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_model (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  -- 会出现在 URL 与 API 的 model 参数里，所以限 ASCII
  name        VARCHAR(128) NOT NULL                COMMENT '模型名。字母开头，只含字母数字下划线短横，最长 64',
  description VARCHAR(512) NULL                    COMMENT '说明。给配置台的读者看，不参与编译',
  created_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  -- 软删除。**不硬删**：cairn_model_release 存着「谁在什么时候发布了什么」，
  -- 那是回溯事故的唯一证据（ADR-0011 的影响面分析也要它）。
  -- 删除已发布过的模型时只标记，查询与列表都不再返回它。
  deleted_at  TIMESTAMP    NULL                    COMMENT '废弃时间。非空表示已删除，不再出现在列表与查询中',
  PRIMARY KEY (id),
  UNIQUE KEY uk_cairn_model_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='语义模型。一个模型多个版本，同一时刻只有一个生效';

-- ---------------------------------------------------------------------
-- 模型版本。**内容不可变** —— 一旦发布，doc 列不再修改。
--
-- 状态机：
--   DRAFT ──发布──▶ PUBLISHED ──新版本发布──▶ ARCHIVED
--
-- 已归档的版本不删除：追溯时要能找回「某个时间点生效的是什么」。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_model_version (
  id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  model_id     BIGINT       NOT NULL                COMMENT '所属模型。关联 cairn_model.id',
  -- 同一模型内递增，从 1 开始
  version_no   INT          NOT NULL                COMMENT '版本号。同一模型内从 1 递增，不跨模型',
  status       VARCHAR(16)  NOT NULL                COMMENT '状态。DRAFT=草稿可改；PUBLISHED=生效中（同一模型只有一个）；ARCHIVED=曾发布已被替换',
  -- 不拆成结构化字段：Ossie 还是 0.3.0.dev0，字段会变
  doc          LONGTEXT     NOT NULL                COMMENT 'Ossie 模型文档原文（YAML）。存原文不拆字段，规范演进时不必迁移表',
  -- 乐观锁。编辑是长事务（人在思考），悲观锁会让人干等半小时
  rev          INT          NOT NULL DEFAULT 1      COMMENT '乐观锁版本号。保存时提交读到的值，不匹配返回 409 冲突',
  created_by   VARCHAR(128) NULL                    COMMENT '创建人。来自配置台的「操作人」输入',
  created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_by   VARCHAR(128) NULL                    COMMENT '最后修改人',
  updated_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  published_by VARCHAR(128) NULL                    COMMENT '发布人。发布是破坏性动作，必须留痕',
  published_at TIMESTAMP    NULL                    COMMENT '发布时间。为空表示从未发布',
  PRIMARY KEY (id),
  UNIQUE KEY uk_cairn_version (model_id, version_no),
  KEY idx_cairn_version_status (model_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='模型版本。内容不可变，发布是切换 PUBLISHED 指针';

-- ---------------------------------------------------------------------
-- 发布记录。版本表已有 published_by/at，这张表额外记「发布说明」，
-- 并且能回答「某个模型发布过几次」而不必扫版本表的状态列。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_model_release (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  model_id    BIGINT       NOT NULL                COMMENT '被发布的模型。关联 cairn_model.id',
  version_id  BIGINT       NOT NULL                COMMENT '被发布的版本。关联 cairn_model_version.id',
  released_by VARCHAR(128) NOT NULL                COMMENT '发布人',
  released_at TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发布时间',
  note        VARCHAR(512) NULL                    COMMENT '发布说明。写「这次改了什么」，出问题回溯时有用',
  PRIMARY KEY (id),
  KEY idx_cairn_release_model (model_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='模型发布记录。每次发布一行，用于审计与回溯';

-- ---------------------------------------------------------------------
-- 本体。与模型分开存储，因为它是**跨模型**的业务概念定义 ——
-- 一个组织结构本体可能被销售、人事、财务三个模型共用（ADR-0014）。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_ontology (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  name        VARCHAR(128) NOT NULL                COMMENT '本体名。字母开头，只含字母数字下划线短横，最长 64',
  description VARCHAR(512) NULL                    COMMENT '说明',
  created_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  -- 软删除，理由同 cairn_model.deleted_at。
  -- 删一个正在生效的本体前，调用方要先确认它不是「最近发布」的那个，
  -- 否则概念闭包会突然变成空 —— 见 ADR-0020。
  deleted_at  TIMESTAMP    NULL                    COMMENT '废弃时间。非空表示已删除',
  PRIMARY KEY (id),
  UNIQUE KEY uk_cairn_ontology_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='本体。业务概念的层级定义，可被多个模型共用';

-- ---------------------------------------------------------------------
-- 本体版本。规则与模型版本一致（不可变、乐观锁、发布切指针），
-- 但校验不同：**本体不能有环**（A extends B 且 B extends A）。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_ontology_version (
  id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  ontology_id  BIGINT       NOT NULL                COMMENT '所属本体。关联 cairn_ontology.id',
  version_no   INT          NOT NULL                COMMENT '版本号。同一本体内从 1 递增',
  status       VARCHAR(16)  NOT NULL                COMMENT '状态。DRAFT=草稿可改；PUBLISHED=生效中；ARCHIVED=曾发布已被替换',
  doc          LONGTEXT     NOT NULL                COMMENT 'Ossie 本体文档原文（YAML）。存原文不拆字段',
  rev          INT          NOT NULL DEFAULT 1      COMMENT '乐观锁版本号',
  created_by   VARCHAR(128) NULL                    COMMENT '创建人',
  created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_by   VARCHAR(128) NULL                    COMMENT '最后修改人',
  updated_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  published_by VARCHAR(128) NULL                    COMMENT '发布人',
  published_at TIMESTAMP    NULL                    COMMENT '发布时间。为空表示从未发布',
  PRIMARY KEY (id),
  UNIQUE KEY uk_cairn_ontology_version (ontology_id, version_no),
  KEY idx_cairn_ontology_version_status (ontology_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='本体版本。内容不可变，发布后概念展开才生效';

-- ---------------------------------------------------------------------
-- 权限策略。**单行表** —— 全库只有一份生效的策略。
--
-- 为什么不像模型那样做多版本：策略是全局开关，同时只可能有一个
-- 生效版本。做多版本会让「现在到底用哪份」变成第二个问题，
-- 而这个问题的答案只能是「最新那份」—— 那就等于没有多版本。
--
-- 但**保留修改痕迹**：updated_by / updated_at 与 rev 乐观锁。
-- 权限改动是审计对象，要知道谁在什么时候改的。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_access_policy (
  id         INT          NOT NULL DEFAULT 1      COMMENT '固定为 1。单行表，防止插入第二份',
  doc        LONGTEXT     NOT NULL                COMMENT '最近一次导出/导入的 YAML 快照。运行时以 cairn_policy_rule 为准',
  fallback   VARCHAR(16)  NULL DEFAULT 'deny'     COMMENT '没有规则命中时的默认判定：deny / allow',
  rev        INT          NOT NULL DEFAULT 1      COMMENT '乐观锁版本号。保存时提交读到的值，不匹配返回 409',
  updated_by VARCHAR(128) NULL                    COMMENT '最后修改人',
  updated_at TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  PRIMARY KEY (id),
  CONSTRAINT ck_cairn_access_policy_single CHECK (id = 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='权限策略元数据。单行表；规则行存 cairn_policy_rule';

-- ---------------------------------------------------------------------
-- 权限策略规则。一行一条规则，position 决定匹配顺序（越小越先匹配）。
--
-- 为什么要拆表：一份 YAML 里维护几十条规则时，改一条要重写整份文档，
-- 并发编辑冲突面大、也没法按规则检索。拆行后每条规则独立增删改，
-- 运行时仍然按 position 排序编译成同一个 RuleBasedPolicy（语义不变）。
-- roles / rows / mask 用 JSON 文本存：规则少、整条读取，不拆子表。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_policy_rule (
  id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  position   INT          NOT NULL                COMMENT '匹配顺序。越小越先匹配；库存间隔（如 1000）',
  name       VARCHAR(255) NOT NULL                COMMENT '规则名。审计与界面用它说明原因',
  roles_json TEXT         NOT NULL                COMMENT '角色列表 JSON 数组；空数组 = 所有人',
  metric     VARCHAR(128) NULL                    COMMENT '匹配的指标名；与 dataset 至少一个非空',
  dataset    VARCHAR(128) NULL                    COMMENT '匹配的表名；与 metric 至少一个非空',
  effect     VARCHAR(16)  NOT NULL                COMMENT 'allow / deny',
  rows_json  TEXT         NULL                    COMMENT '行级条件 JSON 数组（field/operator/value）；空表示不限',
  mask_json  TEXT         NULL                    COMMENT '脱敏列 JSON 数组；空表示不脱敏',
  PRIMARY KEY (id),
  KEY idx_cairn_policy_rule_position (position)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='权限策略规则。按 position 排序后编译为 RuleBasedPolicy';

-- ---------------------------------------------------------------------
-- 数据源注册。连接信息、连接池参数、加密后的密码都在这里。
--
-- 密码通过主密钥 AES-256-GCM 加密后存在 password_enc，
-- 不存明文；password_env 是历史列（旧版本存环境变量名），已废弃。
-- 软删除：历史审计里还引着数据源名，物理删会让回溯断掉。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_datasource (
  id                           BIGINT        NOT NULL AUTO_INCREMENT,
  name                         VARCHAR(64)   NOT NULL                COMMENT '数据源名。与模型里 dataset 的 source 前缀对应',
  jdbc_url                     VARCHAR(1024) NOT NULL                COMMENT 'JDBC URL。不含密码',
  username                     VARCHAR(128)  NULL                    COMMENT '连接用户名',
  dialect                      VARCHAR(16)   NOT NULL                COMMENT '方言：mysql / postgresql / doris',
  password_env                 VARCHAR(128)  NULL                    COMMENT '废弃：旧版本的密码环境变量名。不再读取',
  description                  VARCHAR(512)  NULL                    COMMENT '说明',
  password_enc                 TEXT          NULL                    COMMENT '加密后的密码（AES-256-GCM 封装 v1:local:<keyId>:<base64>）',
  password_alg                 VARCHAR(32)   NULL                    COMMENT '密码加密算法/提供者标识',
  password_key_id              VARCHAR(128)  NULL                    COMMENT '加密所用主密钥标识',
  password_updated_at          TIMESTAMP     NULL                    COMMENT '密码最后修改时间',
  pool_max_size                INT           NULL                    COMMENT '连接池最大连接数；空=用 cairn.pool.size 默认',
  pool_min_idle                INT           NULL                    COMMENT '连接池最小空闲连接数；空=用默认',
  pool_connection_timeout_ms   BIGINT        NULL                    COMMENT '取连接最长等待（毫秒）；空=用默认',
  pool_idle_timeout_ms         BIGINT        NULL                    COMMENT '空闲连接回收（毫秒）；空=用默认',
  pool_max_lifetime_ms         BIGINT        NULL                    COMMENT '连接最大存活（毫秒）；空=用默认',
  rev                          INT           NOT NULL DEFAULT 1      COMMENT '乐观锁版本号',
  updated_by                   VARCHAR(128)  NULL                    COMMENT '最后修改人',
  updated_at                   TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  deleted_at                   TIMESTAMP     NULL                    COMMENT '废弃时间。非空表示已删除',
  PRIMARY KEY (id),
  UNIQUE KEY uk_cairn_datasource_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据源注册表。密码加密落库';

-- ---------------------------------------------------------------------
-- 指标的治理元数据：责任人 / SLA / 复核周期。
--
-- **为什么不写进模型文档**：这些是「谁负责」的组织信息，不是「怎么算」
-- 的语义信息。写进 Ossie 文档有两个后果 ——
--   1. 换责任人就要发布一个新模型版本，而那会让所有查询重新做影响面分析
--   2. 同一份模型被复制到别的环境时，带走一个跟你无关的人名
--
-- 所以它挂在「模型名 + 指标名」上，不随版本走。指标改名或删掉时，
-- 这一行会变成孤儿 —— 那**是可见的**，由 health 接口报出来，
-- 而不是让一条过期责任人静默留在那里。
--
-- 没有外键：模型可以软删、指标可以随版本改名。用软约束（对账）比硬约束
-- 更符合这张表的性质 —— 它记录的是组织事实，不是引用完整性。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_metric_owner (
  id          BIGINT       NOT NULL AUTO_INCREMENT,
  model_name  VARCHAR(128) NOT NULL                COMMENT '模型名。与 cairn_model.name 对应，但不做外键',
  metric_name VARCHAR(128) NOT NULL                COMMENT '指标名。模型里的指标名',
  owner       VARCHAR(128) NULL                    COMMENT '责任人（用户名或团队名）',
  backup      VARCHAR(128) NULL                    COMMENT '备用责任人。主责不在时找谁',
  sla         VARCHAR(32)  NULL                    COMMENT 'SLA。如 每日 08:00 前、每周一。自由文本，不做解析',
  review_days INT          NULL                    COMMENT '复核周期（天）。0 或空 = 不复核。到期由健康度提示',
  description VARCHAR(512) NULL                    COMMENT '备注：口径约定、已知问题',
  rev         INT          NOT NULL DEFAULT 1      COMMENT '乐观锁版本号',
  updated_by  VARCHAR(128) NULL                    COMMENT '最后修改人',
  updated_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_cairn_metric_owner (model_name, metric_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='指标责任人。与模型版本解耦，不随发布变更';

-- ---------------------------------------------------------------------
-- 协作评论。追加式：**没有编辑、没有删除**。
--
-- 多人维护一个模型时，「这行为什么这么写」会丢。把原因写在提交说明里
-- 是一种办法，但改模型的人很少会去翻别的系统的提交历史。
--
-- 为什么不给编辑：评论一旦可改，它就不再是「当时谁说了什么」的记录，
-- 而是「现在是这么说的」。治理要靠后者的话，就不需要评论了，
-- 直接改模型说明即可。追加式让它天然成为一条时间线。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_comment (
  id         BIGINT       NOT NULL AUTO_INCREMENT,
  subject    VARCHAR(160) NOT NULL                COMMENT '评论对象：model:name / metric:model.metric / version:id',
  body       TEXT         NOT NULL                COMMENT '正文。纯文本，不解析 markdown',
  author     VARCHAR(128) NOT NULL                COMMENT '作者',
  created_at TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发表时间',
  PRIMARY KEY (id),
  KEY idx_cairn_comment_subject (subject, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='协作评论。追加式，不可编辑不可删除';

-- ---------------------------------------------------------------------
-- 体检快照。每次定时体检写一批，用来回答「和上次比变了什么」。
--
-- 为什么存快照而不是只存「上次的结论」：只存结论时，「昨天 82、今天 78」
-- 这种慢慢腐化看不出来 —— 每天都只差一点点，而累积三个月就是另一个模型。
-- 快照能画出趋势，也能在事故后回看「哪个版本开始掉的」。
--
-- failing_ids 存检查项 id（见 ModelHealth.Check.id），不是文案：
-- 文案会改，而「和上次比」必须建立在不会变的东西上。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_health_snapshot (
  id          BIGINT       NOT NULL AUTO_INCREMENT,
  taken_at    TIMESTAMP    NOT NULL                COMMENT '体检时间。同一批写入共享同一时刻',
  model_name  VARCHAR(128) NOT NULL                COMMENT '模型名',
  score       INT          NOT NULL                COMMENT '0–100',
  blocking    INT          NOT NULL                COMMENT '未通过的阻断项数',
  quality     INT          NOT NULL                COMMENT '未通过的质量项数',
  failing_ids VARCHAR(512) NULL                    COMMENT '未通过的检查项 id，逗号分隔。空 = 全过',
  PRIMARY KEY (id),
  KEY idx_cairn_health_taken (taken_at),
  KEY idx_cairn_health_model (model_name, taken_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='模型体检快照。用于「和上次比变了什么」';

-- ---------------------------------------------------------------------
-- 审计。只记意图与事实，不记返回数据（ADR-0009）。
--
-- 合库后与配置表同库同账号（ADR-0035 记录了交换的隔离性）：
-- 有配置库读写权限的人也能读审计，必须靠数据库账号与备份权限控制。
-- ---------------------------------------------------------------------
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
