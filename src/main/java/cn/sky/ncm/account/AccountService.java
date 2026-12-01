package cn.sky.ncm.account;

import cn.sky.ncm.client.NcmResponse;
import cn.sky.ncm.client.RequestOptions;
import cn.sky.ncm.security.SecretBox;
import cn.sky.ncm.security.SecretStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.MetadataOperator;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import run.halo.app.extension.index.query.Queries;

/** Halo 用户、网易云资料与版本化 Secret 之间的绑定。 */
@Slf4j
@Component
public class AccountService {

    public static final String REBIND_MESSAGE = "网易云登录已失效，请在「个人中心 → 网抑云」重新绑定";
    static final String COOKIE_KEY = "cookie";
    static final String PURPOSE = "account";
    private static final String LEGACY_SITE = "site";
    private static final Duration PROFILE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration LEGACY_PROFILE_TIMEOUT = Duration.ofSeconds(18);
    private static final Duration EXPIRY_STORE_TIMEOUT = Duration.ofSeconds(2);
    private static final int MAX_EXPIRED_SESSIONS = 5_000;

    private final ReactiveExtensionClient client;
    private final SecretBox box;
    private final SecretStore secrets;
    private final LinkedHashSet<SessionRevision> expiredSessions = new LinkedHashSet<>();

    public AccountService(ReactiveExtensionClient client, SecretBox box, SecretStore secrets) {
        this.client = client;
        this.box = box;
        this.secrets = secrets;
    }

    public record Owner(String username, Instant createdAt) {
    }

    public record BindingChange(String name, Owner owner, Optional<NcmAccount> previous) {
        @Override
        public String toString() {
            return "BindingChange[" + name + "]";
        }
    }

    public record Credentials(Map<String, String> cookie, String revision, boolean expired) {
        public Credentials(Map<String, String> cookie, String revision) {
            this(cookie, revision, false);
        }

        @Override
        public String toString() {
            return "Credentials[redacted]";
        }
    }

    public record Binding(NcmAccount account, Optional<Credentials> credentials, boolean readable,
                          boolean sessionExpired) {
        public Binding(NcmAccount account, Optional<Credentials> credentials) {
            this(account, credentials, credentials.isPresent(), false);
        }
    }

    private record SessionRevision(String username, String revision) {
    }

    public static String userAccountName(String username) {
        return "user-" + username;
    }

    /** 兼容仍引用固定名 Secret 的现有绑定。 */
    public static String secretNameOf(String accountName) {
        return "ncm-account-" + accountName;
    }

    private Mono<NcmAccount> find(String name) {
        return client.fetch(NcmAccount.class, name);
    }

    private Mono<Owner> owner(String username) {
        return client.fetch(User.class, username)
            .filter(user -> user.getSpec() == null || !Boolean.TRUE.equals(user.getSpec().getDisabled()))
            .map(User::getMetadata)
            .filter(metadata -> metadata.getDeletionTimestamp() == null && metadata.getCreationTimestamp() != null)
            .map(metadata -> new Owner(username, metadata.getCreationTimestamp()));
    }

