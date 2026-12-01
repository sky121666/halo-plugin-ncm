package cn.sky.ncm.page;

import cn.sky.ncm.account.AccountService;
import cn.sky.ncm.account.AccountService.Credentials;
import cn.sky.ncm.api.more.ToolApis;
import cn.sky.ncm.api.more.ToolApis.SongUrl;
import cn.sky.ncm.bootstrap.NcmBootstrap;
import cn.sky.ncm.client.RequestOptions;
import cn.sky.ncm.gateway.Identity;
import cn.sky.ncm.gateway.IdentityResolver;
import cn.sky.ncm.setting.AdvancedSetting;
import cn.sky.ncm.setting.SettingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuples;

/**
 * 播放取址：每次请求时按当前访客决定用谁的网易云身份，并给出明确的结果（可播放 / 试听 / 没有音源 / 服务不可用）。
 * <pre>
 * 登录的 Halo 用户有可用的网易云绑定 → 用他自己的账号（会员歌曲可以听完整版）
 * 其他访客（含登录后未绑定的用户）   → 游客身份
 * </pre>
 * 绑定过期时，公开音源可以用游客身份尝试，私有音源要求重新绑定。
 * 成功和“没有音源”的结果按身份缓存一小段时间（不超过音频地址的有效期），服务出错不缓存。
 */
@Slf4j
@Component
public class PlayService {

    static final Duration TIMEOUT = Duration.ofSeconds(10);
    static final int MAX_ENTRIES = 2000;
    private static final long AUDIO_TTL_MS = Duration.ofMinutes(10).toMillis();
    private static final long UNAVAILABLE_TTL_MS = Duration.ofMinutes(2).toMillis();
    static final Set<String> LEVELS =
        Set.of("standard", "exhigh", "lossless", "hires", "jyeffect", "vivid", "jymaster", "sky");

    /**
     * @param status     ok / unavailable / rebind_required / rate_limited / service
     * @param url        音频地址（status 为 ok 时）
     * @param trialStart 试听片段在整首歌里的开始时间（毫秒，已从网易云的秒换算），不是试听时为 null
     * @param trialEnd   试听片段的结束时间（毫秒）
     * @param identity   user（访客自己的绑定）/ guest（游客）
     * @param message    给访客看的说明，成功使用游客身份时也可能包含重新绑定提示
     */
    public record PlayResult(String status, String url, Long trialStart, Long trialEnd, String level, long br,
                             String identity, String message, Double gain) {

        public PlayResult(String status, String url, Long trialStart, Long trialEnd, String level, long br,
                          String identity, String message) {
            this(status, url, trialStart, trialEnd, level, br, identity, message, null);
        }

        public boolean ok() {
            return "ok".equals(status);
        }

        public boolean trial() {
            return trialEnd != null;
        }

        public boolean rebindRequired() {
            return "rebind_required".equals(status);
        }

        PlayResult withMessage(String message) {
            return new PlayResult(status, url, trialStart, trialEnd, level, br, identity, message, gain);
        }
    }

    record Who(String username, Credentials credentials, boolean sessionExpired) {
        Identity identity() {
            return credentials == null ? Identity.anonymous() : new Identity("user", credentials.cookie());
        }

        String label() {
            return username == null ? "guest" : "user";
        }

        String cacheKey() {
            if (username == null) {
                return "guest";
            }
            String revision = credentials.revision();
            return revision == null ? null : "user:" + username + ":" + revision;
        }
    }

    private static final Who GUEST = new Who(null, null, false);

    private record Entry(PlayResult result, long expireAt) {
    }

    private record Fetched(PlayResult result, long ttlMs) {
    }

    private record Deadline(Scheduler timer, long expiresAtNanos) {
        Deadline(Scheduler timer) {
            this(timer, timer.now(TimeUnit.NANOSECONDS) + TIMEOUT.toNanos());
        }

        <T> Mono<T> limit(Mono<T> source) {
            return Mono.defer(() -> {
                long remaining = expiresAtNanos - timer.now(TimeUnit.NANOSECONDS);
                return remaining <= 0 ? Mono.error(new TimeoutException())
                    : source.timeout(Duration.ofNanos(remaining), timer);
            });
        }
    }

