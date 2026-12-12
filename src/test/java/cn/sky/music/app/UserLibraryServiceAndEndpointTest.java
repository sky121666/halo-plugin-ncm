package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.GenerationLabels;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.featured.PreflightJobService;
import cn.sky.music.core.model.ClientConfigExtension;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.model.UserLibraryData;
import cn.sky.music.core.model.UserLibraryManifest;
import cn.sky.music.core.model.UserLibraryNotes;
import cn.sky.music.core.model.UserLibraryPlaylist;
import cn.sky.music.core.model.UserLibraryScratchpad;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.yaml.snakeyaml.Yaml;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.plugin.PluginContext;

class UserLibraryServiceAndEndpointTest {

    private static final Instant NOW = Instant.parse("2026-12-09T04:00:00Z");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FakeExtensionClient fake;
    private MusicProvider.MusicClock clock;
    private SecretBox secretBox;
    private V1SecretStore secretStore;
    private AccountPoolService poolService;
    private ProviderRegistry registry;
    private MediaTicketService tickets;
    private MusicAccessService access;
    private RequestGuard guard;
    private AtomicReference<MusicSettings.LibrarySync> librarySyncRef;
    private AtomicReference<MusicSettings.Network> networkRef;
    private MusicSettings settings;
    private RateLimiter limiter;
    private UserLibraryService libraryService;
    private MusicUcEndpoint ucEndpoint;
    private MusicConsoleEndpoint consoleEndpoint;
    private MusicPublicEndpoint publicEndpoint;

