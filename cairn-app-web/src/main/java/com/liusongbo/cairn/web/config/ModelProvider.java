package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.List;
import java.util.Optional;

/**
 * 从哪拿模型。抽出来是为了让服务不必知道模型存在文件还是库里。
 *
 * <h2>两种实现</h2>
 *
 * <ul>
 *   <li>{@link Static} —— 启动时加载一个文件。现在 { @code cairn serve } 用的</li>
 *   <li>{@link StoreBacked} —— 从 {@link ModelStore} 取**当前发布的版本**，
 *       带缓存。Web 平台用这个</li>
 * </ul>
 *
 * <h2>为什么是 Optional 而不是抛异常</h2>
 *
 * <p>「这个模型没有发布版本」是一个**正常状态**（刚建、还没发布），
 * 不是错误。调用方要能区分「没有」与「取的时候出错了」。
 */
public interface ModelProvider {

    /**
     * 取某个模型当前生效的版本。
     *
     * @param modelName 模型名。空字符串表示「默认模型」
     * @return 没有已发布版本时为空
     */
    Optional<SemanticModel> current(String modelName);

    /** 当前可查询的模型名。默认空 —— 调用方可在实现里返回已发布模型。 */
    default List<String> publishedModelNames() {
        return List.of();
    }

    /** 固定一个模型。文件加载场景用。 */
    static ModelProvider of(SemanticModel fixed) {
        return name -> Optional.of(fixed);
    }

    /**
     * 固定模型，且忽略请求的模型名。
     *
     * <p>与 {@link #of(SemanticModel)} 相同 —— 保留这个重载是为了让调用点
     * 读起来表达意图（「只有一个模型，随便叫什么」）。
     */
    final class Static implements ModelProvider {
        private final SemanticModel model;
        private final String name;

        public Static(SemanticModel model) {
            this.model = model;
            this.name = model == null ? null : model.name();
        }

        @Override
        public Optional<SemanticModel> current(String modelName) {
            return Optional.ofNullable(model);
        }

        /** 这个静态 provider 提供的模型名。 */
        public String modelName() {
            return name;
        }
    }
}
