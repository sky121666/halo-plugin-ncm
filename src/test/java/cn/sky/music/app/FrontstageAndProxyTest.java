package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.legacy.LegacyNcmCardAdapter;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * 端到端 WebFlux 路由、Base64URL 特殊字符往返、Showcase 关闭后 Range 立即失效、
 * SVG 封面拦截、重复单值参数拒绝与旧版网易云分享链接兼容测试。
 */
class FrontstageAndProxyTest {

    private static final String PLAYLIST_ID = "pl/1+a:b";
    private static final String FIRST_TRACK = "tr/1%2F+a:b";
    private static final SafeHttpClient.Response AUDIO = new SafeHttpClient.Response(206,
        Map.of("Content-Type", List.of("audio/mpeg"), "Content-Range", List.of("bytes 0-3/100")),
        new byte[] {1, 2, 3, 4});
    private static final SafeHttpClient.Response PNG = new SafeHttpClient.Response(200,
        Map.of("Content-Type", List.of("image/png")), Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aCH4AAAAASUVORK5CYII="));

    private FakeExtensionClient fake;
    private AccountPoolService poolService;
    private V1SecretStore secretStore;
    private MusicAccessService access;
    private WebTestClient web;
    private AtomicReference<SafeHttpClient.Response> nextUpstreamResp;
    private final Map<String, Mono<SafeHttpClient.Response>> playlists = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-08T12:00:00Z"));
    private final MusicProvider.MusicClock clock = now::get;
    private ProviderRegistry registry;
    private MediaTicketService tickets;
    private SafeHttpClient stubHttp;

    @BeforeEach
    void setUp() {
        fake = new FakeExtensionClient();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", key)));
        poolService = new AccountPoolService(fake.client(), secretStore, clock, PoolAdmission.defaults(), "node-1");

        nextUpstreamResp = new AtomicReference<>(AUDIO);

        stubHttp = req -> {
            if (req.url().contains("getPlaylist")) {
                return playlists.getOrDefault(req.serverId(), Mono.just(playlist("v1", FIRST_TRACK)));
            }
            if (req.url().contains("getSong")) {
                String rawId = UriComponentsBuilder.fromUriString(req.url()).build().getQueryParams().getFirst("id");
                String id = URLDecoder.decode(rawId, StandardCharsets.UTF_8);
                return Mono.just(jsonResponse("""
                    {"subsonic-response":{"status":"ok","song":{"id":"%s","suffix":"mp3","contentType":"audio/mpeg","bitRate":320}}}
                    """.formatted(id)));
            }
            return Mono.just(nextUpstreamResp.get());
        };

        registry = new ProviderRegistry(List.of(new SubsonicProvider(stubHttp, clock)));
        tickets = new MediaTicketService(MediaTicketService.randomKey(), clock);
        access = new MusicAccessService(registry, poolService, secretStore, fake.client(), tickets, clock);
        web = frontend(access);
    }

    private WebTestClient frontend(MusicAccessService access) {
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override public Mono<Frontstage> frontstage() { return Mono.just(Frontstage.DEFAULT); }
            @Override public Mono<Player> player() { return Mono.just(Player.DEFAULT); }
            @Override public Mono<Network> network() { return Mono.just(Network.DEFAULT); }
            @Override public Mono<Ai> ai() { return Mono.just(Ai.DEFAULT); }
        };
        var proxy = new MediaProxyHandler(access, guard, settings, stubHttp);
        var front = new MusicFrontstageRouter(registry, poolService, access, proxy, guard, settings, new RateLimiter(1024, clock), fake.client());
        var legacy = new LegacyNcmCardAdapter(front);

        return WebTestClient.bindToRouterFunction(
            front.musicV1Routes().and(legacy.legacyNcmRoutes()).and(front.musicSpaRoutes())).build();
    }

    private WebTestClient coldFrontend() {
        return frontend(new MusicAccessService(registry, poolService, secretStore, fake.client(), tickets, clock));
    }

