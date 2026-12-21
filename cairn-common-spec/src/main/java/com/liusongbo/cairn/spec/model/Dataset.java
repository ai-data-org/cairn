package com.liusongbo.cairn.spec.model;

import java.util.List;

/**
 * 一个逻辑数据集：一张物理表（或视图、或一段 SQL），加上它的字段与量度说明。
 *
 * <p>对应 Ossie 的 {@code datasets[]} 一项。Cairn 只保留编译需要的部分：
 * 物理来源、主键、字段。Ossie 里的 {@code ai_context} / {@code nonportable_extensions}
 * 会被保留在原始文档里（供外部工具读取），但不参与编译。
 *
 * @param name      dataset 名，模型内唯一
 * @param source    物理来源，形如 {@code dw.dwd_orders}；渲染时原样引用
 * @param fields    字段表，按名字可查
 * @param primaryKey 主键字段名；可为空（Ossie 里是可选的）
 * @param kind      事实表还是维度表 —— 决定它在分治聚合里的角色
 */
public record Dataset(
        String name,
        String source,
        List<Field> fields,
        List<String> primaryKey,
        DatasetKind kind,
        /**
         * 业务说明。可以为空 —— 但空着会被健康度扣分（见 ModelHealth）：
         * agent 选表靠的正是这段话，没有它只能按表名猜。
         *
         * <p>Ossie 的 {@code datasets[].description} 原样带过来。
         */
        String description
) {

    public Dataset {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("dataset 名不能为空");
        }
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("dataset「" + name + "」缺少物理来源");
        }
        fields = fields == null ? List.of() : List.copyOf(fields);
        primaryKey = primaryKey == null ? List.of() : List.copyOf(primaryKey);
        kind = kind == null ? DatasetKind.UNKNOWN : kind;
        description = (description == null || description.isBlank())
                ? null : description.trim();
    }

    /** 兼容构造器：没有说明。 */
    public Dataset(String name, String source, List<Field> fields,
                   List<String> primaryKey, DatasetKind kind) {
        this(name, source, fields, primaryKey, kind, null);
    }

    /** 这个 dataset 有没有写说明。 */
    public boolean hasDescription() {
        return description != null;
    }

    public Field field(String fieldName) {
        return fields.stream()
                .filter(f -> f.name().equals(fieldName))
                .findFirst()
                .orElse(null);
    }

    /**
     * 数据集在聚合中的角色。
     *
     * <p>Ossie 的 dataset 没有这个字段 —— 它用「有没有 metric」来隐含区分。
     * Cairn 显式化，因为分治聚合的判定需要它：
     * 两个 dataset 都有 measure 且没有共享的 primary key 路径时，就是 chasm trap 的形状。
     */
    public enum DatasetKind {
        /** 事实：聚合的源头，通常有 measure，主键是组合键或代理键。 */
        FACT,
        /** 维度：被 join 的目标，通常没有 measure，主键是自然键。 */
        DIMENSION,
        /** 未声明。降级为「按有没有 measure 推断」。 */
        UNKNOWN
    }
}
