package com.liusongbo.cairn.web;

import com.liusongbo.cairn.web.http.OptimisticLockConflictException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.sql.SQLException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.http.GlobalExceptionHandler;
import com.liusongbo.cairn.web.http.RequestValidationException;

/**
 * 阶段 0 地基的单元测试：统一响应体 + 异常 → 封套的映射。
 *
 * <p>老 handler 目前仍在自己的 {@code try/catch} 里手工拼封套，
 * 所以这些映射在实际请求里还走不到。但它们是阶段 1 每个控制器
 * 要依赖的东西 —— 先在单元测试里把行为定死，搬运时才有参照。
 */
@DisplayName("web 地基")
class WebFoundationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode body(ResponseEntity<Result<?>> r) throws Exception {
        return JSON.valueToTree(r.getBody());
    }

    @Nested
    @DisplayName("Result 统一响应体")
    class ResultShape {

        @Test
        @DisplayName("成功：{code:200, message:success, data} —— 不带 details")
        void okShape() {
            var r = Result.ok(Map.of("dialect", "mysql"));

            assertThat(r.code()).isEqualTo(200);
            assertThat(r.message()).isEqualTo("success");
            assertThat(r.isSuccess()).isTrue();
            Map<String, Object> map = r.toMap();
            assertThat(map).containsKeys("code", "message", "data");
            assertThat(map).doesNotContainKey("details");
        }

        @Test
        @DisplayName("失败：{code:\"conflict\", message, details} —— 不带 data")
        void errorShape() {
            var r = Result.error("conflict", "版本已被他人修改",
                    Map.of("expectedRev", 1, "actualRev", 2));

            assertThat(r.isSuccess()).isFalse();
            Map<String, Object> map = r.toMap();
            assertThat(map).containsEntry("code", "conflict")
                    .containsEntry("message", "版本已被他人修改")
                    .doesNotContainKey("data");
            assertThat(r.details()).containsEntry("expectedRev", 1)
                    .containsEntry("actualRev", 2);
        }

        @Test
        @DisplayName("无明细的失败不序列化 details 字段")
        void errorWithoutDetailsOmitsField() {
            var map = Result.error("not_found", "不存在").toMap();

            assertThat(map).doesNotContainKey("details");
        }

        @Test
        @DisplayName("withDetail 返回新对象，不修改原对象")
        void withDetailIsImmutable() {
            var base = Result.error("conflict", "m");
            var withRev = base.withDetail("actualRev", 3);

            assertThat(base.details()).isEmpty();
            assertThat(withRev.details()).containsEntry("actualRev", 3);
        }
    }

    @Nested
    @DisplayName("GlobalExceptionHandler 异常 → 封套")
    class ExceptionMapping {

        private final GlobalExceptionHandler h = new GlobalExceptionHandler();

        @Test
        @DisplayName("OptimisticLockConflictException（版本）→ 409 conflict，带 expectedRev/actualRev")
        void modelConflict() throws Exception {
            ResponseEntity<Result<?>> r = h.conflict(
                    OptimisticLockConflictException.version(1L, 2, 3));

            assertThat(r.getStatusCode().value()).isEqualTo(409);
            var b = body(r);
            assertThat(b.get("code").asText()).isEqualTo("conflict");
            assertThat(b.get("details").get("expectedRev").asInt()).isEqualTo(2);
            assertThat(b.get("details").get("actualRev").asInt()).isEqualTo(3);
            assertThat(b.has("status")).as("旧封套的冗余 status 字段不应出现").isFalse();
        }

        @Test
        @DisplayName("OptimisticLockConflictException（策略）→ 409 conflict")
        void policyConflict() throws Exception {
            ResponseEntity<Result<?>> r = h.conflict(
                    new OptimisticLockConflictException("策略已被他人修改（期望 rev=1，实际 rev=2）", 1, 2));

            assertThat(r.getStatusCode().value()).isEqualTo(409);
            assertThat(body(r).get("code").asText()).isEqualTo("conflict");
            assertThat(body(r).get("details").get("actualRev").asInt()).isEqualTo(2);
        }

        @Test
        @DisplayName("RequestValidationException → 用异常自带状态码与 code（如 422 missing_table）")
        void requestValidation() throws Exception {
            var ex = RequestValidationException.unprocessable("missing_table", "表不存在",
                    Map.of("missing", java.util.List.of("orders")));
            ResponseEntity<Result<?>> r = h.requestValidation(ex);

            assertThat(r.getStatusCode().value()).isEqualTo(422);
            var b = body(r);
            assertThat(b.get("code").asText()).isEqualTo("missing_table");
            assertThat(b.get("details").get("missing").toString()).contains("orders");
        }

        @Test
        @DisplayName("IllegalArgumentException → 400 bad_request")
        void badRequest() throws Exception {
            ResponseEntity<Result<?>> r = h.badRequest(new IllegalArgumentException("缺字段：name"));

            assertThat(r.getStatusCode().value()).isEqualTo(400);
            assertThat(body(r).get("code").asText()).isEqualTo("bad_request");
            assertThat(body(r).get("message").asText()).isEqualTo("缺字段：name");
        }

        @Test
        @DisplayName("IllegalStateException → 409 invalid_state")
        void invalidState() throws Exception {
            ResponseEntity<Result<?>> r = h.invalidState(new IllegalStateException("只有草稿能改"));

            assertThat(r.getStatusCode().value()).isEqualTo(409);
            assertThat(body(r).get("code").asText()).isEqualTo("invalid_state");
        }

        @Test
        @DisplayName("SQLException → 500 db_error，且不把 SQL 原文给调用方")
        void dbErrorHidesSql() throws Exception {
            ResponseEntity<Result<?>> r = h.dbError(
                    new SQLException("Table 'cairn_model' doesn't exist in cairn_m10"));

            assertThat(r.getStatusCode().value()).isEqualTo(500);
            var b = body(r);
            assertThat(b.get("code").asText()).isEqualTo("db_error");
            assertThat(b.get("message").asText()).doesNotContain("cairn_model")
                    .doesNotContain("cairn_m10");
        }

        @Test
        @DisplayName("未预期异常 → 500 internal，不暴露异常消息")
        void unexpectedHidesMessage() throws Exception {
            ResponseEntity<Result<?>> r = h.unexpected(new RuntimeException("secret /path/leak"));

            assertThat(r.getStatusCode().value()).isEqualTo(500);
            var b = body(r);
            assertThat(b.get("code").asText()).isEqualTo("internal");
            assertThat(b.get("message").asText()).doesNotContain("secret")
                    .doesNotContain("/path/leak");
        }
    }
}
