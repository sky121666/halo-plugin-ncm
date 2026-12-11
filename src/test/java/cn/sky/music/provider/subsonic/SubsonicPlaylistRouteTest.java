package cn.sky.music.provider.subsonic;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.app.MediaProxyHandler;
import cn.sky.music.app.MusicAccessService;
import cn.sky.music.app.MusicFrontstageRouter;
import cn.sky.music.app.MusicSettings;
import cn.sky.music.app.MusicUcEndpoint;
import cn.sky.music.app.RequestGuard;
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
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class SubsonicPlaylistRouteTest {

    private static final String UC_BASE = "/apis/uc.api.music.5ee.net/v1alpha1";
    private static final String ME = UC_BASE + "/providers/subsonic/me";
    private static final String PLAYLIST_ID = "pl+1";
    private static final String TRACK_ID = "same/id";

    @Test
    void managesASubsonicPlaylistThroughHaloAndKeepsTheUnselectedOccurrence() {
        var fixture = fixture();
        var web = fixture.web();
        web.get().uri("/music/v1/providers").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].id").isEqualTo("subsonic")
            .jsonPath("$.items[0].effective.serverId").isEqualTo(fixture.serverId());
        web.get().uri("/music/v1/search/subsonic?q=track&" + fixture.bindingQuery()).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.tracks.items[0].ref.serverId").isEqualTo(fixture.serverId());
        web.get().uri(ME + "/playlists?" + fixture.bindingQuery()).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.items[0].ownedByCaller").isEqualTo(true);
        web.get().uri(fixture.catalog() + "?offset=3&limit=1&expectedBindingId=old-binding")
            .exchange().expectStatus().isUnauthorized().expectBody().jsonPath("$.error").isEqualTo("auth_expired");

        String selection = fixture.selectedRevision();
        fixture.remove(fixture.bindingQuery(), Map.of("playlistId", PLAYLIST_ID, "trackIds", List.of(TRACK_ID)))
            .expectStatus().isEqualTo(409).expectBody().jsonPath("$.error").isEqualTo("conflict");
        assertThat(fixture.writes()).isEmpty();

        Collections.swap(fixture.entries(), 0, 2);
        fixture.remove(fixture.bindingQuery(), selectedRow(selection)).expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error").isEqualTo("conflict")
            .jsonPath("$.message").value(String.class, message -> assertThat(message).contains("Refresh"));
        assertThat(fixture.writes()).isEmpty();

        String refreshed = fixture.selectedRevision();
        assertThat(refreshed).isNotEqualTo(selection);
        fixture.remove(fixture.bindingQuery(), selectedRow(refreshed)).expectStatus().isOk()
            .expectBody().jsonPath("$.ok").isEqualTo(true);
        assertThat(fixture.writes()).containsExactly(3);
        web.get().uri(fixture.catalog() + "?expectedBindingId=" + fixture.bindingId()).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.tracks.length()").isEqualTo(3).jsonPath("$.tracks[1].ref.itemId").isEqualTo(TRACK_ID);

        fixture.remove("", Map.of("playlistId", PLAYLIST_ID, "trackIds", List.of("one")))
            .expectStatus().isOk().expectBody().jsonPath("$.ok").isEqualTo(true);
        assertThat(fixture.writes()).containsExactly(3, 2);
        assertThat(fixture.entries()).containsExactly("three", TRACK_ID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "3", "{}", "[null]", "[\"3\"]", "[3.0]", "[3.5]", "[-1]", "[4294967299]",
        "[9223372036854775808]", "[]", "[1,3]"})
    void rejectsMalformedExplicitIndicesWithoutWriting(String indices) {
        var fixture = fixture();
        String body = """
            {"playlistId":"pl+1","trackIds":["same/id"],"indices":%s}
            """.formatted(indices);
        fixture.remove(fixture.bindingQuery(), body).expectStatus().isBadRequest()
            .expectBody().jsonPath("$.error").isEqualTo("invalid_argument");
        assertThat(fixture.writes()).isEmpty();
    }

    @Test
    void checksTheServerAndBindingBeforeRemovingASelectedRow() {
        var fixture = fixture();
        var row = selectedRow(fixture.selectedRevision());
        fixture.remove("serverId=other-server&expectedBindingId=" + fixture.bindingId(), row)
            .expectStatus().isForbidden();
        fixture.remove("serverId=" + fixture.serverId() + "&expectedBindingId=old-binding", row)
            .expectStatus().isUnauthorized();
        fixture.remove("serverId=" + fixture.serverId(), row).expectStatus().isBadRequest();
        fixture.remove("expectedBindingId=" + fixture.bindingId(), row).expectStatus().isBadRequest();
        assertThat(fixture.writes()).isEmpty();
    }

    @Test
    void acceptsAnUnversionedPositionalRequestOnTheSameBinding() {
        var fixture = fixture();
        fixture.remove(fixture.bindingQuery(), Map.of("playlistId", PLAYLIST_ID, "trackIds", List.of(TRACK_ID), "indices", List.of(3)))
            .expectStatus().isOk().expectBody().jsonPath("$.ok").isEqualTo(true);
        assertThat(fixture.writes()).containsExactly(3);
        assertThat(fixture.entries()).containsExactly("one", TRACK_ID, "three");
    }

    private static Map<String, Object> selectedRow(String revision) {
        return Map.of("playlistId", PLAYLIST_ID, "trackIds", List.of(TRACK_ID), "indices", List.of(3),
            "expectedPlaylistRevision", revision);
    }

    private static PlaylistFixture fixture() {
        String serverId = UUID.randomUUID().toString();
        String baseUrl = "https://subsonic-fixture.invalid/library";
        String fixtureKey = "fixture-key";
        List<String> entries = new ArrayList<>(List.of("one", TRACK_ID, "three", TRACK_ID));
        List<Integer> writes = new ArrayList<>();
        SafeHttpClient upstream = req -> {
            assertThat(req.serverId()).isEqualTo(serverId);
            assertThat(req.url()).startsWith(baseUrl + "/rest/");
            if (req.url().contains("/getOpenSubsonicExtensions.view?")) return response(404, "");
            assertThat(req.url()).contains("apiKey=" + fixtureKey);
            if (req.url().contains("/search3.view?")) {
                return response(200, """
                    {"subsonic-response":{"status":"ok","searchResult3":{"song":[{"id":"same/id"}]}}}
                    """);
            }
            if (req.url().contains("/getPlaylists.view?")) {
                return response(200, """
                    {"subsonic-response":{"status":"ok","playlists":{"playlist":[{"id":"pl+1","owner":"alice"}]}}}
                    """);
            }
            if (req.url().contains("/getPlaylist.view?") && req.url().endsWith("&id=pl%2B1")) {
                String rawEntries = entries.stream().map(id -> "{\"id\":\"" + id + "\"}").collect(Collectors.joining(","));
                return response(200, """
                    {"subsonic-response":{"status":"ok","playlist":{"id":"pl+1","owner":"alice","songCount":%d,"entry":[%s]}}}
                    """.formatted(entries.size(), rawEntries));
            }
            if (req.url().contains("/updatePlaylist.view?")) {
                var params = UriComponentsBuilder.fromUriString(req.url()).build().getQueryParams();
                assertThat(params.getFirst("playlistId")).isEqualTo("pl%2B1");
                int position = Integer.parseInt(params.getFirst("songIndexToRemove"));
                writes.add(position);
                entries.remove(position);
                return response(200, "{\"subsonic-response\":{\"status\":\"ok\"}}");
            }
            return Mono.error(new AssertionError("Unexpected fixture endpoint"));
        };

        var fake = new FakeExtensionClient();
        Instant now = Instant.parse("2026-12-10T00:00:00Z");
        MusicProvider.MusicClock clock = () -> now;
        var secrets = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("key", Map.of("key", new byte[32])));
        var pools = new AccountPoolService(fake.client(), secrets, clock, PoolAdmission.defaults(), "fixture-node");
        var server = new ServerDefinition.Spec();
        server.setBaseUrl(baseUrl);
        server.setDisplayName("Navidrome fixture");
        fake.client().create(ServerDefinition.create(SubsonicProvider.ID, serverId, server)).block();
        pools.registerServer(SubsonicProvider.ID, serverId).block();
        var user = new User();
        var metadata = new Metadata();
        metadata.setName("alice");
        metadata.setCreationTimestamp(now);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        fake.client().create(user).block();
        String owner = AccountPoolService.deriveOwnerKey(user);
        String bindingId = "alice-binding";
        String secretName = "alice-fixture-credential";
        secrets.createImmutable(new V1SecretStore.SecretMeta(secretName, SubsonicProvider.ID, "cred", owner, null,
            null, false, null), Map.of("authType", "apiKey", "username", "alice", "apiKey", fixtureKey)).block();
        var pool = pools.getOrCreatePool(SubsonicProvider.ID).block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        pool.getSpec().setLibraryWriteMode(ProviderAccountPool.LibraryWriteMode.INHERIT_BIND);
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName(secretName);
        binding.setBindingId(bindingId);
        binding.setServerId(serverId);
        pool.getSpec().getBindings().put(owner, binding);
        fake.client().update(pool).block();

        var registry = new ProviderRegistry(List.of(new SubsonicProvider(upstream, clock)));
        var access = new MusicAccessService(registry, pools, secrets, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override public Mono<Network> network() { return Mono.just(Network.DEFAULT); }
            @Override public Mono<Frontstage> frontstage() { return Mono.just(Frontstage.DEFAULT); }
        };
        var limiter = new RateLimiter(1024, clock);
        var front = new MusicFrontstageRouter(registry, pools, access, new MediaProxyHandler(access, guard, settings, upstream),
            guard, settings, limiter, fake.client());
        var uc = new MusicUcEndpoint(registry, pools, secrets, fake.client(), access, guard, clock, "fixture-node", settings,
            limiter, new byte[32]);
        var auth = new UsernamePasswordAuthenticationToken("alice", "test",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        var web = WebTestClient.bindToRouterFunction(front.musicV1Routes()
                .and(RouterFunctions.nest(RequestPredicates.path(UC_BASE), uc.endpoint())))
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).build();
        return new PlaylistFixture(web, serverId, bindingId, owner, entries, writes);
    }

    private record PlaylistFixture(WebTestClient web, String serverId, String bindingId, String owner,
                                   List<String> entries, List<Integer> writes) {
        private String bindingQuery() {
            return "serverId=" + serverId + "&expectedBindingId=" + bindingId;
        }

        private String encodedPlaylist() {
            return ResourceRefCodec.encode(new ResourceRef(SubsonicProvider.ID, serverId, ResourceKind.PLAYLIST, PLAYLIST_ID));
        }

        private String catalog() {
            return "/music/v1/catalog/" + encodedPlaylist();
        }

        private String selectedRevision() {
            var revision = new AtomicReference<String>();
            web.get().uri(catalog() + "?offset=3&limit=1&expectedBindingId=" + bindingId)
                .header(RequestGuard.EXPECTED_OWNER_HEADER, owner).exchange().expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .expectBody().jsonPath("$.tracks[0].ref.itemId").isEqualTo(TRACK_ID)
                .jsonPath("$.tracks[0].opaqueIds.playlistRowIndex").isEqualTo("3")
                .jsonPath("$.tracks[0].opaqueIds.playlistRowRef").isEqualTo(encodedPlaylist())
                .jsonPath("$.tracks[0].opaqueIds.playlistRowRevision").value(String.class, revision::set);
            assertThat(revision.get()).matches("[0-9a-f]{64}");
            return revision.get();
        }

        private WebTestClient.ResponseSpec remove(String query, Object body) {
            return web.method(HttpMethod.DELETE).uri(ME + "/playlist-tracks" + (query.isEmpty() ? "" : "?" + query))
                .header(RequestGuard.WRITE_HEADER, "1").header(RequestGuard.EXPECTED_OWNER_HEADER, owner)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange();
        }
    }

    private static Mono<SafeHttpClient.Response> response(int status, String body) {
        return Mono.just(new SafeHttpClient.Response(status, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }
}
