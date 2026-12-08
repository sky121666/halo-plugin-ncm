package cn.sky.music.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.security.AudiencePolicy.AudienceRule;
import cn.sky.music.core.security.AudiencePolicy.CallerRoles;
import cn.sky.music.core.security.AudiencePolicy.RoleContains;
import cn.sky.music.core.security.AudiencePolicy.RuleAction;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AudiencePolicyTest {

    private static final RoleContains SIMPLE = (granted, required) -> granted.containsAll(required);

    @Test
    void disabledTakesPrecedenceOverSuperAdmin() {
        var superAdmin = CallerRoles.session(Set.of(AudiencePolicy.ROLE_SUPER));
        assertThat(AudiencePolicy.matches(AudienceRule.disabled(), RuleAction.PUBLIC_READ, superAdmin, SIMPLE)).isFalse();
        assertThat(AudiencePolicy.matches(AudienceRule.disabled(), RuleAction.BIND, superAdmin, SIMPLE)).isFalse();
    }

    @Test
    void lowPrivilegePatCannotEscalateUsingSuperAdminUser() {
        var lowPat = CallerRoles.pat(Set.of(AudiencePolicy.ROLE_SUPER), Set.of("authenticated"));
        assertThat(AudiencePolicy.isEffectiveSuperAdmin(lowPat, SIMPLE)).isFalse();
        assertThat(AudiencePolicy.matches(AudienceRule.adminOnly(), RuleAction.BIND, lowPat, SIMPLE)).isFalse();

        var fullPat = CallerRoles.pat(Set.of(AudiencePolicy.ROLE_SUPER), Set.of(AudiencePolicy.ROLE_SUPER));
        assertThat(AudiencePolicy.isEffectiveSuperAdmin(fullPat, SIMPLE)).isTrue();
        assertThat(AudiencePolicy.matches(AudienceRule.adminOnly(), RuleAction.BIND, fullPat, SIMPLE)).isTrue();
    }

    @Test
    void roleAllowlistRequiresSameTargetRoleOnBothSidesOfPat() {
        var rule = AudienceRule.roles(Set.of("role-a", "role-b"));
        // live 有 role-a，PAT 仅有 role-b -> 交集为空，必须拒绝
        var splitPat = CallerRoles.pat(Set.of("role-a"), Set.of("role-b"));
        assertThat(AudiencePolicy.matches(rule, RuleAction.BIND, splitPat, SIMPLE)).isFalse();

        var matchedPat = CallerRoles.pat(Set.of("role-a", "role-b"), Set.of("role-b"));
        assertThat(AudiencePolicy.matches(rule, RuleAction.BIND, matchedPat, SIMPLE)).isTrue();
    }

    @Test
    void liveUserAutomaticallyIncludesAuthenticatedAndAnonymous() {
        var sessionUser = CallerRoles.session(Set.of());
        assertThat(sessionUser.effectiveLiveRoles()).contains("authenticated", "anonymous");
        assertThat(AudiencePolicy.matches(AudienceRule.all(), RuleAction.PUBLIC_READ, CallerRoles.anonymous(), SIMPLE)).isTrue();
        assertThat(AudiencePolicy.matches(AudienceRule.all(), RuleAction.BIND, CallerRoles.anonymous(), SIMPLE)).isFalse();
        assertThat(AudiencePolicy.matches(AudienceRule.authenticated(), RuleAction.BIND, sessionUser, SIMPLE)).isTrue();
    }
}
