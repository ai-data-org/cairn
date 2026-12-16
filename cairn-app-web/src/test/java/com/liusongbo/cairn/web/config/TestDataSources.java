package com.liusongbo.cairn.web.config;

import javax.sql.DataSource;

/** 测试用内存 H2 数据源（MySQL 模式，DB_CLOSE_DELAY=-1 让库在借还连接之间保留）。 */
public final class TestDataSources {

    private TestDataSources() {
    }

    public static DataSource h2(String name) {
        var ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        ds.setUser("sa");
        return ds;
    }
}
