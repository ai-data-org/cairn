package com.liusongbo.cairn.web.http;

import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局异常映射：把异常统一转成错误封套
 * {@code {code, message, details}}。
 *
 * <h2>返回值直接是 {@link Result}</h2>
 *
 * <p>Cairn 与 Spring Boot 4 现在统一使用 Jackson 3（{@code tools.jackson}），
 * 所以这里直接返回 {@code Result}，由 Spring MVC 的 Jackson 转换器序列化，
 * 不再手工把 JSON 写成字符串。
 *
 * <h2>错误码取值不能随手改</h2>
 *
 * <p>{@code conflict}、{@code bad_request}、{@code missing_table} 等字符串码
 * 是前端 {@code http.ts} 用来分支的契约（{@code isConflict}、
 * {@code missing_table} 高亮）。迁移期间一个都不能换。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    // ── 乐观锁冲突 ──

    @ExceptionHandler(OptimisticLockConflictException.class)
    public ResponseEntity<Result<?>> conflict(OptimisticLockConflictException e) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("expectedRev", e.expected());
        details.put("actualRev", e.actual());
        return json(409, Result.error("conflict", e.getMessage(), details));
    }

    // ── 业务校验 ──

    @ExceptionHandler(RequestValidationException.class)
    public ResponseEntity<Result<?>> requestValidation(RequestValidationException e) {
        return json(e.status(), Result.error(e.code(), e.getMessage(), e.details()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Result<?>> badRequest(IllegalArgumentException e) {
        return json(400, Result.error("bad_request", e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Result<?>> invalidState(IllegalStateException e) {
        return json(409, Result.error("invalid_state", e.getMessage()));
    }

    /**
     * 方法级权限拒绝（{@code @PreAuthorize} 抛 {@code AuthorizationDeniedException}，
     * 是 {@code AccessDeniedException} 的子类）。
     *
     * <p>必须单独接住：落到下面的 {@code Exception} 兜底会被当成服务端 bug 返回
     * 500，而真实原因是「当前账号没有这个功能权限」——界面会显示「服务器内部错误」。
     * 这里返回 403 {@code forbidden}，与过滤链级的拒绝同一个封套。
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Result<?>> accessDenied(AccessDeniedException e) {
        log.warn("权限拒绝：{}", e.getMessage());
        return json(403, Result.error("forbidden", "没有权限执行此操作"));
    }

    // ── 请求解析 / 校验（Spring MVC 参数绑定）──

    /**
     * {@code @Valid @RequestBody} 校验失败。
     *
     * <p>取第一条字段错误的消息 —— 前端只显示一行，多条反而看不清。
     * 所有字段的错误都在 {@code details.errors} 里。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<?>> argumentNotValid(MethodArgumentNotValidException e) {
        FieldError first = e.getBindingResult().getFieldError();
        String message = first != null && first.getDefaultMessage() != null
                ? first.getDefaultMessage()
                : "参数校验失败";
        Map<String, Object> errors = new LinkedHashMap<>();
        for (FieldError fe : e.getBindingResult().getFieldErrors()) {
            errors.put(fe.getField(), fe.getDefaultMessage());
        }
        Map<String, Object> details = new LinkedHashMap<>();
        if (!errors.isEmpty()) {
            details.put("errors", errors);
        }
        return json(400, Result.error("bad_request", message, details));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Result<?>> constraintViolation(ConstraintViolationException e) {
        return json(400, Result.error("bad_request", e.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Result<?>> unreadableBody(HttpMessageNotReadableException e) {
        return json(400, Result.error("bad_request", "请求体不是合法 JSON"));
    }

    /**
     * 路径/查询参数类型不对（如 {@code /versions/abc} 里 id 不是数字）。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Result<?>> typeMismatch(MethodArgumentTypeMismatchException e) {
        String name = e.getName() == null ? "参数" : e.getName();
        String message = "id".equals(name) ? "版本 id 不是数字" : name + " 不是合法值";
        return json(400, Result.error("bad_request", message));
    }

    // ── 路由层 ──

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Result<?>> methodNotAllowed(HttpRequestMethodNotSupportedException e) {
        String allowed = e.getSupportedMethods() == null
                ? ""
                : String.join(" / ", e.getSupportedMethods());
        String message = allowed.isBlank() ? "方法不支持" : "只支持 " + allowed;
        return json(405, Result.error("method", message));
    }

    /**
     * 路径不存在 → 404 not_found，不是 500。
     */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Result<?>> notFound(Exception e) {
        return json(404, Result.error("not_found", "资源不存在"));
    }

    // ── 基础设施 ──

    @ExceptionHandler(SQLException.class)
    public ResponseEntity<Result<?>> dbError(SQLException e) {
        log.error("数据库操作失败：{}", e.getMessage(), e);
        // 不把 SQL 错误原文给调用方 —— 它可能带表名/列名/连接串
        return json(500, Result.error("db_error", "数据库错误"));
    }

    /**
     * MyBatis / Spring 的数据访问异常（运行时）。同样不把 SQL 原文给调用方。
     */
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public ResponseEntity<Result<?>> dataAccessError(org.springframework.dao.DataAccessException e) {
        log.error("数据库操作失败：{}", e.getMessage(), e);
        return json(500, Result.error("db_error", "数据库错误"));
    }

    /**
     * 兜底。不暴露内部路径、堆栈或异常消息。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<?>> unexpected(Exception e) {
        log.error("未处理的异常", e);
        return json(500, Result.error("internal", "服务器内部错误"));
    }

    // ────────────────────────────────────────────────────────

    private static ResponseEntity<Result<?>> json(int status, Result<?> body) {
        return ResponseEntity.status(HttpStatus.valueOf(status)).body(body);
    }
}
