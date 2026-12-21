package com.liusongbo.cairn.web.security;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * 查询 IAM 数据范围（服务间调用）。
 *
 * <h2>为什么 Cairn 自己带一份</h2>
 *
 * <p>公开的 {@code iam-client} 里没有这个客户端（数据范围 API 是 iam-platform
 * 侧后来才补的能力）。按 README「先装 iam-client 再构建 Cairn」走时，
 * 它不能成为构建失败的原因。协议本身很小：一次性拿服务令牌，
 * 再 GET {@code /iam/data-scope} 读三元组。
 *
 * <h2>它回答什么</h2>
 *
 * <p>「这个人在某个数据维度下能看哪些组织的行」。应用拿到
 * {@code field / operator / values} 三元组，按自己的表结构拼过滤条件——
 * 平台不替应用拼 SQL，但值从哪来必须由平台算。
 *
 * <pre>
 *   STARTS_WITH → field LIKE 'value%'
 *   EQ          → field = value
 *   IN          → field IN (values…)
 * </pre>
 *
 * <h2>403 不返回空结果</h2>
 *
 * <p>用户不持有该维度、或取不到任何组织时，IAM 返回 403。**吞掉这个错误
 * 返回空列表是危险的**：空意味着「不过滤 → 全都能看」。所以这里 403
 * 抛 {@link DataScopeUnavailableException}，由调用方拒绝本次查询。
 *
 * <h2>超时</h2>
 *
 * <p>连接 2 秒、读取 5 秒。这个调用通常在每次业务查询路径上，卡住比失败更糟。
 */
public class IamDataScopeClient {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {
            };

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    /** 数据范围比只读目录更敏感，单独一个 scope：不借 iam.principal 的光。 */
    private static final String SCOPE = "iam.data.scope";

    private final RestClient client;
    private final String clientId;
    private final String clientSecret;

    private volatile String accessToken;
    private volatile Instant accessTokenExpiry = Instant.EPOCH;

    public IamDataScopeClient(String iamBaseUrl, String clientId, String clientSecret) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT);
        factory.setReadTimeout(READ_TIMEOUT);
        this.client = RestClient.builder()
                .baseUrl(stripTrailingSlash(iamBaseUrl))
                .requestFactory(factory)
                .build();
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    /**
     * @param dimension 应用上报的 DATA 类型权限码
     * @param username  要查询的业务主体
     * @throws DataScopeUnavailableException 用户没有该维度、取不到范围（403），
     *                                      或 IAM 不可用（其他失败）。
     *                                       **调用方必须拒绝本次查询，不能当成空范围放行**
     */
    public DataScope scope(String dimension, String username) {
        Map<String, Object> body;
        try {
            String token = token();
            body = client.get()
                    .uri(uri -> uri.path("/iam/data-scope")
                            .queryParam("dimension", dimension == null ? "" : dimension)
                            .queryParam("username", username == null ? "" : username)
                            .build())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .retrieve()
                    .body(MAP_TYPE);
        } catch (RestClientResponseException e) {
            throw new DataScopeUnavailableException(
                    "IAM 拒绝数据范围查询（HTTP " + e.getStatusCode().value() + "）：dimension="
                            + dimension + " username=" + username, e);
        } catch (RuntimeException e) {
            if (e instanceof DataScopeUnavailableException unavailable) {
                throw unavailable;
            }
            throw new DataScopeUnavailableException(
                    "数据范围查询失败：" + e.getMessage(), e);
        }

        if (body == null || body.get("values") == null) {
            // 结构不对不能当成「空范围」：那会让调用方放行
            throw new DataScopeUnavailableException("IAM 的数据范围响应结构不符合预期：" + body, null);
        }
        List<String> values = new ArrayList<>();
        if (body.get("values") instanceof List<?> raw) {
            for (Object v : raw) {
                if (v != null) {
                    values.add(String.valueOf(v));
                }
            }
        }
        if (values.isEmpty()) {
            // 平台契约是「取不到就 403」，走到这里说明对方实现有问题。
            // 仍然拒绝——空集合会被误读成「不过滤」
            throw new DataScopeUnavailableException("IAM 返回了空的数据范围：" + body, null);
        }
        return new DataScope(
                str(body.get("field")),
                str(body.get("operator")),
                values);
    }

    /** 服务身份令牌（client_credentials，scope=iam.data.scope），带进程内缓存。 */
    private synchronized String token() {
        if (accessToken != null && Instant.now().isBefore(accessTokenExpiry)) {
            return accessToken;
        }
        if (clientSecret == null || clientSecret.isBlank()) {
            throw new DataScopeUnavailableException(
                    "未配置 IAM 服务客户端密钥（IAM_RESOURCE_SECRET），无法查询数据范围", null);
        }

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("scope", SCOPE);
        String basic = Base64.getEncoder().encodeToString(
                (clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));

        Map<String, Object> body;
        try {
            body = client.post()
                    .uri("/oauth2/token")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .header(HttpHeaders.AUTHORIZATION, "Basic " + basic)
                    .body(form)
                    .retrieve()
                    .body(MAP_TYPE);
        } catch (RuntimeException e) {
            throw new DataScopeUnavailableException("获取 IAM 服务令牌失败：" + e.getMessage(), e);
        }
        if (body == null || body.get("access_token") == null) {
            throw new DataScopeUnavailableException("IAM 未返回 access_token", null);
        }
        this.accessToken = String.valueOf(body.get("access_token"));
        long expiresIn = body.get("expires_in") instanceof Number n ? n.longValue() : 300;
        // 提前 30 秒视为过期：避免卡在到期那一刻因时钟偏差拿到过期令牌
        this.accessTokenExpiry = Instant.now().plusSeconds(Math.max(30, expiresIn - 30));
        return accessToken;
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static String stripTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /**
     * 一个数据范围。
     *
     * @param field    业务表列名
     * @param operator {@code EQ} / {@code STARTS_WITH} / {@code IN}
     * @param values   可见值，**保证非空**
     */
    public record DataScope(String field, String operator, List<String> values) {
        public DataScope {
            values = values == null ? List.of() : List.copyOf(values);
        }
    }

    /**
     * 数据范围无法确定。
     *
     * <p>**不要捕获它之后当成「没有范围限制」继续查询。** 它的存在就是为了
     * 让「取不到范围」表现为一次失败，而不是一次全量放行。
     */
    public static class DataScopeUnavailableException extends RuntimeException {
        public DataScopeUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
