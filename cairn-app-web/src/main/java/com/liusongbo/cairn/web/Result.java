package com.liusongbo.cairn.web;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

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
 * 两个字段都为 null 时从序列化里省略（{@link JsonInclude}）。
 *
 * <p>现在 CAIRN 全部使用 Spring Boot 4 自带的 Jackson 3，{@code Result}
 * 直接作为控制器与 {@code @RestControllerAdvice} 的返回值，由 Spring 的
 * 消息转换器序列化 —— 不再手工拼 JSON 字符串。
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record Result<T>(
        Object code,
        String message,
        T data,
        Map<String, Object> details) {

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
        return new Result<>(code, message, null, Map.of());
    }

    public static <T> Result<T> error(String code, String message,
                                      Map<String, ?> details) {
        return new Result<>(code, message, null, copy(details));
    }

    private static Map<String, Object> copy(Map<String, ?> m) {
        if (m == null || m.isEmpty()) {
            return Map.of();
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

    public Map<String, Object> detailsOrEmpty() {
        return details == null ? Map.of() : details;
    }

    /** 成功判定：成功的 code 是数字 200，失败的是字符串。 */
    @JsonIgnore
    public boolean isSuccess() {
        return code instanceof Number n && n.intValue() == 200 && details == null;
    }

    /**
     * 序列化用的形状。省略 null 字段（成功不带 details，失败不带 data）。
     * 保留给只关心封套形状的单元测试使用；HTTP 路径直接返回 {@code Result}
     * 本身，由 Spring 的 Jackson 3 转换器序列化。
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
