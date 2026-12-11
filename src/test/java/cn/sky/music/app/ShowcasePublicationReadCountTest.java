package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.CatalogCapability;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 定向用例：Showcase 热路径不得按 TTL 缓存发布清单。已登记的成员快照只能用于定位候选，
 * 授权前必须按 publication name 点读 FeaturedPlaylist；撤下 / 重发无需等待任何 TTL。
 */
class ShowcasePublicationReadCountTest {

    private static final String PLAYLIST_ID = "pl/1+a:b";
    private static final String FIRST_TRACK = "tr/1%2F+a:b";

    private final AtomicInteger publicationListAlls = new AtomicInteger();
    private final AtomicInteger publicationFetches = new AtomicInteger();
    private final Map<String, Mono<SafeHttpClient.Response>> playlists = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-08T12:00:00Z"));
    private final MusicProvider.MusicClock clock = now::get;

    private FakeExtensionClient fake;
    private AccountPoolService poolService;
    private V1SecretStore secretStore;
    private ProviderRegistry registry;
    private MusicAccessService access;

    @BeforeEach
    void setUp() {
        fake = new FakeExtensionClient();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", key)));
        poolService = new AccountPoolService(fake.client(), secretStore, clock, PoolAdmission.defaults(), "node-1");

        SafeHttpClient stubHttp = req -> {
            if (req.url().contains("getPlaylist")) {
                return playlists.getOrDefault(req.serverId(), Mono.just(playlist(FIRST_TRACK)));
            }
            return Mono.just(jsonResponse("{\"subsonic-response\":{\"status\":\"ok\"}}"));
        };
        registry = new ProviderRegistry(List.of(new SubsonicProvider(stubHttp, clock)));
        access = new MusicAccessService(registry, poolService, secretStore,
            counting(fake.client(), publicationListAlls, publicationFetches),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
    }

    @Test
    void hotShowcaseAuthorizationVerifiesThePublicationRecordWithoutListingEveryTime() {
        String serverId = "counted-nas";
        registerShowcase(serverId);
        var featured = publishPlaylist(serverId);
        playlists.put(serverId, Mono.just(playlist(FIRST_TRACK)));

        var playlistRef = new ResourceRef("subsonic", serverId, ResourceKind.PLAYLIST, PLAYLIST_ID);
        var mediaRef = new ResourceRef("subsonic", serverId, ResourceKind.MEDIA, FIRST_TRACK);
        var auth = access.resolvePlaybackOrRead("subsonic", serverId, anonymous(), false, true, playlistRef).block();
        assertThat(auth).isNotNull();
        assertThat(access.readPlaylist(auth, playlistRef, catalog(), 0, 1).block()).isNotNull();
        // 首次读取还没有成员快照：范围检查和分页读取各需要一次发布清单。
        assertThat(publicationListAlls.get()).isEqualTo(2);
        assertThat(publicationFetches.get()).isZero();

        publicationListAlls.set(0);
        publicationFetches.set(0);
        // 热路径：成员快照命中后只按 publication name 点读发布记录，不整表 listAll。
        assertThat(access.resolvePlaybackOrRead("subsonic", serverId, anonymous(), false, true, mediaRef).block())
            .isNotNull();
        assertThat(publicationListAlls.get()).isZero();
        assertThat(publicationFetches.get()).isEqualTo(1);

        // 1 分钟成员快照内的相邻分页同样只点读一次，不重新拉全表。
        assertThat(access.readPlaylist(auth, playlistRef, catalog(), 0, 1).block()).isNotNull();
        assertThat(publicationListAlls.get()).isZero();
        assertThat(publicationFetches.get()).isEqualTo(2);

        // 另一副本撤下：下一次授权立即失效（无需等任何 TTL），并回落实时发布清单。
        featured.getSpec().setPublished(false);
        featured = fake.client().update(featured).block();
        publicationListAlls.set(0);
        publicationFetches.set(0);
        assertThatThrownBy(() -> access.resolvePlaybackOrRead(
            "subsonic", serverId, anonymous(), false, true, mediaRef).block())
            .isInstanceOf(MusicException.class)
            .satisfies(err -> assertThat(((MusicException) err).errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN));
        assertThat(publicationFetches.get()).isGreaterThanOrEqualTo(1);
        assertThat(publicationListAlls.get()).isEqualTo(1);

        // 同一条记录重发（版本推进）后重新登记成员快照，热路径恢复点读。
        featured.getSpec().setPublished(true);
        featured = fake.client().update(featured).block();
        assertThat(access.readPlaylist(auth, playlistRef, catalog(), 0, 1).block()).isNotNull();
        publicationListAlls.set(0);
        publicationFetches.set(0);
        assertThat(access.resolvePlaybackOrRead("subsonic", serverId, anonymous(), false, true, mediaRef).block())
            .isNotNull();
        assertThat(publicationListAlls.get()).isZero();
        assertThat(publicationFetches.get()).isEqualTo(1);
    }

    private CatalogCapability catalog() {
        return registry.require("subsonic").capability(CatalogCapability.class).orElseThrow();
    }

    private static RequestGuard.ResolvedCaller anonymous() {
        return RequestGuard.ResolvedCaller.anonymous();
    }

    private void registerShowcase(String serverId) {
        var spec = new ServerDefinition.Spec();
        spec.setDisplayName("NAS");
        spec.setBaseUrl("https://nas.example.test");
        fake.client().create(ServerDefinition.create("subsonic", serverId, spec)).block();
        poolService.registerServer("subsonic", serverId).block();

        String op = UUID.randomUUID().toString();
        String secret = poolService.prepareShowcaseSecret("subsonic", serverId, op).block();
        secretStore.createImmutable(new V1SecretStore.SecretMeta(
            secret, "subsonic", "showcase", serverId, op, Instant.parse("2026-12-08T13:00:00Z"), true, "sc"),
            Map.of("authType", "apiKey", "apiKey", "ro-key")).block();
        poolService.commitShowcase("subsonic", serverId, op, "ro-user", "k1").block();
    }

    private FeaturedPlaylist publishPlaylist(String serverId) {
        var spec = new FeaturedPlaylist.Spec();
        spec.setProviderId("subsonic");
        spec.setServerId(serverId);
        spec.setPlaylistId(PLAYLIST_ID);
        spec.setPublished(true);
        spec.setUsesShowcase(true);
        return fake.client().create(FeaturedPlaylist.create(serverId, spec)).block();
    }

    /** 只统计 FeaturedPlaylist 的整表读取与按名点读，其余调用原样透传。 */
    private static ReactiveExtensionClient counting(ReactiveExtensionClient delegate,
        AtomicInteger listAlls, AtomicInteger fetches) {
        return (ReactiveExtensionClient) Proxy.newProxyInstance(
            ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] { ReactiveExtensionClient.class },
            (proxy, method, args) -> {
                if (args != null && args.length > 0 && args[0] == FeaturedPlaylist.class) {
                    if ("listAll".equals(method.getName())) listAlls.incrementAndGet();
                    if ("fetch".equals(method.getName())) fetches.incrementAndGet();
                }
                try {
                    return method.invoke(delegate, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
    }

    private static SafeHttpClient.Response playlist(String... trackIds) {
        var tracks = new ArrayList<String>();
        for (String trackId : trackIds) {
            tracks.add("""
                {"id":"%s","title":"Song","duration":60,"coverArt":"cover-%s",
                "artists":[{"id":"artist-%s","name":"Artist","coverArt":"avatar-%s"}]}
                """.formatted(trackId, trackId, trackId, trackId));
        }
        return jsonResponse("""
            {"subsonic-response":{"status":"ok","playlist":{"id":"%s","name":"Demo","coverArt":"playlist-cover",
            "changed":"v1","songCount":%d,"entry":[%s]}}}
            """.formatted(PLAYLIST_ID, trackIds.length, String.join(",", tracks)));
    }

    private static SafeHttpClient.Response jsonResponse(String json) {
        return new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8));
    }
}