    @Test
    void showcaseRangeSeekImmediatelyFailsAfterShowcaseDisabledAndBlocksSvgAndMultiRange() {
        String srvId = UUID.randomUUID().toString();
        registerShowcase(srvId);
        publishPlaylist(srvId);

        // 1. 含 / + : 的 Base64URL 歌单往返，自动登记子资源白名单并返回 Cache-Control: no-store
        String plRef = encoded(srvId, ResourceKind.PLAYLIST, PLAYLIST_ID);
        web.get().uri("/music/v1/catalog/" + plRef)
            .exchange()
            .expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store");

        // 2. 获取曲目播放票据（含 / % + : 的不透明 ID）
        String trRef = encoded(srvId, ResourceKind.TRACK, FIRST_TRACK);
        @SuppressWarnings("unchecked")
        Map<String, Object> playBody = web.get().uri("/music/v1/play/" + trRef)
            .exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
        assertThat(playBody).isNotNull();
        assertThat(playBody.get("deliveryType")).isEqualTo("proxy");
        String proxyUrl = (String) playBody.get("url");

        // 3. 合法单 Range 拖动成功返回 206 + no-store
        web.get().uri(proxyUrl)
            .header(HttpHeaders.RANGE, "bytes=0-3")
            .exchange()
            .expectStatus().isEqualTo(206)
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff");

        // 4. 多区间 Range 拒绝 416
        web.get().uri(proxyUrl)
            .header(HttpHeaders.RANGE, "bytes=0-3,5-8")
            .exchange()
            .expectStatus().isEqualTo(416);

        nextUpstreamResp.set(new SafeHttpClient.Response(403, Map.of(), new byte[0]));
        web.get().uri(proxyUrl).exchange().expectStatus().isForbidden()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectBody().jsonPath("$.error").isEqualTo("forbidden");
        nextUpstreamResp.set(new SafeHttpClient.Response(429, Map.of(HttpHeaders.RETRY_AFTER, List.of("15")), new byte[0]));
        web.get().uri(proxyUrl).exchange().expectStatus().isEqualTo(429)
            .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "15")
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectBody().jsonPath("$.error").isEqualTo("rate_limited");

        // 5. 伪装成 image/png 的 SVG 封面拒绝 415
        ResourceRef covRef = new ResourceRef("subsonic", srvId, ResourceKind.COVER, "cov-1");
        var auth = access.resolvePlaybackOrRead("subsonic", srvId, RequestGuard.ResolvedCaller.anonymous(), false, true, covRef).block();
        String covTicket = access.issueMediaTicket(auth, covRef);
        nextUpstreamResp.set(new SafeHttpClient.Response(200,
            Map.of("Content-Type", List.of("image/png")),
            "<svg onload=alert(1)>".getBytes(StandardCharsets.UTF_8)));
        web.get().uri("/music/v1/media/" + ResourceRefCodec.encode(covRef) + "?ticket=" + covTicket)
            .exchange()
            .expectStatus().isEqualTo(415);

