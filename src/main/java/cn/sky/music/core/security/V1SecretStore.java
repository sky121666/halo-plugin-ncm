package cn.sky.music.core.security;

import cn.sky.music.core.GenerationLabels;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/**
 * v1 代际隔离 Halo {@link Secret} 加密存储。
 * <p>
 * 仅读写同时携带 {@code plugin.halo.run/plugin-name=plugin-ncm} 与 {@code music.5ee.net/generation=v1} 的 Secret，
 * 绝不触碰旧 {@code v0.1.1} 对象；逐字段使用 {@link SecretBox} 认证加密并绑定字段名 AAD。
 */
@Component
public class V1SecretStore {

    public static final String SECRET_TYPE = "music.5ee.net/encrypted-v1";

    private final ReactiveExtensionClient client;
    private final SecretBox box;

    public V1SecretStore(ReactiveExtensionClient client, SecretBox box) {
        this.client = client;
        this.box = box;
    }

    public record SecretMeta(
        String secretName,
        String provider,
        String purpose,
        String scope,
        String opId,
        Instant hardDeadline,
        boolean ephemeral,
        String description
    ) {
    }

    public record DecryptedSecret(
        String name,
        String keyId,
        Map<String, String> fields,
        Map<String, String> labels,
        Map<String, String> annotations,
        Instant deletionTimestamp
    ) {
    }

    public String currentWriteKeyId() {
        return box.primaryKeyId();
    }

