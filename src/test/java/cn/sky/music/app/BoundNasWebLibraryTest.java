package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class BoundNasWebLibraryTest {

    private static final String PROVIDER = SubsonicProvider.ID;
    private static final String ME = "/providers/" + PROVIDER + "/me/";
    private static final String CACHE_CONTROL = "private, no-store";
    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final FakeExtensionClient fake = new FakeExtensionClient();
    private final V1SecretStore secrets = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("key", Map.of("key", new byte[32])));
    private final MusicProvider.MusicClock clock = () -> NOW;
    private final AccountPoolService pools = new AccountPoolService(fake.client(), secrets, clock, PoolAdmission.defaults(), "fixture");
    private final List<ProtocolCall> calls = new ArrayList<>();
    private final SubsonicProvider provider = new SubsonicProvider(this::execute, clock);
    private final Map<String, String> titles = new LinkedHashMap<>(Map.of("nas-a", "Alpha", "nas-b", "Beta"));
    private RouterFunction<ServerResponse> router;
    private WebTestClient alice;
    private WebTestClient bob;
    private String aliceOwner;
    private int randomDraw;
    private boolean readOnlyPlaylist;
    private boolean anotherOwner;
    private boolean refuseUpdate;
    private boolean staleRenameReadback;
    private String structuredLyrics = "text";

    @BeforeEach
    void setUp() {
        var registry = new ProviderRegistry(List.of(provider));
        var access = new MusicAccessService(registry, pools, secrets, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var endpoint = new MusicUcEndpoint(registry, pools, secrets, fake.client(), access,
            new RequestGuard(fake.client(), null), clock, "fixture", new MusicSettings(null), new RateLimiter(1024, clock), new byte[32]);
        router = endpoint.endpoint();
        for (String id : titles.keySet()) {
            var spec = new ServerDefinition.Spec();
            spec.setDisplayName(id);
            spec.setBaseUrl("https://" + id + ".example.test/audio");
            fake.client().create(ServerDefinition.create(PROVIDER, id, spec)).block();
            pools.registerServer(PROVIDER, id).block();
        }
        alice = member("alice", "nas-a");
        bob = member("bob", "nas-b");
    }

    @Test
    void boundProfileAndEachIndexUseTheSameServerAndRestorePagination() {
        String scope = "?serverId=nas-a&expectedBindingId=alice-binding";
        alice.get().uri(ME + "bound-server" + scope).exchange().expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL).expectBody()
            .jsonPath("$.username").isEqualTo("alice").jsonPath("$.serverType").isEqualTo("navidrome")
            .jsonPath("$.apiVersion").isEqualTo("1.16.1").jsonPath("$.serverVersion").isEqualTo("0.60.1 (build8)")
            .jsonPath("$.musicFolderCount").isEqualTo(2).jsonPath("$.extensions[0].name").isEqualTo("formPost")
            .jsonPath("$.extensions[0].versions[0]").isEqualTo(1)
            .jsonPath("$.baseUrl").doesNotExist().jsonPath("$.apiKey").doesNotExist().jsonPath("$.license").doesNotExist();
        assertThat(calls).extracting(ProtocolCall::endpoint).containsExactlyInAnyOrder("ping", "getUser", "getMusicFolders", "getOpenSubsonicExtensions");
        assertThat(calls).filteredOn(call -> !call.endpoint().equals("getOpenSubsonicExtensions"))
            .allSatisfy(call -> assertThat(call.parameters()).containsEntry("apiKey", "fixture-alice"));

        alice.get().uri(ME + "bound-albums" + scope + "&limit=1").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].title").isEqualTo("Alpha 1").jsonPath("$.items[0].ref.serverId").isEqualTo("nas-a")
            .jsonPath("$.items[0].coverUrl").value(url -> assertThat(url.toString()).startsWith("/music/v1/media/"))
            .jsonPath("$.hasMore").isEqualTo(true).jsonPath("$.nextOffset").isEqualTo(1);
        alice.get().uri(ME + "bound-albums" + scope + "&limit=1&offset=1").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].title").isEqualTo("Alpha 2").jsonPath("$.hasMore").isEqualTo(false);
        assertThat(calls).filteredOn(call -> call.endpoint().equals("getAlbumList2"))
            .extracting(call -> call.parameters().get("type") + ":" + call.parameters().get("size") + ":" + call.parameters().get("offset"))
            .containsExactly("alphabeticalByName:2:0", "alphabeticalByName:2:1");

        alice.get().uri(ME + "bound-artists" + scope + "&limit=1").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].name").isEqualTo("A Singer").jsonPath("$.nextOffset").isEqualTo(1);
        alice.get().uri(ME + "bound-artists" + scope + "&limit=1&offset=1").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].name").isEqualTo("B Singer").jsonPath("$.hasMore").isEqualTo(false);
        bob.get().uri(ME + "bound-albums?serverId=nas-b&expectedBindingId=bob-binding&limit=1")
            .exchange().expectStatus().isOk().expectBody().jsonPath("$.items[0].title").isEqualTo("Beta 1")
            .jsonPath("$.items[0].ref.itemId").isEqualTo("same-album").jsonPath("$.items[0].ref.serverId").isEqualTo("nas-b");

        alice.get().uri(ME + "bound-random-tracks" + scope + "&limit=1").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].ref.itemId").isEqualTo("random-1").jsonPath("$.items[0].ref.serverId").isEqualTo("nas-a");
        alice.get().uri(ME + "bound-random-tracks" + scope + "&limit=1").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].ref.itemId").isEqualTo("random-2");
    }

    @Test
    void personalNasOperationsRejectMissingAndStaleScopesBeforeAnyUpstreamCall() {
        String read = ME + "bound-albums";
        String showcaseOp = "showcase-fixture";
        String showcaseSecret = pools.prepareShowcaseSecret(PROVIDER, "nas-a", showcaseOp).block();
        secrets.createImmutable(new V1SecretStore.SecretMeta(showcaseSecret, PROVIDER, "showcase", "nas-a", showcaseOp,
            NOW.plusSeconds(600), true, "fixture"), credentials("showcase")).block();
        pools.commitShowcase(PROVIDER, "nas-a", showcaseOp, "showcase", "key").block();
        var guest = WebTestClient.bindToRouterFunction(router).build();
        guest.get().uri(read + "?serverId=nas-a&expectedBindingId=alice-binding").exchange()
            .expectStatus().isUnauthorized().expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL);
        alice.get().uri(read + "?expectedBindingId=alice-binding").exchange().expectStatus().isBadRequest();
        alice.get().uri(read + "?serverId=nas-a").exchange().expectStatus().isBadRequest();
        alice.get().uri(read + "?serverId=nas-a&expectedBindingId=old-binding").exchange().expectStatus().isUnauthorized();
        alice.get().uri(read + "?serverId=nas-a&expectedBindingId=alice-binding").header(RequestGuard.EXPECTED_OWNER_HEADER, "old-owner")
            .exchange().expectStatus().isUnauthorized();
        bob.get().uri(read + "?serverId=nas-a&expectedBindingId=bob-binding").exchange().expectStatus().isForbidden();
        rename(alice, "nas-a", "alice-binding", "nas-b", "Wrong NAS").expectStatus().isForbidden();
        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().getBindings().remove(aliceOwner);
        fake.client().update(pool).block();
        alice.get().uri(read + "?serverId=nas-a&expectedBindingId=alice-binding").exchange().expectStatus().isUnauthorized();
        assertThat(calls).isEmpty();

        var showcase = CallerContext.showcase("nas-a", "https://nas-a.example.test/audio", credentials("alice"));
        assertThatThrownBy(() -> provider.getBoundAlbums(showcase, 0, 10).block()).isInstanceOf(MusicException.class);
        assertThatThrownBy(() -> provider.getBoundArtists(showcase, 0, 10).block()).isInstanceOf(MusicException.class);
        assertThatThrownBy(() -> provider.getBoundServerProfile(showcase).block()).isInstanceOf(MusicException.class);
        assertThatThrownBy(() -> provider.getBoundRandomTracks(showcase, 10).block()).isInstanceOf(MusicException.class);
        assertThatThrownBy(() -> provider.renamePlaylist(showcase, "same-playlist", "New").block()).isInstanceOf(MusicException.class);
        assertThat(calls).isEmpty();
    }

    @Test
    void separatesUnknownActionsFromMethodMisuseAndValidatesNasPositionDeletesBeforeIdentity() {
        var guest = WebTestClient.bindToRouterFunction(router).build();

        // 未知动作在身份与限流之前就返回 404，语义不再与“方法误用”混同。
        guest.post().uri(ME + "not-a-mutation").header(RequestGuard.WRITE_HEADER, "1").bodyValue(Map.of())
            .exchange().expectStatus().isNotFound()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL)
            .expectBody().jsonPath("$.error").isEqualTo("not_found")
            .jsonPath("$.message").isEqualTo("Unknown library mutation");
        assertThat(calls).isEmpty();

        // POST-only 动作收到错误方法时返回 405 和允许的方法。
        String ref = ResourceRefCodec.encode(new ResourceRef(PROVIDER, "nas-a", ResourceKind.PLAYLIST, "same-playlist"));
        alice.method(HttpMethod.DELETE)
            .uri(ME + "playlist-rename?serverId=nas-a&expectedBindingId=alice-binding")
            .header(RequestGuard.WRITE_HEADER, "1").bodyValue(Map.of("playlistRef", ref, "title", "Wrong method"))
            .exchange().expectStatus().isEqualTo(405)
            .expectHeader().valueEquals(HttpHeaders.ALLOW, "POST")
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL)
            .expectBody().jsonPath("$.error").isEqualTo("method_not_allowed");
        assertThat(calls).isEmpty();

        // PUT 只适用于历史兼容动作，不会扩大为重命名入口。
        alice.put().uri(ME + "playlist-rename")
            .header(RequestGuard.WRITE_HEADER, "1").bodyValue(Map.of("playlistRef", ref, "title", "Renamed"))
            .exchange().expectStatus().isEqualTo(405).expectHeader().valueEquals(HttpHeaders.ALLOW, "POST")
            .expectBody().jsonPath("$.error").isEqualTo("method_not_allowed");
        assertThat(calls).isEmpty();

        // NAS 按位置删歌缺少 serverId 时，不做身份解析、不限流，直接 400；未登录与已登录的错误优先级一致。
        Map<String, Object> positional = Map.of("playlistId", "same-playlist", "trackIds", List.of("track"),
            "indices", List.of(0));
        guest.method(HttpMethod.DELETE).uri(ME + "playlist-tracks")
            .header(RequestGuard.WRITE_HEADER, "1").bodyValue(positional)
            .exchange().expectStatus().isBadRequest().expectBody().jsonPath("$.error").isEqualTo("invalid_argument");
        alice.method(HttpMethod.DELETE).uri(ME + "playlist-tracks")
            .header(RequestGuard.WRITE_HEADER, "1").bodyValue(positional)
            .exchange().expectStatus().isBadRequest().expectBody().jsonPath("$.error").isEqualTo("invalid_argument");
        assertThat(calls).isEmpty();
    }

    @Test
    void renamesOnlyAnOwnedWritablePlaylistAndConfirmsItFromTheNas() {
        rename(alice, "nas-a", "alice-binding", "nas-a", "新歌单 & 回读").expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL).expectBody()
            .jsonPath("$.title").isEqualTo("新歌单 & 回读").jsonPath("$.ref.serverId").isEqualTo("nas-a")
            .jsonPath("$.isPrivate").isEqualTo(true);
        assertThat(calls).extracting(ProtocolCall::endpoint).containsExactly("getPlaylist", "getOpenSubsonicExtensions", "updatePlaylist", "getPlaylist");
        assertThat(calls.get(2).method()).isEqualTo("POST");
        assertThat(calls.get(2).parameters()).containsEntry("playlistId", "same-playlist").containsEntry("name", "新歌单 & 回读")
            .doesNotContainKeys("songIdToAdd", "songIndexToRemove", "public", "comment");
        assertThat(titles.get("nas-b")).isEqualTo("Beta");
        calls.clear();
        rename(alice, "nas-a", "alice-binding", "nas-a", "新歌单 & 回读").expectStatus().isOk();
        assertThat(calls).extracting(ProtocolCall::endpoint).containsExactly("getPlaylist");

        calls.clear();
        readOnlyPlaylist = true;
        rename(alice, "nas-a", "alice-binding", "nas-a", "Forbidden").expectStatus().isForbidden();
        readOnlyPlaylist = false;
        anotherOwner = true;
        rename(alice, "nas-a", "alice-binding", "nas-a", "Forbidden").expectStatus().isForbidden();
        assertThat(calls).extracting(ProtocolCall::endpoint).containsExactly("getPlaylist", "getPlaylist");

        anotherOwner = false;
        refuseUpdate = true;
        rename(alice, "nas-a", "alice-binding", "nas-a", "Business rejected").expectStatus().isForbidden().expectBody()
            .jsonPath("$.message").isEqualTo("OpenSubsonic request failed (code=50)");
        refuseUpdate = false;
        staleRenameReadback = true;
        rename(alice, "nas-a", "alice-binding", "nas-a", "Unconfirmed").expectStatus().isEqualTo(409);
        calls.clear();
        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setLibraryWriteMode(ProviderAccountPool.LibraryWriteMode.DISABLED);
        fake.client().update(pool).block();
        rename(alice, "nas-a", "alice-binding", "nas-a", "Read only").expectStatus().isForbidden();
        assertThat(calls).isEmpty();
        alice.get().uri(ME + "bound-artists?serverId=nas-a&expectedBindingId=alice-binding").exchange().expectStatus().isOk();
    }

    @Test
    void fallsBackToServerTrackMetadataOnlyForMissingStructuredLyrics() {
        var caller = CallerContext.user(aliceOwner, "alice-binding", "nas-a", "https://nas-a.example.test/audio", null, credentials("alice"), Map.of());
        var timed = provider.getLyrics(caller, "track").block().tracks();
        assertThat(timed).singleElement().satisfies(lyric -> assertThat(lyric.content()).isEqualTo("[00:02.500]Structured\n"));
        assertThat(calls).extracting(ProtocolCall::endpoint).containsExactly("getLyricsBySongId");
        assertThat(calls.getFirst().parameters()).containsEntry("enhanced", "true");

        for (String unavailable : List.of("empty", "unsupported")) {
            calls.clear();
            structuredLyrics = unavailable;
            assertThat(provider.getLyrics(caller, "track").block().tracks()).singleElement().satisfies(lyric -> {
                assertThat(lyric.format()).isEqualTo("lrc");
                assertThat(lyric.fallbackText()).isEqualTo("Legacy lyrics");
            });
            assertThat(calls).extracting(ProtocolCall::endpoint).containsExactly("getLyricsBySongId", "getSong", "getLyrics");
            assertThat(calls.getLast().parameters()).containsEntry("artist", "歌手 & B").containsEntry("title", "同名 + demo");
        }

        calls.clear();
        structuredLyrics = "denied";
        assertThatThrownBy(() -> provider.getLyrics(caller, "track").block()).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN));
        assertThat(calls).extracting(ProtocolCall::endpoint).containsExactly("getLyricsBySongId");
    }

    private WebTestClient.ResponseSpec rename(WebTestClient web, String server, String binding, String refServer, String title) {
        String ref = ResourceRefCodec.encode(new ResourceRef(PROVIDER, refServer, ResourceKind.PLAYLIST, "same-playlist"));
        return web.post().uri(ME + "playlist-rename?serverId=" + server + "&expectedBindingId=" + binding)
            .header(RequestGuard.WRITE_HEADER, "1").bodyValue(Map.of("playlistRef", ref, "title", title)).exchange();
    }

    private WebTestClient member(String username, String server) {
        var user = new User();
        var metadata = new Metadata();
        metadata.setName(username);
        metadata.setCreationTimestamp(NOW);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        fake.client().create(user).block();
        String owner = AccountPoolService.deriveOwnerKey(user);
        if (username.equals("alice")) aliceOwner = owner;
        String secretName = "cred-" + username;
        secrets.createImmutable(new V1SecretStore.SecretMeta(secretName, PROVIDER, "cred", owner, null, null, false, null), credentials(username)).block();
        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        pool.getSpec().setLibraryWriteMode(ProviderAccountPool.LibraryWriteMode.INHERIT_BIND);
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName(secretName);
        binding.setBindingId(username + "-binding");
        binding.setServerId(server);
        pool.getSpec().getBindings().put(owner, binding);
        fake.client().update(pool).block();
        var auth = new UsernamePasswordAuthenticationToken(username, "fixture", List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        return WebTestClient.bindToRouterFunction(router).webFilter((exchange, chain) -> chain.filter(exchange)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).build();
    }

    private static Map<String, String> credentials(String username) {
        return Map.of("authType", "apiKey", "apiKey", "fixture-" + username, "accountUsername", username);
    }

    private Mono<SafeHttpClient.Response> execute(SafeHttpClient.Request request) {
        return Mono.fromCallable(() -> {
            URI uri = URI.create(request.url());
            String server = request.serverId();
            assertThat(uri.getHost()).isEqualTo(server + ".example.test");
            String endpoint = uri.getPath().substring("/audio/rest/".length()).replace(".view", "");
            var params = parameters(request.body() == null ? uri.getRawQuery() : new String(request.body(), StandardCharsets.UTF_8));
            calls.add(new ProtocolCall(endpoint, request.method(), params));
            String username = server.equals("nas-a") ? "alice" : "bob";
            if (!endpoint.equals("getOpenSubsonicExtensions")) assertThat(params).containsEntry("apiKey", "fixture-" + username);
            return switch (endpoint) {
                case "ping" -> ok(Map.of("version", "1.16.1", "type", "navidrome", "serverVersion", "0.60.1 (build8)",
                    "openSubsonic", true, "apiKey", "fixture-leak"));
                case "getOpenSubsonicExtensions" -> ok(Map.of("openSubsonicExtensions", List.of(Map.of("name", "formPost", "versions", List.of(1)))));
                case "getUser" -> {
                    assertThat(params).containsEntry("username", username);
                    yield ok(Map.of("user", Map.of("username", username, "email", "unused@example.test")));
                }
                case "getMusicFolders" -> ok(Map.of("musicFolders", Map.of("musicFolder", List.of(Map.of("id", 1), Map.of("id", 2)))));
                case "getAlbumList2" -> {
                    var entries = List.of(Map.of("id", "same-album", "name", titles.get(server) + " 1", "coverArt", "cover"),
                        Map.of("id", "other-album", "name", titles.get(server) + " 2"));
                    int offset = Integer.parseInt(params.get("offset"));
                    int size = Integer.parseInt(params.get("size"));
                    yield ok(Map.of("albumList2", Map.of("album", entries.subList(offset, Math.min(offset + size, entries.size())))));
                }
                case "getArtists" -> ok(Map.of("artists", Map.of("index", List.of(
                    Map.of("name", "A", "artist", List.of(Map.of("id", "ar-a", "name", "A Singer"))),
                    Map.of("name", "B", "artist", List.of(Map.of("id", "ar-b", "name", "B Singer")))))));
                case "getRandomSongs" -> ok(Map.of("randomSongs", Map.of("song", List.of(Map.of("id", "random-" + ++randomDraw, "title", "Draw")))));
                case "getPlaylist" -> ok(Map.of("playlist", Map.of("id", params.get("id"), "owner", anotherOwner ? "someone" : username,
                    "readonly", readOnlyPlaylist, "name", titles.get(server), "public", false)));
                case "updatePlaylist" -> {
                    if (refuseUpdate) yield failure(50);
                    if (!staleRenameReadback) titles.put(server, params.get("name"));
                    yield ok(Map.of());
                }
                case "getLyricsBySongId" -> switch (structuredLyrics) {
                    case "denied" -> failure(50);
                    case "unsupported" -> new SafeHttpClient.Response(404, Map.of(), new byte[0]);
                    case "empty" -> ok(Map.of("lyricsList", Map.of("structuredLyrics", List.of(Map.of("line", List.of(Map.of("value", "  ")))))));
                    default -> ok(Map.of("lyricsList", Map.of("structuredLyrics", List.of(Map.of("synced", true,
                        "line", List.of(Map.of("start", 2500, "value", "Structured")))))));
                };
                case "getSong" -> ok(Map.of("song", Map.of("id", params.get("id"), "artist", "歌手 & B", "title", "同名 + demo")));
                case "getLyrics" -> ok(Map.of("lyrics", Map.of("value", "[00:01.00]Legacy lyrics")));
                default -> throw new AssertionError("Unexpected fixture operation: " + endpoint);
            };
        });
    }

    private static Map<String, String> parameters(String query) {
        Map<String, String> parameters = new LinkedHashMap<>();
        for (String item : query.split("&")) {
            String[] pair = item.split("=", 2);
            parameters.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return parameters;
    }

    private static SafeHttpClient.Response ok(Map<String, Object> fields) throws Exception {
        var body = new LinkedHashMap<>(fields);
        body.put("status", "ok");
        return new SafeHttpClient.Response(200, Map.of(), JSON.writeValueAsBytes(Map.of("subsonic-response", body)));
    }

    private static SafeHttpClient.Response failure(int code) throws Exception {
        return new SafeHttpClient.Response(200, Map.of(), JSON.writeValueAsBytes(Map.of("subsonic-response",
            Map.of("status", "failed", "error", Map.of("code", code, "message", "fixture-leak ignored")))));
    }

    private record ProtocolCall(String endpoint, String method, Map<String, String> parameters) {}
}
