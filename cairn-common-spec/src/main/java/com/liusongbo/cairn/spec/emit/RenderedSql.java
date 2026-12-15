package com.liusongbo.cairn.spec.emit;

import com.liusongbo.cairn.spec.ir.Filter;

import java.util.ArrayList;
import java.util.List;

/**
 * 渲染后的 SQL 与它的绑定参数。
 *
 * <h2>为什么 SQL 与参数分开</h2>
 *
 * <p>筛选值<b>绝不拼进 SQL 字符串</b>。{@code WHERE region = '华东'} 里的
 * 「华东」来自调用方，直接拼接就是注入面 —— 而语义层的调用方很可能是
 * 一个把用户原话转成查询的 agent，它的输入本来就不可信。
 *
 * <p>所以 SQL 里是 {@code ?}，值在 {@code params} 里按顺序对应。
 * 执行时用 {@code PreparedStatement} 绑定。
 *
 * <p>这不只是安全考虑，也让同一个查询结构能被数据库缓存执行计划。
 *
 * @param sql    带占位符的 SQL
 * @param params 按出现顺序对应的参数值
 */
public record RenderedSql(String sql, List<Object> params) {

    public RenderedSql {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("渲染结果不能为空 SQL");
        }
        params = params == null ? List.of() : List.copyOf(params);
        // 占位符个数必须与参数个数一致。不一致会在执行时抛一个
        // 「参数索引越界」的错误，而那个错误不会告诉你是哪个筛选条件的问题。
        long placeholders = sql.chars().filter(c -> c == '?').count();
        if (placeholders != params.size()) {
            throw new IllegalStateException(
                    "SQL 有 " + placeholders + " 个占位符，但给了 " + params.size() + " 个参数");
        }
    }

    /** 便于调试：把参数内联回去。**不要用它执行** —— 内联后就有注入了。 */
    public String debugInline() {
        StringBuilder sb = new StringBuilder();
        int argIndex = 0;
        for (char c : sql.toCharArray()) {
            if (c == '?' && argIndex < params.size()) {
                Object v = params.get(argIndex++);
                sb.append(v instanceof String s ? "'" + s.replace("'", "''") + "'" : v);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
