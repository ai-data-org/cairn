package com.cairn.runtime.web;

import com.cairn.runtime.config.AccessPolicyStore;
import com.cairn.runtime.config.ModelStore;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.HttpRequestMethodNotSupportedException;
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
 * <h2>与旧代码的关系</h2>
 *
 * <p>阶段 0 里这条 advice 已经装配进配置台的 Spring 上下文，但老
 * {@code ModelAdminServer} 仍在用自己的 {@code try/catch + respond(...)}
 * 输出同样的错误码。两者映射的**状态码与 code 完全一致** ——
 * 迁移一个端点时把老的 catch 换成抛异常，响应不变，契约测试守得住。
 *
 * <h2>为什么返回 String 而不是 Result</h2>
 *
 * <p>与 {@code CairnQueryController} 同一个原因（见 ADR-0033）：
 * Spring Boot 4 的 web 层用 Jackson 3，而 Cairn 用 Jackson 2。
 * 把 Jackson 2 的对象交给 Jackson 3 序列化会得到类型元数据而不是数据。
 * 这里自己用 Jackson 2 序列化成字符串，绕开两代 Jackson 的边界。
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

    private static final com.fasterxml.jackson.databind.ObjectWriter WRITER =
            new com.fasterxml.jackson.databind.ObjectMapper().writer();

    // ── 乐观锁冲突 ──

    @ExceptionHandler(ModelStore.ConflictException.class)
    public ResponseEntity<String> modelConflict(ModelStore.ConflictException e) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("expectedRev", e.expected());
        details.put("actualRev", e.actual());
        return json(409, Result.error("conflict", e.getMessage(), details));
    }

    @ExceptionHandler(AccessPolicyStore.ConflictException.class)
    public ResponseEntity<String> policyConflict(AccessPolicyStore.ConflictException e) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("expectedRev", e.expected());
        details.put("actualRev", e.actual());
        return json(409, Result.error("conflict", e.getMessage(), details));
    }

    // ── 业务校验 ──

    @ExceptionHandler(RequestValidationException.class)
    public ResponseEntity<String> requestValidation(RequestValidationException e) {
        return json(e.status(), Result.error(e.code(), e.getMessage(), e.details()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> badRequest(IllegalArgumentException e) {
        return json(400, Result.error("bad_request", e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<String> invalidState(IllegalStateException e) {
        return json(409, Result.error("invalid_state", e.getMessage()));
    }

    // ── 请求解析 / 校验（Spring MVC 参数绑定）──

    /**
     * {@code @Valid @RequestBody} 校验失败。
     *
     * <p>取第一条字段错误的消息 —— 前端只显示一行，多条反而看不清。
     * 所有字段的错误都在 {@code details.errors} 里。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<String> argumentNotValid(MethodArgumentNotValidException e) {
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
    public ResponseEntity<String> constraintViolation(ConstraintViolationException e) {
        return json(400, Result.error("bad_request", e.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<String> unreadableBody(HttpMessageNotReadableException e) {
        return json(400, Result.error("bad_request", "请求体不是合法 JSON"));
    }

    /**
     * 路径/查询参数类型不对（如 {@code /versions/abc} 里 id 不是数字）。
     *
     * <p>不处理的话会落到兜底的 {@code Exception} → 500，而这是调用方
     * 传错了参数 —— 400 才对。旧代码对非数字 id 显式返回
     * {@code 400 bad_request "版本 id 不是数字"}；这里消息保持同形。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<String> typeMismatch(MethodArgumentTypeMismatchException e) {
        String name = e.getName() == null ? "参数" : e.getName();
        return json(400, Result.error("bad_request", name + " 不是合法值"));
    }

    // ── 路由层 ──

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<String> methodNotAllowed(HttpRequestMethodNotSupportedException e) {
        String allowed = e.getSupportedMethods() == null
                ? ""
                : String.join(" / ", e.getSupportedMethods());
        String message = allowed.isBlank() ? "方法不支持" : "只支持 " + allowed;
        return json(405, Result.error("method", message));
    }

    /**
     * 路径不存在 → 404 not_found，不是 500。
     *
     * <p>Spring Boot 4 的静态资源处理器在「没有匹配的 handler」时抛
     * {@code NoResourceFoundException}；它是 {@code ServletException}
     * 而不是带 404 语义的异常，不单独处理就会落到兜底的 500 ——
     * 那样「链接写错了」会看起来像「服务挂了」。
     */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<String> notFound(Exception e) {
        return json(404, Result.error("not_found", "资源不存在"));
    }

    // ── 基础设施 ──

    @ExceptionHandler(SQLException.class)
    public ResponseEntity<String> dbError(SQLException e) {
        log.error("数据库操作失败：{}", e.getMessage(), e);
        // 不把 SQL 错误原文给调用方 —— 它可能带表名/列名/连接串
        return json(500, Result.error("db_error", "数据库错误"));
    }

    /**
     * 兜底。不暴露内部路径、堆栈或异常消息。
     *
     * <p>日志记全量；响应只说「服务器内部错误」。把 {@code e.getMessage()}
     * 回给调用方会泄露内部实现（SQL、文件路径、类名）。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<String> unexpected(Exception e) {
        log.error("未处理的异常", e);
        return json(500, Result.error("internal", "服务器内部错误"));
    }

    // ────────────────────────────────────────────────────────

    private static ResponseEntity<String> json(int status, Result<?> body) {
        try {
            return ResponseEntity.status(HttpStatus.valueOf(status))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(WRITER.writeValueAsString(body.toMap()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // 封套序列化失败几乎不可能（字段都是字符串/数字/Map），
            // 但万一 —— 手写一个最小 JSON，不再走序列化
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"code\":\"internal\",\"message\":\"响应序列化失败\"}");
        }
    }
}
