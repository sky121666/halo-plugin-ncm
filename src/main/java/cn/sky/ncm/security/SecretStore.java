package cn.sky.ncm.security;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import run.halo.app.infra.utils.JsonUtils;

/**
 * 把凭据存进 Halo Secret（按 Halo 插件安全规范，凭据不放在自定义模型的 spec 里）。
 * <p>
 * Halo 的 Secret 在数据库里只是 JSON，并不加密，所以写入前仍用 {@link SecretBox} 加密每个值：
 * 单独泄露数据库备份时看不到明文，Secret 也只有超级管理员能通过 Halo 的接口读取。
 * <p>
 * 只读写带有本插件标签的 Secret；同名但不属于本插件的 Secret 一律不读、不覆盖。
 */
@Component
public class SecretStore {

    public static final String LABEL_PLUGIN = "plugin.halo.run/plugin-name";
    public static final String PLUGIN_NAME = "plugin-ncm";
    public static final String LABEL_PURPOSE = "ncm.halo.run/purpose";
    /** Halo Console 密钥列表里显示的备注。 */
    public static final String ANNOTATION_DESCRIPTION = "secret.halo.run/description";
    private static final String EXPIRED_REVISION = "ncm.halo.run/expired-credential-revision";

    private final ReactiveExtensionClient client;
    private final SecretBox box;

    public SecretStore(ReactiveExtensionClient client, SecretBox box) {
        this.client = client;
        this.box = box;
    }

    public static boolean owned(Secret s) {
        var labels = s.getMetadata() == null ? null : s.getMetadata().getLabels();
        return labels != null && PLUGIN_NAME.equals(labels.get(LABEL_PLUGIN));
    }

    /** ConfigMap 是否由本插件创建（带本插件标签）。 */
    public static boolean ownedConfigMap(ConfigMap c) {
        var labels = c.getMetadata() == null ? null : c.getMetadata().getLabels();
        return labels != null && PLUGIN_NAME.equals(labels.get(LABEL_PLUGIN));
    }

    /**
     * 读取并解密。Secret 不存在或不属于本插件时为空。
     *
     * @return 发出 {@link SecretBox.SecretException} 表示密钥不对（加密密钥已更换）
     */
    public Mono<Map<String, String>> read(String name, String purpose) {
        return encryptedValues(name, purpose).map(raw -> {
            Map<String, String> out = new LinkedHashMap<>();
            raw.forEach((k, v) -> {
                if (v != null && !v.isEmpty()) {
                    out.put(k, decrypt(v));
                }
            });
            return out;
        });
    }

    /** 解密值与版本来自同一次读取。随机 IV 使同一凭据重新保存时也得到新版本。 */
    public Mono<VersionedValue> readVersionedValue(String name, String purpose, String key) {
        return ownedSecret(name, purpose).mapNotNull(secret -> {
            String value = rawValues(secret).get(key);
            if (value == null || value.isEmpty()) return null;
            String revision = revision(value);
            var annotations = secret.getMetadata().getAnnotations();
            return new VersionedValue(decrypt(value), revision,
                annotations != null && revision.equals(annotations.get(EXPIRED_REVISION)));
        });
    }

    /** 只标记请求实际使用的凭据版本，不改绑定记录或覆盖换绑后的凭据。 */
    public Mono<Void> expireVersion(String name, String purpose, String key, String expectedRevision) {
        return Mono.defer(() -> ownedSecret(name, purpose).flatMap(secret -> {
            String value = rawValues(secret).get(key);
            if (value == null || !expectedRevision.equals(revision(value))) return Mono.empty();
            var annotations = new HashMap<>(Objects.requireNonNullElse(secret.getMetadata().getAnnotations(), Map.of()));
            if (expectedRevision.equals(annotations.put(EXPIRED_REVISION, expectedRevision))) return Mono.empty();
            box.requirePersistent();
            var updated = JsonUtils.deepCopy(secret);
            updated.getMetadata().setAnnotations(annotations);
            return client.update(updated);
        })).retryWhen(Retry.max(2).filter(OptimisticLockingFailureException.class::isInstance)).then();
    }