    private final class Flight {
        final boolean fresh;
        final Mono<PlayResult> result;
        final Sinks.Empty<Fetched> abandoned = Sinks.empty();
        int listeners;

        Flight(String key, String id, String level, boolean fresh, AdvancedSetting setting, Who who) {
            this.fresh = fresh;
            this.result = Mono.firstWithSignal(abandoned.asMono(), fetch(id, level, setting, who))
                .doOnSuccess(outcome -> finish(key, this, outcome))
                .doOnError(error -> finish(key, this, null))
                .map(Fetched::result)
                .cache();
        }

        // 在缓存锁内登记订阅，避免最后一个旧订阅离开时取消已经被新请求选中的取址。
        Mono<PlayResult> listen(String key) {
            listeners++;
            return result.doFinally(signal -> release(key, this));
        }
    }

    private final ToolApis tools;
    private final AccountService accounts;
    private final SettingService settings;
    private final NcmBootstrap bootstrap;
    private final LongSupplier clock;
    private final Map<String, Entry> cache = new HashMap<>();
    private final Map<String, Flight> inflight = new HashMap<>();

    @Autowired
    public PlayService(ToolApis tools, AccountService accounts, SettingService settings, NcmBootstrap bootstrap) {
        this(tools, accounts, settings, bootstrap, System::currentTimeMillis);
    }

    PlayService(ToolApis tools, AccountService accounts, SettingService settings, NcmBootstrap bootstrap,
                LongSupplier clock) {
        this.tools = tools;
        this.accounts = accounts;
        this.settings = settings;
        this.bootstrap = bootstrap;
        this.clock = clock;
    }

    static String level(String level) {
        return level != null && LEVELS.contains(level) ? level : "standard";
    }

    /**
     * @param fresh 为 true 时不读缓存（播放器在音频加载失败后重试时使用）
     */
    public Mono<PlayResult> resolve(String id, String level, boolean fresh) {
        return resolve(id, level, fresh, who(), false);
    }

    /** 精选歌单试听等公开预览固定使用游客权限。 */
    public Mono<PlayResult> resolveGuest(String id, String level, boolean fresh) {
        return resolve(id, level, fresh, Mono.just(GUEST), false);
    }

    /** 私人曲库中的曲目要求使用当前 Halo 用户自己的有效绑定。 */
    public Mono<PlayResult> resolveBound(String id, String level, boolean fresh) {
        return resolve(id, level, fresh, who(), true);
    }

    private Mono<PlayResult> resolve(String id, String level, boolean fresh, Mono<Who> identity,
                                     boolean requireBinding) {
        String lv = level(level);
        return Mono.defer(() -> {
            var deadline = new Deadline(Schedulers.parallel());
            var inputs = Mono.defer(settings::advanced).flatMap(s -> identity.map(w -> Tuples.of(s, w)));
            return deadline.limit(inputs).flatMap(resolved -> {
                var setting = resolved.getT1();
                var who = resolved.getT2();
                if (who.sessionExpired()) {
                    return requireBinding ? Mono.just(rebindRequired(lv))
                        : fallbackToGuest(id, lv, fresh, setting, deadline);
                }
                if (requireBinding && who.credentials() == null) {
                    return Mono.just(rebindRequired(lv).withMessage("请先在「个人中心 → 网抑云」绑定有效的网易云账号"));
                }
                var playback = resolveAddress(id, lv, fresh, setting, who, deadline);
                if (who == GUEST) {
                    return playback.map(result -> result.rebindRequired() ? service("guest", "网易云返回 301") : result);
                }
                return requireBinding ? playback : playback.flatMap(result -> result.rebindRequired()
                    ? fallbackToGuest(id, lv, fresh, setting, deadline) : Mono.just(result));
            }).onErrorReturn(TimeoutException.class, service(requireBinding ? "user" : "guest", "播放取址超时"));
        });
    }

