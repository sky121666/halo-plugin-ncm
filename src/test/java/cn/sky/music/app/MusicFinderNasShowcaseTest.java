package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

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
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * {@code musicFinder} 的 NAS Showcase 只读入口与启停可见性回归测试。
 * <p>
 * 覆盖：已发布歌单/曲目可读、完整 ResourceRef 入口、显式服务器入口、同 ID 多服务器不猜测、
 * 撤下后不泄露、禁用源不出现在 providers()、NAS 搜索不打开私有全库。
 */
class MusicFinderNasShowcaseTest {

    private static final String PROVIDER = SubsonicProvider.ID;
    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final String API_KEY_PREFIX = "fixture-api-key-";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final FakeExtensionClient fake = new FakeExtensionClient();
    private final V1SecretStore secrets = new V1SecretStore(fake.client(),
        SecretBox.fromMasterKeys("key", Map.of("key", new byte[32])));
    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
    private final MusicProvider.MusicClock clock = now::get;
    private final AccountPoolService pools =
        new AccountPoolService(fake.client(), secrets, clock, PoolAdmission.defaults(), "fixture");
    private final SubsonicProvider provider = new SubsonicProvider(this::execute, clock);
    private final List<ProtocolCall> calls = new ArrayList<>();
    private final Map<String, List<String>> playlistEntries = new LinkedHashMap<>();

    private MusicFinder finder;

