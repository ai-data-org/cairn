package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 从 {@link ModelStore} 取已发布版本，带缓存。
 *
 * <h2>缓存键是版本 id，不是模型名</h2>
 *
 * <p>缓存的键是 {@code (modelName, versionId)}。发布新版本时 versionId 变了，
 * 旧的缓存条目自然失效 —— 不需要显式清缓存，也不会有「清了但没清干净」
 * 的竞态。
 *
 * <p>旧条目会留在 map 里，但数量等于「发布过的版本数」，不会无限增长。
 * 需要时再加 LRU。
 *
 * <h2>为什么不在发布时主动失效</h2>
 *
 * <p>多实例部署时，实例 A 发布，实例 B 不知道。主动失效需要广播机制。
 * 而「按 versionId 缓存」让 B 在下次请求时自然发现新版本 —— 不需要广播。
 *
 * <p>代价是每个实例第一次见到新版本时要解析一次 YAML。那是毫秒级的事。
 */
public final class StoreBackedProvider implements ModelProvider {

    private final ModelStore store;
    /** 键是 modelName + "@" + versionId。 */
    private final Map<String, SemanticModel> cache = new ConcurrentHashMap<>();
    /** 解析次数。用于验证缓存真的起作用。 */
    private final AtomicLong parses = new AtomicLong();

    public StoreBackedProvider(ModelStore store) {
        this.store = store;
    }

    @Override
    public List<String> publishedModelNames() {
        if (store == null) {
            return List.of();
        }
        try {
            List<String> names = new ArrayList<>();
            for (var summary : store.listModels()) {
                if (store.published(summary.id()).isPresent()) {
                    names.add(summary.name());
                }
            }
            return names;
        } catch (SQLException e) {
            throw new IllegalStateException("读取模型列表失败：" + e.getMessage(), e);
        }
    }

    @Override
    public Optional<SemanticModel> current(String modelName) {
        String name = modelName == null || modelName.isBlank() ? "default" : modelName;
        try {
            var model = store.findModelByName(name).orElse(null);
            if (model == null) {
                return Optional.empty();
            }
            var published = store.published(model.id()).orElse(null);
            if (published == null) {
                // 没有发布版本 = 这个模型还不能对外服务。
                // 不能回落到草稿 —— 草稿不该影响生产查询（ADR-0010）。
                return Optional.empty();
            }
            String key = name + "@" + published.id();
            SemanticModel cached = cache.get(key);
            if (cached != null) {
                return Optional.of(cached);
            }
            SemanticModel parsed;
            try {
                parsed = OssieLoader.load(new ByteArrayInputStream(
                        published.doc().getBytes(StandardCharsets.UTF_8)),
                        name + "#v" + published.versionNo());
            } catch (java.io.IOException e) {
                // 存进去时校验过，这里还失败说明库里被手工改坏了。
                // 明确报错，不静默返回空 —— 那会表现成「模型突然消失」。
                throw new IllegalStateException(
                        "模型 " + name + " v" + published.versionNo()
                                + " 无法解析（可能被手工改坏）：" + e.getMessage(), e);
            }
            parses.incrementAndGet();
            cache.put(key, parsed);
            return Optional.of(parsed);
        } catch (SQLException e) {
            throw new IllegalStateException("读取模型配置失败：" + e.getMessage(), e);
        }
    }

    /** 已解析次数。测试用它验证缓存命中。 */
    public long parseCount() {
        return parses.get();
    }

    /** 清缓存。发布后同实例内想立刻生效时用；多实例场景不必。 */
    public void clearCache() {
        cache.clear();
    }
}
