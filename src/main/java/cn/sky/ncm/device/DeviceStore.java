package cn.sky.ncm.device;

import cn.sky.ncm.client.DeviceState;
import cn.sky.ncm.security.SecretBox;
import cn.sky.ncm.security.SecretStore;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/**
 * 把 DeviceState 存进 Halo：非敏感字段放 NcmDevice/default，
 * 游客 token、xeapi sk、xeapi 会话密钥放 Halo Secret「ncm-device-default」（值再经 SecretBox 加密）。
 * 变更后 2 秒内合并保存一次。旧版本存在 NcmDevice 里的敏感字段会在启动时自动迁移到 Secret。
 */
@Slf4j
@Component
public class DeviceStore {

    public static final String NAME = "default";
    public static final String SECRET_NAME = "ncm-device-default";
    static final String PURPOSE = "device";
    static final String DESCRIPTION = "网抑云管理的游客身份和 xeapi 会话密钥（已加密）";
    static final String K_ANONYMOUS = "anonymousToken";
    static final String K_XEAPI_SK = "xeapiSk";
    static final String K_XEAPI_SESSION = "xeapiSessionKey";
    static final Duration DEBOUNCE = Duration.ofSeconds(2);
    static final Duration RESTORE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration CACHE_FOREVER = Duration.ofMillis(Long.MAX_VALUE);

    private final ReactiveExtensionClient client;
    private final DeviceState state;
    private final SecretBox box;
    private final SecretStore secrets;
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final Mono<Void> loaded;
    private volatile boolean restored;
    private Mono<Void> saveTail = Mono.empty();
    private volatile String lastSaved;
    private volatile String lastError = "";

    public DeviceStore(ReactiveExtensionClient client, DeviceState state, SecretBox box, SecretStore secrets) {
        this.client = client;
        this.state = state;
        this.box = box;
        this.secrets = secrets;
        this.loaded = Mono.defer(this::doLoad)
            .cache(ignored -> CACHE_FOREVER, error -> Duration.ZERO, () -> CACHE_FOREVER);
        state.onChange(this::scheduleSave);
    }

    /** 并发调用共享同一次读取，只缓存成功的恢复结果。 */
    public Mono<Void> load() {
        return loaded;
    }

    private Mono<Void> doLoad() {
        lastError = "";
        return client.fetch(NcmDevice.class, NAME)
            .flatMap(d -> secrets.read(SECRET_NAME, PURPOSE)
                .map(sec -> new StoredDevice(d, sec))
                .defaultIfEmpty(new StoredDevice(d, null)))
            .switchIfEmpty(Mono.defer(() -> secrets.read(SECRET_NAME, PURPOSE).hasElement()
                .flatMap(exists -> exists
                    ? Mono.error(new IllegalStateException("已存在设备 Secret，但缺少对应的 NcmDevice"))
                    : Mono.empty())))
            .timeout(RESTORE_TIMEOUT)
            .map(stored -> restore(stored.device(), stored.secret()))
            .defaultIfEmpty(false)
            .doOnNext(legacy -> {
                restored = true;
                if (legacy) {
                    log.info("[ncm] 发现旧版本保存在 NcmDevice 里的敏感字段，正在迁移到 Halo Secret {}", SECRET_NAME);
                    scheduleSave();
                }
            })
            .doOnError(e -> {
                lastError = e instanceof SecretBox.SecretException
                    ? "设备凭据无法解密，请检查插件加密密钥"
                    : "读取设备状态失败: " + e.getMessage();
                log.warn("[ncm] {}", lastError, e);
            })
            .then();
    }

    private record StoredDevice(NcmDevice device, Map<String, String> secret) {
    }

    @SuppressWarnings("deprecation")
    private boolean restore(NcmDevice d, Map<String, String> sec) {
        var s = d.getSpec();
        if (s == null) {
            throw new IllegalStateException("NcmDevice 缺少设备状态");
        }
        if (s.getSecretName() != null && (!SECRET_NAME.equals(s.getSecretName()) || sec == null)) {
            throw new IllegalStateException("设备引用的 Secret 不可用");
        }
        String sk = sec != null ? sec.get(K_XEAPI_SK) : box.decrypt(s.getXeapiSk());
        DeviceState.XeapiPublicKey key = s.getXeapiPublicKey() == null ? null
            : new DeviceState.XeapiPublicKey(s.getXeapiPublicKey(), s.getXeapiKeyVersion(), sk);
        state.restore(new DeviceState.Snapshot(s.getDeviceId(), s.getWnmcid(), s.getNmtid(),
            sec != null ? sec.get(K_ANONYMOUS) : box.decrypt(s.getAnonymousToken()), key,
            s.getXeapiFetchedAt() == null ? 0 : s.getXeapiFetchedAt(), s.getXeapiSessionId(),
            sec != null ? sec.get(K_XEAPI_SESSION) : box.decrypt(s.getXeapiSessionKey())));
        return notEmpty(s.getAnonymousToken()) || notEmpty(s.getXeapiSk())
            || notEmpty(s.getXeapiSessionKey());
    }