    private static String revision(String encryptedValue) {
        return HexFormat.of().formatHex(SecretBox.sha256(encryptedValue));
    }

    public record VersionedValue(String value, String revision, boolean expired) {
        public VersionedValue(String value, String revision) {
            this(value, revision, false);
        }

        @Override
        public String toString() {
            return "VersionedValue[redacted]";
        }
    }

    private String decrypt(String value) {
        if (!SecretBox.isEncrypted(value)) {
            throw new SecretBox.SecretException("Secret 需要使用插件的加密格式", null);
        }
        return box.decrypt(value);
    }

    private static boolean ownedFor(Secret secret, String purpose) {
        return owned(secret) && purpose.equals(secret.getMetadata().getLabels().get(LABEL_PURPOSE));
    }

    private Mono<Map<String, String>> encryptedValues(String name, String purpose) {
        return ownedSecret(name, purpose).map(SecretStore::rawValues);
    }

    private Mono<Secret> ownedSecret(String name, String purpose) {
        return client.fetch(Secret.class, name).filter(secret -> ownedFor(secret, purpose));
    }

    private static Map<String, String> rawValues(Secret secret) {
        Map<String, String> raw = new LinkedHashMap<>();
        if (secret.getData() != null) {
            secret.getData().forEach((k, v) -> raw.put(k, v == null ? null : new String(v, UTF_8)));
        }
        if (secret.getStringData() != null) {
            raw.putAll(secret.getStringData());
        }
        return raw;
    }

    /** 整体覆盖写入（空值会被丢弃）。不存在时创建。 */
    public Mono<Void> write(String name, String purpose, String description, Map<String, String> values) {
        return Mono.defer(() -> {
            box.requirePersistent();
            return writeEncrypted(name, purpose, description, values);
        });
    }

    private Mono<Void> writeEncrypted(String name, String purpose, String description, Map<String, String> values) {
        Map<String, String> enc = new LinkedHashMap<>();
        values.forEach((k, v) -> {
            if (v != null && !v.isEmpty()) {
                enc.put(k, box.encrypt(v));
            }
        });
        return Mono.defer(() -> client.fetch(Secret.class, name)
                .flatMap(existing -> {
                    if (!ownedFor(existing, purpose)) {
                        return Mono.error(new IllegalStateException(
                            "Secret " + name + " 已由其他资源使用，网抑云无法覆盖"));
                    }
                    var updated = JsonUtils.deepCopy(existing);
                    updated.setType(Secret.SECRET_TYPE_OPAQUE);
                    updated.setData(null);
                    updated.setStringData(enc);
                    updated.getMetadata().setAnnotations(withDescription(existing.getMetadata().getAnnotations(),
                        description));
                    return client.update(updated);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    var s = new Secret();
                    var m = new Metadata();
                    m.setName(name);
                    m.setLabels(new HashMap<>(Map.of(LABEL_PLUGIN, PLUGIN_NAME, LABEL_PURPOSE, purpose)));
                    m.setAnnotations(withDescription(null, description));
                    s.setMetadata(m);
                    s.setType(Secret.SECRET_TYPE_OPAQUE);
                    s.setStringData(enc);
                    return client.create(s);
                })))
            // 并发保存时可能遇到版本冲突，重新读取后再试
            .retryWhen(Retry.max(2).filter(e -> !(e instanceof IllegalStateException)))
            .then();
    }

    public Mono<Void> delete(String name, String purpose) {
        return client.fetch(Secret.class, name)
            .filter(secret -> ownedFor(secret, purpose))
            .flatMap(secret -> {
                box.requirePersistent();
                return client.delete(secret);
            })
            .then();
    }

    static Map<String, String> withDescription(Map<String, String> annotations, String description) {
        Map<String, String> a = annotations == null ? new HashMap<>() : new HashMap<>(annotations);
        a.put(ANNOTATION_DESCRIPTION, description);
        return a;
    }
}
