package cn.sky.ncm;

import cn.sky.ncm.account.AccountService;
import cn.sky.ncm.account.NcmAccount;
import cn.sky.ncm.device.NcmDevice;
import cn.sky.ncm.featured.NcmFeaturedPlaylist;
import cn.sky.ncm.security.SecretBox;
import cn.sky.ncm.setting.NcmClientConfig;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.SchemeManager;
import run.halo.app.infra.utils.JsonUtils;

/** 首次切换 GVK 时复制有效记录。保留旧记录供回退，之后以新分组为准。 */
@Component
@RequiredArgsConstructor
public class ExtensionGroupMigration {
    static final String CONFIG = "plugin-ncm-configmap";
    static final String COMPLETED = "ncm.5ee.net/extension-group-migrated";
    static final String OWNERSHIP_REPAIRED = "ncm.5ee.net/extension-group-migration-v2";
    private static final String OLD_GROUP = "ncm.halo.run";
    private static final Duration IO_TIMEOUT = Duration.ofSeconds(30);

    private final ReactiveExtensionClient client;
    private final SchemeManager schemes;
    private final SecretBox box;

    Mono<Void> migrate() {
        return settings().flatMap(config -> {
            // 回退运行后可能重新产生内联值或未核验绑定。每次启动检查，只有首次迁移能创建缺失记录。
            boolean initial = !marked(config, COMPLETED) && !marked(config, OWNERSHIP_REPAIRED);
            return (initial ? copyPublicRecords() : Mono.<Void>empty())
                .then(secureGroup(LegacyAccount.class, NcmAccount.class, initial, this::sealAccount,
                    this::accountCopy, this::repairAccount))
                .then(secureGroup(LegacyDevice.class, NcmDevice.class, initial, this::sealDevice, old -> {
                    var current = new NcmDevice();
                    current.setSpec(old.getSpec());
                    return Mono.just(current);
                }, this::sealDevice))
                .then(Mono.defer(this::markCompleted));
        });
    }

    private Mono<Void> copyPublicRecords() {
        return copy(LegacyPlaylist.class, NcmFeaturedPlaylist.class, old -> {
                var current = new NcmFeaturedPlaylist();
                current.setSpec(old.getSpec());
                current.setStatus(old.getStatus());
                return current;
            }).then(copy(LegacyPreferences.class, NcmClientConfig.class, old -> {
                var current = new NcmClientConfig();
                current.setSpec(old.getSpec());
                return current;
            }));
    }

    private <L extends Extension, T extends Extension> Mono<Void> copy(Class<L> legacy, Class<T> current,
                                                                       Function<L, T> convert) {
        return withScheme(legacy, () -> client.list(legacy, old -> old.getMetadata().getDeletionTimestamp() == null, null)
            .concatMap(old -> copyMissing(old, current, () -> Mono.just(convert.apply(old))).thenReturn(true))
            .timeout(IO_TIMEOUT).then());
    }

    private <L extends Extension, T extends Extension> Mono<Void> secureGroup(
        Class<L> legacy, Class<T> current, boolean initial, Function<L, Mono<L>> seal,
        Function<L, Mono<T>> convert, Function<T, Mono<T>> repair) {
        // 旧组保留可回退的密文。修复已复制实例时只处理仍存在的目标，避免恢复已删除记录。
        return withScheme(legacy, () -> Flux.defer(() -> client.list(legacy, old -> true, null))
            .concatMap(old -> seal.apply(old).flatMap(saved ->
                initial && saved.getMetadata().getDeletionTimestamp() == null
                    ? copyMissing(saved, current, () -> convert.apply(saved)) : Mono.empty()).thenReturn(true))
            .timeout(IO_TIMEOUT)
            .thenMany(Flux.defer(() -> client.list(current, row -> true, null)).concatMap(repair).timeout(IO_TIMEOUT))
            .then()
            .retryWhen(Retry.max(3).filter(OptimisticLockingFailureException.class::isInstance)));
    }

    private <T extends Extension> Mono<Void> copyMissing(Extension old, Class<T> current, Supplier<Mono<T>> convert) {
        var metadata = old.getMetadata();
        String name = metadata.getName();
        return client.fetch(current, name).switchIfEmpty(Mono.defer(convert).flatMap(copy -> {
            var fresh = new Metadata();
            fresh.setName(name);
            fresh.setLabels(metadata.getLabels());
            fresh.setAnnotations(metadata.getAnnotations());
            copy.setMetadata(fresh);
            return client.create(copy).onErrorResume(DataIntegrityViolationException.class, error ->
                client.fetch(current, name).switchIfEmpty(Mono.error(error)));
        })).then();
    }