    @BeforeEach
    void setUp() {
        fake = new FakeExtensionClient();
        clock = () -> NOW;
        secretBox = SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32]));
        secretStore = new V1SecretStore(fake.client(), secretBox);
        poolService = new AccountPoolService(fake.client(), secretStore, clock, PoolAdmission.defaults(), "node-1");

        MusicProvider fixedSource = stubProvider("alpha",
            MusicProvider.AccessModel.PUBLIC_GUEST_AND_ACCOUNT, MusicProvider.ServerModel.FIXED_UPSTREAM);
        MusicProvider nasSource = stubProvider("bravo",
            MusicProvider.AccessModel.ACCOUNT_ONLY, MusicProvider.ServerModel.ADMIN_MANAGED_SERVER);
        registry = new ProviderRegistry(List.of(fixedSource, nasSource));

        tickets = new MediaTicketService(secretBox.deriveSubKeyOrNull("media-ticket-hmac-v1"), clock);
        access = new MusicAccessService(registry, poolService, secretStore, fake.client(), tickets, clock);
        guard = new RequestGuard(fake.client(), null);

        librarySyncRef = new AtomicReference<>(MusicSettings.LibrarySync.DEFAULT);
        networkRef = new AtomicReference<>(MusicSettings.Network.DEFAULT);
        settings = new MusicSettings(null, fake.client()) {
            @Override
            public Mono<LibrarySync> librarySync() {
                return Mono.just(librarySyncRef.get());
            }

            @Override
            public Mono<Network> network() {
                return Mono.just(networkRef.get());
            }
        };
        limiter = new RateLimiter(1024, clock);
        libraryService = new UserLibraryService(fake.client(), registry, access, settings, clock);
        byte[] riskKey = secretBox.deriveSubKeyOrNull("risk-token-hmac-v1");
        ucEndpoint = new MusicUcEndpoint(registry, poolService, secretStore, fake.client(), access, guard,
            clock, "node-1", settings, limiter, riskKey, libraryService);
        consoleEndpoint = new MusicConsoleEndpoint(registry, poolService, secretStore, fake.client(), access,
            new PreflightJobService(clock), guard, clock, null, settings);
        publicEndpoint = new MusicPublicEndpoint(registry, poolService, access, guard, fake.client(),
            settings, null, limiter);
    }

    @Test
    @SuppressWarnings("unchecked")
    void settingsClampingAndYamlSchemaFollowContract() throws Exception {
        var clamped = new MusicSettings.LibrarySync(true, AudiencePolicy.Mode.ALL, Set.of("editor"), 999, 10, 99999);
        assertThat(clamped.audience()).isEqualTo(AudiencePolicy.Mode.AUTHENTICATED);
        assertThat(clamped.maxPlaylistsPerUser()).isEqualTo(200);
        assertThat(clamped.maxTracksPerPlaylist()).isEqualTo(50);
        assertThat(clamped.maxLibraryKiBPerUser()).isEqualTo(4096);
        assertThat(clamped.maxBytes()).isEqualTo(4096L * 1024L);

        var low = new MusicSettings.LibrarySync(false, null, null, 0, 5000, 1);
        assertThat(low.audience()).isEqualTo(AudiencePolicy.Mode.ADMIN_ONLY);
        assertThat(low.maxPlaylistsPerUser()).isEqualTo(1);
        assertThat(low.maxTracksPerPlaylist()).isEqualTo(1000);
        assertThat(low.maxLibraryKiBPerUser()).isEqualTo(128);

        Yaml yaml = new Yaml();
        try (InputStream in = getClass().getResourceAsStream("/extensions/settings.yaml")) {
            Map<String, Object> doc = yaml.load(in);
            Map<String, Object> spec = (Map<String, Object>) doc.get("spec");
            List<Map<String, Object>> forms = (List<Map<String, Object>>) spec.get("forms");
            Map<String, Object> group = forms.stream()
                .filter(f -> "librarySync".equals(f.get("group")))
                .findFirst()
                .orElseThrow();
            assertThat(group.get("label")).isEqualTo("资料库存储");
            List<Map<String, Object>> schema = (List<Map<String, Object>>) group.get("formSchema");
            Map<String, Object> audienceField = schema.stream()
                .filter(f -> "audience".equals(f.get("name"))).findFirst().orElseThrow();
            assertThat(audienceField.get("id")).isEqualTo("librarySync_audience");
            assertThat(audienceField.get("value")).isEqualTo("ADMIN_ONLY");
            Map<String, Object> rolesField = schema.stream()
                .filter(f -> "allowedRoles".equals(f.get("name"))).findFirst().orElseThrow();
            assertThat(String.valueOf(rolesField.get("if")))
                .contains("$get(librarySync_audience).value === 'ROLE_ALLOWLIST'");
        }
    }

    @Test
    void pluginStartAndStopRegisterAndUnregisterAllFourLibraryModels() {
        SchemeManager schemeManager = mock(SchemeManager.class);
        Scheme dummy = mock(Scheme.class);
        when(schemeManager.fetch(GroupVersionKind.fromExtension(UserLibraryManifest.class))).thenReturn(Optional.of(dummy));
        when(schemeManager.fetch(GroupVersionKind.fromExtension(UserLibraryPlaylist.class))).thenReturn(Optional.of(dummy));
        when(schemeManager.fetch(GroupVersionKind.fromExtension(UserLibraryScratchpad.class))).thenReturn(Optional.of(dummy));
        when(schemeManager.fetch(GroupVersionKind.fromExtension(UserLibraryNotes.class))).thenReturn(Optional.of(dummy));

        MusicPlugin plugin = new MusicPlugin(mock(PluginContext.class), schemeManager);
        plugin.start();
        verify(schemeManager).register(UserLibraryManifest.class);
        verify(schemeManager).register(UserLibraryPlaylist.class);
        verify(schemeManager).register(UserLibraryScratchpad.class);
        verify(schemeManager).register(UserLibraryNotes.class);

        plugin.stop();
        verify(schemeManager).fetch(GroupVersionKind.fromExtension(UserLibraryManifest.class));
        verify(schemeManager).fetch(GroupVersionKind.fromExtension(UserLibraryPlaylist.class));
        verify(schemeManager).fetch(GroupVersionKind.fromExtension(UserLibraryScratchpad.class));
        verify(schemeManager).fetch(GroupVersionKind.fromExtension(UserLibraryNotes.class));
    }

    @Test
    void statusAudienceGateAndSelfWipeExemptionWhenDisallowed() {
        createUser("admin", NOW, List.of("super-role"));
        createUser("alice", NOW, List.of("authenticated"));

        WebTestClient adminWeb = ucClientFor("admin", List.of("super-role", "authenticated"));
        WebTestClient aliceWeb = ucClientFor("alice", List.of("authenticated"));

        // 默认 ADMIN_ONLY：管理员 allowed=true，普通用户 allowed=false
        adminWeb.get().uri("/library/status/me")
            .exchange()
            .expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody()
            .jsonPath("$.enabled").isEqualTo(true)
            .jsonPath("$.allowed").isEqualTo(true)
            .jsonPath("$.cleared").isEqualTo(false)
            .jsonPath("$.manifestRevision").isEqualTo(0)
            .jsonPath("$.audience").isEqualTo("ADMIN_ONLY")
            .jsonPath("$.maxPlaylists").isEqualTo(50)
            .jsonPath("$.maxTracksPerPlaylist").isEqualTo(500)
            .jsonPath("$.maxBytes").isEqualTo(1048576)
            .jsonPath("$.notesRevisions.0").isEqualTo(0)
            .jsonPath("$.notesRevisions.3").isEqualTo(0);

        aliceWeb.get().uri("/library/status/me")
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.allowed").isEqualTo(false);

        aliceWeb.get().uri("/library/manifest/doc")
            .exchange()
            .expectStatus().isForbidden()
            .expectBody()
            .jsonPath("$.error").isEqualTo("forbidden")
            .jsonPath("$.message").isEqualTo("当前账号未开通资料库存储");

        aliceWeb.put().uri("/library/manifest/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "playlists", List.of(), "tags", List.of()))
            .exchange()
            .expectStatus().isForbidden();

        // 临时放开 AUTHENTICATED 让 alice 写入资料库
        librarySyncRef.set(new MusicSettings.LibrarySync(
            true, AudiencePolicy.Mode.AUTHENTICATED, Set.of(), 50, 500, 1024));
        aliceWeb.put().uri("/library/playlists/favorites/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of(
                "expectedRevision", 0,
                "name", "Liked Songs",
                "entries", List.of(playlistEntry("online:alpha:1", trackMap("alpha", null, "1", "One", "https://cdn.example.com/1.jpg", null)))
            ))
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.revision").isEqualTo(1)
            .jsonPath("$.isFavorite").isEqualTo(true)
            .jsonPath("$.manifestRevision").isEqualTo(1);

        // 切回 ADMIN_ONLY 后：alice 的 GET/PUT 被拒，但 status 仍暴露其已有用量，且 DELETE 允许本人自助清空！
        librarySyncRef.set(new MusicSettings.LibrarySync(
            true, AudiencePolicy.Mode.ADMIN_ONLY, Set.of(), 50, 500, 1024));

        aliceWeb.get().uri("/library/status/me")
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.allowed").isEqualTo(false)
            .jsonPath("$.playlistCount").isEqualTo(1)
            .jsonPath("$.manifestRevision").isEqualTo(1)
            .jsonPath("$.usedBytes").value(v -> assertThat(((Number) v).longValue()).isGreaterThan(0L));

        aliceWeb.get().uri("/library/playlists/favorites/doc")
            .exchange()
            .expectStatus().isForbidden();

        // 缺少同源写头 X-Music-Request: 1 时仍须 403
        aliceWeb.delete().uri("/library/manifest/doc")
            .exchange()
            .expectStatus().isForbidden();

        // 携带 X-Music-Request: 1 后自助清空成功
        aliceWeb.delete().uri("/library/manifest/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.deleted").isEqualTo(true);

        aliceWeb.get().uri("/library/status/me")
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.usedBytes").isEqualTo(0)
            .jsonPath("$.playlistCount").isEqualTo(0)
            .jsonPath("$.cleared").isEqualTo(true)
            .jsonPath("$.manifestRevision").isEqualTo(2);

        // enabled=false 时即使 super-role 也返回 allowed=false
        librarySyncRef.set(new MusicSettings.LibrarySync(
            false, AudiencePolicy.Mode.AUTHENTICATED, Set.of(), 50, 500, 1024));
        adminWeb.get().uri("/library/status/me")
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.enabled").isEqualTo(false)
            .jsonPath("$.allowed").isEqualTo(false);

        adminWeb.delete().uri("/library/manifest/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.manifestRevision").isEqualTo(1);
        adminWeb.get().uri("/library/status/me")
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.cleared").isEqualTo(true);
        adminWeb.put().uri("/library/manifest/doc")
            .header(RequestGuard.WRITE_HEADER, "1").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 1, "resumeAfterClear", true, "playlists", List.of(), "tags", List.of()))
            .exchange().expectStatus().isForbidden();
    }

    @Test
    void staleManifestWithLatestShardWriteRevisionPreservesOtherDevicePlaylist() {
        var caller = libraryCaller();
        var favorites = Map.of("id", "favorites", "isFavorite", true, "name", "Favorites", "rank", 0);
        libraryService.putPlaylist(caller, "favorites", MAPPER.valueToTree(Map.of(
            "expectedRevision", 0, "name", "Favorites", "entries", List.of()))).block();
        var first = libraryService.putManifest(caller, MAPPER.valueToTree(Map.of(
            "expectedRevision", 1, "playlists", List.of(favorites), "tags", List.of()))).block();
        assertThat(first.revision()).isEqualTo(2L);

        libraryService.putPlaylist(caller, "extra", MAPPER.valueToTree(Map.of(
            "expectedRevision", 0, "name", "Extra", "rank", 42, "entries", List.of(
                playlistEntry("online:alpha:30", trackMap("alpha", null, "30", "Third", null, null)))))).block();
        var edit = libraryService.putPlaylist(caller, "favorites", MAPPER.valueToTree(Map.of(
            "expectedRevision", 1, "name", "Favorites", "entries", List.of(
                playlistEntry("online:alpha:20", trackMap("alpha", null, "20", "Second", null, null)))))).block();
        assertThat(edit.manifestRevision()).isEqualTo(4L);
        var saved = libraryService.putManifest(caller, MAPPER.valueToTree(Map.of(
            "expectedRevision", edit.manifestRevision(), "playlists", List.of(favorites), "tags", List.of()))).block();
        assertThat(saved.revision()).isEqualTo(5L);
        var reloaded = libraryService.getManifest(caller).block();
        assertThat(reloaded.playlists()).isEqualTo(saved.playlists());
        assertThat(reloaded.playlists()).extracting(h -> h.id()).containsExactly("favorites", "extra");
        var extra = reloaded.playlists().get(1);
        assertThat(extra.name()).isEqualTo("Extra");
        assertThat(extra.rank()).isEqualTo(42);
        assertThat(extra.revision()).isEqualTo(1L);
        assertThat(extra.trackCount()).isEqualTo(1);
        assertThat(libraryService.getPlaylist(caller, extra.id()).block().entries()).hasSize(1);

        libraryService.deletePlaylist(caller, extra.id()).block();
        assertThat(libraryService.getManifest(caller).block().playlists()).extracting(h -> h.id())
            .containsExactly("favorites");
    }

    @Test
    void omittedHeaderWithoutShardStillCountsTowardsQuotaUntilExplicitDelete() {
        var caller = libraryCaller();
        librarySyncRef.set(new MusicSettings.LibrarySync(
            true, AudiencePolicy.Mode.AUTHENTICATED, Set.of(), 1, 500, 1024));
        libraryService.putManifest(caller, MAPPER.valueToTree(Map.of("expectedRevision", 0,
            "playlists", List.of(Map.of("id", "empty")), "tags", List.of()))).block();
        var result = libraryService.putManifest(caller, MAPPER.valueToTree(Map.of("expectedRevision", 1,
            "playlists", List.of(Map.of("id", "second")), "tags", List.of()))).materialize().block();
        assertThat(result.getThrowable()).isInstanceOfSatisfying(MusicException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(MusicErrorCode.QUOTA_EXCEEDED));
        var preserved = libraryService.putManifest(caller, MAPPER.valueToTree(Map.of(
            "expectedRevision", 1, "playlists", List.of(), "tags", List.of()))).block();
        assertThat(preserved.playlists()).extracting(h -> h.id()).containsExactly("empty");
        libraryService.deletePlaylist(caller, "empty").block();
        assertThat(libraryService.getManifest(caller).block().playlists()).isEmpty();
    }

    private RequestGuard.ResolvedCaller libraryCaller() {
        var user = createUser("test-sync", NOW, List.of("authenticated"));
        librarySyncRef.set(new MusicSettings.LibrarySync(
            true, AudiencePolicy.Mode.AUTHENTICATED, Set.of(), 50, 500, 1024));
        return new RequestGuard.ResolvedCaller(true, "test-sync", AccountPoolService.deriveOwnerKey(user),
            AudiencePolicy.CallerRoles.session(Set.of("authenticated")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void fullCrudRoundTripManifestPlaylistScratchpadAndNotesWithFnv1aShard() {
        createUser("admin", NOW, List.of("super-role"));
        WebTestClient web = ucClientFor("admin", List.of("super-role", "authenticated"));

        // 空态默认读取
        web.get().uri("/library/manifest/doc")
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.revision").isEqualTo(0)
            .jsonPath("$.updatedAt").isEmpty()
            .jsonPath("$.playlists.length()").isEqualTo(0)
            .jsonPath("$.usedBytes").isEqualTo(0);

        web.get().uri("/library/playlists/favorites/doc")
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.id").isEqualTo("favorites")
            .jsonPath("$.revision").isEqualTo(0)
            .jsonPath("$.isFavorite").isEqualTo(true);

        // 非法 playlistId 拒绝 400
        web.get().uri("/library/playlists/bad.id!/doc")
            .exchange().expectStatus().isBadRequest();

        // 非 favorites 歌单禁止 isFavorite=true
        web.put().uri("/library/playlists/custom-1/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "name", "Bad", "isFavorite", true, "entries", List.of()))
            .exchange().expectStatus().isBadRequest();

        // 写入 favorites（即便传 isFavorite=false 仍强制 true）
        web.put().uri("/library/playlists/favorites/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of(
                "expectedRevision", 0,
                "name", "Liked Songs",
                "isFavorite", false,
                "rank", 512.5,
                "updatedAt", 1796785000000L,
                "entries", List.of(
                    playlistEntry("online:alpha:10", trackMap("alpha", null, "10", "First", "https://cdn.example.com/a.jpg", null)),
                    playlistEntry("online:alpha:20", trackMap("alpha", null, "20", "Second", null, null))
                )
            ))
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.revision").isEqualTo(1)
            .jsonPath("$.isFavorite").isEqualTo(true)
            .jsonPath("$.manifestRevision").isEqualTo(1);

        // 写入自定义歌单（带 origin）
        web.put().uri("/library/playlists/pl_work-1/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of(
                "expectedRevision", 0,
                "name", "Work Focus",
                "rank", 1024,
                "origin", Map.of("sourceId", "alpha", "collectionId", "99", "name", "Origin PL", "collectionType", "playlist"),
                "entries", List.of(playlistEntry("online:alpha:30", trackMap("alpha", null, "30", "Third", null, null)))
            ))
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.revision").isEqualTo(1)
            .jsonPath("$.isFavorite").isEqualTo(false)
            .jsonPath("$.origin.collectionType").isEqualTo("playlist")
            .jsonPath("$.manifestRevision").isEqualTo(2);

        // PUT manifest 重排并写 tags：即使请求里伪造 revision/trackCount，也必须保留真实分片值！
        web.put().uri("/library/manifest/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of(
                "expectedRevision", 2,
                "playlists", List.of(
                    Map.of("id", "favorites", "name", "My Likes", "isFavorite", true, "rank", 100, "trackCount", 999, "revision", 888),
                    Map.of("id", "pl_work-1", "name", "Work Focus", "isFavorite", false, "rank", 200, "trackCount", 0, "revision", 0)
                ),
                "tags", List.of(Map.of("key", "chill", "name", "Chill", "order", 1, "createdAt", 1796780000000L))
            ))
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.revision").isEqualTo(3)
            .jsonPath("$.playlists[0].trackCount").isEqualTo(2)
            .jsonPath("$.playlists[0].revision").isEqualTo(1)
            .jsonPath("$.playlists[1].trackCount").isEqualTo(1)
            .jsonPath("$.playlists[1].revision").isEqualTo(1)
            .jsonPath("$.tags[0].key").isEqualTo("chill");

        // Scratchpad CRUD
        web.put().uri("/library/scratchpad/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of(
                "expectedRevision", 0,
                "updatedAt", 1796786000000L,
                "entries", List.of(Map.of(
                    "key", "online:alpha:42",
                    "addedAt", 1796786000000L,
                    "originLabel", "Search",
                    "track", trackMap("alpha", null, "42", "FortyTwo", null, null)
                ))
            ))
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.revision").isEqualTo(1)
            .jsonPath("$.manifestRevision").isEqualTo(4);

        web.get().uri("/library/scratchpad/doc")
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.revision").isEqualTo(1)
            .jsonPath("$.entries[0].originLabel").isEqualTo("Search");

        // Notes FNV-1a 分片确定性 + 错分片拒绝
        String songKey = "online:alpha:123456";
        int expectedShard = UserLibraryService.noteShardForKey(songKey);
        assertThat(expectedShard).isBetween(0, 3);
        assertThat(UserLibraryService.noteShardForKey(songKey)).isEqualTo(expectedShard);
        int wrongShard = (expectedShard + 1) & 3;

        Map<String, Object> noteSong = new LinkedHashMap<>();
        noteSong.put("key", songKey);
        noteSong.put("tags", List.of("chill"));
        noteSong.put("tagAddedAt", Map.of("chill", 1796787000000L));
        noteSong.put("updatedAt", 1796787000000L);
        noteSong.put("track", trackMap("alpha", null, "123456", "Song", null, null));
        Map<String, Object> comment = new LinkedHashMap<>();
        comment.put("id", "c1");
        comment.put("text", "Line 1\r\nLine 2\u0007\u202E");
        comment.put("at", 12.5);
        comment.put("createdAt", 1796787000000L);
        comment.put("editedAt", null);
        noteSong.put("comments", List.of(comment));

        web.put().uri("/library/notes/" + wrongShard + "/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "updatedAt", 1796787000000L, "songs", List.of(noteSong)))
            .exchange().expectStatus().isBadRequest();

        web.put().uri("/library/notes/9/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "songs", List.of()))
            .exchange().expectStatus().isBadRequest();

        web.put().uri("/library/notes/" + expectedShard + "/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "updatedAt", 1796787000000L, "songs", List.of(noteSong)))
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.shard").isEqualTo(expectedShard)
            .jsonPath("$.revision").isEqualTo(1)
            .jsonPath("$.songs[0].comments[0].text").isEqualTo("Line 1\nLine 2")
            .jsonPath("$.songs[0].comments[0].at").isEqualTo(12.5)
            .jsonPath("$.manifestRevision").isEqualTo(5);

        // 控制台汇总接口验证 activeUsers & totalUsedBytes
        WebTestClient consoleWeb = WebTestClient.bindToRouterFunction(consoleEndpoint.endpoint())
            .webFilter((ex, ch) -> ch.filter(ex).contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "n/a",
                    List.of(new SimpleGrantedAuthority("ROLE_super-role"), new SimpleGrantedAuthority("ROLE_authenticated"))))))
            .build();
        consoleWeb.get().uri("/library-sync/status")
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.enabled").isEqualTo(true)
            .jsonPath("$.audience").isEqualTo("ADMIN_ONLY")
            .jsonPath("$.activeUsers").isEqualTo(1)
            .jsonPath("$.totalUsedBytes").value(v -> assertThat(((Number) v).longValue()).isGreaterThan(0L));

        // 幂等删除不存在的歌单不递增 manifestRevision
        web.delete().uri("/library/playlists/never-existed/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.deleted").isEqualTo(true)
            .jsonPath("$.manifestRevision").isEqualTo(5);

        // 删除已有歌单 / scratchpad / notes 分片同步更新 manifest
        web.delete().uri("/library/playlists/pl_work-1/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.manifestRevision").isEqualTo(6);
        web.delete().uri("/library/scratchpad/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.manifestRevision").isEqualTo(7);
        web.delete().uri("/library/notes/" + expectedShard + "/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.manifestRevision").isEqualTo(8);

        Map<String, Object> manifest = web.get().uri("/library/manifest/doc")
            .exchange().expectStatus().isOk()
            .expectBody(Map.class).returnResult().getResponseBody();
        assertThat(manifest).isNotNull();
        assertThat(((Number) manifest.get("scratchpadRevision")).longValue()).isEqualTo(0L);
        Map<String, Object> nr = (Map<String, Object>) manifest.get("notesRevisions");
        assertThat(((Number) nr.get(String.valueOf(expectedShard))).longValue()).isEqualTo(0L);
    }

    @Test
    void casConflictsOptimisticLockingRetryAndPublicConfigConflictMapping() {
        createUser("admin", NOW, List.of("super-role"));
        WebTestClient web = ucClientFor("admin", List.of("super-role", "authenticated"));

        // 缺少 expectedRevision -> 400
        web.put().uri("/library/manifest/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("playlists", List.of(), "tags", List.of()))
            .exchange().expectStatus().isBadRequest();

        // 文档不存在但 expectedRevision != 0 -> 409
        web.put().uri("/library/manifest/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 1, "playlists", List.of(), "tags", List.of()))
            .exchange().expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error").isEqualTo("conflict");

        // 正常写入 revision 1，再用旧 expectedRevision=0 写 -> 409
        web.put().uri("/library/manifest/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "playlists", List.of(), "tags", List.of()))
            .exchange().expectStatus().isOk();

        web.put().uri("/library/manifest/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "playlists", List.of(), "tags", List.of()))
            .exchange().expectStatus().isEqualTo(409);

        // 模拟底层 OptimisticLockingFailureException（主分片直接映射 409，而非 503）
        AtomicInteger failPlaylistUpdates = new AtomicInteger(1);
        AtomicInteger failManifestUpdates = new AtomicInteger(0);
        AtomicInteger failConfigCreates = new AtomicInteger(1);
        ReactiveExtensionClient flakyClient = (ReactiveExtensionClient) Proxy.newProxyInstance(
            ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] { ReactiveExtensionClient.class },
            (p, method, args) -> {
                if ("create".equals(method.getName()) && args[0] instanceof UserLibraryPlaylist
                    && failPlaylistUpdates.getAndDecrement() > 0) {
                    return Mono.error(new OptimisticLockingFailureException("simulated race"));
                }
                if ("update".equals(method.getName()) && args[0] instanceof UserLibraryManifest
                    && failManifestUpdates.getAndDecrement() > 0) {
                    return Mono.error(new OptimisticLockingFailureException("transient manifest conflict"));
                }
                if ("create".equals(method.getName()) && args[0] instanceof ClientConfigExtension
                    && failConfigCreates.getAndDecrement() > 0) {
                    return Mono.error(new DuplicateKeyException("simulated duplicate key"));
                }
                return method.invoke(fake.client(), args);
            });

        UserLibraryService flakyLib = new UserLibraryService(flakyClient, registry, access, settings, clock);
        MusicUcEndpoint flakyUc = new MusicUcEndpoint(registry, poolService, secretStore, flakyClient, access,
            new RequestGuard(flakyClient, null), clock, "node-1", settings, limiter, new byte[32], flakyLib);
        WebTestClient flakyUcWeb = WebTestClient.bindToRouterFunction(flakyUc.endpoint())
            .webFilter((ex, ch) -> ch.filter(ex).contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "n/a",
                    List.of(new SimpleGrantedAuthority("ROLE_super-role"), new SimpleGrantedAuthority("ROLE_authenticated"))))))
            .build();

        flakyUcWeb.put().uri("/library/playlists/race/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "name", "Race", "entries", List.of()))
            .exchange().expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error").isEqualTo("conflict");

        // Manifest 摘要同步遇到 2 次瞬时 OptimisticLockingFailureException 时自动重试成功
        failManifestUpdates.set(2);
        flakyUcWeb.put().uri("/library/playlists/retry-ok/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "name", "Retry OK", "entries", List.of()))
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.revision").isEqualTo(1)
            .jsonPath("$.manifestRevision").isEqualTo(2);

        // MusicPublicEndpoint.putMyConfig / putConfigDefaults 并发冲突映射 409（非 503）
        MusicPublicEndpoint flakyPub = new MusicPublicEndpoint(registry, poolService, access,
            new RequestGuard(flakyClient, null), flakyClient, settings, null, limiter);
        WebTestClient flakyPubWeb = WebTestClient.bindToRouterFunction(flakyPub.endpoint())
            .webFilter((ex, ch) -> ch.filter(ex).contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "n/a",
                    List.of(new SimpleGrantedAuthority("ROLE_super-role"), new SimpleGrantedAuthority("ROLE_authenticated"))))))
            .build();

        flakyPubWeb.put().uri("/my-configs/folia")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"expectedRevision\":0,\"config\":{\"volume\":0.5}}")
            .exchange().expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error").isEqualTo("conflict");

        failConfigCreates.set(1);
        flakyPubWeb.put().uri("/config-defaults/folia")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"expectedRevision\":0,\"config\":{\"theme\":\"site\"}}")
            .exchange().expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error").isEqualTo("conflict");
    }

    @Test
    void enforcesQuotasAndHard200KiBBodyLimit() throws Exception {
        createUser("admin", NOW, List.of("super-role"));
        librarySyncRef.set(new MusicSettings.LibrarySync(
            true, AudiencePolicy.Mode.ADMIN_ONLY, Set.of(), 1, 50, 128));
        WebTestClient web = ucClientFor("admin", List.of("super-role", "authenticated"));

        // 1. > 200 KiB 原始请求体在 JSON 解析前即被拒绝 400
        String oversizedBody = "{\"expectedRevision\":0,\"name\":\"" + "x".repeat(205_000) + "\",\"entries\":[]}";
        web.put().uri("/library/playlists/big/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(oversizedBody)
            .exchange().expectStatus().isBadRequest()
            .expectBody().jsonPath("$.error").isEqualTo("invalid_argument");

        // 2. maxTracksPerPlaylist = 50 -> 51 首被拒 QUOTA_EXCEEDED
        List<Map<String, Object>> fiftyOne = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            fiftyOne.add(playlistEntry("online:alpha:" + i, trackMap("alpha", null, String.valueOf(i), "T" + i, null, null)));
        }
        web.put().uri("/library/playlists/favorites/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "name", "Fav", "entries", fiftyOne))
            .exchange().expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error").isEqualTo("quota_exceeded");

        // 3. maxPlaylistsPerUser = 1 -> 第 1 个成功，第 2 个被拒 QUOTA_EXCEEDED
        web.put().uri("/library/playlists/favorites/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "name", "Fav", "entries", List.of()))
            .exchange().expectStatus().isOk();

        web.put().uri("/library/playlists/second/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "name", "Second", "entries", List.of()))
            .exchange().expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error").isEqualTo("quota_exceeded");

        // 4. maxLibraryKiBPerUser = 128 KiB -> 写入 > 128 KiB 的总容量（但单次请求 < 200 KiB）被拒 QUOTA_EXCEEDED
        librarySyncRef.set(new MusicSettings.LibrarySync(
            true, AudiencePolicy.Mode.ADMIN_ONLY, Set.of(), 5, 500, 128));
        String padTitle = "A".repeat(240);
        List<Map<String, Object>> heavyEntries = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            heavyEntries.add(playlistEntry("online:alpha:h" + i,
                trackMap("alpha", null, "h" + i, padTitle, "https://cdn.example.com/" + "p".repeat(120) + i + ".jpg", null)));
        }
        byte[] payload = MAPPER.writeValueAsBytes(Map.of(
            "expectedRevision", 0, "name", "Heavy1", "entries", heavyEntries));
        assertThat(payload.length).isLessThan(UserLibraryService.MAX_BODY_BYTES);
        assertThat(payload.length).isGreaterThan(65_000);
        assertThat(payload.length).isLessThan(110_000);

        web.put().uri("/library/playlists/heavy1/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange().expectStatus().isOk();

        // 第二个 ~110 KiB 歌单导致总容量 > 128 KiB，必须被拒且不落库
        web.put().uri("/library/playlists/heavy2/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(payload)
            .exchange().expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error").isEqualTo("quota_exceeded");
        String adminHash = UserLibraryData.ownerHash("admin#" + NOW);
        assertThat(fake.existsRaw(UserLibraryPlaylist.class,
            UserLibraryPlaylist.extensionName(adminHash, "heavy2"))).isFalse();
    }

    @Test
    void sanitizesTracksCoversControlCharsRejectsLocalAndHydratesCoverRefOnGet() {
        createUser("admin", NOW, List.of("super-role"));
        String adminOwnerKey = "admin#" + NOW;
        String srvId = UUID.randomUUID().toString();
        ServerDefinition.Spec srvSpec = new ServerDefinition.Spec();
        srvSpec.setDisplayName("My NAS");
        srvSpec.setBaseUrl("https://nas.example.com");
        fake.client().create(ServerDefinition.create("bravo", srvId, srvSpec)).block();
        poolService.registerServer("bravo", srvId).block();

        // 为 admin 挂上 bravo 个人绑定（用于验证 GET 封面票据按需重签）
        String credSec = "music-v1-cred-bravo-test";
        secretStore.createImmutable(new V1SecretStore.SecretMeta(
            credSec, "bravo", "cred", adminOwnerKey, "op1", NOW.plusSeconds(3600), false, "test"),
            Map.of("token", "t")).block();
        ProviderAccountPool pool = poolService.getOrCreatePool("bravo").block();
        ProviderAccountPool.Binding binding = new ProviderAccountPool.Binding();
        binding.setBindingId("b-1");
        binding.setAccountId("acc-1");
        binding.setServerId(srvId);
        binding.setSecretName(credSec);
        binding.setStatus(ProviderAccountPool.BindingStatus.ACTIVE);
        pool.getSpec().getBindings().put(adminOwnerKey, binding);
        fake.client().update(pool).block();

        WebTestClient web = ucClientFor("admin", List.of("super-role", "authenticated"));

        // 1. 拒绝 local provider、URL serverId、原型污染键
        web.put().uri("/library/playlists/bad/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "name", "Bad",
                "entries", List.of(playlistEntry("local:1", trackMap("local", null, "1", "Local", null, null)))))
            .exchange().expectStatus().isBadRequest();

        web.put().uri("/library/playlists/bad/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "name", "Bad",
                "entries", List.of(playlistEntry("online:bravo:1",
                    trackMap("bravo", "https://127.0.0.1:8080", "1", "SSRF", null, null)))))
            .exchange().expectStatus().isBadRequest();

        Map<String, Object> protoTrack = trackMap("alpha", null, "1", "Proto", null, null);
        protoTrack.put("opaqueIds", Map.of("__proto__", "evil"));
        web.put().uri("/library/playlists/bad/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "name", "Bad",
                "entries", List.of(playlistEntry("online:alpha:1", protoTrack))))
            .exchange().expectStatus().isBadRequest();

        // 2. coverUrl 清洗覆盖全部危险形态
        assertThat(UserLibraryService.sanitizeCoverUrl("https://cdn.example.com/c.jpg?size=300"))
            .isEqualTo("https://cdn.example.com/c.jpg?size=300");
        assertThat(UserLibraryService.sanitizeCoverUrl("/music/v1/media/abc?ticket=123")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://site.example.com/music/v1/media/abc?ticket=123")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://cdn.example.com/c.jpg?token=xyz")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://cdn.example.com/c.jpg?apiKey=xyz")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://cdn.example.com/c.jpg?secret=1")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://cdn.example.com/c.jpg?password=1")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://cdn.example.com/c.jpg?cookie=1")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("data:image/png;base64,AAAA")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("http://cdn.example.com/c.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://localhost/c.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://127.0.0.1/c.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://10.0.0.8/c.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://192.168.1.9/c.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://172.16.5.4/c.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://[::1]/c.jpg")).isNull();

        // 3. PUT 清洗控制/双向字符、FIXED_UPSTREAM 强制 serverId=null、剥离旧 ticket 封面，GET 按 coverRef 重签新票据
        String coverRef = ResourceRefCodec.encode(new ResourceRef("bravo", srvId, ResourceKind.COVER, "cov-7"));
        web.put().uri("/library/playlists/clean/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of(
                "expectedRevision", 0,
                "name", "Clean\u0000\u202EList",
                "entries", List.of(
                    playlistEntry("online:alpha:1", trackMap("alpha", "ignored-srv", "1", "Hi\u0007\u2066There",
                        "https://192.168.1.1/lan.jpg", null)),
                    playlistEntry("online:bravo:7", trackMap("bravo", srvId, "7", "NAS Track",
                        "https://site.example.com/music/v1/media/old?ticket=stale", coverRef))
                )
            ))
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.name").isEqualTo("CleanList")
            .jsonPath("$.entries[0].track.serverId").isEmpty()
            .jsonPath("$.entries[0].track.title").isEqualTo("HiThere")
            .jsonPath("$.entries[0].track.coverUrl").isEmpty()
            .jsonPath("$.entries[1].track.coverUrl").isEmpty()
            .jsonPath("$.entries[1].track.coverRef").isEqualTo(coverRef);

        // GET 时有效绑定自动签发同源短票据封面 URL
        web.get().uri("/library/playlists/clean/doc")
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.entries[1].track.coverUrl")
            .value(url -> assertThat(String.valueOf(url))
                .startsWith("/music/v1/media/" + coverRef + "?ticket="));

        // 撤除绑定后，GET 仍成功返回 200，coverUrl fail-open 回落为 null
        ProviderAccountPool latestPool = poolService.getOrCreatePool("bravo").block();
        latestPool.getSpec().getBindings().remove(adminOwnerKey);
        fake.client().update(latestPool).block();

        web.get().uri("/library/playlists/clean/doc")
            .exchange().expectStatus().isOk()
            .expectBody()
            .jsonPath("$.entries[1].track.coverUrl").isEmpty();

        // ownerKey 哈希碰撞防御：若底层 Extension ownerKey 与调用者不符 -> 403
        String adminHash = UserLibraryData.ownerHash(adminOwnerKey);
        UserLibraryPlaylist tampered = fake.client()
            .fetch(UserLibraryPlaylist.class, UserLibraryPlaylist.extensionName(adminHash, "clean")).block();
        tampered.getSpec().setOwnerKey("other-user#" + NOW);
        fake.client().update(tampered).block();

        web.get().uri("/library/playlists/clean/doc")
            .exchange().expectStatus().isForbidden();
    }

    @Test
    void enforcesRateLimitsOnLibraryAndPublicEndpoints() {
        createUser("admin", NOW, List.of("super-role"));
        networkRef.set(new MusicSettings.Network(
            "", "", false, List.of(), 1, 2, 2, 30, 300, 600, 16, 2));

        WebTestClient ucWeb = ucClientFor("admin", List.of("super-role", "authenticated"));
        ucWeb.get().uri("/library/status/me").exchange().expectStatus().isOk();
        ucWeb.get().uri("/library/status/me").exchange().expectStatus().isOk();
        ucWeb.get().uri("/library/status/me").exchange().expectStatus().isEqualTo(429);

        WebTestClient pubWeb = WebTestClient.bindToRouterFunction(publicEndpoint.endpoint())
            .webFilter((ex, ch) -> ch.filter(ex.mutate()
                    .request(r -> r.remoteAddress(new InetSocketAddress("203.0.113.10", 54321)))
                    .build())
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                    new UsernamePasswordAuthenticationToken("admin", "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_super-role"), new SimpleGrantedAuthority("ROLE_authenticated"))))))
            .build();

        pubWeb.get().uri("/my-configs/folia").exchange().expectStatus().isOk();
        pubWeb.get().uri("/my-configs/folia").exchange().expectStatus().isOk();
        pubWeb.get().uri("/my-configs/folia").exchange().expectStatus().isEqualTo(429);

        pubWeb.post().uri("/link-resolve")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"text\":\"\"}")
            .exchange().expectStatus().isOk();
        pubWeb.post().uri("/link-resolve")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"text\":\"\"}")
            .exchange().expectStatus().isOk();
        pubWeb.post().uri("/link-resolve")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"text\":\"\"}")
            .exchange().expectStatus().isEqualTo(429);
    }

    @Test
    void maintenanceSchedulerSweepsOrphanUserExtensionsAndPreservesActiveAndSiteDefaults() {
        // 1. 活跃用户 alive -> 必须保留
        createUser("alive", NOW, List.of("authenticated"));
        String aliveKey = "alive#" + NOW;
        seedAllUserExtensions(aliveKey);

        // 2. 已硬删除用户 gone -> 必须全部清理（5 个 Extension）
        String goneKey = "gone#" + NOW;
        seedAllUserExtensions(goneKey);

        // 3. 已软删除用户 softdel -> 必须全部清理（5 个 Extension）
        User soft = createUser("softdel", NOW, List.of("authenticated"));
        soft.getMetadata().setDeletionTimestamp(NOW.plusSeconds(10));
        fake.client().update(soft).block();
        String softKey = "softdel#" + NOW;
        seedAllUserExtensions(softKey);

        // 4. 删除后重建同名用户 reborn（旧 creationTimestamp 数据必须清理，新代次必须保留）
        Instant newerTs = NOW.plusSeconds(3600);
        createUser("reborn", newerTs, List.of("authenticated"));
        String oldRebornKey = "reborn#" + NOW;
        String newRebornKey = "reborn#" + newerTs;
        seedAllUserExtensions(oldRebornKey);
        seedAllUserExtensions(newRebornKey);

        // 5. 站点默认配置（purpose=config-defaults, ownerKey=null）绝不能被误删
        ClientConfigExtension siteDefaults = ClientConfigExtension.create(
            ClientConfigExtension.siteDefaultsName("folia"), "folia", null);
        fake.client().create(siteDefaults).block();

        // 6. 非 v1 标签的历史遗留对象绝不能被误删
        ClientConfigExtension legacyCfg = ClientConfigExtension.create("legacy-cfg", "folia", "gone#" + NOW);
        legacyCfg.getMetadata().getLabels().put(GenerationLabels.LABEL_GENERATION, "v0");
        fake.client().create(legacyCfg).block();

        MusicMaintenanceScheduler scheduler = new MusicMaintenanceScheduler(registry, poolService, fake.client());
        Integer swept = scheduler.sweepOrphanUserExtensions().block();
        assertThat(swept).isEqualTo(15); // gone(5) + softdel(5) + oldReborn(5)

        assertUserExtensionsExist(aliveKey, true);
        assertUserExtensionsExist(newRebornKey, true);
        assertUserExtensionsExist(goneKey, false);
        assertUserExtensionsExist(softKey, false);
        assertUserExtensionsExist(oldRebornKey, false);
        assertThat(fake.existsRaw(ClientConfigExtension.class, ClientConfigExtension.siteDefaultsName("folia"))).isTrue();
        assertThat(fake.existsRaw(ClientConfigExtension.class, "legacy-cfg")).isTrue();
    }

    @Test
    void expectedOwnerMismatchReturnsAuthExpiredOnLibraryAndMyConfigs() {
        User alice = createUser("alice", NOW, List.of("authenticated"));
        String aliceKey = AccountPoolService.deriveOwnerKey(alice);
        String wrongKey = "bob#" + NOW;
        librarySyncRef.set(new MusicSettings.LibrarySync(
            true, AudiencePolicy.Mode.AUTHENTICATED, Set.of(), 50, 500, 1024));

        WebTestClient ucAlice = ucClientFor("alice", List.of("authenticated"));
        ucAlice.get().uri("/library/status/me")
            .header(RequestGuard.EXPECTED_OWNER_HEADER, wrongKey)
            .exchange()
            .expectStatus().isUnauthorized()
            .expectBody().jsonPath("$.error").isEqualTo("auth_expired");

        ucAlice.put().uri("/library/playlists/pl-1/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .header(RequestGuard.EXPECTED_OWNER_HEADER, wrongKey)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("expectedRevision", 0, "name", "Hijack", "entries", List.of()))
            .exchange()
            .expectStatus().isUnauthorized()
            .expectBody().jsonPath("$.error").isEqualTo("auth_expired");

        ucAlice.delete().uri("/library/manifest/doc")
            .header(RequestGuard.WRITE_HEADER, "1")
            .header(RequestGuard.EXPECTED_OWNER_HEADER, wrongKey)
            .exchange()
            .expectStatus().isUnauthorized()
            .expectBody().jsonPath("$.error").isEqualTo("auth_expired");

        ucAlice.get().uri("/library/status/me")
            .header(RequestGuard.EXPECTED_OWNER_HEADER, aliceKey)
            .exchange()
            .expectStatus().isOk();

        WebTestClient pubAlice = publicClientFor("alice", List.of("authenticated"));
        pubAlice.get().uri("/my-configs/folia")
            .header(RequestGuard.EXPECTED_OWNER_HEADER, wrongKey)
            .exchange()
            .expectStatus().isUnauthorized()
            .expectBody().jsonPath("$.error").isEqualTo("auth_expired");

        pubAlice.put().uri("/my-configs/folia")
            .header(RequestGuard.WRITE_HEADER, "1")
            .header(RequestGuard.EXPECTED_OWNER_HEADER, wrongKey)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("config", Map.of("language", "en")))
            .exchange()
            .expectStatus().isUnauthorized()
            .expectBody().jsonPath("$.error").isEqualTo("auth_expired");

        pubAlice.get().uri("/my-configs/folia")
            .header(RequestGuard.EXPECTED_OWNER_HEADER, aliceKey)
            .exchange()
            .expectStatus().isOk();
    }

    @Test
    void concurrentPutPlaylistSerializesOwnerQuotaAndPreventsOverrun() {
        User alice = createUser("alice", NOW, List.of("authenticated"));
        String aliceKey = AccountPoolService.deriveOwnerKey(alice);
        var caller = new RequestGuard.ResolvedCaller(
            true, "alice", aliceKey, AudiencePolicy.CallerRoles.session(Set.of("authenticated")));
        librarySyncRef.set(new MusicSettings.LibrarySync(
            true, AudiencePolicy.Mode.AUTHENTICATED, Set.of(), 1, 500, 128));

        var bodyA = MAPPER.valueToTree(Map.of("expectedRevision", 0, "name", "A", "entries", List.of()));
        var bodyB = MAPPER.valueToTree(Map.of("expectedRevision", 0, "name", "B", "entries", List.of()));

        var res = Mono.zip(
            libraryService.putPlaylist(caller, "pl-a", bodyA).materialize(),
            libraryService.putPlaylist(caller, "pl-b", bodyB).materialize()
        ).block();

        assertThat(res).isNotNull();
        long successes = List.of(res.getT1(), res.getT2()).stream().filter(s -> s.isOnNext()).count();
        long quotaFailures = List.of(res.getT1(), res.getT2()).stream()
            .filter(s -> s.isOnError()
                && s.getThrowable() instanceof MusicException me
                && me.errorCode() == MusicErrorCode.QUOTA_EXCEEDED)
            .count();
        assertThat(successes).isEqualTo(1L);
        assertThat(quotaFailures).isEqualTo(1L);

        var manifest = libraryService.getManifest(caller).block();
        assertThat(manifest).isNotNull();
        assertThat(manifest.playlists()).hasSize(1);
    }

    @Test
    void clearRemovesPersonalDataAndBlocksWritesUntilExplicitCurrentRevisionResume() {
        var caller = libraryCaller();
        var web = ucClientFor("test-sync", List.of("authenticated"));
        String hash = UserLibraryData.ownerHash(caller.ownerKey());
        seedAllUserExtensions(caller.ownerKey());
        libraryService.putManifest(caller, MAPPER.valueToTree(Map.of("expectedRevision", 0,
            "playlists", List.of(Map.of("id", "favorites", "name", "Private")),
            "tags", List.of(Map.of("key", "private"))))).block();
        for (int attempt = 0; attempt < 2; attempt++) {
            web.delete().uri("/library/manifest/doc").header(RequestGuard.WRITE_HEADER, "1")
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.manifestRevision").isEqualTo(2);
        }
        assertThat(fake.existsRaw(UserLibraryPlaylist.class, UserLibraryPlaylist.extensionName(hash, "favorites"))).isFalse();
        assertThat(fake.existsRaw(UserLibraryScratchpad.class, UserLibraryScratchpad.extensionName(hash))).isFalse();
        assertThat(fake.existsRaw(UserLibraryNotes.class, UserLibraryNotes.extensionName(hash, 0))).isFalse();
        var marker = fake.client().fetch(UserLibraryManifest.class, UserLibraryManifest.extensionName(hash))
            .block().getSpec();
        assertThat(marker.isCleared()).isTrue();
        assertThat(marker.getPlaylists()).isEmpty();
        assertThat(marker.getTags()).isEmpty();
        assertThat(marker.getShardBytes()).isEmpty();
        assertThat(marker.getUsedBytes()).isZero();
        assertThat(marker.getNotesRevisions()).isEqualTo(UserLibraryData.emptyNotesRevisions());
        assertThat(marker.getScratchpadRevision()).isZero();
        assertThat(libraryService.getConsoleStatus().block().activeUsers()).isZero();

        // 即使旧设备重读最新修订或按空库从零开始上传，也不能静默恢复。
        for (String path : List.of("playlists/favorites", "scratchpad", "notes/0")) {
            web.put().uri("/library/" + path + "/doc").header(RequestGuard.WRITE_HEADER, "1")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("expectedRevision", 0, "entries", List.of(), "songs", List.of()))
                .exchange().expectStatus().isEqualTo(409);
        }
        putManifest(web, Map.of("expectedRevision", 2, "playlists", List.of(), "tags", List.of()))
            .expectStatus().isEqualTo(409);
        putManifest(web, Map.of("expectedRevision", 1, "resumeAfterClear", true, "playlists", List.of(), "tags", List.of()))
            .expectStatus().isEqualTo(409);
        putManifest(web, Map.of("expectedRevision", 2, "resumeAfterClear", "true", "playlists", List.of(), "tags", List.of()))
            .expectStatus().isBadRequest();
        putManifest(web, Map.of("expectedRevision", 2, "resumeAfterClear", true,
            "playlists", List.of(Map.of("id", "old")), "tags", List.of())).expectStatus().isBadRequest();
        web.get().uri("/library/status/me").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.cleared").isEqualTo(true).jsonPath("$.manifestRevision").isEqualTo(2);

        putManifest(web, Map.of("expectedRevision", 2, "resumeAfterClear", true, "playlists", List.of(), "tags", List.of()))
            .expectStatus().isOk().expectBody().jsonPath("$.revision").isEqualTo(3)
            .jsonPath("$.playlists").isEmpty().jsonPath("$.tags").isEmpty();
        web.get().uri("/library/status/me").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.cleared").isEqualTo(false).jsonPath("$.manifestRevision").isEqualTo(3);
        putManifest(web, Map.of("expectedRevision", 3, "resumeAfterClear", true, "playlists", List.of(), "tags", List.of()))
            .expectStatus().isEqualTo(409);
        var body = MAPPER.valueToTree(Map.of("expectedRevision", 0, "entries", List.of(), "songs", List.of()));
        assertThat(libraryService.putPlaylist(caller, "favorites", body).block().manifestRevision()).isEqualTo(4L);
        assertThat(libraryService.putScratchpad(caller, body).block().manifestRevision()).isEqualTo(5L);
        assertThat(libraryService.putNotes(caller, "0", body).block().manifestRevision()).isEqualTo(6L);
    }

    private WebTestClient.ResponseSpec putManifest(WebTestClient web, Map<String, Object> body) {
        return web.put().uri("/library/manifest/doc").header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange();
    }

    @Test
    void shardArrivingAfterAnotherInstanceClearsIsRemovedAndDoesNotBlockResume() {
        var caller = libraryCaller();
        ReactiveExtensionClient racingClient = (ReactiveExtensionClient) Proxy.newProxyInstance(
            ReactiveExtensionClient.class.getClassLoader(), new Class<?>[] { ReactiveExtensionClient.class },
            (proxy, method, args) -> {
                if ("create".equals(method.getName()) && args[0] instanceof UserLibraryPlaylist playlist) {
                    // 分片已通过旧实例的写入检查，在真正落库前让另一实例完成清空。
                    return libraryService.deleteAll(caller).then(fake.client().create(playlist));
                }
                return method.invoke(fake.client(), args);
            });
        var staleService = new UserLibraryService(racingClient, registry, access, settings, clock);
        var result = staleService.putPlaylist(caller, "late", MAPPER.valueToTree(Map.of(
            "expectedRevision", 0, "entries", List.of()))).materialize().block();
        assertThat(result.getThrowable()).isInstanceOfSatisfying(MusicException.class,
            ex -> assertThat(ex.errorCode()).isEqualTo(MusicErrorCode.CONFLICT));
        assertThat(fake.existsRaw(UserLibraryPlaylist.class,
            UserLibraryPlaylist.extensionName(UserLibraryData.ownerHash(caller.ownerKey()), "late"))).isFalse();
        assertThat(libraryService.getStatus(caller).block().cleared()).isTrue();
        var resumed = libraryService.putManifest(caller, MAPPER.valueToTree(Map.of("expectedRevision", 1,
            "resumeAfterClear", true, "playlists", List.of(), "tags", List.of()))).block();
        assertThat(resumed.revision()).isEqualTo(2L);
        assertThat(resumed.playlists()).isEmpty();
    }

    @Test
    void deleteAllPropagatesShardFailureAndPreservesManifestForRetry() {
        User alice = createUser("alice", NOW, List.of("authenticated"));
        String aliceKey = AccountPoolService.deriveOwnerKey(alice);
        String ownerHash = UserLibraryData.ownerHash(aliceKey);
        seedAllUserExtensions(aliceKey);

        ReactiveExtensionClient failingProxy = (ReactiveExtensionClient) Proxy.newProxyInstance(
            ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] { ReactiveExtensionClient.class },
            (proxy, method, args) -> {
                if ("delete".equals(method.getName()) && args != null && args.length == 1
                    && args[0] instanceof UserLibraryNotes) {
                    return Mono.error(new IllegalStateException("Simulated disk error"));
                }
                return method.invoke(fake.client(), args);
            });

        UserLibraryService failingService = new UserLibraryService(failingProxy, registry, access, settings, clock);
        var caller = new RequestGuard.ResolvedCaller(
            true, "alice", aliceKey, AudiencePolicy.CallerRoles.session(Set.of("authenticated")));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> failingService.deleteAll(caller).block())
            .hasMessageContaining("Simulated disk error");

        // Manifest must NOT be deleted when a child shard deletion failed
        assertThat(fake.existsRaw(UserLibraryManifest.class, UserLibraryManifest.extensionName(ownerHash))).isTrue();
        assertThat(libraryService.getStatus(caller).block().cleared()).isFalse();
        assertThat(libraryService.deleteAll(caller).block().manifestRevision()).isEqualTo(1L);
        assertThat(libraryService.getStatus(caller).block().cleared()).isTrue();
    }

    @Test
    void linkResolvePreviewEnforcesProviderEnabledAndPublicReadAudience() {
        User user = createUser("reader", NOW, List.of("authenticated"));
        User admin = createUser("admin", NOW, List.of("authenticated", AudiencePolicy.ROLE_SUPER));
        AtomicInteger catalogCalls = new AtomicInteger();

        MusicProvider catalogProvider = new StubCatalogProvider(
            "gamma",
            "https://gamma.example/pl/99",
            new MusicProvider.ParsedLink(ResourceKind.PLAYLIST, "99"),
            catalogCalls);
        ProviderRegistry localRegistry = new ProviderRegistry(List.of(catalogProvider));
        MusicAccessService localAccess = new MusicAccessService(
            localRegistry, poolService, secretStore, fake.client(), tickets, clock);
        MusicPublicEndpoint localPublic = new MusicPublicEndpoint(
            localRegistry, poolService, localAccess, guard, fake.client(), settings, null, limiter);

        var pubUser = publicClientForRouter(localPublic.endpoint(), "reader", List.of("authenticated"));
        var pubAdmin = publicClientForRouter(localPublic.endpoint(), "admin", List.of("authenticated", AudiencePolicy.ROLE_SUPER));

        // 1. Disabled provider: link parses locally, zero catalog calls, preview redacted
        var q1 = poolService.readQuota("gamma").block();
        poolService.updatePolicy("gamma", new AccountPoolService.PolicyUpdate(
            false, AudiencePolicy.Mode.ALL, Set.of(),
            AudiencePolicy.Mode.ADMIN_ONLY, Set.of(),
            ProviderAccountPool.LibraryWriteMode.INHERIT_BIND, q1.poolVersion())).block();

        pubUser.post().uri("/link-resolve")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("text", "https://gamma.example/pl/99"))
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.matched").isEqualTo(true)
            .jsonPath("$.title").isEmpty();
        assertThat(catalogCalls.get()).isZero();

        // 2. Enabled provider with publicRead = ADMIN_ONLY: non-admin denied preview, zero catalog calls
        var q2 = poolService.readQuota("gamma").block();
        poolService.updatePolicy("gamma", new AccountPoolService.PolicyUpdate(
            true, AudiencePolicy.Mode.ADMIN_ONLY, Set.of(),
            AudiencePolicy.Mode.ADMIN_ONLY, Set.of(),
            ProviderAccountPool.LibraryWriteMode.INHERIT_BIND, q2.poolVersion())).block();

        pubUser.post().uri("/link-resolve")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("text", "https://gamma.example/pl/99"))
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.matched").isEqualTo(true)
            .jsonPath("$.title").isEmpty();
        assertThat(catalogCalls.get()).isZero();

        // 3. Super admin passes ADMIN_ONLY publicRead policy -> receives catalog preview
        pubAdmin.post().uri("/link-resolve")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("text", "https://gamma.example/pl/99"))
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.matched").isEqualTo(true)
            .jsonPath("$.title").isEqualTo("Preview Playlist 99");
        assertThat(catalogCalls.get()).isEqualTo(1);
    }

    @Test
    void frontstageRouterEmitsAccessScopeHeaderAndTopLevelOwnerKey() {
        User alice = createUser("alice", NOW, List.of("authenticated"));
        String aliceKey = AccountPoolService.deriveOwnerKey(alice);
        AtomicInteger calls = new AtomicInteger();
        MusicProvider gamma = new StubCatalogProvider(
            "gamma",
            "https://gamma.example/pl/42",
            new MusicProvider.ParsedLink(ResourceKind.PLAYLIST, "42"),
            calls);
        ProviderRegistry localRegistry = new ProviderRegistry(List.of(gamma));
        MusicAccessService localAccess = new MusicAccessService(
            localRegistry, poolService, secretStore, fake.client(), tickets, clock);
        MusicFrontstageRouter router = new MusicFrontstageRouter(
            localRegistry, poolService, localAccess, mock(MediaProxyHandler.class),
            guard, settings, limiter, fake.client());

        WebTestClient anon = WebTestClient.bindToRouterFunction(router.musicV1Routes()).build();
        WebTestClient authed = publicClientForRouter(router.musicV1Routes(), "alice", List.of("authenticated"));

        anon.get().uri("/music/v1/providers")
            .exchange()
            .expectStatus().isOk()
            .expectBody().jsonPath("$.ownerKey").isEqualTo("guest");

        authed.get().uri("/music/v1/providers")
            .exchange()
            .expectStatus().isOk()
            .expectBody().jsonPath("$.ownerKey").isEqualTo(aliceKey);

        String plRef = ResourceRefCodec.encode(new ResourceRef("gamma", null, ResourceKind.PLAYLIST, "42"));
        String trRef = ResourceRefCodec.encode(new ResourceRef("gamma", null, ResourceKind.TRACK, "t42"));

        anon.get().uri("/music/v1/catalog/" + plRef)
            .exchange()
            .expectStatus().isOk()
            .expectHeader().valueEquals("X-Music-Access-Scope", "public");

        anon.get().uri("/music/v1/cards/" + trRef)
            .exchange()
            .expectStatus().isOk()
            .expectHeader().valueEquals("X-Music-Access-Scope", "public");

        // Tightening publicRead from ALL to AUTHENTICATED flips X-Music-Access-Scope to private
        var q = poolService.readQuota("gamma").block();
        poolService.updatePolicy("gamma", new AccountPoolService.PolicyUpdate(
            true, AudiencePolicy.Mode.AUTHENTICATED, Set.of(),
            AudiencePolicy.Mode.ADMIN_ONLY, Set.of(),
            ProviderAccountPool.LibraryWriteMode.INHERIT_BIND, q.poolVersion())).block();

        authed.get().uri("/music/v1/catalog/" + plRef)
            .exchange()
            .expectStatus().isOk()
            .expectHeader().valueEquals("X-Music-Access-Scope", "private");

        authed.get().uri("/music/v1/cards/" + trRef)
            .exchange()
            .expectStatus().isOk()
            .expectHeader().valueEquals("X-Music-Access-Scope", "private");
    }

    @Test
    void sanitizeCoverUrlRejectsSingleLabelAndInternalDomainSuffixes() {
        assertThat(UserLibraryService.sanitizeCoverUrl("https://nas/cover.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://metadata/cover.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://player.lan/cover.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://nas.home.arpa/cover.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://box.localdomain/cover.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://media.corp/cover.jpg")).isNull();
        assertThat(UserLibraryService.sanitizeCoverUrl("https://cdn.example.com/cover.jpg"))
            .isEqualTo("https://cdn.example.com/cover.jpg");
        assertThat(UserLibraryService.sanitizeCoverUrl("https://[2001:4860:4860::8888]/cover.jpg"))
            .isEqualTo("https://[2001:4860:4860::8888]/cover.jpg");
    }

    private WebTestClient publicClientFor(String username, List<String> roles) {
        return publicClientForRouter(publicEndpoint.endpoint(), username, roles);
    }

    private static WebTestClient publicClientForRouter(
        org.springframework.web.reactive.function.server.RouterFunction<org.springframework.web.reactive.function.server.ServerResponse> routes,
        String username,
        List<String> roles
    ) {
        var auth = new UsernamePasswordAuthenticationToken(
            username, "n/a",
            roles.stream().map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList());
        return WebTestClient.bindToRouterFunction(routes)
            .webFilter((ex, ch) -> ch.filter(ex)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
            .build();
    }

    private static final class StubCatalogProvider implements MusicProvider, MusicProvider.CatalogCapability {
        private final ProviderDescriptor desc;
        private final String matchUrl;
        private final ParsedLink parsedLink;
        private final AtomicInteger calls;

        StubCatalogProvider(String id, String matchUrl, ParsedLink parsedLink, AtomicInteger calls) {
            this.desc = new ProviderDescriptor(
                id, id.toUpperCase(), new Badge(id.substring(0, 1).toUpperCase(), "#111111"),
                1, "audio", AccessModel.PUBLIC_GUEST_AND_ACCOUNT, ServerModel.FIXED_UPSTREAM,
                Set.of(CapabilityFamily.CATALOG), List.of(), Set.of(), false, List.of());
            this.matchUrl = matchUrl;
            this.parsedLink = parsedLink;
            this.calls = calls;
        }

        @Override
        public ProviderDescriptor descriptor() {
            return desc;
        }

        @Override
        public Optional<ParsedLink> parseShareLink(String rawInput) {
            return matchUrl.equals(rawInput) ? Optional.of(parsedLink) : Optional.empty();
        }

        @Override
        public Mono<List<MusicModels.Track>> getTracks(CallerContext ctx, List<String> trackIds) {
            calls.incrementAndGet();
            String tid = trackIds.isEmpty() ? "t1" : trackIds.get(0);
            return Mono.just(List.of(new MusicModels.Track(
                new ResourceRef(desc.id(), null, ResourceKind.TRACK, tid),
                "Track " + tid,
                List.of(new MusicModels.ArtistSummary(new ResourceRef(desc.id(), null, ResourceKind.ARTIST, "a1"), "Singer", null, null)),
                new MusicModels.AlbumSummary(new ResourceRef(desc.id(), null, ResourceKind.ALBUM, "al1"), "Album", "https://cdn.example.com/a.jpg", null, null),
                180000L, "https://cdn.example.com/t.jpg", null, false, MusicModels.AvailabilityHint.FREE_FULL, Map.of())));
        }

        @Override
        public Mono<MusicModels.AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
            calls.incrementAndGet();
            return Mono.just(new MusicModels.AlbumDetail(
                new MusicModels.AlbumSummary(new ResourceRef(desc.id(), null, ResourceKind.ALBUM, albumId), "Album " + albumId, null, null, null),
                List.of(), "", List.of()));
        }

        @Override
        public Mono<MusicModels.ArtistDetail> getArtist(CallerContext ctx, String artistId) {
            calls.incrementAndGet();
            return Mono.just(new MusicModels.ArtistDetail(
                new MusicModels.ArtistSummary(new ResourceRef(desc.id(), null, ResourceKind.ARTIST, artistId), "Artist " + artistId, null, null),
                "", List.of(), List.of()));
        }

        @Override
        public Mono<MusicModels.PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
            calls.incrementAndGet();
            return Mono.just(new MusicModels.PlaylistDetail(
                new MusicModels.PlaylistSummary(
                    new ResourceRef(desc.id(), null, ResourceKind.PLAYLIST, playlistId),
                    "Preview Playlist " + playlistId, "", "https://cdn.example.com/p.jpg", null,
                    "Curator", "u1", 1, false, false, "1"),
                List.of(), false, 1));
        }
    }

    private void seedAllUserExtensions(String ownerKey) {
        String h = UserLibraryData.ownerHash(ownerKey);
        fake.client().create(ClientConfigExtension.create(
            ClientConfigExtension.userConfigName("folia", h), "folia", ownerKey)).block();
        fake.client().create(UserLibraryManifest.create(ownerKey, h)).block();
        fake.client().create(UserLibraryPlaylist.create(ownerKey, h, "favorites")).block();
        fake.client().create(UserLibraryScratchpad.create(ownerKey, h)).block();
        fake.client().create(UserLibraryNotes.create(ownerKey, h, 0)).block();
    }

    private void assertUserExtensionsExist(String ownerKey, boolean expected) {
        String h = UserLibraryData.ownerHash(ownerKey);
        assertThat(fake.existsRaw(ClientConfigExtension.class, ClientConfigExtension.userConfigName("folia", h))).isEqualTo(expected);
        assertThat(fake.existsRaw(UserLibraryManifest.class, UserLibraryManifest.extensionName(h))).isEqualTo(expected);
        assertThat(fake.existsRaw(UserLibraryPlaylist.class, UserLibraryPlaylist.extensionName(h, "favorites"))).isEqualTo(expected);
        assertThat(fake.existsRaw(UserLibraryScratchpad.class, UserLibraryScratchpad.extensionName(h))).isEqualTo(expected);
        assertThat(fake.existsRaw(UserLibraryNotes.class, UserLibraryNotes.extensionName(h, 0))).isEqualTo(expected);
    }

    private User createUser(String username, Instant createdAt, List<String> roles) {
        User u = new User();
        Metadata m = new Metadata();
        m.setName(username);
        m.setCreationTimestamp(createdAt);
        String jsonRoles = "[" + String.join(",", roles.stream().map(r -> "\"" + r + "\"").toList()) + "]";
        m.setAnnotations(Map.of("rbac.authorization.halo.run/role-names", jsonRoles));
        u.setMetadata(m);
        User.UserSpec spec = new User.UserSpec();
        spec.setDisabled(false);
        u.setSpec(spec);
        return fake.client().create(u).block();
    }

    private WebTestClient ucClientFor(String username, List<String> roles) {
        var auth = new UsernamePasswordAuthenticationToken(
            username, "n/a",
            roles.stream().map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList());
        return WebTestClient.bindToRouterFunction(ucEndpoint.endpoint())
            .webFilter((ex, ch) -> ch.filter(ex)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
            .build();
    }

    private static Map<String, Object> playlistEntry(String key, Map<String, Object> track) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("pos", 1024);
        m.put("addedAt", 1796781000000L);
        m.put("fromOrigin", false);
        m.put("track", track);
        return m;
    }

    private static Map<String, Object> trackMap(
        String provider, String serverId, String mediaId, String title, String coverUrl, String coverRef
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", "online:" + provider + ":" + mediaId);
        m.put("provider", provider);
        m.put("serverId", serverId);
        m.put("mediaId", mediaId);
        m.put("title", title);
        m.put("artists", List.of(Map.of("id", "a1", "name", "Artist")));
        m.put("album", Map.of("id", "al1", "title", "Album"));
        m.put("durationMs", 215000);
        m.put("coverUrl", coverUrl);
        m.put("coverRef", coverRef);
        m.put("opaqueIds", Map.of());
        return m;
    }

    private static MusicProvider stubProvider(
        String id,
        MusicProvider.AccessModel accessModel,
        MusicProvider.ServerModel serverModel
    ) {
        var desc = new MusicProvider.ProviderDescriptor(
            id, id.toUpperCase(), new MusicProvider.Badge(id.substring(0, 1).toUpperCase(), "#111111"),
            1, "native", accessModel, serverModel, Set.of(), List.of(), Set.of(), false, List.of());
        return () -> desc;
    }
}
