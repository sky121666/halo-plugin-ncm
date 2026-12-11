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
import cn.sky.music.provider.kugou.KugouProvider;
import cn.sky.music.spi.MusicProvider.MusicClock;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class KugouPlaylistRouteTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HASH = "ABCDEF0123456789ABCDEF0123456789";
    private static final String OTHER_HASH = "000000000000000000000000000000FA";
    private static final String ME = "/providers/kugou/me";
    private static final String BINDING = "kugou-playlist-binding";
    private static final String PLAYLIST = "own_gid";
    private static final String OTHER_PLAYLIST = "other_gid";
    private static final int SELECTED = 102;
    private List<Entry> tracks;
    private final List<Long> deletes = new ArrayList<>();
    private final List<Integer> reads = new ArrayList<>();
    private int revision = 17;
    private boolean rejectDelete;
    private boolean omitTailRevision;
    private boolean builtInLiked = true;
    private WebTestClient web;
    private String owner;

    @BeforeEach
    void setUp() {
        tracks = new ArrayList<>(IntStream.rangeClosed(0, SELECTED).mapToObj(index -> switch (index) {
            case 0 -> new Entry(73, HASH);
            case 1 -> new Entry(74, OTHER_HASH);
            case SELECTED -> new Entry(75, HASH);
            default -> new Entry(1000 + index, null);
        }).toList());
        MusicClock clock = () -> Instant.parse("2026-12-10T00:00:00Z");
        var client = new FakeExtensionClient().client();
        var secrets = new V1SecretStore(client, SecretBox.fromMasterKeys("test", Map.of("test", new byte[32])));
        var pools = new AccountPoolService(client, secrets, clock, PoolAdmission.defaults(), "test-node");
        var user = new User();
        var metadata = new Metadata();
        metadata.setName("alice");
        metadata.setCreationTimestamp(clock.now());
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        client.create(user).block();
        owner = AccountPoolService.deriveOwnerKey(user);
        secrets.createImmutable(new V1SecretStore.SecretMeta("kugou-fixture", "kugou", "cred", owner, null, null, false, null),
            Map.of("userid", "101", "token", "fake-credential")).block();
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName("kugou-fixture");
        binding.setBindingId(BINDING);
        var pool = pools.getOrCreatePool("kugou").block();
        pool.getSpec().setPublicReadMode(AudiencePolicy.Mode.ALL);
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        pool.getSpec().setLibraryWriteMode(ProviderAccountPool.LibraryWriteMode.INHERIT_BIND);
        pool.getSpec().getBindings().put(owner, binding);
        client.update(pool).block();

        var registry = new ProviderRegistry(List.of(new KugouProvider(this::upstream, clock)));
        var access = new MusicAccessService(registry, pools, secrets, client,
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var guard = new RequestGuard(client, null);
        var settings = new MusicSettings(null) {
            @Override public Mono<Network> network() { return Mono.just(Network.DEFAULT); }
        };
        var limiter = new RateLimiter(1024, clock);
        var front = new MusicFrontstageRouter(registry, pools, access,
            new MediaProxyHandler(access, guard, settings, this::upstream), guard, settings, limiter, client);
        var uc = new MusicUcEndpoint(registry, pools, secrets, client, access, guard, clock, "test-node", settings, limiter, new byte[32]);
        var auth = new UsernamePasswordAuthenticationToken("alice", "test",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        web = WebTestClient.bindToRouterFunction(front.musicV1Routes().and(uc.endpoint()))
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).build();
    }

    @Test
    void deletesTheSelectedFileIdAcrossPagesAndKeepsTheOtherCopy() {
        String selection = selectedRow(PLAYLIST, "17");
        omitTailRevision = true;
        remove(BINDING, body(PLAYLIST, selection, "17")).expectStatus().isOk()
            .expectBody().jsonPath("$.ok").isEqualTo(true);
        assertThat(reads).containsExactly(100, 0, 100);
        assertThat(deletes).containsExactly(75L);
        catalog(PLAYLIST, 0, 2).expectStatus().isOk().expectBody()
            .jsonPath("$.tracks[0].ref.itemId").isEqualTo(HASH)
            .jsonPath("$.tracks[0].opaqueIds.playlistRowId").value(String.class, id -> assertThat(id).isNotEqualTo(selection));
        remove(null, Map.of("playlistId", PLAYLIST, "trackIds", List.of(OTHER_HASH))).expectStatus().isOk();
        assertThat(deletes).containsExactly(75L, 74L);
    }

    @Test
    void rejectsLegacyAmbiguousMalformedAndStaleSelectionsBeforeSendingAWrite() {
        String selection = selectedRow(PLAYLIST, "17");
        remove(BINDING, Map.of("playlistId", PLAYLIST, "trackIds", List.of(HASH))).expectStatus().isEqualTo(409);
        remove(BINDING, Map.of("playlistId", PLAYLIST, "trackIds", List.of(HASH), "indices", List.of(SELECTED),
            "expectedPlaylistRowIds", List.of())).expectStatus().isBadRequest();
        remove(null, body(PLAYLIST, selection, "17")).expectStatus().isBadRequest();
        remove("old-binding", body(PLAYLIST, selection, "17")).expectStatus().isUnauthorized();
        remove(BINDING, body(OTHER_PLAYLIST, selection, "17")).expectStatus().isEqualTo(409);

        revision++;
        remove(BINDING, body(PLAYLIST, selection, "17")).expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error").isEqualTo("conflict");
        revision = 0;
        remove(BINDING, body(PLAYLIST, selection, "17")).expectStatus().isEqualTo(409);
        String unversioned = selectedRow(PLAYLIST, null);
        Collections.swap(tracks, 0, SELECTED);
        remove(BINDING, body(PLAYLIST, unversioned, null)).expectStatus().isEqualTo(409);
        Collections.swap(tracks, 0, SELECTED);
        tracks.set(0, new Entry(75, HASH));
        remove(BINDING, body(PLAYLIST, unversioned, null)).expectStatus().isEqualTo(409);
        assertThat(deletes).isEmpty();
    }

    @Test
    void propagatesAnUpstreamBusinessRejectionWithoutRetrying() {
        String selection = selectedRow(PLAYLIST, "17");
        rejectDelete = true;
        remove(BINDING, body(PLAYLIST, selection, "17")).expectStatus().isEqualTo(502)
            .expectBody().jsonPath("$.error").isEqualTo("protocol_error");
        assertThat(deletes).containsExactly(75L);
        assertThat(tracks.get(SELECTED)).isEqualTo(new Entry(75, HASH));
    }

    @Test
    void usesTheBuiltInListBeforeFallingBackToTheOwnedLikedName() {
        var path = ME + "/playlists?expectedBindingId=" + BINDING;
        web.get().uri(path).header(RequestGuard.EXPECTED_OWNER_HEADER, owner).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].playlistKind").isEqualTo("OWNED_ORDINARY")
            .jsonPath("$.items[2].playlistKind").isEqualTo("OWNED_SYSTEM")
            .jsonPath("$.items[3].playlistKind").isEqualTo("LIKED")
            .jsonPath("$.items[3].title").isEqualTo("Renamed favorites")
            .jsonPath("$.items[4].playlistKind").doesNotExist();
        remove(BINDING, Map.of("playlistId", "red-heart", "trackIds", List.of(HASH))).expectStatus().isForbidden();
        builtInLiked = false;
        web.get().uri(path).header(RequestGuard.EXPECTED_OWNER_HEADER, owner).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[2].playlistKind").isEqualTo("LIKED");
        assertThat(deletes).isEmpty();
    }

    private WebTestClient.ResponseSpec catalog(String playlistId, int offset, int limit) {
        return web.get().uri("/music/v1/catalog/" + playlistRef(playlistId) + "?offset=" + offset + "&limit=" + limit
                + "&expectedBindingId=" + BINDING)
            .header(RequestGuard.EXPECTED_OWNER_HEADER, owner).exchange();
    }

    private String selectedRow(String playlistId, String expectedRevision) {
        var id = new AtomicReference<String>();
        var response = catalog(playlistId, 100, 3).expectStatus().isOk().expectBody()
            .jsonPath("$.summary.playlistKind").isEqualTo("OWNED_ORDINARY")
            .jsonPath("$.tracks.length()").isEqualTo(1)
            .jsonPath("$.nextOffset").isEqualTo(103)
            .jsonPath("$.tracks[0].ref.itemId").isEqualTo(HASH)
            .jsonPath("$.tracks[0].opaqueIds.playlistRowRef").isEqualTo(playlistRef(playlistId))
            .jsonPath("$.tracks[0].opaqueIds.playlistRowIndex").isEqualTo("102")
            .jsonPath("$.tracks[0].opaqueIds.playlistRowId").value(String.class, id::set);
        if (expectedRevision == null) response.jsonPath("$.tracks[0].opaqueIds.playlistRowRevision").doesNotExist();
        else response.jsonPath("$.tracks[0].opaqueIds.playlistRowRevision").isEqualTo(expectedRevision);
        assertThat(id.get()).matches("[0-9a-f]{64}");
        return id.get();
    }

    private WebTestClient.ResponseSpec remove(String binding, Map<String, Object> body) {
        String query = binding == null ? "" : "?expectedBindingId=" + binding;
        return web.method(HttpMethod.DELETE).uri(ME + "/playlist-tracks" + query)
            .header(RequestGuard.WRITE_HEADER, "1").header(RequestGuard.EXPECTED_OWNER_HEADER, owner)
            .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange();
    }

    private static Map<String, Object> body(String playlist, String rowId, String revision) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("playlistId", playlist, "trackIds", List.of(HASH),
            "indices", List.of(SELECTED), "expectedPlaylistRowIds", List.of(rowId)));
        if (revision != null) body.put("expectedPlaylistRevision", revision);
        return body;
    }

    private Mono<SafeHttpClient.Response> upstream(SafeHttpClient.Request request) {
        var uri = UriComponentsBuilder.fromUriString(request.url()).build();
        return switch (uri.getPath()) {
            case "/v7/get_all_list" -> reply(cloudLibrary());
            case "/pubsongs/v2/get_other_list_file_nofilt" -> {
                var query = uri.getQueryParams();
                String id = query.getFirst("global_collection_id");
                assertThat(id).isIn(PLAYLIST, OTHER_PLAYLIST);
                assertThat(query.getFirst("userid")).isEqualTo("101");
                int offset = Integer.parseInt(query.getFirst("begin_idx"));
                int size = Integer.parseInt(query.getFirst("pagesize"));
                reads.add(offset);
                ObjectNode answer = JSON.createObjectNode().put("status", 1);
                var data = answer.putObject("data").put("begin_idx", offset).put("total", tracks.size());
                var info = data.putObject("list_info").put("name", "Duplicates").put("global_collection_id", id)
                    .put("list_create_userid", 101);
                if (!omitTailRevision || offset == 0) info.put("list_ver", revision);
                var rows = data.putArray("songs");
                for (Entry entry : tracks.subList(offset, Math.min(offset + size, tracks.size()))) {
                    var row = rows.addObject().put("fileid", entry.fileId());
                    if (entry.hash() == null) row.put("shield", 1);
                    else row.put("hash", entry.hash());
                }
                yield reply(answer.toString());
            }
            case "/v4/delete_songs" -> Mono.fromCallable(() -> {
                var payload = JSON.readTree(request.body());
                assertThat(payload.path("listid").asInt()).isEqualTo(7);
                for (var row : payload.path("data")) {
                    long fileId = row.path("fileid").asLong();
                    deletes.add(fileId);
                    if (!rejectDelete) assertThat(tracks.removeIf(entry -> entry.fileId() == fileId)).isTrue();
                }
                if (!rejectDelete) revision++;
                return response(rejectDelete ? "{\"status\":1,\"data\":{\"error_code\":45059}}" : "{\"status\":1,\"error_code\":0}");
            });
            default -> throw new AssertionError("Unexpected KuGou fixture endpoint: " + uri.getPath());
        };
    }

    private String cloudLibrary() {
        return """
            {"status":1,"data":{"info":[
              {"type":0,"listid":7,"name":"Duplicates","global_collection_id":"own_gid","pic":"https://imge.kugou.com/cover.jpg"},
              {"type":0,"listid":8,"name":"Other","global_collection_id":"other_gid","pic":"https://imge.kugou.com/cover.jpg"},
              {"type":0,"listid":9,"name":"我喜欢","global_collection_id":"old-likes","pic":"https://imge.kugou.com/cover.jpg"},
              %s
              {"type":1,"listid":11,"name":"我喜欢","global_collection_id":"subscribed"}
            ]}}
            """.formatted(builtInLiked ? """
              {"type":0,"listid":"2","name":"Renamed favorites","global_collection_id":"red-heart","pic":"https://imge.kugou.com/cover.jpg"},
            """ : "");
    }

    private static String playlistRef(String playlist) {
        return ResourceRefCodec.encode(new ResourceRef("kugou", null, ResourceKind.PLAYLIST, playlist));
    }

    private static Mono<SafeHttpClient.Response> reply(String body) {
        return Mono.just(response(body));
    }

    private static SafeHttpClient.Response response(String body) {
        return new SafeHttpClient.Response(200, Map.of(), body.getBytes(StandardCharsets.UTF_8));
    }

    private record Entry(long fileId, String hash) {}
}