    /**
     * 创建新的不可变加密 Secret（Step 2：必须在 Pool CAS 登记候选名之后调用）。
     * 返回实际加密所使用的 {@code keyId}，供发布 CAS 校验是否被退钥拦截。
     */
    public Mono<String> createImmutable(SecretMeta meta, Map<String, String> plaintextFields) {
        Objects.requireNonNull(meta, "meta must not be null");
        if (!box.isPersistentAvailable()) {
            return Mono.error(new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE,
                "Persistent SecretBox key unavailable"));
        }
        String keyId = box.primaryKeyId();
        Secret secret = new Secret();
        Metadata md = new Metadata();
        md.setName(meta.secretName());
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME);
        labels.put(GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1);
        labels.put(GenerationLabels.LABEL_PROVIDER, meta.provider());
        labels.put(GenerationLabels.LABEL_PURPOSE, meta.purpose());
        if (meta.ephemeral()) {
            labels.put(GenerationLabels.LABEL_EPHEMERAL, "true");
        }
        md.setLabels(labels);

        Map<String, String> annotations = new LinkedHashMap<>();
        if (meta.opId() != null && !meta.opId().isEmpty()) {
            annotations.put(GenerationLabels.ANNOTATION_OP_ID, meta.opId());
        }
        if (meta.hardDeadline() != null) {
            annotations.put(GenerationLabels.ANNOTATION_HARD_DEADLINE, meta.hardDeadline().toString());
        }
        if (meta.description() != null && !meta.description().isEmpty()) {
            annotations.put(GenerationLabels.ANNOTATION_DESCRIPTION, meta.description());
        }
        md.setAnnotations(annotations);
        secret.setMetadata(md);
        secret.setType(SECRET_TYPE);

        Map<String, String> encrypted = new LinkedHashMap<>();
        for (var entry : plaintextFields.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            var aad = new SecretBox.Aad(meta.secretName(), entry.getKey(), meta.provider(), meta.purpose(), meta.scope());
            encrypted.put(entry.getKey(), box.encrypt(entry.getValue(), aad));
        }
        secret.setStringData(encrypted);
        return client.create(secret).thenReturn(keyId);
    }

    /** 读取并逐字段解密属于本代际的 Secret；不存在或不属于 v1 返回 empty。 */
    public Mono<DecryptedSecret> read(String secretName, String provider, String purpose, String scope) {
        return client.fetch(Secret.class, secretName)
            .filter(V1SecretStore::isOwnedV1)
            .map(s -> {
                Map<String, String> enc = s.getStringData() == null ? Map.of() : s.getStringData();
                Map<String, String> plain = new LinkedHashMap<>();
                String keyId = null;
                for (var entry : enc.entrySet()) {
                    String k = SecretBox.extractKeyId(entry.getValue());
                    if (keyId == null) keyId = k;
                    var aad = new SecretBox.Aad(secretName, entry.getKey(), provider, purpose, scope);
                    plain.put(entry.getKey(), box.decrypt(entry.getValue(), aad));
                }
                return new DecryptedSecret(
                    secretName,
                    keyId,
                    Map.copyOf(plain),
                    s.getMetadata().getLabels() == null ? Map.of() : Map.copyOf(s.getMetadata().getLabels()),
                    s.getMetadata().getAnnotations() == null ? Map.of() : Map.copyOf(s.getMetadata().getAnnotations()),
                    s.getMetadata().getDeletionTimestamp());
            });
    }

    /**
     * 更新可变的临时扫码进度 Secret（如 QQ 多副本 MQTT 轮询状态，不写入 Pool 避免写放大）。
     */
    public Mono<Void> upsertMutableSession(SecretMeta meta, Map<String, String> plaintextFields) {
        return client.fetch(Secret.class, meta.secretName())
            .flatMap(existing -> {
                if (!isOwnedV1(existing)) {
                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT,
                        "Secret belongs to another owner/generation: " + meta.secretName()));
                }
                Map<String, String> encrypted = new LinkedHashMap<>();
                for (var entry : plaintextFields.entrySet()) {
                    if (entry.getKey() == null || entry.getValue() == null) continue;
                    var aad = new SecretBox.Aad(meta.secretName(), entry.getKey(), meta.provider(), meta.purpose(), meta.scope());
                    encrypted.put(entry.getKey(), box.encrypt(entry.getValue(), aad));
                }
                existing.setStringData(encrypted);
                return client.update(existing);
            })
            .switchIfEmpty(Mono.defer(() -> createImmutable(meta, plaintextFields).then(Mono.empty())))
            .then();
    }

    /**
     * 适配 Halo 软删除语义的幂等删除：
     * <ul>
     *   <li>对象已不存在（{@code fetch} 为空）→ 返回 {@code true}（可安全从 {@code pendingSecretDeletes} 销账）；</li>
     *   <li>对象存在且 {@code deletionTimestamp == null} → 触发 {@code delete()} 并返回 {@code false}（等下次确认彻底消失后再销账）；</li>
     *   <li>对象存在且 {@code deletionTimestamp != null} → 已处于 finalizer 软删除中，不重复调用 {@code delete()}，返回 {@code false}。</li>
     * </ul>
     */
    public Mono<Boolean> deleteAndConfirmGone(String secretName) {
        return client.fetch(Secret.class, secretName)
            .flatMap(s -> {
                if (!isOwnedV1(s)) {
                    // 安全边界：绝不删除非 v1 插件对象，也视为本队列无权操作
                    return Mono.just(true);
                }
                if (s.getMetadata().getDeletionTimestamp() != null) {
                    return Mono.just(false);
                }
                return client.delete(s)
                    .then(client.fetch(Secret.class, secretName)
                        .map(ignored -> false)
                        .defaultIfEmpty(true));
            })
            .defaultIfEmpty(true);
    }

    /** 枚举指定音源下所有带 {@code generation=v1} 与 {@code ephemeral=true} 标签的 Secret（先枚举后读池）。 */
    public Flux<Secret> listEphemeralV1(String provider) {
        ListOptions opts = ListOptions.builder()
            .labelSelector()
                .eq(GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME)
                .eq(GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1)
                .eq(GenerationLabels.LABEL_PROVIDER, provider)
                .eq(GenerationLabels.LABEL_EPHEMERAL, "true")
            .end()
            .build();
        return client.listAll(Secret.class, opts, org.springframework.data.domain.Sort.unsorted())
            .filter(V1SecretStore::isOwnedV1);
    }

    /** 检查某批 Secret 中是否仍存在使用 {@code retiredKeyIds} 加密的字段（5 步轮换第 4 步核验）。 */
    public Mono<List<String>> findSecretsUsingKeyIds(String provider, Set<String> retiredKeyIds) {
        if (retiredKeyIds == null || retiredKeyIds.isEmpty()) {
            return Mono.just(List.of());
        }
        ListOptions opts = ListOptions.builder()
            .labelSelector()
                .eq(GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME)
                .eq(GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1)
                .eq(GenerationLabels.LABEL_PROVIDER, provider)
            .end()
            .build();
        return client.listAll(Secret.class, opts, org.springframework.data.domain.Sort.unsorted())
            .filter(V1SecretStore::isOwnedV1)
            .filter(s -> s.getStringData() != null && s.getStringData().values().stream()
                .anyMatch(v -> v != null && v.startsWith(SecretBox.PREFIX)
                    && retiredKeyIds.contains(SecretBox.extractKeyId(v))))
            .map(s -> s.getMetadata().getName())
            .collectList();
    }

    public static boolean isOwnedV1(Secret s) {
        return s != null && s.getMetadata() != null && GenerationLabels.isOwnedV1(s.getMetadata().getLabels());
    }
}
