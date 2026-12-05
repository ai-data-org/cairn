package com.cairn.exec;

import com.cairn.spec.emit.SqlDialect;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * 一个可执行的数据源：连哪里、用什么方言、怎么连。
 *
 * <h2>凭据只在服务端</h2>
 *
 * <p>见 ADR-0008：调用方**不能**指定 JDBC URL、用户名、密码。
 * 否则 {@code /query} 就成了 SSRF 跳板 —— 攻击者可以让服务
 * 连他指定的任何数据库。
 *
 * <p>所以数据源在**服务启动时**按配置建立，调用方只能通过
 * 模型里的 dataset 名间接引用它。
 *
 * @param name     数据源名。与 model 里 dataset 的 source 前缀对应，
 *                 例如 source 是 {@code dw.orders} 时，数据源名可以是 {@code dw}
 * @param dialect  这个数据源用哪个方言
 * @param jdbcUrl  JDBC URL。**只在服务端配置**
 * @param username 用户名
 * @param password 密码。实现方应当从环境变量或密钥管理器取，不要写进配置文件
 */
public record DataSourceConfig(
        String name,
        SqlDialect dialect,
        String jdbcUrl,
        String username,
        String password,
        int maxPoolSize
) {

    public DataSourceConfig {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("数据源名不能为空");
        }
        if (dialect == null) {
            throw new IllegalArgumentException("数据源「" + name + "」缺方言");
        }
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("数据源「" + name + "」缺 JDBC URL");
        }
        if (maxPoolSize <= 0) {
            maxPoolSize = 4;
        }
    }

    /**
     * 从模型里的 source 推断数据源名。
     *
     * <p>约定：{@code source} 取第一段作为数据源名（{@code dw.orders} → {@code dw}）。
     * 没有点号时用 {@code source} 本身。
     *
     * <p>这个约定是刻意的：它让模型文件本身携带「该连哪个库」的信息，
     * 而模型文件是受版本控制的、可审计的。
     */
    public static String datasourceOf(String source) {
        if (source == null || source.isBlank()) {
            return "<default>";
        }
        int dot = source.indexOf('.');
        return dot > 0 ? source.substring(0, dot) : source;
    }
}
