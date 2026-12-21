package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 数据源注册表（表 {@code cairn_datasource}）。密码只存密文。 */
@Data
@TableName("cairn_datasource")
public class CairnDataSource {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String name;

    private String jdbcUrl;

    private String username;

    private String dialect;

    /** 废弃列：旧版本的密码环境变量名，不再读取，也不再写入。 */
    private String passwordEnv;

    private String description;

    private String passwordEnc;

    private String passwordAlg;

    private String passwordKeyId;

    private Instant passwordUpdatedAt;

    private Integer poolMaxSize;

    private Integer poolMinIdle;

    private Long poolConnectionTimeoutMs;

    private Long poolIdleTimeoutMs;

    private Long poolMaxLifetimeMs;

    private Integer rev;

    private String updatedBy;

    private Instant updatedAt;

    private Instant deletedAt;
}