    public Mono<Owner> requireOwner(String username) {
        return owner(username).switchIfEmpty(Mono.error(
            new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请重新登录 Halo")));
    }

    public Mono<Binding> binding(String username) {
        return owner(username).flatMap(owner -> owned(userAccountName(username), owner)
            .flatMap(account -> snapshot(account, owner))
            .flatMap(binding -> owned(userAccountName(username), owner)
                .filter(latest -> sameRecord(binding.account(), latest))
                .flatMap(latest -> owner(username).filter(owner::equals))
                .map(ignored -> binding)));
    }

    private static boolean sameRecord(NcmAccount expected, NcmAccount current) {
        return Objects.equals(expected.getMetadata().getCreationTimestamp(), current.getMetadata().getCreationTimestamp())
            && Objects.equals(expected.getMetadata().getVersion(), current.getMetadata().getVersion())
            && Objects.equals(expected.getSpec().getSecretName(), current.getSpec().getSecretName());
    }

    /** 只记录发起请求时所用的凭据版本，替换或撤销绑定后，旧版本的结果不影响当前绑定。 */
    public Mono<Void> markSessionExpired(String username, String revision) {
        if (revision == null) {
            return Mono.empty();
        }
        return Mono.defer(() -> {
            synchronized (expiredSessions) {
                if (expiredSessions.add(new SessionRevision(username, revision))
                    && expiredSessions.size() > MAX_EXPIRED_SESSIONS) {
                    expiredSessions.removeFirst();
                }
            }
            return owner(username).flatMap(owner -> owned(userAccountName(username), owner))
                .flatMap(account -> Mono.justOrEmpty(secretReference(account)))
                .flatMap(name -> secrets.expireVersion(name, PURPOSE, COOKIE_KEY, revision));
        }).timeout(EXPIRY_STORE_TIMEOUT)
            .onErrorResume(error -> {
                log.warn("[ncm] 保存账号过期状态失败（{}）", error.getClass().getSimpleName());
                return Mono.empty();
            }).cache();
    }

    public boolean sessionExpired(String username, String revision) {
        synchronized (expiredSessions) {
            return revision != null && expiredSessions.contains(new SessionRevision(username, revision));
        }
    }

    /** 业务 301 表示需要登录。没有业务码的 HTTP 跳转和传输错误不能用于判断会话。 */
    public static boolean isExpiredResponse(NcmResponse response) {
        return response != null && response.sessionExpired();
    }

    /** 升级时只为原绑定人迁移有效会话，所有点播继续读取个人绑定。 */
    public Mono<NcmAccount> restoreLegacyOwnerBinding(Function<RequestOptions, Mono<NcmResponse>> verify) {
        return Mono.defer(() -> find(LEGACY_SITE))
            .filter(legacy -> legacy.getSpec() != null && legacy.getMetadata().getDeletionTimestamp() == null)
            .flatMap(legacy -> {
                if (legacy.getSpec().isRevoked()) {
                    if (Boolean.FALSE.equals(legacy.getSpec().getOwnerVerified())) return Mono.empty();
                    return retireLegacy(legacy).then(Mono.empty());
                }
                if (!active(legacy)) {
                    return Mono.empty();
                }
                return owner(legacy.getSpec().getOwner())
                    .filter(owner -> belongsTo(legacy, owner))
                    .flatMap(owner -> find(userAccountName(owner.username())).hasElement()
                        .flatMap(exists -> exists
                            ? retireLegacy(legacy).then(Mono.empty())
                            : restoreToOwner(legacy, owner, verify)
                                .flatMap(saved -> retireLegacy(legacy).thenReturn(saved))));
            });
    }

    /** 先持久化退役并清空内联凭据，再清理旧站长名下的 Secret。 */
    @SuppressWarnings("deprecation")
    private Mono<Void> retireLegacy(NcmAccount legacy) {
        return Mono.defer(() -> {
            var previous = legacy.getSpec();
            if (previous.isRevoked() && previous.getSecretName() == null && previous.getCookie() == null) {
                return Mono.empty();
            }
            var retired = new NcmAccount();
            retired.setMetadata(copyMetadata(LEGACY_SITE, legacy.getMetadata()));
            retired.setStatus(legacy.getStatus());
            var spec = new NcmAccount.Spec();
            spec.setOwner(previous.getOwner());
            spec.setOwnerCreatedAt(previous.getOwnerCreatedAt());
            spec.setRevoked(true);
            retired.setSpec(spec);
            return client.update(retired).then();
        }).then(Mono.defer(this::cleanupRetiredSiteSecrets))
            .onErrorResume(error -> {
                log.warn("[ncm] 旧站长绑定清理未完成，后续启动时重试（{}）", error.getClass().getSimpleName());
                return Mono.empty();
            });
    }

    private Mono<Void> cleanupRetiredSiteSecrets() {
        // revoked 记录本身就是持久标记。按站长绑定的命名空间查找，也能补删旧版丢失引用的 Secret。
        String prefix = NcmAccount.versionedSecretPrefix(LEGACY_SITE);
        var options = ListOptions.builder().labelSelector()
            .eq(SecretStore.LABEL_PLUGIN, SecretStore.PLUGIN_NAME)
            .eq(SecretStore.LABEL_PURPOSE, PURPOSE).end()
            .fieldQuery(Queries.startsWith("metadata.name", prefix)).build();
        return Flux.concat(Mono.just(secretNameOf(LEGACY_SITE)),
                client.listAllNames(Secret.class, options, Sort.unsorted()).filter(name -> name.startsWith(prefix)))
            .concatMap(name -> secrets.delete(name, PURPOSE))
            .then();
    }

    private Mono<NcmAccount> restoreToOwner(NcmAccount legacy, Owner owner,
                                            Function<RequestOptions, Mono<NcmResponse>> verify) {
        var original = legacy.getStatus();
        if (original == null || original.getUserId() == null || original.getUserId() <= 0) {
            return Mono.empty();
        }
        String name = userAccountName(owner.username());
        // 即使个人绑定已撤销或暂时不可读，也不回填旧会话。
        return find(name).hasElement().filter(exists -> !exists)
            .flatMap(ignored -> readLegacyCookie(legacy))
            .flatMap(credential -> verifySession(credential.value(), verify, LEGACY_PROFILE_TIMEOUT).flatMap(profile -> {
                if (!original.getUserId().equals(profile.getUserId())) {
                    return Mono.error(invalidSession());
                }
                if (original.getBoundAt() != null) {
                    profile.setBoundAt(original.getBoundAt());
                }
                // 并发新增或撤销由创建冲突保护。停用插件时让已开始的保存收尾。
                var stillCurrent = Mono.defer(() -> owned(LEGACY_SITE, owner)
                    .filter(current -> sameRecord(legacy, current)).flatMap(this::readLegacyCookie)
                    .filter(credential::equals).switchIfEmpty(Mono.error(conflict())).then());
                return saveSnapshot(new BindingChange(name, owner, Optional.empty()), credential.value(), profile,
                    stillCurrent).cache();
            }));
    }

    private Mono<NcmAccount> owned(String name, Owner owner) {
        return find(name).filter(account -> belongsTo(account, owner));
    }

    private static boolean active(NcmAccount account) {
        return account.getMetadata().getDeletionTimestamp() == null && account.getSpec() != null
            && !account.getSpec().isRevoked() && account.getSpec().getOwner() != null;
    }

    static boolean belongsTo(NcmAccount account, Owner owner) {
        if (!active(account) || !owner.username().equals(account.getSpec().getOwner())) {
            return false;
        }
        // 新 GVK 的资源创建时间可能只是复制时间。缺少原始归属的记录等待迁移核验或重新绑定。
        return Boolean.TRUE.equals(account.getSpec().getOwnerVerified())
            && owner.createdAt().toString().equals(account.getSpec().getOwnerCreatedAt())
            && account.bindingTimeConsistentWith(owner.createdAt());
    }

    private Mono<Binding> snapshot(NcmAccount account, Owner owner) {
        return readCookieSecret(account).flatMap(value -> {
            var credentials = new Credentials(Map.copyOf(parseCookie(value.value())), value.revision(), value.expired());
            var expired = new Binding(account, Optional.empty(), true, true);
            if (credentials.expired()) return Mono.just(expired);
            if (!hasSession(credentials.cookie())) return Mono.just(new Binding(account, Optional.empty()));
            if (sessionExpired(owner.username(), credentials.revision())) {
                // 上次保存过期状态失败时，用当前版本重试。
                return markSessionExpired(owner.username(), credentials.revision()).thenReturn(expired);
            }
            return Mono.just(new Binding(account, Optional.of(credentials)));
        }).switchIfEmpty(Mono.defer(() -> legacyInline(account)
                .filter(cookie -> hasSession(parseCookie(cookie)))
                .flatMap(cookie -> saveSnapshot(new BindingChange(account.getMetadata().getName(), owner,
                    Optional.of(account)), cookie, account.getStatus()))
                .flatMap(saved -> snapshot(saved, owner))))
            .onErrorResume(SecretBox.SecretException.class, error -> {
                log.warn("[ncm] 账号凭据无法解密，需要重新绑定");
                return Mono.empty();
            })
            .defaultIfEmpty(new Binding(account, Optional.empty()));
    }

    public static ObjectNode bindingView(Binding binding) {
        return view(binding.account()).put("readable", binding.readable())
            .put("sessionExpired", binding.sessionExpired());
    }

    @SuppressWarnings("deprecation")
    private static String inlineOnly(NcmAccount account) {
        return account.getSpec().getSecretName() == null ? account.getSpec().getCookie() : null;
    }

    private Mono<String> legacyInline(NcmAccount account) {
        return Mono.justOrEmpty(inlineOnly(account)).flatMap(value ->
            client.fetch(Secret.class, secretNameOf(account.getMetadata().getName())).hasElement()
                .filter(exists -> !exists).map(ignored -> box.decrypt(value)));
    }

    private Mono<SecretStore.VersionedValue> readCookieSecret(NcmAccount account) {
        return Mono.justOrEmpty(secretReference(account))
            .flatMap(name -> secrets.readVersionedValue(name, PURPOSE, COOKIE_KEY));
    }

    private Mono<SecretStore.VersionedValue> readLegacyCookie(NcmAccount account) {
        return readCookieSecret(account).switchIfEmpty(Mono.defer(() -> legacyInline(account)
                .map(inline -> new SecretStore.VersionedValue(inline, null))))
            .filter(value -> !value.expired());
    }

    private static String secretReference(NcmAccount account) {
        if (!active(account)) return null;
        return scopedReference(account);
    }

    private static String cleanupReference(NcmAccount account) {
        var spec = account.getSpec();
        if (spec != null && spec.isRevoked() && Boolean.TRUE.equals(spec.getOwnerVerified())
            && spec.getSecretName() != null) return scopedReference(account);
        return secretReference(account);
    }

    private static String scopedReference(NcmAccount account) {
        String name = account.getMetadata().getName();
        String reference = account.getSpec().getSecretName();
        if (reference == null || reference.equals(secretNameOf(name))) return secretNameOf(name);
        return reference.startsWith(NcmAccount.versionedSecretPrefix(name)) ? reference : null;
    }

    public Mono<BindingChange> begin(String name, Owner owner) {
        if (!userAccountName(owner.username()).equals(name)) {
            return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "账号归属无效"));
        }
        return find(name).map(Optional::of).defaultIfEmpty(Optional.empty())
            .map(previous -> new BindingChange(name, owner, previous));
    }

