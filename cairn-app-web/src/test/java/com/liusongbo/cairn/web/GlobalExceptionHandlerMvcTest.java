package com.liusongbo.cairn.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.sql.SQLException;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.liusongbo.cairn.web.http.GlobalExceptionHandler;
import com.liusongbo.cairn.web.http.RequestValidationException;

/**
 * 在真实的 Spring MVC 分发链路上验证 {@link GlobalExceptionHandler}：
 * 异常被 advice 接住、映射成正确状态码、body 是 JSON 封套
 * （不是被二次序列化成字符串，也不是 Spring 的默认错误体）。
 *
 * <p>为什么不能只测处理器的方法返回值：{@code @RestControllerAdvice} 要
 * 被 MVC 认出、{@code ResponseEntity<String>} 要按字符串原样写出 ——
 * 这两步是框架行为，只有走一遍 MockMvc 才能证明。
 *
 * <p>用 {@code standaloneSetup} 而不是整个 Spring 上下文：这里要验的是
 * advice 与 MVC 的接线，不是上下文装配（那个由 {@code AdminApiTest}
 * 真起服务覆盖）。
 */
@DisplayName("GlobalExceptionHandler 在 MVC 链路上")
class GlobalExceptionHandlerMvcTest {

    /** 只用来抛出各种异常的测试控制器。 */
    @RestController
    static class ThrowingController {

        @GetMapping("/conflict")
        String conflict() {
            throw com.liusongbo.cairn.web.http.OptimisticLockConflictException.version(1L, 2, 3);
        }

        @GetMapping("/invalid-state")
        String invalidState() {
            throw new IllegalStateException("只有草稿能改");
        }

        @GetMapping("/bad-arg")
        String badArg() {
            throw new IllegalArgumentException("缺字段：name");
        }

        @GetMapping("/validation")
        String validation() {
            throw RequestValidationException.unprocessable("missing_table", "表不存在",
                    Map.of("missing", java.util.List.of("orders")));
        }

        @GetMapping("/sql")
        String sql() throws SQLException {
            throw new SQLException("Table 'cairn_model' doesn't exist");
        }

        @GetMapping("/boom")
        String boom() {
            throw new RuntimeException("secret internal detail");
        }

        @GetMapping("/denied")
        String denied() {
            throw new org.springframework.security.access.AccessDeniedException("Access Denied");
        }

        @GetMapping("/ok")
        Map<String, Object> ok() {
            return Map.of("dialect", "mysql");
        }

        @PostMapping("/only-post")
        String onlyPost(@RequestBody String body) {
            return "ok";
        }

        @GetMapping("/items/{id}")
        String item(@PathVariable long id) {
            return "id=" + id;
        }

        @PostMapping("/expect-json")
        @ResponseStatus(HttpStatus.CREATED)
        Map<String, Object> expectJson(@RequestBody Map<String, Object> body) {
            return Map.of("got", body.get("x"));
        }
    }

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new ThrowingController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("ConflictException → 409，JSON 封套带 expectedRev/actualRev")
    void conflict() throws Exception {
        mvc.perform(get("/conflict"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.code").value("conflict"))
                .andExpect(jsonPath("$.details.expectedRev").value(2))
                .andExpect(jsonPath("$.details.actualRev").value(3))
                .andExpect(jsonPath("$.status").doesNotExist());
    }

    @Test
    @DisplayName("IllegalStateException → 409 invalid_state")
    void invalidState() throws Exception {
        mvc.perform(get("/invalid-state"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("invalid_state"));
    }

    @Test
    @DisplayName("IllegalArgumentException → 400 bad_request")
    void badArg() throws Exception {
        mvc.perform(get("/bad-arg"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("bad_request"))
                .andExpect(jsonPath("$.message").value("缺字段：name"));
    }

    @Test
    @DisplayName("RequestValidationException → 422 + 自带 code + details")
    void validation() throws Exception {
        mvc.perform(get("/validation"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("missing_table"))
                .andExpect(jsonPath("$.details.missing[0]").value("orders"));
    }

    @Test
    @DisplayName("SQLException → 500 db_error，不泄露 SQL 原文")
    void sql() throws Exception {
        mvc.perform(get("/sql"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("db_error"))
                .andExpect(jsonPath("$.message").value("数据库错误"));
    }

    @Test
    @DisplayName("未预期异常 → 500 internal，不泄露异常消息")
    void unexpected() throws Exception {
        mvc.perform(get("/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("internal"))
                .andExpect(jsonPath("$.message").value("服务器内部错误"));
    }

    @Test
    @DisplayName("方法不支持 → 405 method（JSON 封套，不是默认错误页）")
    void methodNotAllowed() throws Exception {
        mvc.perform(get("/only-post"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.code").value("method"));
    }

    @Test
    @DisplayName("路径不存在 → 404 not_found（JSON 封套）")
    void notFound() throws Exception {
        mvc.perform(get("/no-such-path"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.code").value("not_found"));
    }

    @Test
    @DisplayName("方法级权限拒绝（AccessDeniedException / AuthorizationDeniedException）→ 403 forbidden，不是 500")
    void accessDenied() throws Exception {
        mvc.perform(get("/denied"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.code").value("forbidden"))
                .andExpect(jsonPath("$.message").value("没有权限执行此操作"));
    }

    @Test
    @DisplayName("正常路径不受 advice 影响")
    void okPathStillWorks() throws Exception {
        mvc.perform(get("/ok"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dialect").value("mysql"));
    }

    @Test
    @DisplayName("非法路径参数（{id} 不是数字）→ 400 bad_request")
    void badPathParam() throws Exception {
        mvc.perform(get("/items/abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("bad_request"));
    }

    @Test
    @DisplayName("正常 POST JSON 仍能绑定并返回 201")
    void postJsonStillWorks() throws Exception {
        mvc.perform(post("/expect-json")
                        .contentType("application/json")
                        .content("{\"x\":\"hello\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.got").value("hello"));
    }

    @Test
    @DisplayName("请求体不是合法 JSON → 400 bad_request")
    void malformedJson() throws Exception {
        mvc.perform(post("/expect-json")
                        .contentType("application/json")
                        .content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("bad_request"));
    }
}
