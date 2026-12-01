package cn.sky.ncm.account;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 绑定的网易云账号。
 * <ul>
 *   <li>name = "site"：旧版后台绑定记录，留存供回退</li>
 *   <li>name = "user-{用户名}"：Halo 注册用户自己的账号（个人中心绑定）</li>
 * </ul>
 * 网易云 Cookie 存在带版本的 Halo Secret 里，绑定记录保存引用。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "ncm.5ee.net", version = "v1alpha1", kind = "NcmAccount",
    plural = "ncmaccounts", singular = "ncmaccount")
public class NcmAccount extends AbstractExtension {

    private Spec spec;

    private Status status;

    public static String versionedSecretPrefix(String name) {
        return "ncm-binding-" + UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)) + "-";
    }

    /** 绑定时间可以缺失，但已记录的时间不能早于当前 Halo 账号。 */
    public boolean bindingTimeConsistentWith(Instant createdAt) {
        if (status == null || status.getBoundAt() == null) return true;
        try {
            return !Instant.parse(status.getBoundAt()).isBefore(createdAt);
        } catch (DateTimeParseException invalidTime) {
            return false;
        }
    }

    @Data
    public static class Spec {
        /** Halo 登录名（旧版站长记录可能为 "__site__"）。 */
        private String owner;

        private String ownerCreatedAt;

        /** true 表示已核验，false 表示归属不明须重绑，null 表示旧版本尚未核验。 */
        private Boolean ownerVerified;

        private boolean revoked;

        /** 保存 Cookie 的 Halo Secret 名称。 */
        private String secretName;

        /**
         * 旧版本直接保存在这里的 Cookie（明文或 enc:v1 加密）。
         * 只用于升级迁移：第一次读取时会转存到 Secret 并清空。
         *
         * @deprecated 改用 {@link #secretName}
         */
        @Deprecated
        @ToString.Exclude
        private String cookie;
    }

    @Data
    public static class Status {
        private Long userId;
        private String nickname;
        private String avatarUrl;
        private Integer vipType;
        private String boundAt;
    }
}
