package com.liusongbo.cairn.web.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cairn 权限清单的自洽性（阶段 3）。
 *
 * <h2>它挡的是三类「看起来正常」的错误</h2>
 *
 * <ol>
 *   <li><b>代码里用了但清单里没有</b>：IAM 里没这个码 → 角色配不了 →
 *       那个接口<b>谁也调不通</b>（只有超管能进）。而症状只是 403。</li>
 *   <li><b>清单里有但代码里没用</b>：配置界面多一个勾了没反应的选项。</li>
 *   <li><b>前端与服务两份清单不一致</b>：导航里看得见、点进去被弹回。</li>
 * </ol>
 *
 * <p>扫 {@code @PreAuthorize} 与前端 {@code permissions.ts} 是从事实反推：
 * 加了一个注解但忘了登记，这里就会红。
 */
@DisplayName("Cairn 权限清单自洽性")
class CairnPermissionCatalogTest {

    /** {@code @perm.has('cairn.…')} 或 {@code hasAny('cairn.…', 'cairn.…')} 里的码。 */
    private static final Pattern PRE_AUTHORIZE =
            Pattern.compile("@perm\\.has(?:Any)?\\(([^)]*)\\)");
    private static final Pattern QUOTED_CAIRN =
            Pattern.compile("'(cairn\\.[A-Za-z0-9_.]+)'");
    /** 前端 {@code P.XXX: 'cairn.…'} 里的码。 */
    private static final Pattern TS_CODE =
            Pattern.compile("'(cairn\\.[A-Za-z0-9_.]+)'");

    @Test
    @DisplayName("★ 权限码唯一")
    void codesAreUnique() {
        Set<String> seen = new LinkedHashSet<>();
        for (var item : CairnPermissions.ALL) {
            assertThat(seen.add(item.code()))
                    .as("重复的权限码：%s", item.code())
                    .isTrue();
        }
    }

    @Test
    @DisplayName("★ 都以 cairn. 开头（IAM 按 appCode 前缀校验，不合规整批拒收）")
    void allPrefixedWithCairn() {
        for (var item : CairnPermissions.ALL) {
            assertThat(item.code())
                    .as("IAM 会拒收非 cairn. 前缀的码——而那是整批拒收")
                    .startsWith("cairn.");
        }
    }

    @Test
    @DisplayName("★ 每条都有 label；parent 都在清单里（否则 IAM 拒收整批）")
    void parentsExist() {
        Set<String> codes = new LinkedHashSet<>();
        CairnPermissions.ALL.forEach(i -> codes.add(i.code()));
        for (var item : CairnPermissions.ALL) {
            assertThat(item.label()).as("%s 缺少 label", item.code()).isNotBlank();
            if (item.parent() != null && !item.parent().isBlank()) {
                assertThat(codes)
                        .as("%s 的 parent「%s」不在清单里", item.code(), item.parent())
                        .contains(item.parent());
            }
        }
    }

    @Test
    @DisplayName("★ 模块节点都有子项（没有子项的模块是权限树里的一行死行）")
    void modulesHaveChildren() {
        for (var module : CairnPermissions.ALL) {
            if (module.kind() != CairnPermissions.Kind.MODULE) {
                continue;
            }
            long children = CairnPermissions.ALL.stream()
                    .filter(i -> module.code().equals(i.parent()))
                    .count();
            assertThat(children)
                    .as("模块「%s」没有任何子项", module.code())
                    .isPositive();
        }
    }

    @Test
    @DisplayName("★ 每个可勾选码至少被一个 @PreAuthorize 使用（清单与代码不漂移）")
    void everySelectableCodeIsUsed() throws IOException {
        Set<String> used = scan(sourceRoot(Path.of("src", "main", "java")), PRE_AUTHORIZE, QUOTED_CAIRN);
        assertThat(used)
                .as("清单里有、代码里没用 → 配置界面多一个勾了没反应的选项")
                .containsAll(CairnPermissions.selectableCodes());
    }

