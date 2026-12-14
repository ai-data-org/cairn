-- =====================================================================
-- Cairn 配置库 schema
--
-- 三组表：
--   1. 模型      cairn_model / cairn_model_version / cairn_model_release
--   2. 本体      cairn_ontology / cairn_ontology_version
--   3. 审计      cairn_audit（由 JdbcAuditSink 建，见该类的 DDL）
--
-- 设计原则见 ADR-0010 / ADR-0014：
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
  doc        LONGTEXT     NOT NULL                COMMENT '策略文档原文（YAML/JSON）。格式见 PolicyLoader',
  rev        INT          NOT NULL DEFAULT 1      COMMENT '乐观锁版本号。保存时提交读到的值，不匹配返回 409',
  updated_by VARCHAR(128) NULL                    COMMENT '最后修改人',
  updated_at TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  PRIMARY KEY (id),
  CONSTRAINT ck_cairn_access_policy_single CHECK (id = 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='权限策略。单行表，全库只有一份生效策略';

-- ---------------------------------------------------------------------
-- 数据源注册。把「连哪里」从环境变量搬进库。
--
-- **密码不存这里**。password_env 存的是环境变量**名**，
-- 密码本身仍然只从进程环境读。理由：配置库是普通 MySQL 库，
-- 明文存业务库密码等于把「能读配置库」提权成「能读所有业务库」。
--
-- 软删除：历史审计里还引着数据源名，物理删会让回溯断掉。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cairn_datasource (
  id           BIGINT       NOT NULL AUTO_INCREMENT,
  name         VARCHAR(64)  NOT NULL                COMMENT '数据源名。与模型里 dataset 的 source 前缀对应',
  jdbc_url     VARCHAR(1024) NOT NULL               COMMENT 'JDBC URL。不含密码',
  username     VARCHAR(128) NULL                    COMMENT '连接用户名',
  dialect      VARCHAR(16)  NOT NULL                COMMENT '方言：mysql / postgresql / doris',
  password_env VARCHAR(128) NOT NULL                COMMENT '密码所在的环境变量名。**不是密码本身**',
  description  VARCHAR(512) NULL                    COMMENT '说明',
  rev          INT          NOT NULL DEFAULT 1      COMMENT '乐观锁版本号',
  updated_by   VARCHAR(128) NULL                    COMMENT '最后修改人',
  updated_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  deleted_at   TIMESTAMP    NULL                    COMMENT '废弃时间。非空表示已删除',
  PRIMARY KEY (id),
  UNIQUE KEY uk_cairn_datasource_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据源注册表。密码不落库';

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
