package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 校验 {@code extensions/role-templates.yaml} 严格遵循 Halo v2.27.0 RBAC 契约：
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

                    // 绝不暴露内部 Pool 或 Secret
                    assertThat(resources).doesNotContain("provideraccountpools", "secrets", "serverdefinitions");

                    if (resourceNames != null) {
                        assertThat(resourceNames)
                            .as("Single pattern per PolicyRule (Halo 2.27 resourceNameMatches): %s", rule)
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
