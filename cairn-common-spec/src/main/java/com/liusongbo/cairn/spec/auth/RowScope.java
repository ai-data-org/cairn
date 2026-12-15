package com.liusongbo.cairn.spec.auth;

import com.liusongbo.cairn.spec.ir.Filter;

import java.util.List;

/**
 * 一个主体在某张表上能看到哪些行。
 *
 * <h2>为什么是三态而不是「一组过滤条件」</h2>
 *
 * <p>「无限制」与「限制到空集」在语义上完全不同，但用空列表表示会有歧义：
 *
 * <ul>
 *   <li>{@link Unrestricted} —— 能看全部。这是**显式授予**的结果，不是默认</li>
 *   <li>{@link Restricted} —— 能看满足条件的行。条件为空列表时有歧义，所以禁止</li>
 *   <li>{@link Denied}  —— 一行都看不到。**这是默认值**</li>
 * </ul>
 *
 * <p>如果只用 {@code List<Filter>}，空列表既可以表示「不限」也可以表示
 * 「限制到空集」，而这两者一个放行全部、一个拒绝全部 ——
 * 猜错的方向恰好是最危险的那个（见 ADR-0007）。
 */
public sealed interface RowScope
        permits RowScope.Unrestricted, RowScope.Restricted, RowScope.Denied {

    /** 能看全部行。必须由策略**显式**授予。 */
    record Unrestricted() implements RowScope {
    }

    /**
     * 只能看满足条件的行。
     *
     * <p>条件会以 AND 与调用方自己的 {@code WHERE} 合并 ——
     * 调用方看不到、也改不了。
     */
    record Restricted(List<Filter> filters) implements RowScope {
        public Restricted {
            if (filters == null || filters.isEmpty()) {
                // 空条件等于「不限」，而那应当用 Unrestricted 显式表达。
                // 允许它存在的话，一个「策略忘了填条件」的 bug
                // 会静默变成「所有人看全部」。
                throw new IllegalArgumentException(
                        "Restricted 必须至少有一个条件；要看全部请用 Unrestricted");
            }
            filters = List.copyOf(filters);
        }
    }

    /** 一行都看不到。默认值。 */
    record Denied() implements RowScope {
    }

    /** 这个作用域是不是「什么都看不到」。 */
    default boolean deniesEverything() {
        return this instanceof Denied;
    }

    /** 这个作用域有没有可能需要过滤。 */
    default boolean filtersAnything() {
        return this instanceof Restricted;
    }
}