    public Mono<NcmAccount> save(BindingChange change, List<String> setCookies,
                                 Function<RequestOptions, Mono<NcmResponse>> verify) {
        return Mono.defer(() -> {
            String cookie = setCookiesToHeader(setCookies);
            return verifySession(cookie, verify, PROFILE_TIMEOUT)
                .flatMap(profile -> saveSnapshot(change, cookie, profile));
        });
    }

    private static Mono<NcmAccount.Status> verifySession(String cookie,
                                                         Function<RequestOptions, Mono<NcmResponse>> verify,
                                                         Duration timeout) {
        return Mono.defer(() -> {
            var values = parseCookie(cookie);
            if (!hasSession(values)) {
                return Mono.error(invalidSession());
            }
            return verify.apply(new RequestOptions("", Map.copyOf(values), null, null, false))
                .timeout(timeout)
                .flatMap(response -> response.status() == HttpStatus.GATEWAY_TIMEOUT.value()
                    ? Mono.error(new TimeoutException("网易云账号核验超时"))
                    : Mono.just(verifiedProfile(response)));
        });
    }

    private Mono<NcmAccount> saveSnapshot(BindingChange change, String cookie, NcmAccount.Status status) {
        return saveSnapshot(change, cookie, status, Mono.empty());
    }

    private Mono<NcmAccount> saveSnapshot(BindingChange change, String cookie, NcmAccount.Status status,
                                          Mono<Void> beforePublish) {
        if (!box.persistent()) {
            return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "账号密钥尚未持久化，暂时无法保存绑定"));
        }
        String secretName = NcmAccount.versionedSecretPrefix(change.name()) + UUID.randomUUID();
        return requireCurrent(change.owner())
            .then(secrets.write(secretName, PURPOSE, "网易云账号会话", Map.of(COOKIE_KEY, cookie)))
            .then(Mono.defer(() -> beforePublish.then(Mono.defer(() -> requireCurrent(change.owner())))
                .then(publish(change, secretName, status))))
            .onErrorResume(error -> find(change.name())
                .filter(current -> secretName.equals(secretReference(current)))
                .switchIfEmpty(cleanup(secretName).then(Mono.error(error))))
            .flatMap(saved -> cleanupPrevious(change).thenReturn(saved));
    }

    /** 留下撤销版本，使已经生成的二维码或正在登录的旧请求无法恢复绑定。 */
    public Mono<Void> revoke(String name, String username) {
        return requireOwner(username).flatMap(owner -> begin(name, owner))
            .flatMap(change -> requireCurrent(change.owner())
                .then(publish(change, null, null))
                .then(cleanupPrevious(change)));
    }

    private Mono<Void> requireCurrent(Owner expected) {
        return requireOwner(expected.username()).filter(expected::equals)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "账号身份已变化，请重新登录 Halo")))
            .then();
    }

    private Mono<NcmAccount> publish(BindingChange change, String secretName, NcmAccount.Status status) {
        return Mono.defer(() -> {
            var account = new NcmAccount();
            account.setMetadata(copyMetadata(change.name(),
                change.previous().map(NcmAccount::getMetadata).orElse(null)));
            var spec = new NcmAccount.Spec();
            spec.setOwner(change.owner().username());
            spec.setOwnerCreatedAt(change.owner().createdAt().toString());
            spec.setOwnerVerified(true);
            // 临时密钥也允许解绑，保留待清理的引用供恢复持久密钥后再次解绑或重绑时回收。
            spec.setSecretName(secretName == null && !box.persistent()
                ? change.previous().map(AccountService::cleanupReference).orElse(null) : secretName);
            spec.setRevoked(secretName == null);
            account.setSpec(spec);
            account.setStatus(status);
            if (change.previous().isPresent()) {
                return client.update(account);
            }
            return client.create(account).onErrorResume(error -> find(change.name())
                .flatMap(existing -> Mono.<NcmAccount>error(conflict()))
                .switchIfEmpty(Mono.error(error)));
        }).onErrorMap(OptimisticLockingFailureException.class, error -> conflict());
    }

    private static Metadata copyMetadata(String name, MetadataOperator previous) {
        var metadata = new Metadata();
        metadata.setName(name);
        if (previous != null) {
            metadata.setVersion(previous.getVersion());
            metadata.setCreationTimestamp(previous.getCreationTimestamp());
            metadata.setDeletionTimestamp(previous.getDeletionTimestamp());
            metadata.setGenerateName(previous.getGenerateName());
            metadata.setLabels(previous.getLabels());
            metadata.setAnnotations(previous.getAnnotations());
            metadata.setFinalizers(previous.getFinalizers());
        }
        return metadata;
    }

    private Mono<Void> cleanupPrevious(BindingChange change) {
        return cleanup(change.previous().map(AccountService::cleanupReference).orElse(null));
    }

    private Mono<Void> cleanup(String secretName) {
        return Mono.justOrEmpty(secretName).flatMap(name -> secrets.delete(name, PURPOSE))
            .onErrorResume(error -> {
                log.warn("[ncm] 旧账号凭据清理失败");
                return Mono.empty();
            });
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "绑定已变化，请重新开始绑定");
    }

    private static ResponseStatusException invalidSession() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "网易云未能确认该账号，请重新授权");
    }

    private static boolean hasSession(Map<String, String> cookie) {
        return !cookie.getOrDefault("MUSIC_U", "").isBlank();
    }

    private static NcmAccount.Status verifiedProfile(NcmResponse response) {
        JsonNode body = response.body().path("data");
        JsonNode profile = body.path("profile");
        JsonNode account = body.path("account");
        long uid = profile.path("userId").asLong(account.path("id").asLong());
        if (!response.ok() || uid <= 0) {
            throw invalidSession();
        }
        var status = new NcmAccount.Status();
        status.setUserId(uid);
        status.setNickname(profile.path("nickname").asText(null));
        status.setAvatarUrl(profile.path("avatarUrl").asText(null));
        status.setVipType(profile.path("vipType").asInt(account.path("vipType").asInt(0)));
        status.setBoundAt(Instant.now().toString());
        return status;
    }

    public static ObjectNode view(NcmAccount a) {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("bound", a != null);
        if (a != null && a.getStatus() != null) {
            var s = a.getStatus();
            n.put("userId", s.getUserId());
            n.put("nickname", s.getNickname());
            n.put("avatarUrl", s.getAvatarUrl());
            n.put("vipType", s.getVipType());
            n.put("boundAt", s.getBoundAt());
        }
        return n;
    }

    public static Map<String, String> parseCookie(String cookie) {
        Map<String, String> map = new LinkedHashMap<>();
        if (cookie == null) {
            return map;
        }
        for (String part : cookie.split(";")) {
            int i = part.indexOf('=');
            if (i > 0) {
                map.put(part.substring(0, i).trim(), part.substring(i + 1).trim());
            }
        }
        return map;
    }

    /** Set-Cookie 列表 → "a=1; b=2"，只保留 name=value，丢掉 Path/Expires 等属性和空值。 */
    static String setCookiesToHeader(List<String> setCookies) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String c : setCookies) {
            String first = c.split(";", 2)[0];
            int i = first.indexOf('=');
            if (i > 0) {
                String v = first.substring(i + 1).trim();
                if (!v.isEmpty()) {
                    map.put(first.substring(0, i).trim(), v);
                }
            }
        }
        var joiner = new StringJoiner("; ");
        map.forEach((k, v) -> joiner.add(k + "=" + v));
        return joiner.toString();
    }
}