    private Mono<PlayResult> fallbackToGuest(String id, String level, boolean fresh, AdvancedSetting setting,
                                            Deadline deadline) {
        return resolveAddress(id, level, fresh, setting, GUEST, deadline).map(guest -> switch (guest.status()) {
            case "ok" -> guest.withMessage(AccountService.REBIND_MESSAGE + "。当前使用游客身份播放");
            case "unavailable", "rebind_required" -> rebindRequired(level);
            default -> guest.withMessage(AccountService.REBIND_MESSAGE + "。" + guest.message());
        });
    }

    private Mono<PlayResult> resolveAddress(String id, String level, boolean fresh, AdvancedSetting setting, Who who,
                                            Deadline deadline) {
        return deadline.limit(Mono.defer(() -> {
            String identityKey = who.cacheKey();
            return identityKey == null ? fetch(id, level, setting, who).map(Fetched::result)
                : cachedAddress(identityKey + "|" + id + "|" + level, id, level, fresh, setting, who);
        })).onErrorReturn(TimeoutException.class, playbackTimeout(who.label()));
    }

    private synchronized Mono<PlayResult> cachedAddress(String key, String id, String level, boolean fresh,
                                                        AdvancedSetting setting, Who who) {
        if (!fresh) {
            Entry current = cache.get(key);
            if (current != null && current.expireAt() > clock.getAsLong()) {
                return Mono.just(current.result());
            }
        }
        Flight pending = inflight.get(key);
        if (pending != null && (!fresh || pending.fresh)) {
            return pending.listen(key);
        }
        if (fresh) {
            cache.remove(key);
        }
        Flight started = new Flight(key, id, level, fresh, setting, who);
        inflight.put(key, started);
        return started.listen(key);
    }

    private synchronized void finish(String key, Flight flight, Fetched outcome) {
        // 刷新会替换同键的普通请求。即使刷新已结束，旧请求也不能写回缓存。
        if (inflight.remove(key, flight) && outcome != null && outcome.ttlMs() > 0) {
            store(key, outcome);
        }
    }

    private void release(String key, Flight flight) {
        synchronized (this) {
            if (--flight.listeners > 0) {
                return;
            }
            inflight.remove(key, flight);
        }
        flight.abandoned.tryEmitEmpty();
    }

    /** 云盘取址只使用已核验归属的绑定账号。 */
    public Mono<PlayResult> resolveForAccount(String id, String level, String username, Credentials credentials) {
        String lv = level(level);
        var who = new Who(username, credentials, false);
        return settings.advanced().flatMap(setting -> accounts.sessionExpired(username, credentials.revision())
            ? Mono.just(rebindRequired(lv)) : fetch(id, lv, setting, who).map(Fetched::result)
                .timeout(TIMEOUT, Mono.just(playbackTimeout(who.label()))));
    }

    private Mono<Fetched> fetch(String id, String level, AdvancedSetting setting, Who who) {
        return Mono.defer(bootstrap::ready)
            .then(Mono.defer(() -> tools.resolveSongUrl(Map.of("id", id, "level", level),
                new RequestOptions("", who.identity().cookie(), null, setting.realIp(), setting.useRandomCnIp()))))
            .flatMap(url -> {
                if (url.sessionExpired()) {
                    var expired = new Fetched(rebindRequired(level), 0);
                    return who.credentials() == null ? Mono.just(expired)
                        : accounts.markSessionExpired(who.username(), who.credentials().revision()).thenReturn(expired);
                }
                var result = classify(url, level, who.label());
                return Mono.just(new Fetched(result, ttlMs(result, url.item())));
            })
            .onErrorResume(e -> {
                log.warn("[ncm] 获取歌曲 {} 的播放地址失败: {}", id, e.getClass().getSimpleName());
                return Mono.just(new Fetched(service(who.label(), e instanceof TimeoutException ? "请求网易云超时" : null), 0));
            });
    }

    private static PlayResult playbackTimeout(String identity) {
        return service(identity, "请求网易云超时");
    }

    /** 当前请求用谁的身份。读取访客自己的绑定出错时退回游客身份。 */
    Mono<Who> who() {
        return IdentityResolver.currentUsername()
            .flatMap(username -> accounts.binding(username)
                .flatMap(binding -> binding.sessionExpired() ? Mono.just(new Who(username, null, true))
                    : Mono.justOrEmpty(binding.credentials()).map(credentials -> new Who(username, credentials, false))))
            .onErrorResume(e -> {
                log.warn("[ncm] 读取访客的网易云绑定失败，改用游客身份: {}", e.getClass().getSimpleName());
                return Mono.empty();
            })
            .defaultIfEmpty(GUEST);
    }

