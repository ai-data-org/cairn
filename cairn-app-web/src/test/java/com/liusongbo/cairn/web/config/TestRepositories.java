package com.liusongbo.cairn.web.config;

import org.mybatis.spring.SqlSessionTemplate;

import javax.sql.DataSource;

/**
 * 测试辅助：用与容器外启动器相同的 MyBatis-Plus 装配方式拿到各 Repository，
 * 并在 H2 上建好 Cairn 统一库的表结构。
 */
public final class TestRepositories {

    private TestRepositories() {
    }

    /** 建表 + 补列 + 默认模型。 */
    public static void initSchema(DataSource ds) {
        try {
            SchemaInitializer.ensureSchema(ds);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static SqlSessionTemplate session(DataSource ds) {
        return new SqlSessionTemplate(CairnDatabase.sessionFactory(ds));
    }

    public static CairnModelRepository models(DataSource ds) {
        var s = session(ds);
        return new CairnModelRepository(
                s.getMapper(com.liusongbo.cairn.web.mapper.CairnModelMapper.class),
                s.getMapper(com.liusongbo.cairn.web.mapper.CairnModelVersionMapper.class),
                s.getMapper(com.liusongbo.cairn.web.mapper.CairnModelReleaseMapper.class));
    }

    public static CairnOntologyRepository ontologies(DataSource ds) {
        var s = session(ds);
        return new CairnOntologyRepository(
                s.getMapper(com.liusongbo.cairn.web.mapper.CairnOntologyMapper.class),
                s.getMapper(com.liusongbo.cairn.web.mapper.CairnOntologyVersionMapper.class));
    }

    public static CairnPolicyRepository policies(DataSource ds) {
        return new CairnPolicyRepository(
                session(ds).getMapper(com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper.class));
    }

    public static CairnMetricOwnerRepository metricOwners(DataSource ds) {
        return new CairnMetricOwnerRepository(
                session(ds).getMapper(com.liusongbo.cairn.web.mapper.CairnMetricOwnerMapper.class));
    }

    public static CairnCommentRepository comments(DataSource ds) {
        return new CairnCommentRepository(
                session(ds).getMapper(com.liusongbo.cairn.web.mapper.CairnCommentMapper.class));
    }

    public static CairnDataSourceRepository dataSources(DataSource ds, com.liusongbo.cairn.web.secret.SecretCipher cipher) {
        return new CairnDataSourceRepository(
                session(ds).getMapper(com.liusongbo.cairn.web.mapper.CairnDataSourceMapper.class),
                null, cipher);
    }
}
