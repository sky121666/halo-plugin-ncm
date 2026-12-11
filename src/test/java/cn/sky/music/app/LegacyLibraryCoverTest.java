package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.app.dto.MusicApiDtos.LibraryPlaylistEntryView;
import cn.sky.music.app.dto.MusicApiDtos.LibraryTrackItem;
import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.UserLibraryData;
import cn.sky.music.core.model.UserLibraryPlaylist;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.CoverMediaVariants;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MusicModels.AlbumDetail;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.ArtistDetail;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.Track;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class LegacyLibraryCoverTest {

    private static final String PROVIDER = "qq";
    private static final String OWNER = "cover-fixture#2026-01-01T00:00:00Z";
    private static final String BINDING = "binding-demo";
    private static final Instant NOW = Instant.parse("2026-01-02T00:00:00Z");
    private static final String IMAGE_BASE = "https://fixture.gtimg.cn/";
    private static final RequestGuard.ResolvedCaller CALLER = new RequestGuard.ResolvedCaller(
        true, "cover-fixture", OWNER, AudiencePolicy.CallerRoles.session(Set.of("super-role")));

    private final FakeExtensionClient store = new FakeExtensionClient();
    private final MemoryCatalog provider = new MemoryCatalog();
    private final MediaTicketService tickets = new MediaTicketService(new byte[32], () -> NOW);
    private UserLibraryService library;
    private AccountPoolService pools;
    private V1SecretStore secrets;

    @BeforeEach
    void setUp() {
        var client = store.client();
        var registry = new ProviderRegistry(List.of(provider));
        var box = SecretBox.fromMasterKeys("fixture", Map.of("fixture", new byte[32]));
        secrets = new V1SecretStore(client, box);
        pools = new AccountPoolService(client, secrets, () -> NOW, PoolAdmission.defaults(), "fixture-node");
        var access = new MusicAccessService(registry, pools, secrets, client, tickets, () -> NOW);
        library = new UserLibraryService(client, registry, access, null, () -> NOW);
    }

    @Test
    void legacyCatalogEntriesShareCurrentArtworkWithinOneRead() {
        bind();
        var ref = ref(ResourceKind.TRACK, "catalog-track");
        provider.catalog.put(ref.itemId(), metadata(ref, IMAGE_BASE + "current.jpg"));
        savePlaylist(stored(ref, IMAGE_BASE + "previous.jpg"), stored(ref, IMAGE_BASE + "older.jpg"));

        assertThat(readPlaylist()).allSatisfy(track -> assertPersonalArtwork(track, IMAGE_BASE + "current.jpg"));
        assertThat(provider.catalogReads).containsExactly("catalog-track");
        assertThat(provider.cloudReads).isEmpty();

        provider.catalog.put(ref.itemId(), metadata(ref, IMAGE_BASE + "changed.jpg"));
        assertThat(readPlaylist()).allSatisfy(track -> assertPersonalArtwork(track, IMAGE_BASE + "changed.jpg"));
        assertThat(provider.catalogReads).containsExactly("catalog-track", "catalog-track");
    }

    @Test
    void legacyCloudEntryUsesCurrentCloudArtwork() {
        bind();
        var ref = ref(ResourceKind.CLOUD_TRACK, "cloud-track");
        provider.cloud.put(ref.itemId(), metadata(ref, IMAGE_BASE + "cloud-current.jpg"));
        var item = stored(ref, IMAGE_BASE + "cloud-previous.jpg");
        item.setOpaqueIds(Map.of("haloBindingId", BINDING));
        savePlaylist(item);

        assertPersonalArtwork(readPlaylist().getFirst(), IMAGE_BASE + "cloud-current.jpg");
        assertThat(provider.cloudReads).containsExactly("cloud-track");
        assertThat(provider.catalogReads).isEmpty();
    }

    @Test
    void legacyEntriesWithoutMatchingArtworkKeepThePlaceholder() {
        bind();
        var noCover = ref(ResourceKind.TRACK, "no-cover");
        var missing = ref(ResourceKind.TRACK, "missing");
        var wrongItem = ref(ResourceKind.TRACK, "different-row");
        var inconsistent = stored(ref(ResourceKind.TRACK, "inconsistent"), IMAGE_BASE + "previous.jpg");
        inconsistent.setEncodedRef(ResourceRefCodec.encode(wrongItem));
        provider.catalog.put(noCover.itemId(), metadata(noCover, null));
        provider.catalog.put(wrongItem.itemId(), metadata(ref(ResourceKind.TRACK, "other"), IMAGE_BASE + "other.jpg"));
        savePlaylist(stored(noCover, IMAGE_BASE + "previous.jpg"), stored(missing, IMAGE_BASE + "previous.jpg"),
            stored(wrongItem, IMAGE_BASE + "previous.jpg"), inconsistent);

        assertThat(readPlaylist()).extracting(LibraryTrackItem::coverUrl).containsExactly(null, null, null, null);
        assertThat(provider.catalogReads).containsExactly("no-cover", "missing", "different-row");
        assertThat(provider.cloudReads).isEmpty();
    }

    @Test
    void ordinaryDirectAndAlbumCoversNeedNoMetadataRead() {
        bind();
        var direct = stored(ref(ResourceKind.TRACK, "public-art"), IMAGE_BASE + "previous.jpg");
        direct.setCoverUrl("https://public.example.invalid/art.jpg");
        var album = stored(ref(ResourceKind.TRACK, "album-art"), null);
        var albumCover = ref(ResourceKind.COVER, "a:fixtureAlbum");
        album.setCoverRef(ResourceRefCodec.encode(albumCover));
        var withoutCover = stored(ref(ResourceKind.TRACK, "no-cover-ref"), null);
        savePlaylist(direct, album, withoutCover);

        var tracks = readPlaylist();
        assertThat(tracks.get(0).coverUrl()).isEqualTo("https://public.example.invalid/art.jpg");
        assertThat(coverClaims(tracks.get(1)).ref()).isEqualTo(albumCover);
        assertThat(tracks.get(2).coverUrl()).isNull();
        assertThat(provider.catalogReads).isEmpty();
        assertThat(provider.cloudReads).isEmpty();
    }

    @Test
    void publicLegacyEntryCanRecoverAlbumArtworkFromTheGuestCatalog() {
        provider.expectedCatalogIdentity = IdentityKind.GUEST;
        var ref = ref(ResourceKind.TRACK, "public-track");
        var album = new AlbumSummary(ref(ResourceKind.ALBUM, "public-album"), "Public album",
            IMAGE_BASE + "public-current.jpg", null, null);
        provider.catalog.put(ref.itemId(), new Track(ref, "Public track", List.of(), album,
            1000, null, null, false, AvailabilityHint.UNKNOWN, Map.of()));
        savePlaylist(stored(ref, IMAGE_BASE + "public-previous.jpg"));

        var track = readPlaylist().getFirst();
        // The browser displays the public CDN image and keeps the byte-read URL in the fragment.
        assertThat(track.coverUrl()).startsWith(IMAGE_BASE + "public-current.jpg#halo-cover-read=")
            .doesNotContain("?ticket=");
        assertThat(provider.catalogReads).containsExactly("public-track");
        assertThat(provider.cloudReads).isEmpty();
    }

    private void bind() {
        String secret = "credential-demo";
        secrets.createImmutable(new V1SecretStore.SecretMeta(
            secret, PROVIDER, "cred", OWNER, "fixture-op", NOW.plusSeconds(60), false, "fixture"),
            Map.of("fixture", "memory-only")).block();
        var binding = new ProviderAccountPool.Binding();
        binding.setBindingId(BINDING);
        binding.setSecretName(secret);
        binding.setStatus(ProviderAccountPool.BindingStatus.ACTIVE);
        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().getBindings().put(OWNER, binding);
        store.client().update(pool).block();
    }

    private void savePlaylist(UserLibraryData.TrackItem... items) {
        var playlist = UserLibraryPlaylist.create(OWNER, UserLibraryData.ownerHash(OWNER), "fixture");
        for (int i = 0; i < items.length; i++) {
            var entry = new UserLibraryPlaylist.Entry();
            entry.setKey("fixture-entry-" + i);
            entry.setPos(i);
            entry.setTrack(items[i]);
            playlist.getSpec().getEntries().add(entry);
        }
        store.client().create(playlist).block();
    }

    private List<LibraryTrackItem> readPlaylist() {
        return library.getPlaylist(CALLER, "fixture").block().entries().stream()
            .map(LibraryPlaylistEntryView::track).toList();
    }

    private void assertPersonalArtwork(LibraryTrackItem track, String expectedArtwork) {
        var claims = coverClaims(track);
        assertThat(claims.scope()).isEqualTo(OWNER);
        assertThat(claims.bindingId()).isEqualTo(BINDING);
        assertThat(CoverMediaVariants.read(PROVIDER, claims.ref()).uri()).hasToString(expectedArtwork);
    }

    private MediaTicketService.TicketClaims coverClaims(LibraryTrackItem track) {
        assertThat(track.coverUrl()).startsWith("/music/v1/media/");
        var uri = URI.create(track.coverUrl());
        var ref = ResourceRefCodec.decode(uri.getPath().substring("/music/v1/media/".length()));
        return tickets.verify(uri.getRawQuery().substring("ticket=".length()), ref);
    }

    private static ResourceRef ref(ResourceKind kind, String id) {
        return new ResourceRef(PROVIDER, null, kind, id);
    }

    private static UserLibraryData.TrackItem stored(ResourceRef track, String legacyArtwork) {
        var item = new UserLibraryData.TrackItem();
        item.setKey("online:" + PROVIDER + ":" + track.itemId());
        item.setEncodedRef(ResourceRefCodec.encode(track));
        item.setProvider(PROVIDER);
        item.setMediaId(track.itemId());
        if (legacyArtwork != null) {
            item.setCoverRef(ResourceRefCodec.encode(CoverMediaVariants.refForUrl(PROVIDER, legacyArtwork)));
        }
        return item;
    }

    private static Track metadata(ResourceRef ref, String artwork) {
        return new Track(ref, ref.itemId(), List.of(), null, 1000, artwork, null, false,
            AvailabilityHint.UNKNOWN, Map.of());
    }

    private static final class MemoryCatalog implements MusicProvider, MusicProvider.CatalogCapability {
        private final Map<String, Track> catalog = new HashMap<>();
        private final Map<String, Track> cloud = new HashMap<>();
        private final List<String> catalogReads = new ArrayList<>();
        private final List<String> cloudReads = new ArrayList<>();
        private IdentityKind expectedCatalogIdentity = IdentityKind.USER;

        @Override
        public ProviderDescriptor descriptor() {
            return new ProviderDescriptor(PROVIDER, "Fixture", new Badge("F", "#111111"), 1, "audio",
                AccessModel.PUBLIC_GUEST_AND_ACCOUNT, ServerModel.FIXED_UPSTREAM, Set.of(CapabilityFamily.CATALOG),
                List.of(), Set.of(), false, List.of());
        }

        @Override
        public Set<Operation> operations() {
            return Set.of(Operation.CLOUD_TRACK_DETAIL);
        }

        @Override
        public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
            assertThat(ctx.identityKind()).isEqualTo(expectedCatalogIdentity);
            catalogReads.addAll(trackIds);
            return Mono.just(trackIds.stream().filter(catalog::containsKey).map(catalog::get).toList());
        }

        @Override
        public Mono<Track> getCloudTrack(CallerContext ctx, String trackId) {
            assertThat(ctx.identityKind()).isEqualTo(IdentityKind.USER);
            cloudReads.add(trackId);
            return Mono.justOrEmpty(cloud.get(trackId));
        }

        @Override
        public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
            throw new AssertionError("Unexpected album lookup");
        }

        @Override
        public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
            throw new AssertionError("Unexpected artist lookup");
        }

        @Override
        public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
            throw new AssertionError("Unexpected upstream playlist lookup");
        }
    }
}
