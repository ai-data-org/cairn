package com.cairn.runtime.web;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一响应体：成功和失败都是它。
 *
 * <pre>
 *   成功  → 200/201 { "code": 200, "message": "success", "data": {...} }
 *   失败  → 4xx/5xx { "code": "conflict", "message": "…", "details": {...} }
 * </pre>
 *
 * <h2>为什么「code」在成功和失败时类型不同</h2>
 *
 * <p>这是迁移中的一个**刻意的不对称**，不是疏漏：
 *
 * <ul>
 *   <li><b>成功响应</b>需要携带 {@code data}，并沿用一个通用的成功码。
 *       参考项目 chatdata-agent 用的是 {@code {code:200, message:"success", data}}。
 *       成功时 HTTP 状态码已经说明了状态，{@code code} 只是封套的一部分。</li>
 *
 *   <li><b>失败响应</b>的 {@code code} 是**机器可读的语义码**
 *       （{@code conflict}、{@code missing_table}、{@code unknown_metric} …）。
 *       前端的 {@code http.ts} 用它在类型上分支（乐观锁提示、缺失表高亮）。
 *       这些字符串码是现有契约，迁移期间一个都不能改。</li>
 * </ul>
 *
 * <p>所以：成功用 {@code code=200}，失败用字符串 {@code code="…"}。
 * {@code data} 与 {@code details} 互斥 —— 成功带 data，失败带 details。
 * 两个字段都为 null 时从序列化里省略（用非 null 判断，见 {@link #toMap()}），
 * 保持现有响应里不出现多余的空字段。
 *
 * <h2>与旧格式的关系</h2>
 *
 * <p>旧错误封套有第四个字段 {@code status:"error"}。它永远等于 {@code "error"}，
 * 是冗余 —— HTTP 状态码已经表达了失败。这次迁移把它去掉；前端的
 * {@code http.ts} 只看 {@code code}/{@code message}/{@code details}，
 * 不需要跟着改。
 *
 * <h2>为什么用普通类而不是 record</h2>
 *
 * <p>Jackson 2 与 Spring Boot 4 自带的 Jackson 3 在 record 上的序列化路径
 * 不同（见 ADR-0033）。{@code toMap()} 产出的是一个普通 {@link Map}，
 * 控制器/异常处理器把它交给 Jackson 2 自己序列化，绕开两代 Jackson
 * 对 record 处理不一致的风险。
 */
public final class Result<T> {

    private final Object code;
    private final String message;
    private final T data;
    private final Map<String, Object> details;

    private Result(Object code, String message, T data, Map<String, Object> details) {
        this.code = code;
        this.message = message;
        this.data = data;
        this.details = details;
    }

    // ── 成功 ──

    public static <T> Result<T> ok(T data) {
        return new Result<>(200, "success", data, null);
    }

    /** 创建类响应的成功码。HTTP 状态码仍是 201，封套里的 code 用 200。 */
    public static <T> Result<T> created(T data) {
        return new Result<>(200, "success", data, null);
    }

    public static <T> Result<T> ok(T data, String message) {
        return new Result<>(200, message, data, null);
    }

    // ── 失败 ──

    public static <T> Result<T> error(String code, String message) {
        return new Result<>(code, message, null, null);
    }

    public static <T> Result<T> error(String code, String message,
                                      Map<String, ?> details) {
        return new Result<>(code, message, null, copy(details));
    }

    private static Map<String, Object> copy(Map<String, ?> m) {
        if (m == null || m.isEmpty()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach(out::put);
        return out;
    }

    /** 带额外明细的副本。用于「先建封套、再补充字段」的场景。 */
    public Result<T> withDetail(String key, Object value) {
        Map<String, Object> next = details == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(details);
        next.put(key, value);
        return new Result<>(code, message, data, next);
    }

    // ── 读取 ──

    public Object code() {
        return code;
    }

    public String message() {
        return message;
    }

    public T data() {
        return data;
    }

    public Map<String, Object> details() {
        return details == null ? Map.of() : details;
    }

    /** 成功判定：成功的 code 是数字 200，失败的是字符串。 */
    public boolean isSuccess() {
        return code instanceof Number n && n.intValue() == 200 && details == null;
    }

    /**
     * 序列化用的形状。省略 null 字段（成功不带 details，失败不带 data）。
     *
     * <p>返回 {@link LinkedHashMap} 而不是 record —— 字段顺序固定、能被
     * Jackson 2 与 Jackson 3 两个版本一致地序列化。
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        out.put("message", message);
        if (data != null) {
            out.put("data", data);
        }
        if (details != null && !details.isEmpty()) {
            out.put("details", details);
        }
        return out;
    }
}
