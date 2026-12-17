package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import com.liusongbo.cairn.web.util.CairnDatabase;
import com.liusongbo.cairn.web.util.CairnSeed;
import com.liusongbo.cairn.web.util.SchemaInitializer;
import org.mybatis.spring.SqlSessionTemplate;

import javax.sql.DataSource;

/**
 * 测试辅助：用与容器外启动器相同的 MyBatis-Plus 装配方式拿到 Mapper，
 * 并在 H2 上建好 Cairn 统一库的表结构。
 */
public final class TestDb {

    private TestDb() {
    }

    /** 建表 + 补列。 */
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

    public static <T> T mapper(DataSource ds, Class<T> type) {
        return session(ds).getMapper(type);
    }

    /** 建表并补齐默认模型。 */
    public static void reset(DataSource ds) {
        initSchema(ds);
        ensureDefaultModel(ds);
    }

    public static void ensureDefaultModel(DataSource ds) {
        CairnSeed.ensureDefaultModel(
                mapper(ds, CairnModelMapper.class),
                mapper(ds, CairnModelVersionMapper.class));
    }
}
