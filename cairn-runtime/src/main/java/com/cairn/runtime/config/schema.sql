-- 语义模型的版本化存储。见 ADR-0010。
--
-- 模型文档（Ossie YAML）存在这里，不在文件系统：
-- Web 平台要多人协作、要权限、要审计，文件系统给不了这些。

CREATE TABLE IF NOT EXISTS cairn_model (
  id          BIGINT       NOT NULL AUTO_INCREMENT,
  name        VARCHAR(128) NOT NULL,
  description VARCHAR(512) NULL,
  created_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_cairn_model_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 版本不可变：一旦写入，内容不再修改。
-- 编辑产生新版本，发布是切换「当前生效」指针。
CREATE TABLE IF NOT EXISTS cairn_model_version (
  id          BIGINT       NOT NULL AUTO_INCREMENT,
  model_id    BIGINT       NOT NULL,
  version_no  INT          NOT NULL,
  status      VARCHAR(16)  NOT NULL,   -- DRAFT / PUBLISHED / ARCHIVED
  doc         LONGTEXT     NOT NULL,   -- Ossie YAML 原文
  -- 乐观锁：保存时提交 expected_rev，不匹配就说明有人先改了
  rev         INT          NOT NULL DEFAULT 1,
  created_by  VARCHAR(128) NULL,
  created_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_by  VARCHAR(128) NULL,
  updated_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  published_by VARCHAR(128) NULL,
  published_at TIMESTAMP   NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_cairn_version (model_id, version_no),
  KEY idx_cairn_version_status (model_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 发布记录。谁在什么时候把哪个版本推上去了。
-- 发布是破坏性操作（错误模型会让所有后续查询受影响），必须留痕。
CREATE TABLE IF NOT EXISTS cairn_model_release (
  id          BIGINT       NOT NULL AUTO_INCREMENT,
  model_id    BIGINT       NOT NULL,
  version_id  BIGINT       NOT NULL,
  released_by VARCHAR(128) NOT NULL,
  released_at TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  note        VARCHAR(512) NULL,
  PRIMARY KEY (id),
  KEY idx_cairn_release_model (model_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