        // 6. 关闭 Showcase 后，拿着同一张未过期票据再次拖动 Range 必须立即 403！
        poolService.disableShowcase("subsonic", srvId).block();
        access.clearShowcasePublishedItems(srvId);
        nextUpstreamResp.set(new SafeHttpClient.Response(206,
            Map.of("Content-Type", List.of("audio/mpeg"), "Content-Range", List.of("bytes 4-7/100")),
            new byte[] {5, 6, 7, 8}));
        web.get().uri(proxyUrl)
            .header(HttpHeaders.RANGE, "bytes=4-7")
            .exchange()
            .expectStatus().isForbidden();
    }

    @Test
    void showcaseKeepsAudioAndCoversFromBothPages() {
        String serverId = "paged-nas";
        registerShowcase(serverId);
        publishPlaylist(serverId);
        String[] tracks = IntStream.rangeClosed(0, 20).mapToObj(i -> "track-" + i).toArray(String[]::new);
        playlists.put(serverId, Mono.just(playlist("v1", tracks)));

        TrackCovers firstCovers = readTrackCovers(serverId, 0);
        String firstAudio = playUrl(serverId, "track-0");
        assertAudioReadable(firstAudio);
        assertCoversReadable(firstCovers);

        TrackCovers secondCovers = readTrackCovers(serverId, 20);
        String secondAudio = playUrl(serverId, "track-20");
        assertAudioReadable(firstAudio);
        assertCoversReadable(firstCovers);
        assertAudioReadable(secondAudio);
        assertCoversReadable(secondCovers);

        // 卡片只读首 20 条，空末页也同属一个快照。
        Map<?, ?> card = web.get().uri("/music/v1/cards/" + encoded(serverId, ResourceKind.PLAYLIST, PLAYLIST_ID))
            .exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
        assertThat(card).isNotNull();
        assertThat((List<?>) card.get("tracks")).hasSize(20);
        assertCoverReadable((String) card.get("coverUrl"));
        web.get().uri(catalogUrl(serverId, 21, 1)).exchange()
            .expectStatus().isOk().expectBody().jsonPath("$.tracks").isEmpty();
        assertAudioReadable(secondAudio);
        assertCoversReadable(secondCovers);
    }

    @Test
    void coldShowcaseReplicaFollowsPagesPastTheFirstFiveHundred() {
        String serverId = "cold-nas";
        registerShowcase(serverId);
        publishPlaylist(serverId);
        String[] tracks = IntStream.rangeClosed(0, 500).mapToObj(i -> "track-" + i).toArray(String[]::new);
        playlists.put(serverId, Mono.just(playlist("v1", tracks)));
        TrackCovers covers = readTrackCovers(serverId, 500);
        String audio = playUrl(serverId, "track-500");

        web = coldFrontend();
        assertAudioReadable(audio);
        assertCoversReadable(covers);
    }

    @Test
    void concurrentPagesOfTheSameRevisionCanArriveInEitherOrder() throws Exception {
        String serverId = "concurrent-nas";
        registerShowcase(serverId);
        publishPlaylist(serverId);
        playlists.put(serverId, Mono.just(playlist("v0", "previous-track")));
        readTrackCovers(serverId, 0);
        var fixture = playlist("v1", FIRST_TRACK, "second-track");
        var firstPage = requestSlowPage(serverId, 0);
        playlists.put(serverId, Mono.just(fixture));
        TrackCovers secondCovers = readTrackCovers(serverId, 1);
        TrackCovers firstCovers = firstPage.complete(fixture);
        playlists.put(serverId, Mono.error(new AssertionError("Both observed pages should already be in scope")));

        assertAudioReadable(playUrl(serverId, FIRST_TRACK));
        assertCoversReadable(firstCovers);
        assertAudioReadable(playUrl(serverId, "second-track"));
        assertCoversReadable(secondCovers);
    }

    @Test
    void readingNewRevisionRevokesRemovedRowsAndAnOldReplyCannotRestoreThem() throws Exception {
        String serverId = "revised-nas";
        registerShowcase(serverId);
        publishPlaylist(serverId);
        var previous = playlist("v1", FIRST_TRACK, "removed-track");
        playlists.put(serverId, Mono.just(previous));
        TrackCovers removedCovers = readTrackCovers(serverId, 1);
        String removedAudio = playUrl(serverId, "removed-track");
        var delayedPage = requestSlowPage(serverId, 1);

        playlists.put(serverId, Mono.just(playlist("v2", FIRST_TRACK, "replacement")));
        TrackCovers retainedCovers = readTrackCovers(serverId, 0);
        delayedPage.complete(previous);

        assertShowcaseRevoked(removedAudio, removedCovers);
        assertAudioReadable(playUrl(serverId, FIRST_TRACK));
        assertCoversReadable(retainedCovers);
    }

    @Test
    void withdrawingRepublishingAndDeletingTheSameFeaturedRecordRevokesOldRows() throws Exception {
        String serverId = "republished-nas";
        registerShowcase(serverId);
        FeaturedPlaylist featured = publishPlaylist(serverId);
        var previous = playlist("v1", FIRST_TRACK, "removed-track");
        playlists.put(serverId, Mono.just(previous));
        TrackCovers oldCovers = readTrackCovers(serverId, 1);
        String oldAudio = playUrl(serverId, "removed-track");
        var delayedPage = requestSlowPage(serverId, 1);

        // 持久化更新模拟另一副本，热节点不会收到本地 evict 调用。
        featured.getSpec().setPublished(false);
        featured = fake.client().update(featured).block();
        assertShowcaseRevoked(oldAudio, oldCovers);
        featured.getSpec().setPublished(true);
        featured = fake.client().update(featured).block();
        playlists.put(serverId, Mono.just(playlist("v1", FIRST_TRACK, "replacement")));
        TrackCovers newCovers = readTrackCovers(serverId, 0);
        String newAudio = playUrl(serverId, FIRST_TRACK);
        delayedPage.complete(previous);

        assertShowcaseRevoked(oldAudio, oldCovers);
        assertAudioReadable(newAudio);
        assertCoversReadable(newCovers);
        fake.setSoftDeleteMode(true);
        fake.client().delete(featured).block();
        assertShowcaseRevoked(newAudio, newCovers);
        web.get().uri(catalogUrl(serverId, 0, 1)).exchange().expectStatus().isForbidden();
    }

    @Test
    void aColdMediaRequestThatStartedBeforeRepublicationCannotAuthorizeTheOldItem() throws Exception {
        String serverId = "cold-republished-nas";
        registerShowcase(serverId);
        var oldPublication = publishPlaylist(serverId);
        readTrackCovers(serverId, 0);
        String audio = playUrl(serverId, FIRST_TRACK);

        web = coldFrontend();
        var subscribed = new CountDownLatch(1);
        var upstream = Sinks.<SafeHttpClient.Response>one();
        playlists.put(serverId, upstream.asMono().doOnSubscribe(ignored -> subscribed.countDown()));
        var pending = CompletableFuture.runAsync(() -> web.get().uri(audio)
            .header(HttpHeaders.RANGE, "bytes=0-3").exchange().expectStatus().isForbidden());
        assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();

        fake.client().delete(oldPublication).block();
        publishPlaylist(serverId);
        playlists.put(serverId, Mono.just(playlist("v1", "replacement")));
        assertThat(upstream.tryEmitValue(playlist("v1", FIRST_TRACK))).isEqualTo(Sinks.EmitResult.OK);
        pending.get(5, TimeUnit.SECONDS);

        assertAudioReadable(playUrl(serverId, "replacement"));
    }

    @Test
    void rotatingShowcaseCredentialsDoesNotReuseOrRestorePriorMembership() throws Exception {
        String serverId = "rotated-nas";
        registerShowcase(serverId);
        publishPlaylist(serverId);
        var previous = playlist("v1", FIRST_TRACK, "removed-track");
        playlists.put(serverId, Mono.just(previous));
        TrackCovers oldCovers = readTrackCovers(serverId, 1);
        String oldAudio = playUrl(serverId, "removed-track");
        var delayedPage = requestSlowPage(serverId, 1);

        bindShowcase(serverId);
        playlists.put(serverId, Mono.just(playlist("v1", FIRST_TRACK, "replacement")));
        TrackCovers newCovers = readTrackCovers(serverId, 0);
        delayedPage.complete(previous);

        assertShowcaseRevoked(oldAudio, oldCovers);
        web.get().uri("/music/v1/play/" + encoded(serverId, ResourceKind.TRACK, "removed-track"))
            .exchange().expectStatus().isForbidden();
        assertAudioReadable(playUrl(serverId, FIRST_TRACK));
        assertCoversReadable(newCovers);
    }

    @Test
    void theSamePlaylistIdOnDifferentServersHasIndependentMembership() {
        String firstServer = "nas-a";
        String secondServer = "nas-b";
        for (String serverId : List.of(firstServer, secondServer)) {
            registerShowcase(serverId);
            publishPlaylist(serverId);
            playlists.put(serverId, Mono.just(playlist("v1", FIRST_TRACK, "only-" + serverId)));
        }
        TrackCovers firstCovers = readTrackCovers(firstServer, 1);
        String firstAudio = playUrl(firstServer, "only-" + firstServer);
        TrackCovers secondCovers = readTrackCovers(secondServer, 1);
        String secondAudio = playUrl(secondServer, "only-" + secondServer);

        assertAudioReadable(firstAudio);
        assertCoversReadable(firstCovers);
        assertAudioReadable(secondAudio);
        assertCoversReadable(secondCovers);
        web.get().uri("/music/v1/play/" + encoded(secondServer, ResourceKind.TRACK, "only-" + firstServer))
            .exchange().expectStatus().isForbidden();
        poolService.retireServer("subsonic", firstServer).block();
        web.get().uri(firstAudio).header(HttpHeaders.RANGE, "bytes=0-3").exchange().expectStatus().isEqualTo(410);
        // 退役会推进全音源的池 epoch，另一服务凭当前授权重新签票后仍可用。
        assertShowcaseRevoked(secondAudio, secondCovers);
        assertAudioReadable(playUrl(secondServer, "only-" + secondServer));
        assertCoversReadable(readTrackCovers(secondServer, 1));
    }

    @Test
    void unversionedPlaylistChangesInvalidateAnOverlappingReadAndUnobservedRowsExpire() {
        String serverId = "unversioned-nas";
        registerShowcase(serverId);
        publishPlaylist(serverId);
        playlists.put(serverId, Mono.just(playlist("", FIRST_TRACK, "removed-track")));
        TrackCovers firstCovers = readTrackCovers(serverId, 0);
        String firstAudio = playUrl(serverId, FIRST_TRACK);
        TrackCovers removedCovers = readTrackCovers(serverId, 1);
        String removedAudio = playUrl(serverId, "removed-track");
        assertAudioReadable(firstAudio);

        playlists.put(serverId, Mono.just(playlist("", FIRST_TRACK, "replacement")));
        readTrackCovers(serverId, 1);
        assertShowcaseRevoked(removedAudio, removedCovers);

        playlists.put(serverId, Mono.just(playlist("", "new-first-track", "replacement")));
        now.updateAndGet(instant -> instant.plusSeconds(61));
        assertShowcaseRevoked(firstAudio, firstCovers);
    }

    @Test
    void aVerifiedUpstreamPlaylistDeletionRevokesTheSnapshotImmediately() {
        String serverId = "deleted-nas";
        registerShowcase(serverId);
        publishPlaylist(serverId);
        TrackCovers covers = readTrackCovers(serverId, 0);
        String audio = playUrl(serverId, FIRST_TRACK);
        playlists.put(serverId, Mono.just(new SafeHttpClient.Response(404, Map.of(), new byte[0])));

        web.get().uri(catalogUrl(serverId, 0, 1)).exchange().expectStatus().isNotFound();
        assertShowcaseRevoked(audio, covers);
    }

    private void registerShowcase(String serverId) {
        var spec = new ServerDefinition.Spec();
        spec.setDisplayName("NAS");
        spec.setBaseUrl("https://nas.example.test");
        fake.client().create(ServerDefinition.create("subsonic", serverId, spec)).block();
        poolService.registerServer("subsonic", serverId).block();
        bindShowcase(serverId);
    }

    private void bindShowcase(String serverId) {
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

    private record TrackCovers(String cover, String avatar) {
    }

    private record PendingPage(Sinks.One<SafeHttpClient.Response> upstream, CompletableFuture<TrackCovers> result) {
        private TrackCovers complete(SafeHttpClient.Response response) throws Exception {
            assertThat(upstream.tryEmitValue(response)).isEqualTo(Sinks.EmitResult.OK);
            return result.get(5, TimeUnit.SECONDS);
        }
    }

    private PendingPage requestSlowPage(String serverId, int offset) throws InterruptedException {
        var subscribed = new CountDownLatch(1);
        var upstream = Sinks.<SafeHttpClient.Response>one();
        playlists.put(serverId, upstream.asMono().doOnSubscribe(ignored -> subscribed.countDown()));
        var result = CompletableFuture.supplyAsync(() -> readTrackCovers(serverId, offset));
        assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
        return new PendingPage(upstream, result);
    }

    private TrackCovers readTrackCovers(String serverId, int offset) {
        Map<?, ?> body = web.get().uri(catalogUrl(serverId, offset, 1)).exchange()
            .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
        assertThat(body).isNotNull();
        var tracks = (List<?>) body.get("tracks");
        assertThat(tracks).hasSize(1);
        var track = (Map<?, ?>) tracks.getFirst();
        var artist = (Map<?, ?>) ((List<?>) track.get("artists")).getFirst();
        return new TrackCovers((String) track.get("coverUrl"), (String) artist.get("avatarUrl"));
    }

    private static String catalogUrl(String serverId, int offset, int limit) {
        return "/music/v1/catalog/" + encoded(serverId, ResourceKind.PLAYLIST, PLAYLIST_ID)
            + "?offset=" + offset + "&limit=" + limit;
    }

    private static String encoded(String serverId, ResourceKind kind, String id) {
        return ResourceRefCodec.encode(new ResourceRef("subsonic", serverId, kind, id));
    }

    private String playUrl(String serverId, String trackId) {
        Map<?, ?> body = web.get().uri("/music/v1/play/" + encoded(serverId, ResourceKind.TRACK, trackId)).exchange()
            .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
        assertThat(body).isNotNull();
        return (String) body.get("url");
    }

    private void assertAudioReadable(String url) {
        nextUpstreamResp.set(AUDIO);
        web.get().uri(url).header(HttpHeaders.RANGE, "bytes=0-3").exchange()
            .expectStatus().isEqualTo(206).expectBody(byte[].class).isEqualTo(AUDIO.body());
    }

    private void assertCoverReadable(String url) {
        nextUpstreamResp.set(PNG);
        web.get().uri(url).exchange().expectStatus().isOk()
            .expectHeader().contentType("image/png").expectBody(byte[].class).isEqualTo(PNG.body());
    }

    private void assertCoversReadable(TrackCovers covers) {
        assertCoverReadable(covers.cover());
        assertCoverReadable(covers.avatar());
    }

    private void assertShowcaseRevoked(String audio, TrackCovers covers) {
        web.get().uri(audio).header(HttpHeaders.RANGE, "bytes=0-3").exchange().expectStatus().isForbidden();
        web.get().uri(covers.cover()).exchange().expectStatus().isForbidden();
        web.get().uri(covers.avatar()).exchange().expectStatus().isForbidden();
    }

    private static SafeHttpClient.Response playlist(String revision, String... trackIds) {
        var tracks = new ArrayList<String>();
        for (String trackId : trackIds) {
            String cover = FIRST_TRACK.equals(trackId) ? "cov-1" : "cover-" + trackId;
            tracks.add("""
                {"id":"%s","title":"Song","duration":60,"coverArt":"%s",
                "artists":[{"id":"artist-%s","name":"Artist","coverArt":"avatar-%s"}]}
                """.formatted(trackId, cover, trackId, trackId));
        }
        return jsonResponse("""
            {"subsonic-response":{"status":"ok","playlist":{"id":"%s","name":"Demo","coverArt":"playlist-cover",
            "changed":"%s","songCount":%d,"entry":[%s]}}}
            """.formatted(PLAYLIST_ID, revision, trackIds.length, String.join(",", tracks)));
    }

    private static SafeHttpClient.Response jsonResponse(String json) {
        return new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void json404NotSwallowedBySpaDuplicateSingleQueryRejectedAndLegacyShareRedirects() {
        web.get().uri("/music/v1/nonexistent")
            .exchange()
            .expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("not_found");

        web.get().uri("/music/v1/search/subsonic?q=a&q=b")
            .exchange()
            .expectStatus().isBadRequest()
            .expectBody().jsonPath("$.error").isEqualTo("invalid_argument");

        web.get().uri("/music/song/24381616")
            .exchange()
            .expectStatus().isEqualTo(301)
            .expectHeader().valueEquals(HttpHeaders.LOCATION, "/music/netease/track/24381616");

        web.get().uri("/music/playlist/999")
            .exchange()
            .expectStatus().isEqualTo(301)
            .expectHeader().valueEquals(HttpHeaders.LOCATION, "/music/netease/playlist/999");
    }

    @Test
    void playlistCardHandlesNullTrackTitleWithoutNullPointerException() {
        String serverId = "null-title-nas";
        registerShowcase(serverId);
        publishPlaylist(serverId);
        playlists.put(serverId, Mono.just(jsonResponse("""
            {"subsonic-response":{"status":"ok","playlist":{"id":"%s","name":"NullTitle","songCount":1,
            "entry":[{"id":"t-null","duration":42}]}}}
            """.formatted(PLAYLIST_ID))));

        web.get().uri("/music/v1/cards/" + encoded(serverId, ResourceKind.PLAYLIST, PLAYLIST_ID))
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.type").isEqualTo("playlist")
            .jsonPath("$.tracks[0].id").isEqualTo("t-null")
            .jsonPath("$.tracks[0].title").isEqualTo("");
    }
}
