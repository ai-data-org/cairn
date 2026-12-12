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