    void scheduleSave() {
        if (!restored || !scheduled.compareAndSet(false, true)) {
            return;
        }
        Mono.delay(DEBOUNCE)
            .then(Mono.defer(() -> {
                scheduled.set(false);
                return saveNow();
            }))
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(x -> {
            }, e -> log.warn("[ncm] 保存设备状态失败", e));
    }

    /** 成功读取设备及 Secret 后，才允许持久化当前快照。 */
    public Mono<Void> saveNow() {
        return load().then(Mono.defer(this::enqueueSave));
    }

    private synchronized Mono<Void> enqueueSave() {
        // 每次轮到保存时才取快照，确保同一进程内的两步写入不会交叉。
        var previous = saveTail;
        var finished = Sinks.<Void>one();
        saveTail = finished.asMono();
        return previous.then(Mono.defer(this::persistSnapshot))
            .doFinally(signal -> finished.tryEmitEmpty())
            .cache();
    }

    private Mono<Void> persistSnapshot() {
        if (!box.persistent()) {
            lastError = "缺少持久加密密钥，设备状态尚未保存";
            return Mono.error(new IllegalStateException(lastError));
        }
        var snap = state.snapshot();
        Map<String, String> sec = new LinkedHashMap<>();
        sec.put(K_ANONYMOUS, snap.anonymousToken());
        sec.put(K_XEAPI_SK, snap.xeapiPublicKey() == null ? null : snap.xeapiPublicKey().sk());
        sec.put(K_XEAPI_SESSION, snap.xeapiSessionKey());
        // 首次保存先建立设备身份，避免中断后留下无法归属的 Secret。
        return Mono.defer(() -> client.fetch(NcmDevice.class, NAME))
            .switchIfEmpty(Mono.defer(() -> createDevice(snap)))
            .retryWhen(Retry.max(2))
            .then(Mono.defer(() -> secrets.write(SECRET_NAME, PURPOSE, DESCRIPTION, sec)))
            .then(Mono.defer(() -> client.get(NcmDevice.class, NAME).flatMap(existing -> {
                var updated = JsonUtils.deepCopy(existing);
                updated.setSpec(toSpec(snap));
                return client.update(updated);
            })).retryWhen(Retry.max(2)))
            .doOnNext(d -> {
                lastSaved = d.getSpec().getUpdatedAt();
                lastError = "";
            })
            .doOnError(e -> lastError = "保存设备状态失败: " + e.getMessage())
            .then();
    }

    private Mono<NcmDevice> createDevice(DeviceState.Snapshot snap) {
        var device = new NcmDevice();
        var metadata = new Metadata();
        metadata.setName(NAME);
        device.setMetadata(metadata);
        var spec = new NcmDevice.Spec();
        spec.setDeviceId(snap.deviceId());
        spec.setWnmcid(snap.wnmcid());
        device.setSpec(spec);
        return client.create(device);
    }

    /** 只包含非敏感字段；旧版本的敏感字段在这里被清空。 */
    static NcmDevice.Spec toSpec(DeviceState.Snapshot s) {
        var spec = new NcmDevice.Spec();
        spec.setDeviceId(s.deviceId());
        spec.setWnmcid(s.wnmcid());
        spec.setNmtid(s.nmtid());
        if (s.xeapiPublicKey() != null) {
            spec.setXeapiPublicKey(s.xeapiPublicKey().publicKey());
            spec.setXeapiKeyVersion(s.xeapiPublicKey().version());
            spec.setXeapiFetchedAt(s.xeapiFetchedAt());
        }
        spec.setXeapiSessionId(s.xeapiSessionId());
        spec.setSecretName(SECRET_NAME);
        spec.setUpdatedAt(Instant.now().toString());
        return spec;
    }

    static boolean notEmpty(String s) {
        return s != null && !s.isEmpty();
    }

    public String lastSaved() {
        return lastSaved;
    }

    public String lastError() {
        return lastError;
    }
}