    @Test
    @DisplayName("★ @PreAuthorize 用到的码全部在清单里且不是 MODULE")
    void preAuthorizeCodesAreDeclared() throws IOException {
        Set<String> used = scan(sourceRoot(Path.of("src", "main", "java")), PRE_AUTHORIZE, QUOTED_CAIRN);
        assertThat(used)
                .as("@PreAuthorize 用到的码没登记 → IAM 里没有 → 那个接口谁也调不通")
                .isNotEmpty()
                .isSubsetOf(declared());
        for (String code : used) {
            var kind = CairnPermissions.ALL.stream()
                    .filter(i -> i.code().equals(code))
                    .map(CairnPermissions.Item::kind)
                    .findFirst().orElseThrow();
            assertThat(kind)
                    .as("%s 被当成接口的准入判据，但它必须是可勾选的", code)
                    .isNotEqualTo(CairnPermissions.Kind.MODULE);
        }
    }

    @Test
    @DisplayName("★ 前端 permissions.ts 的码与服务端清单完全一致")
    void frontendCodesMatch() throws IOException {
        Path ts = Path.of("..", "cairn-console", "src", "permissions.ts");
        assertThat(ts)
                .as("找不到前端权限常量——路径变了就要同步改这个断言")
                .exists();
        Set<String> frontend = scan(ts, null, TS_CODE);
        Set<String> backend = CairnPermissions.selectableCodes();

        Set<String> onlyFrontend = new LinkedHashSet<>(frontend);
        onlyFrontend.removeAll(backend);
        assertThat(onlyFrontend)
                .as("前端有、后端没有 → 那个按钮永远不出现，也不报错")
                .isEmpty();
        assertThat(frontend)
                .as("前端权限常量一个都没扫到 → 正则或路径失效，这个测试会永远绿")
                .isNotEmpty();
        assertThat(backend)
                .as("后端有、前端没有 → 配置界面多一个勾了没反应的选项")
                .isSubsetOf(frontend);
    }

    @Test
    @DisplayName("★ 导航项引用的码都在清单里，路径以 /console/ 开头")
    void navEntriesAreConsistent() {
        Set<String> declared = declared();
        assertThat(CairnPermissions.NAV).hasSize(8);
        for (var entry : CairnPermissions.NAV) {
            List<String> codes = entry.anyPermission() != null && !entry.anyPermission().isEmpty()
                    ? entry.anyPermission()
                    : (entry.permission() == null ? List.of() : List.of(entry.permission()));
            assertThat(codes)
                    .as("导航项「%s」必须给 permission 或 anyPermission", entry.label())
                    .isNotEmpty();
            assertThat(declared)
                    .as("导航项「%s」引用了未声明的码", entry.label())
                    .containsAll(codes);
            assertThat(entry.path())
                    .as("导航「%s」的路径必须带 /console/ 前缀", entry.label())
                    .startsWith("/console/");
        }
    }

    @Test
    @DisplayName("★ allPageCodes 与清单里 KIND=PAGE 的项一致")
    void allPageCodesMatchPages() {
        Set<String> pages = new LinkedHashSet<>();
        for (var item : CairnPermissions.ALL) {
            if (item.kind() == CairnPermissions.Kind.PAGE) {
                pages.add(item.code());
            }
        }
        assertThat(CairnPermissions.allPageCodes())
                .containsExactlyInAnyOrderElementsOf(pages);
    }

    // ── 辅助 ──

    private static Set<String> declared() {
        Set<String> out = new LinkedHashSet<>();
        CairnPermissions.ALL.forEach(i -> out.add(i.code()));
        return out;
    }

    private static Path sourceRoot(Path relative) {
        return Files.isDirectory(relative) ? relative : Path.of("cairn-app-web").resolve(relative);
    }

    /**
     * 从目录/单个文件里扫出 {@code outer} 匹配块里的 {@code inner} 码。
     * {@code outer == null} 时直接对整个文件扫 {@code inner}。
     */
    private static Set<String> scan(Path root, Pattern outer, Pattern inner) throws IOException {
        Set<String> out = new LinkedHashSet<>();
        try (Stream<Path> files = Files.isRegularFile(root)
                ? Stream.of(root)
                : Files.walk(root)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")
                    || f.toString().endsWith(".ts")).toList()) {
                String text = Files.readString(p);
                if (outer == null) {
                    Matcher m = inner.matcher(text);
                    while (m.find()) {
                        out.add(m.group(1));
                    }
                } else {
                    Matcher o = outer.matcher(text);
                    while (o.find()) {
                        Matcher m = inner.matcher(o.group(1));
                        while (m.find()) {
                            out.add(m.group(1));
                        }
                    }
                }
            }
        }
        return out;
    }
}