    @BeforeEach
    void setUp() {
        var registry = new ProviderRegistry(List.of(provider));
        var access = new MusicAccessService(registry, pools, secrets, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        finder = new MusicFinder(registry, access, fake.client());
        for (String serverId : List.of("nas-a", "nas-b")) {
            var spec = new ServerDefinition.Spec();
            spec.setDisplayName(serverId);
            spec.setBaseUrl("https://" + serverId + ".example.test/audio");
            fake.client().create(ServerDefinition.create(PROVIDER, serverId, spec)).block();
            pools.registerServer(PROVIDER, serverId).block();
            enableShowcase(serverId);
        }
    }

    @Test
    void publishedShowcasePlaylistAndTrackAreReadableThroughIdsAndFullRef() {
        var published = publishPlaylist("p1", "nas-a", "p1", true, "a-1");
        publishPlaylist("draft", "nas-a", "draft", false, "secret-1");

        var featured = finder.featuredPlaylists().collectList().block();
        assertThat(featured)
            .extracting(FeaturedPlaylist.Spec::getPlaylistId)
            .containsExactly("p1");
        assertThat(featured.getFirst().getCoverRef()).isNull();
        assertThat(featured.getFirst().getCoverUrl()).startsWith("/music/v1/media/").contains("ticket=");

        var detail = finder.playlist(PROVIDER, "p1", 20).block();
        assertThat(detail).isNotNull();
        assertThat(detail.tracks()).singleElement().satisfies(track -> {
            assertThat(track.ref().provider()).isEqualTo(PROVIDER);
            assertThat(track.ref().serverId()).isEqualTo("nas-a");
            assertThat(track.ref().itemId()).isEqualTo("a-1");
            assertThat(track.title()).isEqualTo("Track a-1");
            assertThat(track.coverUrl()).startsWith("/music/v1/media/").contains("ticket=");
        });
        assertThat(calls).anySatisfy(call -> {
            assertThat(call.endpoint()).isEqualTo("getPlaylist");
            assertThat(call.serverId()).isEqualTo("nas-a");
            assertThat(call.parameters()).containsEntry("id", "p1");
        });

        var byRef = finder.playlistByRef(published.getSpec().getEncodedRef(), 20).block();
        assertThat(byRef).isNotNull();
        assertThat(byRef.tracks()).extracting(track -> track.ref().itemId()).containsExactly("a-1");

        var track = finder.track(PROVIDER, "a-1").block();
        assertThat(track).isNotNull();
        assertThat(track.title()).isEqualTo("Track a-1");
        assertThat(track.ref().serverId()).isEqualTo("nas-a");
        assertThat(track.coverUrl()).startsWith("/music/v1/media/").contains("ticket=");

        var trackByRef = finder.trackByRef(ResourceRefCodec.encode(track.ref())).block();
        assertThat(trackByRef).isNotNull();
        assertThat(trackByRef.ref().itemId()).isEqualTo("a-1");

        assertThat(finder.playlistByRef(ResourceRefCodec.encode(track.ref()), 20).block()).isNull();
    }

    @Test
    void unpublishedPlaylistAndTrackAreEmptyBeforeAnyUpstreamRead() {
        publishPlaylist("p1", "nas-a", "p1", true, "a-1");
        publishPlaylist("draft", "nas-a", "draft", false, "secret-1");
        calls.clear();

        assertThat(finder.playlist(PROVIDER, "draft", 20).block()).isNull();
        assertThat(calls).isEmpty();

        assertThat(finder.track(PROVIDER, "secret-1").block()).isNull();
        assertThat(calls).noneMatch(call -> call.endpoint().equals("getSong"));

        assertThat(finder.searchTracks(PROVIDER, "secret", 10).block()).isNull();
        assertThat(calls).noneMatch(call -> call.endpoint().equals("search3"));
    }

    @Test
    void withdrawingPublicationStopsReadsAfterThePublicationCacheExpires() {
        var published = publishPlaylist("p1", "nas-a", "p1", true, "a-1");
        assertThat(finder.playlist(PROVIDER, "p1", 20).block()).isNotNull();
        calls.clear();

        var fresh = fake.client().fetch(FeaturedPlaylist.class, published.getMetadata().getName()).block();
        fresh.getSpec().setPublished(false);
        fake.client().update(fresh).block();
        now.set(NOW.plusSeconds(20));

        assertThat(finder.playlist(PROVIDER, "p1", 20).block()).isNull();
        assertThat(finder.track(PROVIDER, "a-1").block()).isNull();
        assertThat(calls).isEmpty();
    }

    @Test
    void samePlaylistIdOnTwoServersRequiresAnExplicitServer() {
        publishPlaylist("a-same", "nas-a", "same", true, "a-1");
        publishPlaylist("b-same", "nas-b", "same", true, "b-1");
        calls.clear();

        assertThat(finder.playlist(PROVIDER, "same", 20).block()).isNull();
        assertThat(finder.track(PROVIDER, "a-1").block()).isNull();
        assertThat(calls).isEmpty();

        var onA = finder.playlistOnServer(PROVIDER, "nas-a", "same", 20).block();
        assertThat(onA).isNotNull();
        assertThat(onA.tracks()).extracting(track -> track.ref().itemId()).containsExactly("a-1");

        var onB = finder.playlistOnServer(PROVIDER, "nas-b", "same", 20).block();
        assertThat(onB).isNotNull();
        assertThat(onB.tracks()).extracting(track -> track.ref().itemId()).containsExactly("b-1");

        assertThat(finder.trackOnServer(PROVIDER, "nas-a", "a-1").block()).isNotNull();
        assertThat(finder.trackOnServer(PROVIDER, "nas-b", "a-1").block()).isNull();
        assertThat(calls).noneMatch(call -> call.endpoint().equals("getSong")
            && call.serverId().equals("nas-b"));
    }

    @Test
    void disabledProviderIsHiddenAndUnreadableUntilReenabled() {
        publishPlaylist("p1", "nas-a", "p1", true, "a-1");

        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setEnabled(false);
        fake.client().update(pool).block();
        finder.refreshProviderState().block();

        assertThat(finder.providers()).isEmpty();
        calls.clear();
        assertThat(finder.playlist(PROVIDER, "p1", 20).block()).isNull();
        assertThat(calls).isEmpty();

        var reenabled = pools.getOrCreatePool(PROVIDER).block();
        reenabled.getSpec().setEnabled(true);
        fake.client().update(reenabled).block();
        finder.refreshProviderState().block();

        assertThat(finder.providers()).extracting(MusicProvider.ProviderDescriptor::id)
            .containsExactly(PROVIDER);
        assertThat(finder.playlist(PROVIDER, "p1", 20).block()).isNotNull();
    }

    private FeaturedPlaylist publishPlaylist(String featureId, String serverId, String playlistId,
        boolean published, String... trackIds) {
        var spec = new FeaturedPlaylist.Spec();
        spec.setProviderId(PROVIDER);
        spec.setServerId(serverId);
        spec.setPlaylistId(playlistId);
        spec.setEncodedRef(ResourceRefCodec.encode(
            new ResourceRef(PROVIDER, serverId, ResourceKind.PLAYLIST, playlistId)));
        spec.setCoverRef(ResourceRefCodec.encode(
            new ResourceRef(PROVIDER, serverId, ResourceKind.COVER, "pl-cover-" + playlistId)));
        spec.setTitle("Playlist " + playlistId + " on " + serverId);
        spec.setTrackCount(trackIds.length);
        spec.setPublished(published);
        spec.setUsesShowcase(true);
        spec.setSortOrder(1);
        playlistEntries.put(serverId + "/" + playlistId, List.of(trackIds));
        return fake.client().create(FeaturedPlaylist.create(featureId, spec)).block();
    }

    private void enableShowcase(String serverId) {
        String opId = "showcase-" + serverId;
        String secretName = pools.prepareShowcaseSecret(PROVIDER, serverId, opId).block();
        secrets.createImmutable(new V1SecretStore.SecretMeta(secretName, PROVIDER, "showcase", serverId,
            opId, NOW.plusSeconds(600), true, "fixture"), credentials("showcase-" + serverId)).block();
        pools.commitShowcase(PROVIDER, serverId, opId, "showcase", "key").block();
    }

    private Mono<SafeHttpClient.Response> execute(SafeHttpClient.Request request) {
        return Mono.fromCallable(() -> {
            URI uri = URI.create(request.url());
            String serverId = request.serverId();
            assertThat(uri.getHost()).isEqualTo(serverId + ".example.test");
            String endpoint = uri.getPath().substring("/audio/rest/".length()).replace(".view", "");
            var parameters = parameters(request.body() == null
                ? uri.getRawQuery() : new String(request.body(), StandardCharsets.UTF_8));
            calls.add(new ProtocolCall(serverId, endpoint, request.method(), parameters));
            assertThat(parameters).containsEntry("apiKey", API_KEY_PREFIX + "showcase-" + serverId);
            return switch (endpoint) {
                case "getPlaylist" -> {
                    String playlistId = parameters.get("id");
                    var entries = playlistEntries.getOrDefault(serverId + "/" + playlistId, List.of())
                        .stream().map(MusicFinderNasShowcaseTest::song).toList();
                    yield ok(Map.of("playlist", Map.of(
                        "id", playlistId,
                        "name", "Playlist " + playlistId,
                        "owner", "showcase",
                        "public", true,
                        "readonly", true,
                        "songCount", entries.size(),
                        "entry", entries)));
                }
                case "getSong" -> ok(Map.of("song", song(parameters.get("id"))));
                default -> throw new AssertionError("Unexpected fixture operation: " + endpoint);
            };
        });
    }

    private static Map<String, Object> song(String id) {
        return Map.of(
            "id", id,
            "title", "Track " + id,
            "artist", "Artist " + id,
            "duration", 180,
            "albumId", "album-" + id,
            "album", "Album " + id,
            "coverArt", "cover-" + id);
    }

    private static Map<String, String> credentials(String username) {
        return Map.of("authType", "apiKey", "apiKey", API_KEY_PREFIX + username,
            "accountUsername", username);
    }

    private static Map<String, String> parameters(String query) {
        Map<String, String> parameters = new LinkedHashMap<>();
        for (String item : query.split("&")) {
            String[] pair = item.split("=", 2);
            parameters.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return parameters;
    }

    private static SafeHttpClient.Response ok(Map<String, Object> fields) throws Exception {
        var body = new LinkedHashMap<>(fields);
        body.put("status", "ok");
        return new SafeHttpClient.Response(200, Map.of(),
            JSON.writeValueAsBytes(Map.of("subsonic-response", body)));
    }

    private record ProtocolCall(String serverId, String endpoint, String method,
        Map<String, String> parameters) {
    }
}
