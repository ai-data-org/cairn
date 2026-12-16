package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.web.entity.CairnModelVersion;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 从 Cairn 库取已发布模型，带缓存。
 *
 * <p>缓存键是 {@code (modelName, versionId)}：发布新版本时 versionId 变了，
 * 旧条目自然失效 —— 不需要广播或多实例失效机制。
 */
public final class StoreBackedProvider implements ModelProvider {

    private final CairnModelRepository repository;
    /** 键是 modelName + "@" + versionId。 */
    private final Map<String, SemanticModel> cache = new ConcurrentHashMap<>();
    /** 解析次数。用于验证缓存真的起作用。 */
    private final AtomicLong parses = new AtomicLong();

    public StoreBackedProvider(CairnModelRepository repository) {
        this.repository = repository;
    }

    @Override
    public List<String> publishedModelNames() {
        if (repository == null) {
            return List.of();
        }
        try {
            List<String> names = new ArrayList<>();
            for (var summary : repository.listModels()) {
                if (repository.published(summary.id()).isPresent()) {
                    names.add(summary.name());
                }
            }
            return names;
        } catch (RuntimeException e) {
            throw new IllegalStateException("读取模型列表失败：" + e.getMessage(), e);
        }
    }

    @Override
    public Optional<SemanticModel> current(String modelName) {
        String name = modelName == null || modelName.isBlank() ? "default" : modelName;
        try {
            var model = repository.findModelByName(name).orElse(null);
            if (model == null) {
                return Optional.empty();
            }
            CairnModelVersion published = repository.published(model.id()).orElse(null);
            if (published == null) {
                // 没有发布版本 = 这个模型还不能对外服务。不能回落到草稿（ADR-0010）。
                return Optional.empty();
            }
            String key = name + "@" + published.getId();
            SemanticModel cached = cache.get(key);
            if (cached != null) {
                return Optional.of(cached);
            }
            SemanticModel parsed;
            try {
                parsed = OssieLoader.load(new ByteArrayInputStream(
                        published.getDoc().getBytes(StandardCharsets.UTF_8)),
                        name + "#v" + published.getVersionNo());
            } catch (java.io.IOException e) {
                throw new IllegalStateException(
                        "模型 " + name + " v" + published.getVersionNo()
                                + " 无法解析（可能被手工改坏）：" + e.getMessage(), e);
            }
            parses.incrementAndGet();
            cache.put(key, parsed);
            return Optional.of(parsed);
        } catch (RuntimeException e) {
            if (e instanceof IllegalStateException ise) {
                throw ise;
            }
            throw new IllegalStateException("读取模型配置失败：" + e.getMessage(), e);
        }
    }

    /** 已解析次数。测试用它验证缓存命中。 */
    public long parseCount() {
        return parses.get();
    }
}
