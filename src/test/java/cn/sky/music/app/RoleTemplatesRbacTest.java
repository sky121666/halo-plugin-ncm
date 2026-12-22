package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 校验 {@code extensions/role-templates.yaml} 严格遵循 Halo v2.28.0 RBAC 契约：
 * <ol>
 *   <li>每条带 {@code resourceNames} 的 {@code PolicyRule} 长度固定为 1（避免 {@code resourceNameMatches} 首项不匹配即返回 false）；</li>
 *   <li>严禁裸 {@code GET/DELETE /providers/{p}/binding} 宽规则（防止 {@code qq} 前缀误放行 {@code qq/poll}）；</li>
 *   <li>status 与 poll 规则双向互斥；</li>
 *   <li>严禁向普通/匿名/管理角色暴露内部 {@code ProviderAccountPool} 或 {@code Secret} 通用读/watch。</li>
 * </ol>
 */
class RoleTemplatesRbacTest {

    @Test
    @SuppressWarnings("unchecked")
    void onlyProviderManagementCanReadTheConsoleTrafficSummary() throws Exception {
        String group = "console.api.music.5ee.net";
        String manager = "plugin-music-v1-role-manage-providers";
        String path = "traffic/summary";
        Map<String, Object> expected = Map.of("apiGroups", List.of(group), "resources", List.of("traffic"),
            "resourceNames", List.of("summary"), "verbs", List.of("get"));
        try (InputStream in = getClass().getResourceAsStream("/extensions/role-templates.yaml")) {
            assertThat(in).isNotNull();
            for (Object doc : new Yaml().loadAll(in)) {
                Map<?, ?> role = (Map<?, ?>) doc;
                String name = (String) ((Map<?, ?>) role.get("metadata")).get("name");
                var rules = (List<Map<String, Object>>) role.get("rules");
                assertThat(haloRuleAllows(rules, group, "get", path)).as(name).isEqualTo(manager.equals(name));
                for (var rule : rules) {
                    List<String> groups = (List<String>) rule.get("apiGroups");
                    List<String> resources = (List<String>) rule.get("resources");
                    if (resources.contains("traffic")
                        || (resources.contains("*") && (groups.contains(group) || groups.contains("*")))) {
                        assertThat(name).isEqualTo(manager);
                        assertThat(rule).isEqualTo(expected);
                    }
                }
            }
        }
        var rules = loadRoleRules(manager);
        assertThat(rules).containsOnlyOnce(expected);
        for (String verb : List.of("list", "create", "update", "patch", "delete", "watch")) {
            assertThat(haloRuleAllows(rules, group, verb, path)).as(verb).isFalse();
        }
        assertThat(haloRuleAllows(rules, group, "get", "traffic/detail")).isFalse();
        assertThat(haloRuleAllows(rules, group, "get", "traffic/summary/detail")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void enforcesSinglePatternRulesAndNoStatusPollOverlapOrInternalExposure() throws Exception {
        Yaml yaml = new Yaml();
        boolean sawStatus = false;
        boolean sawPoll = false;
        boolean sawUnbind = false;
        boolean sawQuotaGet = false;
        boolean sawDenylistList = false;
        boolean sawDenylistRemove = false;
        boolean sawCancelRes = false;

        try (InputStream in = getClass().getResourceAsStream("/extensions/role-templates.yaml")) {
            assertThat(in).isNotNull();
            for (Object doc : yaml.loadAll(in)) {
                if (!(doc instanceof Map<?, ?> map)) continue;
                List<Map<String, Object>> rules = (List<Map<String, Object>>) map.get("rules");
                assertThat(rules).isNotEmpty();
                for (Map<String, Object> rule : rules) {
                    List<String> resources = (List<String>) rule.get("resources");
                    List<String> resourceNames = (List<String>) rule.get("resourceNames");
                    List<String> verbs = (List<String>) rule.get("verbs");
                    assertThat(rule).doesNotContainKey("nonResourceURLs");

                    // 绝不暴露内部 Pool、Secret 或个人资料库内部 Extension
                    assertThat(resources).doesNotContain(
                        "provideraccountpools", "secrets", "serverdefinitions",
                        "musicuserlibrarymanifests", "musicuserplaylists",
                        "musicuserscratchpads", "musicusersongnotes");

                    if (resourceNames != null) {
                        assertThat(resourceNames)
                            .as("Single pattern per PolicyRule (Halo 2.28 resourceNameMatches): %s", rule)
                            .hasSize(1);
                    }
                    if (resources != null && resources.contains("providers/binding")) {
                        assertThat(resourceNames).isNotNull();
                        String pat = resourceNames.get(0);
                        // 禁止裸 "*" / "{p}"（会前缀匹配 */poll）
                        assertThat(pat).startsWith("*/");
                        if ("*/status".equals(pat) && verbs.contains("get")) sawStatus = true;
                        if ("*/poll".equals(pat) && verbs.contains("get")) sawPoll = true;
                        if ("*/unbind".equals(pat) && verbs.contains("create")) sawUnbind = true;
                    }
                    if (resources != null && resources.contains("providers/quota") && verbs.contains("get")) {
                        sawQuotaGet = true;
                    }
                    if (resources != null && resources.contains("providers/denylist")) {
                        if ("*/list".equals(resourceNames.get(0))) sawDenylistList = true;
                        if ("*/remove".equals(resourceNames.get(0))) sawDenylistRemove = true;
                    }
                    if (resources != null && resources.contains("providers/accounts")
                        && resourceNames != null && "*/cancel-reservation".equals(resourceNames.get(0))) {
                        sawCancelRes = true;
                    }
                }
            }
        }
        assertThat(sawStatus).isTrue();
        assertThat(sawPoll).isTrue();
        assertThat(sawUnbind).isTrue();
        assertThat(sawQuotaGet).isTrue();
        assertThat(sawDenylistList).isTrue();
        assertThat(sawDenylistRemove).isTrue();
        assertThat(sawCancelRes).isTrue();

        // 模拟 Halo resourceNameMatches 段遍历语义：双向验证 */status 与 */poll 互不匹配
        assertThat(matchesHaloResourceName("*/status", "qq/status")).isTrue();
        assertThat(matchesHaloResourceName("*/status", "qq/poll")).isFalse();
        assertThat(matchesHaloResourceName("*/poll", "qq/poll")).isTrue();
        assertThat(matchesHaloResourceName("*/poll", "qq/status")).isFalse();
        assertThat(matchesHaloResourceName("*/status", "qq")).isFalse();

        // 模拟 Halo v2.28.0 RequestInfoFactory (seg1/seg3, seg2/seg4) 验证新增资料库路由精确放行且无越权重叠
        List<Map<String, Object>> authRules = loadRoleRules("plugin-music-v1-role-authenticated");
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "get", "library/status/me")).isTrue();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "update", "library/status/me")).isFalse();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "get", "library/manifest/doc")).isTrue();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "update", "library/manifest/doc")).isTrue();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "delete", "library/manifest/doc")).isTrue();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "get", "library/playlists/favorites/doc")).isTrue();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "update", "library/playlists/My_List-01/doc")).isTrue();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "delete", "library/playlists/My_List-01/doc")).isTrue();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "get", "library/playlists/favorites/other")).isFalse();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "get", "library/scratchpad/doc")).isTrue();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "update", "library/scratchpad/doc")).isTrue();
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "delete", "library/scratchpad/doc")).isTrue();
        for (int shard = 0; shard < 4; shard++) {
            assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "get", "library/notes/" + shard + "/doc")).isTrue();
            assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "update", "library/notes/" + shard + "/doc")).isTrue();
            assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "delete", "library/notes/" + shard + "/doc")).isTrue();
        }
        assertThat(haloRuleAllows(authRules, "uc.api.music.5ee.net", "get", "library/notes/4/doc")).isFalse();
        assertThat(haloRuleAllows(authRules, "music.5ee.net", "get", "musicuserplaylists/x")).isFalse();
        assertThat(haloRuleAllows(authRules, "console.api.music.5ee.net", "get", "library-sync/status")).isFalse();

        List<Map<String, Object>> manageRules = loadRoleRules("plugin-music-v1-role-manage-providers");
        assertThat(haloRuleAllows(manageRules, "console.api.music.5ee.net", "get", "library-sync/status")).isTrue();
        assertThat(haloRuleAllows(manageRules, "console.api.music.5ee.net", "update", "library-sync/status")).isFalse();
        assertThat(haloRuleAllows(manageRules, "console.api.music.5ee.net", "create", "providers/netease/accounts/verify")).isTrue();
        assertThat(haloRuleAllows(manageRules, "console.api.music.5ee.net", "update", "providers/netease/accounts/verify")).isFalse();
        assertThat(haloRuleAllows(manageRules, "console.api.music.5ee.net", "create", "notifications/test")).isTrue();
        assertThat(haloRuleAllows(manageRules, "console.api.music.5ee.net", "get", "notifications/test")).isFalse();

        List<Map<String, Object>> featuredRules = loadRoleRules("plugin-music-v1-role-manage-featured");
        assertThat(haloRuleAllows(featuredRules, "console.api.music.5ee.net", "create", "featured-playlists/f1/refresh-metadata")).isTrue();
        assertThat(haloRuleAllows(authRules, "console.api.music.5ee.net", "create", "featured-playlists/f1/refresh-metadata")).isFalse();
        assertThat(haloRuleAllows(authRules, "console.api.music.5ee.net", "create", "providers/netease/accounts/verify")).isFalse();
        assertThat(haloRuleAllows(authRules, "console.api.music.5ee.net", "create", "notifications/test")).isFalse();
        assertThat(haloRuleAllows(featuredRules, "console.api.music.5ee.net", "create", "providers/netease/accounts/verify")).isFalse();
        assertThat(haloRuleAllows(featuredRules, "console.api.music.5ee.net", "create", "notifications/test")).isFalse();
    }

    @Test
    void personalProviderRoutesHaveExactAuthenticatedRoleVerbs() throws Exception {
        List<Map<String, Object>> auth = loadRoleRules("plugin-music-v1-role-authenticated");
        List<Map<String, Object>> guest = loadRoleRules("plugin-music-v1-role-public");
        String group = "uc.api.music.5ee.net";
        for (String view : List.of("liked-count", "like-status", "subscription-status", "cloud", "cloud-tracks",
            "listening-ranks", "listening-rank-tracks", "recommended-collections", "history-entries",
            "history-tracks", "personal-fm", "personal-fm-catalog", "daily-style-groups", "daily-style-tracks",
            "recommendation-preferences", "bound-server", "bound-albums", "bound-artists", "bound-random-tracks")) {
            String path = "providers/some-source/me/" + view;
            assertThat(haloRuleAllows(auth, group, "get", path)).as(path).isTrue();
            assertThat(haloRuleAllows(guest, group, "get", path)).as(path).isFalse();
        }
        for (String action : List.of("subscribe-album", "dislike-daily-track", "daily-style",
            "recommendation-preferences", "playback-report", "playlist-rename")) {
            String path = "providers/some-source/me/" + action;
            assertThat(haloRuleAllows(auth, group, "create", path)).as(path).isTrue();
            assertThat(haloRuleAllows(auth, group, "update", path)).as(path).isFalse();
            assertThat(haloRuleAllows(guest, group, "create", path)).as(path).isFalse();
        }
        assertThat(haloRuleAllows(auth, group, "delete", "providers/some-source/me/subscribe-album")).isTrue();
        assertThat(haloRuleAllows(auth, group, "delete", "providers/some-source/me/playback-report")).isFalse();
        assertThat(haloRuleAllows(auth, group, "get", "providers/some-source/me/unknown")).isFalse();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> loadRoleRules(String roleName) throws Exception {
        Yaml yaml = new Yaml();
        try (InputStream in = getClass().getResourceAsStream("/extensions/role-templates.yaml")) {
            for (Object doc : yaml.loadAll(in)) {
                if (!(doc instanceof Map<?, ?> map)) continue;
                Map<String, Object> md = (Map<String, Object>) map.get("metadata");
                if (md != null && roleName.equals(md.get("name"))) {
                    return (List<Map<String, Object>>) map.get("rules");
                }
            }
        }
        throw new AssertionError("Role not found: " + roleName);
    }

    @SuppressWarnings("unchecked")
    private static boolean haloRuleAllows(List<Map<String, Object>> rules, String group, String verb, String suffixPath) {
        String[] parts = suffixPath.split("/");
        String resource = parts.length >= 1 ? parts[0] : "";
        String name = parts.length >= 2 ? parts[1] : "";
        String subresource = parts.length >= 3 ? parts[2] : "";
        String subName = parts.length >= 4 ? parts[3] : "";
        String combinedResource = subresource.isEmpty() ? resource : resource + "/" + subresource;
        String combinedName = subName.isEmpty() ? name : name + "/" + subName;

        for (Map<String, Object> rule : rules) {
            List<String> groups = (List<String>) rule.get("apiGroups");
            List<String> verbs = (List<String>) rule.get("verbs");
            List<String> resources = (List<String>) rule.get("resources");
            List<String> resourceNames = (List<String>) rule.get("resourceNames");
            if (groups == null || (!groups.contains("*") && !groups.contains(group))) continue;
            if (verbs == null || (!verbs.contains("*") && !verbs.contains(verb))) continue;
            if (resources == null || (!resources.contains("*") && !resources.contains(combinedResource))) continue;
            if (resourceNames == null || resourceNames.isEmpty()
                || matchesHaloResourceName(resourceNames.get(0), combinedName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesHaloResourceName(String pattern, String target) {
        String[] p = pattern.split("/");
        String[] t = target.split("/");
        if (t.length < p.length) return false;
        for (int i = 0; i < p.length; i++) {
            if (!"*".equals(p[i]) && !p[i].equals(t[i])) return false;
        }
        return true;
    }
}
