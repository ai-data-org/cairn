package com.liusongbo.cairn.web.http;

import java.util.Map;

/**
 * 业务校验失败：HTTP 状态码 + 机器可读的 {@code code} + 明细。
 *
 * <h2>为什么需要它，而不是都用 Bean Validation 注解</h2>
 *
 * <p>{@code @NotBlank} 能表达「这个字段不能为空」，但表达不了 Cairn 里
 * 真正重要的那类拒绝：
 *
 * <ul>
 *   <li>发布时发现物理表不存在 → 422 {@code missing_table}，
 *       details 里列出哪张 dataset 对应哪个 source</li>
 *   <li>闭包表不完整 → 422 {@code closure_table_broken}</li>
 *   <li>字段挂在生效本体里不存在的概念上 → 422 {@code dangling_concept}</li>
 * </ul>
 *
 * <p>这些都是「请求本身对，但当前状态不允许」—— 422 而不是 400。
 * 它们由 handler 在算出结果后抛出，交给
 * {@link GlobalExceptionHandler} 统一转成错误封套。
 *
 * <h2>与旧逻辑的关系</h2>
 *
 * <p>阶段 0 只提供类型与映射，老 handler 仍用
 * {@code respond(res, 422, error(...))} 手工写封套。迁移一个端点时
 * 把那段换成 {@code throw RequestValidationException.unprocessable(...)}，
 * 响应形状保持一致。
 */
public class RequestValidationException extends RuntimeException {

    /** HTTP 状态码。422 最常见，但不限定。 */
    private final int status;

    /** 机器可读的错误码（{@code missing_table} / {@code bad_doc} …）。 */
    private final String code;

    /** 结构化明细。可为空。 */
    private final Map<String, Object> details;

    public RequestValidationException(int status, String code, String message,
                                      Map<String, ?> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public RequestValidationException(int status, String code, String message) {
        this(status, code, message, Map.of());
    }

    /**
     * 422：请求格式没问题，但业务规则拒绝执行。
     *
     * <p>例如发布时表不存在 —— 不是请求体写错（400），而是「现在不能
     * 这么干」。前端按 {@code code} 分支给提示（{@code missing_table}）。
     */
    public static RequestValidationException unprocessable(String code, String message,
                                                           Map<String, ?> details) {
        return new RequestValidationException(422, code, message, details);
    }

    public static RequestValidationException unprocessable(String code, String message) {
        return new RequestValidationException(422, code, message);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }
}
