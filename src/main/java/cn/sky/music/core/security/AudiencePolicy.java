package cn.sky.music.core.security;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 统一受众策略与双边 PAT 角色交集裁决器。
 * <p>
 * 核心硬约束：
 * <ol>
 *   <li>{@code DISABLED -> false} <b>必须优先于 {@code isSuperAdmin}</b> 判定；</li>
 *   <li>PAT 令牌请求必须同时对 {@code tokenRoles} 与补齐 {@code authenticated} + {@code anonymous}
 *       双隐式角色的 {@code liveUserRoles} 分别做包含检查；</li>
 *   <li>超级管理员判定同样服从 PAT 双边交集（低权 PAT 不得借超管身份越权）；</li>
 *   <li>写操作复查绑号资格时，显式传入 {@link RuleAction#BIND}。</li>
 * </ol>
 */
public final class AudiencePolicy {

    public static final String ROLE_SUPER = "super-role";
    public static final String ROLE_AUTHENTICATED = "authenticated";
    public static final String ROLE_ANONYMOUS = "anonymous";

    private AudiencePolicy() {
    }

    public enum Mode {
        ALL,
        AUTHENTICATED,
        ROLE_ALLOWLIST,
        ADMIN_ONLY,
        DISABLED
    }

    public enum RuleAction {
        PUBLIC_READ,
        BIND,
        LIBRARY_READ,
        LIBRARY_WRITE
    }

    public record AudienceRule(Mode mode, Set<String> allowedRoles) {
        public AudienceRule {
            Objects.requireNonNull(mode, "mode must not be null");
            allowedRoles = allowedRoles == null ? Set.of() : Set.copyOf(allowedRoles);
        }

        public static AudienceRule all() {
            return new AudienceRule(Mode.ALL, Set.of());
        }

        public static AudienceRule authenticated() {
            return new AudienceRule(Mode.AUTHENTICATED, Set.of());
        }

        public static AudienceRule adminOnly() {
            return new AudienceRule(Mode.ADMIN_ONLY, Set.of());
        }

        public static AudienceRule disabled() {
            return new AudienceRule(Mode.DISABLED, Set.of());
        }

        public static AudienceRule roles(Set<String> roles) {
            return new AudienceRule(Mode.ROLE_ALLOWLIST, roles);
        }
    }

    /**
     * 角色包含检查抽象（生产环境桥接 Halo {@code RoleService.contains(source, candidates)}）。
     */
    @FunctionalInterface
    public interface RoleContains {
        boolean contains(Collection<String> grantedRoles, Collection<String> requiredRoles);
    }

    /**
     * 调用者有效身份上下文。
     *
     * @param authenticated 是否已登录有效且未删除的 Halo 用户
     * @param liveUserRoles 当前用户的实时角色（裁决器会自动补齐 {@code authenticated} 与 {@code anonymous}）
     * @param patToken      是否为 PAT 令牌请求
     * @param tokenRoles    PAT 令牌自身携带的角色（非 PAT 请求为 {@code null}）
     */
    public record CallerRoles(
        boolean authenticated,
        Set<String> liveUserRoles,
        boolean patToken,
        Set<String> tokenRoles
    ) {
        public static CallerRoles anonymous() {
            return new CallerRoles(false, Set.of(ROLE_ANONYMOUS), false, null);
        }

        public static CallerRoles session(Set<String> roles) {
            return new CallerRoles(true, roles == null ? Set.of() : Set.copyOf(roles), false, null);
        }

        public static CallerRoles pat(Set<String> liveRoles, Set<String> tokenRoles) {
            return new CallerRoles(true,
                liveRoles == null ? Set.of() : Set.copyOf(liveRoles),
                true,
                tokenRoles == null ? Set.of() : Set.copyOf(tokenRoles));
        }

        public Set<String> effectiveLiveRoles() {
            Set<String> out = new LinkedHashSet<>(liveUserRoles);
            out.add(ROLE_ANONYMOUS);
            if (authenticated) {
                out.add(ROLE_AUTHENTICATED);
            }
            return out;
        }
    }

    /** 判断调用者是否具备有效超级管理员权限（PAT 须双边同时含 {@code super-role}）。 */
    public static boolean isEffectiveSuperAdmin(CallerRoles caller, RoleContains checker) {
        if (!caller.authenticated()) {
            return false;
        }
        return hasRoleBilaterally(caller, ROLE_SUPER, checker);
    }

    /** 唯一放行公式 {@code matches(rule, ruleAction)}。 */
    public static boolean matches(AudienceRule rule, RuleAction ruleAction, CallerRoles caller, RoleContains checker) {
        Objects.requireNonNull(rule, "rule must not be null");
        Objects.requireNonNull(ruleAction, "ruleAction must not be null");
        Objects.requireNonNull(caller, "caller must not be null");
        Objects.requireNonNull(checker, "checker must not be null");

        // 硬约束 1：DISABLED 永远优先于 isSuperAdmin
        if (rule.mode() == Mode.DISABLED) {
            return false;
        }
        // 非公开动作（BIND / LIBRARY_READ / LIBRARY_WRITE）绝不允许匿名访问
        if (ruleAction != RuleAction.PUBLIC_READ && !caller.authenticated()) {
            return false;
        }
        // 有效超管（已受 PAT 交集约束）可绕过受众限制
        if (isEffectiveSuperAdmin(caller, checker)) {
            return true;
        }
        return switch (rule.mode()) {
            case DISABLED -> false;
            case ADMIN_ONLY -> false;
            case ALL -> ruleAction == RuleAction.PUBLIC_READ
                ? (!caller.patToken() || hasRoleBilaterally(caller, ROLE_ANONYMOUS, checker)
                    || hasRoleBilaterally(caller, ROLE_AUTHENTICATED, checker))
                : hasRoleBilaterally(caller, ROLE_AUTHENTICATED, checker);
            case AUTHENTICATED -> caller.authenticated()
                && hasRoleBilaterally(caller, ROLE_AUTHENTICATED, checker);
            case ROLE_ALLOWLIST -> {
                if (!caller.authenticated() || rule.allowedRoles().isEmpty()) {
                    yield false;
                }
                // 对同一目标角色分别校验 liveUserRoles 与 tokenRoles（不能 A 匹配 live、B 匹配 token）
                for (String targetRole : rule.allowedRoles()) {
                    if (hasRoleBilaterally(caller, targetRole, checker)) {
                        yield true;
                    }
                }
                yield false;
            }
        };
    }

    private static boolean hasRoleBilaterally(CallerRoles caller, String targetRole, RoleContains checker) {
        Set<String> single = Set.of(targetRole);
        if (!checker.contains(caller.effectiveLiveRoles(), single)) {
            return false;
        }
        if (caller.patToken()) {
            return caller.tokenRoles() != null && checker.contains(caller.tokenRoles(), single);
        }
        return true;
    }
}