    static PlayResult classify(SongUrl su, String level, String identity) {
        JsonNode item = su.item() == null ? MissingNode.getInstance() : su.item();
        var availability = su.availability();
        return switch (availability) {
            case FULL, TRIAL -> {
                boolean trial = availability == ToolApis.SongAvailability.TRIAL;
                JsonNode range = item.path("freeTrialInfo");
                double gain = item.path("gain").asDouble(Double.NaN);
                yield new PlayResult("ok", su.url(),
                    trial ? toMs(range.path("start").asDouble(0)) : null,
                    trial ? toMs(range.path("end").asDouble(0)) : null,
                    item.path("level").asText(level), item.path("br").asLong(0), identity, null,
                    Double.isFinite(gain) ? gain : null);
            }
            case UNAVAILABLE -> new PlayResult("unavailable", null, null, null, level, 0, identity,
                unavailableMessage(item, identity));
            case RATE_LIMITED -> rateLimited(identity);
            case SERVICE -> {
                int code = su.response() != null && su.response().transportStatus() >= 500
                    ? su.response().transportStatus() : su.responseCode();
                yield service(identity, code == 200 ? "网易云返回的音源信息不完整" : "网易云返回 " + code);
            }
        };
    }

    /**
     * 网易云的 freeTrialInfo 用秒（例如 { start: 0, end: 30 }），插件对外统一用毫秒。
     * 个别接口可能已经是毫秒：大于 1000 时视为毫秒（试听片段不会超过 1000 秒）。
     */
    static long toMs(double v) {
        if (!(v > 0)) {
            return 0;
        }
        return v > 1000 ? Math.round(v) : Math.round(v * 1000);
    }

    static String unavailableMessage(JsonNode item, String identity) {
        int fee = item.path("fee").asInt(-1);
        String reason = switch (fee) {
            case 1 -> "会员歌曲";
            case 4 -> "付费专辑里的歌曲";
            default -> "没有版权或已下架";
        };
        String hint = "guest".equals(identity) && (fee == 1 || fee == 4) ? "，登录并绑定有权限的网易云账号后可以播放" : "";
        return "这首歌没有可用的音源（" + reason + hint + "）";
    }

    static PlayResult service(String identity, String detail) {
        return new PlayResult("service", null, null, null, null, 0, identity,
            "音乐服务暂时不可用" + (detail == null ? "" : "（" + detail + "）") + "，请稍后再试");
    }

    static PlayResult rateLimited(String identity) {
        return new PlayResult("rate_limited", null, null, null, null, 0, identity, "请求太频繁，请稍等一会儿再播放");
    }

    static PlayResult rebindRequired(String level) {
        return new PlayResult("rebind_required", null, null, null, level, 0, "user", AccountService.REBIND_MESSAGE);
    }

    private static long ttlMs(PlayResult result, JsonNode item) {
        if (!result.ok()) {
            return "unavailable".equals(result.status()) ? UNAVAILABLE_TTL_MS : 0;
        }
        JsonNode expi = item.path("expi");
        if (expi.isMissingNode()) {
            // 旧响应可能没有有效期，继续使用原有的缓存上限。
            return AUDIO_TTL_MS;
        }
        double seconds = expi.isNumber() || expi.isTextual() ? expi.asDouble(0) : 0;
        if (seconds > 0 && Double.isFinite(seconds)) {
            return (long) Math.min(seconds * 1_000, AUDIO_TTL_MS);
        }
        return 0;
    }

    private void store(String key, Fetched outcome) {
        long now = clock.getAsLong();
        if (cache.size() >= MAX_ENTRIES) {
            cache.entrySet().removeIf(e -> e.getValue().expireAt() <= now);
            if (cache.size() >= MAX_ENTRIES) {
                cache.clear();
            }
        }
        cache.put(key, new Entry(outcome.result(), now + outcome.ttlMs()));
    }
}
