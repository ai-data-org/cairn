package com.liusongbo.cairn.web.util;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.liusongbo.cairn.web.mapper.CairnAccessPolicyMapper;
import com.liusongbo.cairn.web.mapper.CairnAuditMapper;
import com.liusongbo.cairn.web.mapper.CairnCommentMapper;
import com.liusongbo.cairn.web.mapper.CairnDataSourceMapper;
import com.liusongbo.cairn.web.mapper.CairnHealthSnapshotMapper;
import com.liusongbo.cairn.web.mapper.CairnMetricOwnerMapper;
import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnModelReleaseMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import com.liusongbo.cairn.web.mapper.CairnPolicyRuleMapper;
import com.liusongbo.cairn.web.mapper.CairnOntologyMapper;
import com.liusongbo.cairn.web.mapper.CairnOntologyVersionMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;

/**
 * 不依赖 Spring 容器的 MyBatis-Plus 启动器（web {@code Main}、MCP、命令行测试使用）。
 *
 * <p>Spring 应用里 Mapper 由 {@code @MapperScan} 与 MyBatis-Plus 自动配置提供；
 * 这里在容器外用同一套 Mapper 接口与实体手工建 {@link SqlSessionFactory}，
 * 保证两边 SQL 行为一致（PostgreSQL / MySQL / H2 均可）。
 */
public final class CairnDatabase {

    private static final List<Class<?>> MAPPERS = List.of(
            CairnModelMapper.class,
            CairnModelVersionMapper.class,
            CairnModelReleaseMapper.class,
            CairnOntologyMapper.class,
            CairnOntologyVersionMapper.class,
            CairnAccessPolicyMapper.class,
            CairnPolicyRuleMapper.class,
            CairnDataSourceMapper.class,
            CairnMetricOwnerMapper.class,
            CairnCommentMapper.class,
            CairnHealthSnapshotMapper.class,
            CairnAuditMapper.class);

    private CairnDatabase() {
    }

    /** 用给定 DataSource 构建 SqlSessionFactory（MyBatis-Plus 全局配置与 Spring 事务同步）。 */
    public static SqlSessionFactory sessionFactory(DataSource dataSource) {
        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setEnvironment(new Environment("cairn", new SpringManagedTransactionFactory(), dataSource));
        for (var m : MAPPERS) {
            cfg.addMapper(m);
        }
        return new MybatisSqlSessionFactoryBuilder().build(cfg);
    }

    /** 容器外用的事务模板：没有 Spring 事务管理器时由它自己开/提交事务。 */
    public static TransactionTemplate transactionTemplate(DataSource dataSource) {
        var tm = new DataSourceTransactionManager(dataSource);
        return new TransactionTemplate(tm);
    }
}