    private <L extends Extension> Mono<Void> withScheme(Class<L> legacy, Supplier<Mono<Void>> work) {
        var registration = Mono.fromCallable(() -> {
            schemes.register(legacy);
            return schemes.get(legacy);
        }).subscribeOn(Schedulers.boundedElastic());
        return Mono.usingWhen(registration, scheme -> Mono.defer(work),
            scheme -> Mono.fromRunnable(() -> schemes.unregister(scheme)).subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<NcmAccount> accountCopy(LegacyAccount old) {
        var copy = new NcmAccount();
        if (old.getSpec() != null) copy.setSpec(JsonUtils.deepCopy(old.getSpec()));
        copy.setStatus(old.getStatus());
        if (copy.getSpec() == null || copy.getSpec().isRevoked()) return Mono.just(copy);
        return verifyOwner(copy, old.getMetadata().getName(), created -> Mono.just(originalBelongsTo(old, created)));
    }

    private Mono<NcmAccount> repairAccount(NcmAccount stored) {
        return sealAccount(stored).flatMap(current -> {
            var spec = current.getSpec();
            if (current.getMetadata().getDeletionTimestamp() != null || spec == null
                || spec.isRevoked() || Boolean.TRUE.equals(spec.getOwnerVerified())) return Mono.just(current);
            String name = current.getMetadata().getName();
            return verifyOwner(copyRow(current), name, created -> client.fetch(LegacyAccount.class, name)
                .filter(original -> sameBinding(current, original))
                .map(original -> originalBelongsTo(original, created))
                .switchIfEmpty(Mono.defer(() -> independentlyBound(current, created))))
                .flatMap(client::update);
        });
    }

    private Mono<NcmAccount> verifyOwner(NcmAccount account, String name, Function<Instant, Mono<Boolean>> proof) {
        var spec = account.getSpec();
        String owner = spec.getOwner();
        Mono<Instant> identity = Mono.empty();
        if (owner != null && !owner.isBlank() && (("site".equals(name) && !"__site__".equals(owner))
            || ("user-" + owner).equals(name))) {
            identity = client.fetch(User.class, owner)
                .filter(user -> user.getMetadata().getDeletionTimestamp() == null)
                .mapNotNull(user -> user.getMetadata().getCreationTimestamp())
                .filter(created -> (spec.getOwnerCreatedAt() == null || created.toString().equals(spec.getOwnerCreatedAt()))
                    && account.bindingTimeConsistentWith(created))
                .filterWhen(proof);
        }
        return identity.map(created -> {
            spec.setOwnerCreatedAt(created.toString());
            spec.setOwnerVerified(true);
            return account;
        }).switchIfEmpty(Mono.fromSupplier(() -> {
            spec.setRevoked(true);
            spec.setOwnerVerified(false);
            return account;
        }));
    }

    private static boolean originalBelongsTo(LegacyAccount original, Instant created) {
        var spec = original.getSpec();
        if (spec == null || spec.isRevoked() || original.getMetadata().getDeletionTimestamp() != null
            || !original.bindingTimeConsistentWith(created)) return false;
        if (spec.getOwnerCreatedAt() != null) return created.toString().equals(spec.getOwnerCreatedAt());
        Instant firstCreated = original.getMetadata().getCreationTimestamp();
        // 两个缺乏先后顺序的同一时间戳无法区分同名重建。
        return firstCreated != null && firstCreated.isAfter(created);
    }

    @SuppressWarnings("deprecation")
    private boolean sameBinding(NcmAccount current, LegacyAccount original) {
        var target = current.getSpec();
        var source = original.getSpec();
        if (source == null || !Objects.equals(target.getOwner(), source.getOwner())
            || !Objects.equals(current.getStatus(), original.getStatus())) return false;
        if (Objects.equals(source.getSecretName(), target.getSecretName())
            && (target.getSecretName() != null || sameInline(source.getCookie(), target.getCookie()))) return true;
        // 上版首次读取内联凭据会更换引用、补写 epoch 并原样保留绑定资料。
        return target.getOwnerCreatedAt() != null && source.getCookie() != null && target.getCookie() == null
            && hasVersionedSecret(current);
    }

    private static boolean hasVersionedSecret(NcmAccount account) {
        String reference = account.getSpec().getSecretName();
        return reference != null && reference.startsWith(NcmAccount.versionedSecretPrefix(account.getMetadata().getName()));
    }

    private Mono<Boolean> independentlyBound(NcmAccount account, Instant created) {
        var spec = account.getSpec();
        var status = account.getStatus();
        String name = account.getMetadata().getName();
        if (!created.toString().equals(spec.getOwnerCreatedAt()) || status == null || status.getBoundAt() == null
            || status.getUserId() == null || status.getUserId() <= 0
            || (!hasVersionedSecret(account) && !AccountService.secretNameOf(name).equals(spec.getSecretName()))) {
            return Mono.just(false);
        }
        // 上版只会新建个人记录来恢复站长绑定；在此之后正常重绑会写入新的核验时间。
        Instant firstCreated = account.getMetadata().getCreationTimestamp();
        if ("site".equals(name) || !hasVersionedSecret(account) || (firstCreated != null &&
            Instant.parse(status.getBoundAt()).truncatedTo(ChronoUnit.MILLIS).isAfter(firstCreated))) {
            return Mono.just(true);
        }
        return client.fetch(LegacyAccount.class, "site").filter(site -> possibleSiteRestore(account, site))
            .map(site -> originalBelongsTo(site, created))
            .switchIfEmpty(Mono.defer(() -> client.fetch(NcmAccount.class, "site")
                .filter(site -> possibleSiteRestore(account, site))
                .map(site -> Boolean.TRUE.equals(site.getSpec().getOwnerVerified())
                    && created.toString().equals(site.getSpec().getOwnerCreatedAt()))
                .defaultIfEmpty(true)));
    }

    private static boolean possibleSiteRestore(NcmAccount account, NcmAccount site) {
        var history = site.getStatus();
        return site.getSpec() != null && Objects.equals(account.getSpec().getOwner(), site.getSpec().getOwner())
            && history != null && history.getUserId() != null && history.getUserId().equals(account.getStatus().getUserId())
            && (history.getBoundAt() == null || history.getBoundAt().equals(account.getStatus().getBoundAt()));
    }

    private boolean sameInline(String left, String right) {
        if (Objects.equals(left, right)) return true;
        if (left == null || right == null) return false;
        return Objects.equals(box.decrypt(left), box.decrypt(right));
    }

    @SuppressWarnings("deprecation")
    private <T extends NcmAccount> Mono<T> sealAccount(T stored) {
        if (stored.getSpec() == null || !plaintext(stored.getSpec().getCookie())) return Mono.just(stored);
        T updated = copyRow(stored);
        updated.getSpec().setCookie(seal(stored.getSpec().getCookie()));
        return client.update(updated);
    }

    @SuppressWarnings("deprecation")
    private <T extends NcmDevice> Mono<T> sealDevice(T stored) {
        var spec = stored.getSpec();
        if (spec == null || !(plaintext(spec.getAnonymousToken()) || plaintext(spec.getXeapiSk())
            || plaintext(spec.getXeapiSessionKey()))) return Mono.just(stored);
        T updated = copyRow(stored);
        updated.getSpec().setAnonymousToken(seal(spec.getAnonymousToken()));
        updated.getSpec().setXeapiSk(seal(spec.getXeapiSk()));
        updated.getSpec().setXeapiSessionKey(seal(spec.getXeapiSessionKey()));
        return client.update(updated);
    }

    private static boolean plaintext(String value) {
        return value != null && !value.isEmpty() && !SecretBox.isEncrypted(value);
    }

    private static <T extends Extension> T copyRow(T row) {
        // MetadataOperator 由宿主的 Jackson 注解映射为 Metadata；插件的 Jackson 位于独立类加载器。
        return JsonUtils.deepCopy(row);
    }

    private String seal(String value) {
        if (!plaintext(value)) return value;
        box.requirePersistent();
        return box.encrypt(value);
    }

    private Mono<ConfigMap> settings() {
        return Mono.defer(() -> client.fetch(ConfigMap.class, CONFIG)).timeout(IO_TIMEOUT)
            .switchIfEmpty(Mono.error(new IllegalStateException("网抑云配置资源尚未初始化")));
    }

    private Mono<Void> markCompleted() {
        return settings().filter(config -> !marked(config, OWNERSHIP_REPAIRED)).flatMap(config -> {
            var annotations = new LinkedHashMap<>(Objects.requireNonNullElse(config.getMetadata().getAnnotations(), Map.of()));
            annotations.put(COMPLETED, "true");
            annotations.put(OWNERSHIP_REPAIRED, "true");
            var updated = copyRow(config);
            updated.getMetadata().setAnnotations(annotations);
            return client.update(updated).timeout(IO_TIMEOUT);
        }).retryWhen(Retry.backoff(3, Duration.ofMillis(50))
            .filter(OptimisticLockingFailureException.class::isInstance)).then();
    }

    private static boolean marked(ConfigMap config, String flag) {
        var annotations = config.getMetadata().getAnnotations();
        return annotations != null && "true".equals(annotations.get(flag));
    }

    @GVK(group = OLD_GROUP, version = "v1alpha1", kind = "NcmFeaturedPlaylist",
        plural = "ncmfeaturedplaylists", singular = "ncmfeaturedplaylist")
    public static final class LegacyPlaylist extends NcmFeaturedPlaylist {}

    @GVK(group = OLD_GROUP, version = "v1alpha1", kind = "NcmClientConfig",
        plural = "ncmclientconfigs", singular = "ncmclientconfig")
    public static final class LegacyPreferences extends NcmClientConfig {}

    @GVK(group = OLD_GROUP, version = "v1alpha1", kind = "NcmAccount",
        plural = "ncmaccounts", singular = "ncmaccount")
    public static final class LegacyAccount extends NcmAccount {}

    @GVK(group = OLD_GROUP, version = "v1alpha1", kind = "NcmDevice",
        plural = "ncmdevices", singular = "ncmdevice")
    public static final class LegacyDevice extends NcmDevice {}
}
