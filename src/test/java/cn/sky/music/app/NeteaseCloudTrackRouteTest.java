package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.netease.NeteaseProvider;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class NeteaseCloudTrackRouteTest {

    private static final String PROVIDER = NeteaseProvider.ID;
    private static final String ME = "/providers/netease/me/";
    private static final String BINDING = "expectedBindingId=alice-binding";
    private static final Instant NOW = Instant.parse("2026-12-11T00:00:00Z");
    private static final String CATALOG = """
        {"id":101,"name":"目录歌曲","t":0,"al":{"id":8,"name":"专辑"}}
        """;
    private static final String UPLOAD = """
        {"id":201,"name":"本人上传","t":1}
        """;
    private static final String MATCHED = """
        {"id":202,"songId":302,"simpleSong":{"id":901,"name":"已匹配的上传","t":2,"durationMs":1234}}
        """;
    private static final String CLOUD_SOURCE = """
        {"id":203,"name":"云盘来源","sourceType":"cloud"}
        """;
    private static final String INLINE_SONGS = String.join(",", CATALOG, UPLOAD, MATCHED, CLOUD_SOURCE);

    private final FakeExtensionClient fake = new FakeExtensionClient();
    private final MusicProvider.MusicClock clock = () -> NOW;
    private final MediaTrafficService traffic = new MediaTrafficService(clock, fake.client());
    private final V1SecretStore secrets = new V1SecretStore(fake.client(),
        SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32])));
    private final AccountPoolService pools = new AccountPoolService(fake.client(), secrets, clock, PoolAdmission.defaults(), "test-node");
    private WebTestClient guest;
    private WebTestClient alice;
    private WebTestClient bob;
    private boolean inlinePlaylist;
    private int upstreamCalls;
    private WebTestClient admin;
    private static final String POLICY = "/providers/netease/policy";

    @BeforeEach
    void setUp() {
        var registry = new ProviderRegistry(List.of(new NeteaseProvider(this::upstream, clock)));
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override
            public Mono<Network> network() {
                return Mono.just(Network.DEFAULT);
            }
        };
        var access = new MusicAccessService(registry, pools, secrets, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var limiter = new RateLimiter(1024, clock);
        var front = new MusicFrontstageRouter(registry, pools, access,
            new MediaProxyHandler(access, guard, settings, this::upstream, fake.client(), traffic),
            guard, settings, limiter, fake.client());
        var uc = new MusicUcEndpoint(registry, pools, secrets, fake.client(), access, guard, clock, "test-node", settings, limiter,
            new byte[32]);
        var router = front.musicV1Routes().and(uc.endpoint());
        guest = WebTestClient.bindToRouterFunction(router).build();
        alice = bind("alice", router);
        bob = bind("bob", router);
        var console = new MusicConsoleEndpoint(registry, pools, secrets, fake.client(), access, null, guard, clock, null, settings);
        var auth = new UsernamePasswordAuthenticationToken("alice", "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        admin = WebTestClient.bindToRouterFunction(console.endpoint())
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
            .build();
    }

    @Test
    void playlistTracksKeepCloudIdsForTheOwnerAndFilterThemFromPublicReads() {
        String catalog = "/music/v1/catalog/" + ref(ResourceKind.PLAYLIST, "52");
        alice.get().uri(catalog + "?limit=4&" + BINDING).exchange().expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().jsonPath("$.tracks[*].ref.kind").isEqualTo(List.of("TRACK", "CLOUD_TRACK", "CLOUD_TRACK", "CLOUD_TRACK"))
            .jsonPath("$.tracks[*].ref.itemId").isEqualTo(List.of("101", "201", "302", "203"))
            .jsonPath("$.tracks[0].album.ref.itemId").isEqualTo("8")
            .jsonPath("$.tracks[2].durationMs").isEqualTo(1234)
            .jsonPath("$.total").isEqualTo(5).jsonPath("$.nextOffset").isEqualTo(4).jsonPath("$.hasMore").isEqualTo(true);

        for (var reader : List.of(guest, bob)) {
            reader.get().uri(catalog + "?limit=4").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.tracks[*].ref.kind").isEqualTo(List.of("TRACK"))
                .jsonPath("$.tracks[*].ref.itemId").isEqualTo(List.of("101"))
                .jsonPath("$.nextOffset").isEqualTo(4).jsonPath("$.hasMore").isEqualTo(true);
        }
    }

    @Test
    void privatePlaylistCanReturnCloudUploadsInItsInlineRows() {
        inlinePlaylist = true;
        String privateCatalog = "/music/v1/catalog/" + ref(ResourceKind.PLAYLIST, "53");
        alice.get().uri(privateCatalog + "?" + BINDING).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.tracks[*].ref.itemId").isEqualTo(List.of("101", "201", "302", "203"))
            .jsonPath("$.tracks[*].ref.kind").isEqualTo(List.of("TRACK", "CLOUD_TRACK", "CLOUD_TRACK", "CLOUD_TRACK"));
        guest.get().uri(privateCatalog).exchange().expectStatus().isNotFound();
        bob.get().uri(privateCatalog).exchange().expectStatus().isNotFound();
    }

    @Test
    void recentAndListeningRankKeepPrivateVariantsAndRankingCounts() {
        alice.get().uri(ME + "recent?" + BINDING).exchange().expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().jsonPath("$.items[*].ref.itemId").isEqualTo(List.of("201", "302", "203", "101"))
            .jsonPath("$.items[*].ref.kind").isEqualTo(List.of("CLOUD_TRACK", "CLOUD_TRACK", "CLOUD_TRACK", "TRACK"));
        alice.get().uri(ME + "listening-rank-tracks?range=week&limit=2&" + BINDING).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.items[*].ref.kind").isEqualTo(List.of("CLOUD_TRACK", "TRACK"))
            .jsonPath("$.items[*].ref.itemId").isEqualTo(List.of("302", "101"))
            .jsonPath("$.items[*].metadata.listenCount").isEqualTo(List.of(19, 3))
            .jsonPath("$.nextOffset").isEqualTo(2).jsonPath("$.total").isEqualTo(3).jsonPath("$.hasMore").isEqualTo(true);
        guest.get().uri(ME + "recent").exchange().expectStatus().isUnauthorized();
        bob.get().uri(ME + "listening-rank-tracks?range=week&" + BINDING).exchange().expectStatus().isUnauthorized();
    }

    @Test
    void cloudRefUsesTheOwnersCloudDetailLyricsAndRevocableMedia() throws IOException {
        String catalog = "/music/v1/catalog/";
        String upload = ref(ResourceKind.CLOUD_TRACK, "302");
        alice.get().uri(catalog + upload + "?" + BINDING).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.ref.itemId").isEqualTo("302").jsonPath("$.ref.kind").isEqualTo("CLOUD_TRACK");
        alice.get().uri("/music/v1/lyrics/" + upload + "?" + BINDING).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.trackRef.itemId").isEqualTo("302").jsonPath("$.tracks[0].fallbackText").isEqualTo("合成歌词");
        guest.get().uri(catalog + upload).exchange().expectStatus().isUnauthorized();
        bob.get().uri(catalog + upload + "?" + BINDING).exchange().expectStatus().isUnauthorized();
        bob.get().uri(catalog + upload).exchange().expectStatus().isNotFound();

        String path = "/music/v1/play/" + upload;
        var playback = alice.get().uri(path + "?" + BINDING).exchange().expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().jsonPath("$.deliveryType").isEqualTo("proxy").jsonPath("$.revocable").isEqualTo(true).returnResult();
        String media = new ObjectMapper().readTree(playback.getResponseBody()).path("url").asText();
        assertThat(media).startsWith("/music/v1/media/");
        ResourceRef ticketRef = ResourceRefCodec.decode(URI.create(media).getPath().substring("/music/v1/media/".length()));
        assertThat(ticketRef.kind()).isEqualTo(ResourceKind.MEDIA);
        assertThat(ticketRef.itemId()).startsWith("cloud:302:");
        assertThat(traffic.snapshot().block().items()).isEmpty();
        alice.get().uri(media).header(HttpHeaders.RANGE, "bytes=0-3").exchange()
            .expectStatus().isEqualTo(206).expectHeader().valueEquals(HttpHeaders.CONTENT_RANGE, "bytes 0-3/10")
            .expectBody(byte[].class).isEqualTo(new byte[] {1, 2, 3, 4});
        bob.get().uri(media).header(HttpHeaders.RANGE, "bytes=0-3").exchange().expectStatus().isForbidden();
        assertThat(traffic.snapshot().block().items()).singleElement().satisfies(row -> {
            assertThat(row.provider()).isEqualTo(PROVIDER);
            assertThat(row.kind()).isEqualTo("CLOUD");
            assertThat(row.todayBytes()).isEqualTo(4);
            assertThat(row.monthBytes()).isEqualTo(4);
            assertThat(row.recentBytes().getLast()).isEqualTo(4);
        });
    }

    @Test
    void ordinaryCatalogAndPlaybackDoNotTreatAnExplicitCloudSourceAsPublic() {
        String catalog = "/music/v1/catalog/";
        guest.get().uri(catalog + ref(ResourceKind.TRACK, "101")).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.ref.kind").isEqualTo("TRACK");
        guest.get().uri("/music/v1/search/netease?q=fixture").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.tracks.items[*].ref.itemId").isEqualTo(List.of("101"));
        String wrongKind = ref(ResourceKind.TRACK, "203");
        guest.get().uri(catalog + wrongKind).exchange().expectStatus().isNotFound();
        alice.get().uri(catalog + wrongKind + "?" + BINDING).exchange().expectStatus().isNotFound();
        alice.get().uri("/music/v1/play/" + wrongKind + "?" + BINDING).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.status").isEqualTo("UNAVAILABLE").jsonPath("$.url").doesNotExist();
    }

    @Test
    void cloudCardUsesTheViewersOwnBindingAndStaysPrivate() {
        String card = "/music/v1/cards/" + ref(ResourceKind.CLOUD_TRACK, "302");
        alice.get().uri(card + "?" + BINDING).exchange().expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().jsonPath("$.type").isEqualTo("song").jsonPath("$.id").isEqualTo("302");
        guest.get().uri(card).exchange().expectStatus().isUnauthorized();
        bob.get().uri(card).exchange().expectStatus().isNotFound();
        bob.get().uri(card + "?" + BINDING).exchange().expectStatus().isUnauthorized();
    }

    @Test
    void cloudSwitchStopsNewAndIssuedPlaybackButDoesNotDisableBrowsingOrOrdinaryTracks() throws IOException {
        String upload = ref(ResourceKind.CLOUD_TRACK, "302");
        String play = "/music/v1/play/" + upload + "?" + BINDING;
        admin.get().uri(POLICY).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.cloudPlaybackEnabled").isEqualTo(true);
        var bytes = alice.get().uri(play).exchange().expectStatus().isOk().expectBody().returnResult().getResponseBody();
        String media = new ObjectMapper().readTree(bytes).path("url").asText();
        var firstVersion = pools.getOrCreatePool(PROVIDER).block().getMetadata().getVersion();
        updateCloud(false, firstVersion).expectStatus().isOk();
        updateCloud(true, firstVersion).expectStatus().isEqualTo(409);
        alice.get().uri("/music/v1/providers").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].cloudPlaybackEnabled").isEqualTo(false)
            .jsonPath("$.items[0].cloudTrackDelivery").isEqualTo("PROXY")
            .jsonPath("$.items[0].trackDelivery").isEqualTo("DIRECT");
        int before = upstreamCalls;
        alice.get().uri(play).exchange().expectStatus().isForbidden().expectBody()
            .jsonPath("$.error").isEqualTo("cloud_playback_disabled");
        alice.get().uri(media).header(HttpHeaders.RANGE, "bytes=0-3").exchange().expectStatus().isForbidden();
        assertThat(upstreamCalls).isEqualTo(before);
        alice.get().uri("/music/v1/catalog/" + upload + "?" + BINDING).exchange().expectStatus().isOk();
        alice.get().uri("/music/v1/lyrics/" + upload + "?" + BINDING).exchange().expectStatus().isOk();
        alice.get().uri("/music/v1/play/" + ref(ResourceKind.TRACK, "101") + "?" + BINDING)
            .exchange().expectStatus().isOk().expectBody().jsonPath("$.deliveryType").isEqualTo("direct");
        updateCloud(true, pools.getOrCreatePool(PROVIDER).block().getMetadata().getVersion()).expectStatus().isOk();
        alice.get().uri(media).header(HttpHeaders.RANGE, "bytes=0-3").exchange().expectStatus().isForbidden();
        alice.get().uri(play).exchange().expectStatus().isOk().expectBody().jsonPath("$.deliveryType").isEqualTo("proxy");
        assertThat(traffic.snapshot().block().items()).isEmpty();
    }

    @Test
    void cloudSwitchRejectsMalformedChangesAndSurvivesOlderPolicyClients() {
        var version = pools.getOrCreatePool(PROVIDER).block().getMetadata().getVersion();
        updateCloud("false", version).expectStatus().isBadRequest();
        admin.put().uri(POLICY).header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("cloudPlaybackEnabled", false)).exchange().expectStatus().isBadRequest();
        updateCloud(false, version).expectStatus().isOk();
        admin.put().uri(POLICY).header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("bindMode", "AUTHENTICATED")).exchange().expectStatus().isOk();
        admin.get().uri(POLICY).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.cloudPlaybackEnabled").isEqualTo(false);
    }

    private WebTestClient.ResponseSpec updateCloud(Object value, long version) {
        return admin.put().uri(POLICY).header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("cloudPlaybackEnabled", value, "expectedPoolVersion", version,
                "enabled", true, "publicReadMode", "ALL", "publicReadRoles", List.of(),
                "bindMode", "AUTHENTICATED", "bindRoles", List.of(), "libraryWriteMode", "INHERIT_BIND"))
            .exchange();
    }

    private WebTestClient bind(String username, RouterFunction<ServerResponse> router) {
        var user = new User();
        var metadata = new Metadata();
        metadata.setName(username);
        metadata.setCreationTimestamp(NOW);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        fake.client().create(user).block();
        String owner = AccountPoolService.deriveOwnerKey(user);
        String secretName = "fixture-" + username;
        secrets.createImmutable(new V1SecretStore.SecretMeta(secretName, PROVIDER, "cred", owner, null, null, false, null),
            Map.of("cookie", "MUSIC_U=fixture-" + username)).block();
        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setPublicReadMode(AudiencePolicy.Mode.ALL);
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName(secretName);
        binding.setBindingId(username + "-binding");
        pool.getSpec().getBindings().put(owner, binding);
        fake.client().update(pool).block();
        var auth = new UsernamePasswordAuthenticationToken(username, "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        return WebTestClient.bindToRouterFunction(router)
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
            .build();
    }

    private Mono<SafeHttpClient.Response> upstream(SafeHttpClient.Request request) {
        upstreamCalls++;
        String endpoint = URI.create(request.url()).getPath();
        boolean owner = request.headers().getOrDefault("Cookie", List.of()).stream()
            .anyMatch(cookie -> cookie.contains("MUSIC_U=fixture-alice"));
        if ("/clip.mp3".equals(endpoint)) {
            assertThat(request.headers()).containsEntry("Range", List.of("bytes=0-3")).doesNotContainKey("Cookie");
            return Mono.just(new SafeHttpClient.Response(206, Map.of(
                HttpHeaders.CONTENT_TYPE, List.of("audio/mpeg"), HttpHeaders.CONTENT_RANGE, List.of("bytes 0-3/10")),
                new byte[] {1, 2, 3, 4}));
        }
        String body = switch (endpoint) {
            case "/weapi/register/anonimous" -> "{\"code\":200,\"musicA\":\"guest-fixture\"}";
            case "/weapi/w/nuser/account/get" -> "{\"code\":200,\"account\":{\"id\":" + (owner ? 17 : 18) + "}}";
            case "/weapi/v6/playlist/detail" -> inlinePlaylist
                ? """
                    {"code":200,"playlist":{"id":53,"privacy":10,"userId":17,"tracks":[%s]}}
                    """.formatted(INLINE_SONGS)
                : """
                    {"code":200,"playlist":{"id":52,"privacy":0,"userId":17,
                        "trackIds":[{"id":101},{"id":201},{"id":202},{"id":203},{"id":204}]}}
                    """;
            case "/weapi/v3/song/detail" -> "{\"code\":200,\"songs\":[" + String.join(",", MATCHED, CLOUD_SOURCE, CATALOG, UPLOAD) + "]}";
            case "/eapi/cloudsearch/pc" -> """
                {"code":200,"result":{"songs":[%s],"songCount":4}}
                """.formatted(INLINE_SONGS);
            case "/weapi/play-record/song/list" -> """
                {"code":200,"data":{"list":[{"data":%s},{"song":%s},{"data":%s},{"song":%s}]}}
                """.formatted(UPLOAD, MATCHED, CLOUD_SOURCE, CATALOG);
            case "/weapi/v1/play/record" -> """
                {"code":200,"weekData":[{"song":%s,"playCount":19},{"song":%s,"playCount":3},{"song":%s,"playCount":1}]}
                """.formatted(MATCHED, CATALOG, CLOUD_SOURCE);
            case "/weapi/v1/cloud/get/byids" -> owner
                ? "{\"code\":200,\"data\":[" + MATCHED + "]}" : "{\"code\":200,\"data\":[]}";
            case "/eapi/cloud/lyric/get" -> "{\"code\":200,\"lrc\":{\"lyric\":\"[00:00.00]合成歌词\"}}";
            case "/eapi/song/enhance/player/url/v1" -> """
                {"code":200,"data":[{"code":200,"url":"https://m701.music.126.net/clip.mp3","type":"mp3"}]}
                """;
            default -> throw new AssertionError("Unexpected fixture endpoint: " + endpoint);
        };
        return Mono.just(new SafeHttpClient.Response(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    private static String ref(ResourceKind kind, String id) {
        return ResourceRefCodec.encode(new ResourceRef(PROVIDER, null, kind, id));
    }
}
