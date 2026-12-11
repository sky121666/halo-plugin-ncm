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
import cn.sky.music.provider.qq.QqProvider;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class QqCatalogRouteTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final String TID = "7000000001";
    private static final String MID = "001FixtureMid1";
    private static final String ACCOUNT = "1000000000000000001";
    private static final String BINDING = "fixture-binding";
    private static final String EXPECTED = "?expectedBindingId=" + BINDING;
    private static final String PLAYLIST = catalog(ResourceKind.PLAYLIST, TID);
    private static final String ITEM = catalog(ResourceKind.TRACK, MID);
    private static final String PLAY = "/music/v1/play/" + ResourceRefCodec.encode(
        new ResourceRef("qq", null, ResourceKind.TRACK, MID));
    private static final String BATCH = "/music/v1/tracks/qq";
    private static final String BINDING_PARAM = "&expectedBindingId=" + BINDING;
    private SafeHttpClient upstream;
    private WebTestClient bound;
    private WebTestClient guest;
    private FakeExtensionClient fake;
    private AccountPoolService pools;

    @BeforeEach
    void setUp() {
        fake = new FakeExtensionClient();
        MusicProvider.MusicClock clock = () -> NOW;
        var client = fake.client();
        var secrets = new V1SecretStore(client, SecretBox.fromMasterKeys("test", Map.of("test", new byte[32])));
        pools = new AccountPoolService(client, secrets, clock, PoolAdmission.defaults(), "test-node");
        var qq = new QqProvider(request -> upstream.execute(request), clock, null);
        var registry = new ProviderRegistry(List.of(qq));
        var guard = new RequestGuard(client, null);
        var access = new MusicAccessService(registry, pools, secrets, client,
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var settings = new MusicSettings(null) {
            @Override
            public Mono<Network> network() {
                return Mono.just(Network.DEFAULT);
            }
        };
        var limiter = new RateLimiter(1024, clock);
        var proxy = new MediaProxyHandler(access, guard, settings, request -> Mono.error(new AssertionError("Unexpected media request")));
        var front = new MusicFrontstageRouter(registry, pools, access, proxy, guard, settings, limiter, client);
        var uc = new MusicUcEndpoint(registry, pools, secrets, client, access, guard, clock, "test-node", settings, limiter, new byte[32]);
        var router = front.musicV1Routes().and(uc.endpoint());

        var user = new User();
        var metadata = new Metadata();
        metadata.setName("alice");
        metadata.setCreationTimestamp(NOW);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        client.create(user).block();
        String owner = AccountPoolService.deriveOwnerKey(user);
        secrets.createImmutable(new V1SecretStore.SecretMeta("qq-fixture", "qq", "cred", owner, null, null, false, null),
            Map.of("uin", ACCOUNT, "musickey", "fixture-key", "encryptUin", "fixture-encrypted-owner")).block();
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName("qq-fixture");
        binding.setBindingId(BINDING);
        var pool = pools.getOrCreatePool("qq").block();
        pool.getSpec().setPublicReadMode(AudiencePolicy.Mode.ALL);
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        pool.getSpec().getBindings().put(owner, binding);
        client.update(pool).block();

        var auth = new UsernamePasswordAuthenticationToken("alice", "test",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        bound = WebTestClient.bindToRouterFunction(router).webFilter((exchange, chain) -> chain.filter(exchange)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).build();
        guest = WebTestClient.bindToRouterFunction(router).build();
    }

    @Test
    void publicPlaylistRemainsAvailableWhileTheSameCallersOwnedIndexIsRateLimited() {
        List<String> calls = new ArrayList<>();
        upstream = request -> {
            if (request.method().equals("GET")) {
                assertThat(request.url()).contains("fcg_ucc_getcdinfo_byids_cp.fcg").endsWith("&disstid=" + TID);
                assertThat(request.headers()).doesNotContainKey("Cookie");
                calls.add("public");
                return reply(200, """
                    {"code":0,"cdlist":[{"disstid":"%s","dir_show":1,"dissname":"Shared playlist","songnum":1,
                     "songlist":[{"id":624,"mid":"%s","name":"Shared track"}]}]}
                    """.formatted(TID, MID));
            }
            JsonNode payload = json(request.body());
            assertThat(payload.path("req_0").path("method").asText()).isEqualTo("GetPlaylistByUin");
            assertThat(payload.path("comm").path("qq").asText()).isEqualTo(ACCOUNT);
            calls.add("owned index");
            return reply(429, "{}");
        };

        bound.get().uri(PLAYLIST).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("X-Music-Access-Scope", "public").expectBody()
            .jsonPath("$.summary.ownedByCaller").isEqualTo(false)
            .jsonPath("$.tracks[0].title").isEqualTo("Shared track");
        bound.get().uri(PLAYLIST + EXPECTED).exchange().expectStatus().isEqualTo(429)
            .expectBody().jsonPath("$.error").isEqualTo("rate_limited");
        bound.get().uri("/providers/qq/me/playlists" + EXPECTED).exchange().expectStatus().isEqualTo(429)
            .expectBody().jsonPath("$.error").isEqualTo("rate_limited");
        assertThat(calls).containsExactly("public", "owned index", "owned index");

        var pool = pools.getOrCreatePool("qq").block();
        pool.getSpec().setPublicReadMode(AudiencePolicy.Mode.DISABLED);
        fake.client().update(pool).block();
        bound.get().uri(PLAYLIST).exchange().expectStatus().isForbidden();
        assertThat(calls).hasSize(3);
    }

    @Test
    void privatePlaylistOnlyUsesItsProvenOwnerDirectory() {
        List<String> calls = new ArrayList<>();
        upstream = request -> {
            if (request.method().equals("GET")) {
                assertThat(request.headers()).doesNotContainKey("Cookie");
                calls.add("public");
                return reply(200, """
                    {"code":0,"cdlist":[{"disstid":"%s","dir_show":2,"dissname":"Private playlist",
                     "songlist":[{"id":624,"mid":"%s","name":"Private track"}]}]}
                    """.formatted(TID, MID));
            }
            JsonNode rpc = json(request.body()).path("req_0");
            String method = rpc.path("method").asText();
            calls.add(method);
            assertThat(request.headers()).containsKey("Cookie");
            return switch (method) {
                case "GetPlaylistByUin" -> rpc("""
                    {"v_playlist":[{"tid":"%s","dirId":42,"dirShow":2,"dirName":"Private playlist","uin":"%s"}]}
                    """.formatted(TID, ACCOUNT));
                case "CgiGetDiss" -> {
                    assertThat(rpc.path("param").path("dirid").asInt()).isEqualTo(42);
                    assertThat(rpc.path("param").path("enc_host_uin").asText()).isEqualTo("fixture-encrypted-owner");
                    yield rpc("""
                        {"dirinfo":{"id":"%s","dirid":42,"dir_show":2},
                         "songlist":[{"id":624,"mid":"%s","name":"Private track"}]}
                        """.formatted(TID, MID));
                }
                default -> throw new AssertionError(method);
            };
        };

        guest.get().uri(PLAYLIST).exchange().expectStatus().isNotFound();
        bound.get().uri(PLAYLIST).exchange().expectStatus().isNotFound();
        bound.get().uri(PLAYLIST + "?expectedBindingId=old-binding").exchange().expectStatus().isUnauthorized();
        bound.get().uri(PLAYLIST + EXPECTED).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("X-Music-Access-Scope", "private").expectBody()
            .jsonPath("$.summary.ownedByCaller").isEqualTo(true)
            .jsonPath("$.summary.playlistKind").isEqualTo("OWNED_ORDINARY")
            .jsonPath("$.summary.isPrivate").isEqualTo(true)
            .jsonPath("$.tracks[0].title").isEqualTo("Private track");
        assertThat(calls).containsExactly("public", "public", "GetPlaylistByUin", "CgiGetDiss");
    }

    @Test
    void onlyTheCurrentBindingCanSeeThatAnExplicitlyPrivateFavoriteIsNotPublic() {
        List<String> calls = new ArrayList<>();
        upstream = request -> {
            if (request.method().equals("GET")) {
                assertThat(request.headers()).doesNotContainKey("Cookie");
                calls.add("public");
                return reply(200, """
                    {"code":0,"cdlist":[{"disstid":"%s","songlist":[]}]}
                    """.formatted(TID));
            }
            String method = json(request.body()).path("req_0").path("method").asText();
            calls.add(method);
            return switch (method) {
                case "GetPlaylistByUin" -> rpc("{\"v_playlist\":[]}");
                case "CgiGetPlaylistFavInfo" -> rpc("""
                    {"v_list":[{"tid":"%s","dirType":0,"dirShow":2,"name":"Fixture favorite"}],"total":1}
                    """.formatted(TID));
                default -> throw new AssertionError(method);
            };
        };
        guest.get().uri(PLAYLIST).exchange().expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("not_found");
        bound.get().uri(PLAYLIST + "?expectedBindingId=old-binding").exchange().expectStatus().isUnauthorized();
        bound.get().uri(PLAYLIST + EXPECTED).exchange().expectStatus().isForbidden()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("$.error").isEqualTo("not_public");
        assertThat(calls).containsExactly("public", "GetPlaylistByUin", "CgiGetPlaylistFavInfo");
    }

    @Test
    void anExplicitBindingHintIsNeverDowngradedToThePublicCatalog() {
        List<String> calls = new ArrayList<>();
        upstream = request -> {
            calls.add(request.url());
            return reply(200, """
                {"code":0,"cdlist":[{"disstid":"%s","dir_show":1,"dissname":"Shared playlist",
                 "songlist":[{"id":624,"mid":"%s","name":"Shared track"}]}]}
                """.formatted(TID, MID));
        };

        // 空值也是“显式要求个人绑定”的写法：直接 400，不能悄悄退回公开目录（否则同一 ref 的语义随参数静默改变）。
        guest.get().uri(PLAYLIST + "?expectedBindingId=").exchange().expectStatus().isBadRequest()
            .expectBody().jsonPath("$.error").isEqualTo("invalid_argument");
        bound.get().uri(PLAYLIST + "?expectedBindingId=").exchange().expectStatus().isBadRequest()
            .expectBody().jsonPath("$.error").isEqualTo("invalid_argument");

        // 匿名调用无法用绑定标记取得个人数据：先校验标记，再要求登录。
        guest.get().uri(PLAYLIST + EXPECTED).exchange().expectStatus().isUnauthorized();
        assertThat(calls).isEmpty();
    }

    @Test
    void publicPlaylistBusinessRefusalKeepsItsCodeAndStatus() {
        upstream = request -> reply(200, "{\"code\":0,\"subcode\":555,\"cdlist\":[]}");
        guest.get().uri(PLAYLIST).exchange().expectStatus().isEqualTo(502).expectBody()
            .jsonPath("$.error").isEqualTo("protocol_error")
            .jsonPath("$.upstreamCode").isEqualTo(555);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"code\":42702}", "{\"code\":0,\"req_0\":{\"code\":42702}}",
        "{\"code\":0,\"req_0\":{\"code\":0,\"subcode\":\"42702\"}}"})
    void playbackRpcRejectsWithTheReportedBusinessCode(String body) {
        List<String> audioCalls = new ArrayList<>();
        upstream = request -> {
            assertThat(request.headers()).doesNotContainKey("Cookie");
            if (request.method().equals("POST")) return playTrackDetail();
            assertThat(request.url()).contains("CgiGetVkey");
            audioCalls.add(request.method());
            return reply(200, body);
        };

        guest.get().uri(PLAY).exchange().expectStatus().isEqualTo(502).expectBody()
            .jsonPath("$.error").isEqualTo("protocol_error")
            .jsonPath("$.upstreamCode").isEqualTo(42702)
            .jsonPath("$.url").doesNotHaveJsonPath();
        assertThat(audioCalls).containsExactly("GET");
    }

    @Test
    void boundPlaybackCredentialRejectionKeepsTheCodeAndDoesNotFallBackToGuest() {
        List<String> calls = new ArrayList<>();
        upstream = request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.headers()).containsKey("Cookie");
            var payload = json(request.body());
            if (payload.has("req")) {
                calls.add("track");
                return playTrackDetail();
            }
            assertThat(payload.path("req_0").path("param").path("songmid").path(0).asText()).isEqualTo(MID);
            calls.add("audio");
            return reply(200, "{\"code\":0,\"req_0\":{\"code\":104401}}");
        };

        bound.get().uri(PLAY + "?expectedBindingId=old-binding").exchange().expectStatus().isUnauthorized();
        assertThat(calls).isEmpty();
        bound.get().uri(PLAY + EXPECTED).exchange().expectStatus().isForbidden().expectBody()
            .jsonPath("$.error").isEqualTo("rebind_required")
            .jsonPath("$.upstreamCode").isEqualTo(104401)
            .jsonPath("$.url").doesNotHaveJsonPath();
        assertThat(calls).containsExactly("track", "audio");
    }

    @Test
    void anAcceptedQqAudioRpcCanStillReturnNoAudio() {
        List<String> audioCalls = new ArrayList<>();
        upstream = request -> {
            assertThat(request.headers()).doesNotContainKey("Cookie");
            if (request.method().equals("POST")) return playTrackDetail();
            assertThat(request.url()).contains("CgiGetVkey");
            audioCalls.add(request.method());
            return rpc("""
                {"midurlinfo":[{"songmid":"%s","result":104003,"purl":""}]}
                """.formatted(MID));
        };

        guest.get().uri(PLAY).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.failure.reason").isEqualTo("NO_AUDIO")
            .jsonPath("$.failure.upstreamCode").doesNotHaveJsonPath()
            .jsonPath("$.url").doesNotHaveJsonPath();
        assertThat(audioCalls).containsExactly("GET", "GET");
    }

    @Test
    void playlistWriteRequiresTheCurrentBindingAndAnOwnedOrdinaryDirectory() {
        String path = "/providers/qq/me/playlist-tracks";
        var body = Map.of("playlistId", TID, "trackIds", List.of("624"));
        var ownerMatches = new AtomicBoolean(false);
        List<String> calls = new ArrayList<>();
        upstream = request -> {
            JsonNode rpc = json(request.body()).path("req_0");
            String method = rpc.path("method").asText();
            calls.add(method);
            return switch (method) {
                case "GetPlaylistByUin" -> rpc("""
                    {"v_playlist":[{"tid":"%s","dirId":42,"dirName":"Playlist","uin":"%s"}]}
                    """.formatted(TID, ownerMatches.get() ? ACCOUNT : "1000000000000000002"));
                case "AddSonglist" -> {
                    assertThat(rpc.path("param").path("dirId").asInt()).isEqualTo(42);
                    assertThat(rpc.path("param").path("v_songInfo").path(0).path("songId").asInt()).isEqualTo(624);
                    yield rpc("""
                        {"retCode":0,"result":{"tid":"%s","dirId":42}}
                        """.formatted(TID));
                }
                default -> throw new AssertionError(method);
            };
        };

        var pool = pools.getOrCreatePool("qq").block();
        pool.getSpec().setLibraryWriteMode(ProviderAccountPool.LibraryWriteMode.DISABLED);
        fake.client().update(pool).block();
        bound.post().uri(path + EXPECTED).header(RequestGuard.WRITE_HEADER, "1").bodyValue(body)
            .exchange().expectStatus().isForbidden();
        pool = pools.getOrCreatePool("qq").block();
        pool.getSpec().setLibraryWriteMode(ProviderAccountPool.LibraryWriteMode.INHERIT_BIND);
        fake.client().update(pool).block();
        bound.post().uri(path + "?expectedBindingId=old-binding").header(RequestGuard.WRITE_HEADER, "1").bodyValue(body)
            .exchange().expectStatus().isUnauthorized();
        assertThat(calls).isEmpty();

        bound.post().uri(path + EXPECTED).header(RequestGuard.WRITE_HEADER, "1").bodyValue(body)
            .exchange().expectStatus().isForbidden();
        assertThat(calls).containsExactly("GetPlaylistByUin");
        ownerMatches.set(true);
        bound.post().uri(path + EXPECTED).header(RequestGuard.WRITE_HEADER, "1").bodyValue(body)
            .exchange().expectStatus().isOk().expectBody().jsonPath("$.ok").isEqualTo(true);
        assertThat(calls).containsExactly("GetPlaylistByUin", "GetPlaylistByUin", "AddSonglist");
    }

    @Test
    void catalogTrackAndBatchPreserveIdentityAliasesDuplicatesAndExplicitMisses() {
        upstream = request -> {
            JsonNode payload = json(request.body());
            boolean personal = request.headers().containsKey("Cookie");
            if (personal) {
                assertThat(payload.path("comm").path("qq").asText()).isEqualTo(ACCOUNT);
            } else {
                assertThat(payload.path("comm")).isEqualTo(JSON.createObjectNode().put("ct", 24).put("cv", 0));
            }
            String title = personal ? "Bound track" : "Public track";
            var answer = JSON.createObjectNode().put("code", 0);
            for (var entry : payload.properties()) {
                if (!entry.getValue().has("method")) continue;
                assertThat(entry.getValue().path("method").asText()).isEqualTo("get_song_detail_yqq");
                var param = entry.getValue().path("param");
                var data = answer.putObject(entry.getKey()).put("code", 0).putObject("data");
                if (param.path("song_mid").asText().equals("missing")) {
                    data.putNull("track_info");
                } else {
                    assertThat(param.path("song_mid").asText().equals(MID) || param.path("song_id").asInt() == 624).isTrue();
                    data.putObject("track_info").put("id", 624).put("mid", MID).put("name", title);
                }
            }
            return reply(200, answer.toString());
        };
        String batchQuery = "?id=624&id=missing&id=" + MID + "&id=624";

        bound.get().uri(ITEM + EXPECTED).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.title").isEqualTo("Bound track");
        bound.get().uri(BATCH + batchQuery + BINDING_PARAM).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items.length()").isEqualTo(4)
            .jsonPath("$.items[0].title").isEqualTo("Bound track")
            .jsonPath("$.items[1]").isEmpty()
            .jsonPath("$.items[2].ref.itemId").isEqualTo(MID)
            .jsonPath("$.items[3].title").isEqualTo("Bound track");
        guest.get().uri(ITEM).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.title").isEqualTo("Public track")
            .jsonPath("$.metadata.pageUrl").isEqualTo("https://y.qq.com/n/ryqq/songDetail/" + MID);
        guest.get().uri(BATCH + batchQuery).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].title").isEqualTo("Public track")
            .jsonPath("$.items[1]").isEmpty();
        bound.get().uri(catalog(ResourceKind.TRACK, "missing") + EXPECTED).exchange().expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("not_found");
    }

    @Test
    void theOwnLikedPlaylistUsesTheCallersOwnBindingWithoutAPublicFallback() {
        List<String> calls = new ArrayList<>();
        upstream = request -> {
            String method = json(request.body()).path("req_0").path("method").asText();
            calls.add(method);
            assertThat(request.headers()).containsKey("Cookie");
            return switch (method) {
                case "GetPlaylistByUin" -> rpc("""
                    {"v_playlist":[{"tid":"0","dirId":201,"dirShow":2,"dirName":"我喜欢","uin":"%s"}]}
                    """.formatted(ACCOUNT));
                case "CgiGetDiss" -> {
                    assertThat(json(request.body()).path("req_0").path("param").path("dirid").asInt())
                        .isEqualTo(201);
                    yield rpc("""
                        {"dirinfo":{"id":"0","dirid":201,"dir_show":2},
                         "songlist":[{"id":624,"mid":"%s","name":"Liked track"}]}
                        """.formatted(MID));
                }
                default -> throw new AssertionError(method);
            };
        };

        // 「喜欢」按本人绑定读取，不需要公开目录兜底，也不会把本人私有内容当成公开歌单。
        String liked = catalog(ResourceKind.PLAYLIST, "liked");
        guest.get().uri(liked).exchange().expectStatus().isUnauthorized();
        bound.get().uri(liked).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("X-Music-Access-Scope", "private").expectBody()
            .jsonPath("$.summary.playlistKind").isEqualTo("LIKED")
            .jsonPath("$.tracks[0].title").isEqualTo("Liked track");
        assertThat(calls).containsExactly("GetPlaylistByUin", "CgiGetDiss");
    }

    @Test
    void songDetailRoutesKeepBusinessRejectionsAsErrors() {
        upstream = request -> {
            var answer = JSON.createObjectNode().put("code", 0);
            json(request.body()).properties().stream().filter(entry -> entry.getValue().has("method"))
                .forEach(entry -> answer.putObject(entry.getKey()).put("code", 0).putObject("data")
                    .put("subcode", 70001).putNull("track_info"));
            return reply(200, answer.toString());
        };

        bound.get().uri(ITEM + EXPECTED).exchange().expectStatus().isEqualTo(502)
            .expectBody().jsonPath("$.error").isEqualTo("protocol_error");
        bound.get().uri(BATCH + "?id=" + MID + BINDING_PARAM).exchange().expectStatus().isEqualTo(502)
            .expectBody().jsonPath("$.error").isEqualTo("protocol_error");
    }

    private static String catalog(ResourceKind kind, String id) {
        return "/music/v1/catalog/" + ResourceRefCodec.encode(new ResourceRef("qq", null, kind, id));
    }

    private static JsonNode json(byte[] body) {
        try {
            return JSON.readTree(body);
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static Mono<SafeHttpClient.Response> rpc(String data) {
        return reply(200, "{\"code\":0,\"req_0\":{\"code\":0,\"data\":" + data + "}}");
    }

    private static Mono<SafeHttpClient.Response> playTrackDetail() {
        return reply(200, """
            {"code":0,"req":{"code":0,"data":{"track_info":{"id":624,"mid":"%s","name":"Fixture track"}}}}
            """.formatted(MID));
    }

    private static Mono<SafeHttpClient.Response> reply(int status, String body) {
        return Mono.just(new SafeHttpClient.Response(status, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }
}
