package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.kugou.KugouProvider;
import cn.sky.music.provider.netease.NeteaseProvider;
import cn.sky.music.provider.qq.QqProvider;
import cn.sky.music.spi.CoverMediaVariants;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.Track;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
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
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class HaloCoverAuthorizationTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final String QQ_SMALL = "https://y.gtimg.cn/music/photo_new/T002R300x300M000album.jpg";
    private static final String QQ_LARGE = "https://y.gtimg.cn/music/photo_new/T002R1200x1200M000album.jpg";
    private static final String QQ_ORIGINAL = "https://y.gtimg.cn/music/photo_new/T002M000album.jpg";
    private static final String KG_SMALL = "https://c1.kgimg.com/stdmusic/256/20251010/example.jpg";
    private static final String N_SMALL = "https://p2.music.126.net/hash/example.jpg?imageKey=fixture%2Btest&param=256y256";
    private static final String N_LARGE = "https://p2.music.126.net/hash/example.jpg?imageKey=fixture%2Btest&param=1024y1024";
    private static final String N_ORIGINAL = "https://p2.music.126.net/hash/example.jpg?imageKey=fixture%2Btest";
    private static final Map<String, Integer> IMAGES = Map.of(
        QQ_SMALL, 300, QQ_LARGE, 1200, QQ_ORIGINAL, 1480, KG_SMALL, 256, N_SMALL, 256, N_LARGE, 1024, N_ORIGINAL, 1560);

    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
    private final MediaTrafficService traffic = mock(MediaTrafficService.class);
    private final List<SafeHttpClient.Request> cdnRequests = new CopyOnWriteArrayList<>();
    private final AtomicReference<Sinks.One<SafeHttpClient.Response>> deferredImage = new AtomicReference<>();
    private final CountDownLatch upstreamStarted = new CountDownLatch(1);
    private FakeExtensionClient fake;
    private AccountPoolService pools;
    private V1SecretStore secrets;
    private MusicAccessService access;
    private RequestGuard guard;
    private MusicSettings settings;
    private RouterFunction<ServerResponse> router;

    @BeforeEach
    void setUp() {
        fake = new FakeExtensionClient();
        byte[] key = MediaTicketService.randomKey();
        var box = SecretBox.fromMasterKeys("fixture", Map.of("fixture", key));
        MusicProvider.MusicClock clock = now::get;
        secrets = new V1SecretStore(fake.client(), box);
        pools = new AccountPoolService(fake.client(), secrets, clock, PoolAdmission.defaults(), "covers-test");
        guard = new RequestGuard(fake.client(), null);
        SafeHttpClient cdn = req -> {
            cdnRequests.add(req);
            assertThat(req.headers()).doesNotContainKeys("Cookie", "Authorization", "Range", "If-Range");
            Integer width = IMAGES.get(req.url());
            assertThat(width).as("The CDN request must use the expected image variant").isNotNull();
            var deferred = deferredImage.get();
            upstreamStarted.countDown();
            return deferred == null ? Mono.fromCallable(() -> image(width)) : deferred.asMono();
        };
        var registry = new ProviderRegistry(List.of(
            new QqProvider(cdn, clock, null), new KugouProvider(cdn, clock), new NeteaseProvider(cdn, clock)));
        access = new MusicAccessService(registry, pools, secrets, fake.client(), new MediaTicketService(key, clock), clock);
        settings = new MusicSettings(null) {
            @Override
            public Mono<Network> network() {
                return Mono.just(Network.DEFAULT);
            }
        };
        router = mediaRouter(cdn);
    }

    private RouterFunction<ServerResponse> mediaRouter(SafeHttpClient cdn) {
        var handler = new MediaProxyHandler(access, guard, settings, cdn, fake.client(), traffic);
        return route().GET("/music/v1/media/{ref}", handler::handle).build();
    }

    @Test
    void publicQqCoverUsesDirectCdnEvenForGuestAndLoggedInReader() throws IOException {
        ResourceRef ref = new ResourceRef("qq", null, ResourceKind.COVER, "a:album");
        var guest = guestAccess("qq", ref);
        String guestUrl = access.resolveCoverUrl(guest, null, ref);
        assertThat(guestUrl).startsWith("https://y.gtimg.cn/music/photo_new/T002R500x500M000album.jpg#halo-cover-read=")
            .doesNotContain("ticket=", "/music/v1/media/");

        var alice = bind("qq", "alice");
        String loggedIn = access.resolveCoverUrl(personal("qq", alice), QQ_ORIGINAL, rawCover("qq", QQ_ORIGINAL), true);
        assertThat(loggedIn).startsWith(QQ_ORIGINAL + "#halo-cover-read=").doesNotContain("ticket=");

        // 个人/私有封面仍走同源签名，不因登录状态放开。
        String personal = access.resolveCoverUrl(personal("qq", alice), QQ_ORIGINAL, rawCover("qq", QQ_ORIGINAL));
        assertThat(personal).contains("/music/v1/media/", "ticket=");

        assertThat(cdnRequests).isEmpty();
        String readUrl = coverReadUrl(guestUrl);
        assertImage(browser(null), readUrl, "300", 300);
        now.set(NOW.plusSeconds(601));
        browser(null).get().uri(renewRequest(readUrl)).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.coverUrl").value(value ->
                assertThat(URI.create((String) value).getPath()).isEqualTo(URI.create(readUrl).getPath()));
        assertThat(cdnRequests).extracting(SafeHttpClient.Request::url).containsExactly(QQ_SMALL);
    }

    @Test
    void publicPlaylistCoverIsDirectForLoggedInReaderButOwnedAndPrivateStayTicketed() {
        var alice = bind("kugou", "alice");
        ResourceRef publicRef = CoverMediaVariants.refForUrl("kugou", KG_SMALL);
        PlaylistSummary open = playlist("public-pl", KG_SMALL, publicRef, false, false);
        String direct = access.withCoverUrl(personal("kugou", alice), open).coverUrl();
        assertThat(direct).startsWith(KG_SMALL + "#halo-cover-read=").doesNotContain("ticket=", "/music/v1/media/");

        PlaylistSummary owned = playlist("owned-pl", KG_SMALL, publicRef, true, false);
        assertThat(access.withCoverUrl(personal("kugou", alice), owned).coverUrl())
            .contains("/music/v1/media/", "ticket=");

        PlaylistSummary hidden = playlist("private-pl", KG_SMALL, publicRef, false, true);
        assertThat(access.withCoverUrl(personal("kugou", alice), hidden).coverUrl())
            .contains("/music/v1/media/", "ticket=");

        // 非白名单地址即便是公开上下文也不能直连或被当作封面签发。
        assertThat(access.resolveCoverUrl(personal("kugou", alice), "https://private.example/cover.png", null, true))
            .isNull();
        assertThat(cdnRequests).isEmpty();
    }

    private static PlaylistSummary playlist(String id, String cover, ResourceRef ref, boolean owned, boolean hidden) {
        return new PlaylistSummary(new ResourceRef("kugou", null, ResourceKind.PLAYLIST, id),
            "Playlist", "", cover, ref, "creator", "c1", 3, owned, hidden, "1", null);
    }

    @Test
    void sizeAndResourceValidationPrecedeAnyCdnRequest() throws IOException {
        ResourceRef ref = CoverMediaVariants.refForUrl("kugou", "https://c1.kgimg.com/stdmusic/480/20251010/example.jpg");
        var alice = bind("kugou", "alice");
        var personal = personal("kugou", alice);
        String cover = access.resolveCoverUrl(personal, null, ref);
        var web = browser(alice);
        for (String size : List.of("original", "0", "1201", "0256", "256x256", "https%3A%2F%2Fexample.invalid")) {
            web.get().uri(request(cover, size)).exchange().expectStatus().isBadRequest();
        }
        web.get().uri(request(cover, "256") + "&size=512").exchange().expectStatus().isBadRequest();
        web.get().uri(request(cover, "256").replace(encoded(pathRef(cover)),
            encoded(new ResourceRef("kugou", null, ResourceKind.MEDIA, "cloud:album"))))
            .exchange().expectStatus().isForbidden();
        ResourceRef untrusted = rawCover("kugou", "https://c1.kgimg.com.example.invalid/stdmusic/480/example.jpg");
        String badHostTicket = access.issueMediaTicket(personal, untrusted);
        web.get().uri("/music/v1/media/" + encoded(untrusted) + "?ticket=" + badHostTicket + "&size=256")
            .exchange().expectStatus().isBadRequest();
        assertThat(cdnRequests).isEmpty();

        assertImage(web, cover, "256", 256);
        assertThat(cdnRequests).extracting(SafeHttpClient.Request::url).containsExactly(KG_SMALL);
    }

    @Test
    void privateCoverSurvivesTicketRefreshAndRejectsOtherOwnersAndBindings() throws Exception {
        var alice = bind("netease", "alice");
        var bob = bind("netease", "bob");
        String upstream = "https://p2.music.126.net/hash/example.jpg?param=300y300&imageKey=fixture%2Btest";
        ResourceRef nativeRef = rawCover("netease", upstream);
        var summary = new AlbumSummary(new ResourceRef("netease", null, ResourceKind.ALBUM, "123"),
            "Private album", upstream, nativeRef, null);
        var safe = access.withCoverUrl(personal("netease", alice), summary);
        String first = safe.coverUrl();
        assertThat(safe.coverProxyRef()).isNull();
        assertThat(pathRef(first).itemId()).startsWith("opaque:").doesNotContain(nativeRef.itemId());
        String ticket = URI.create(first).getQuery().substring("ticket=".length());
        String envelope = new String(Base64.getUrlDecoder().decode(ticket.substring("cover.".length())), StandardCharsets.UTF_8);
        assertThat(envelope).startsWith("enc:v2:").doesNotContain(upstream, nativeRef.itemId(), encoded(nativeRef));

        assertImage(browser(alice), first, "256", 256);
        assertImage(browser(alice), first, "1024", 1024);
        assertImage(browser(alice), first, "original", 1560);
        assertThat(cdnRequests).extracting(SafeHttpClient.Request::url).containsExactly(N_SMALL, N_LARGE, N_ORIGINAL);
        browser(bob).get().uri(request(first, "256")).exchange().expectStatus().isForbidden();
        browser(null).get().uri(request(first, "256")).exchange().expectStatus().isForbidden();

        now.set(NOW.plusSeconds(60));
        String refreshed = access.resolveCoverUrl(personal("netease", alice), upstream, nativeRef);
        assertThat(refreshed).isNotEqualTo(first);
        assertThat(URI.create(refreshed).getPath()).isEqualTo(URI.create(first).getPath());
        // 同图标识（key/initial）不变，只有票据与过期提示更新。
        assertThat(fragmentWithoutExp(refreshed)).isEqualTo(fragmentWithoutExp(first));
        assertThat(expOf(refreshed)).isGreaterThan(expOf(first));
        String anotherSize = access.resolveCoverUrl(personal("netease", alice), upstream.replace("300y300", "800y800"), null);
        // 尺寸只改 CDN 查询参数，仍是同一个公开图片地址，也不再需要票据。
        assertThat(anotherSize).isEqualTo("https://p2.music.126.net/hash/example.jpg?param=800y800&imageKey=fixture%2Btest");
        String otherUpstream = upstream.replace("example", "other");
        String otherPicture = access.resolveCoverUrl(personal("netease", alice), otherUpstream, rawCover("netease", otherUpstream));
        assertThat(pathRef(otherPicture)).isNotEqualTo(pathRef(refreshed));
        browser(alice).get().uri(request(refreshed, "256").replace(URI.create(refreshed).getPath(), URI.create(otherPicture).getPath()))
            .exchange().expectStatus().isForbidden();
        assertThat(cdnRequests).hasSize(3);

        now.set(NOW.plusSeconds(601));
        browser(alice).get().uri(request(first, "256")).exchange().expectStatus().isUnauthorized();
        assertImage(browser(alice), refreshed, "256", 256);

        rotateBinding("netease", alice);
        String replacement = access.resolveCoverUrl(personal("netease", alice), upstream, nativeRef);
        assertThat(pathRef(replacement)).isNotEqualTo(pathRef(refreshed));
        assertThat(identity(replacement)).isNotEqualTo(identity(refreshed));
        browser(alice).get().uri(request(refreshed, "256")).exchange().expectStatus().isForbidden();
        assertImage(browser(alice), replacement, "256", 256);
        assertThat(cdnRequests).hasSize(5);
        assertThat(access.resolveCoverUrl(personal("netease", alice), "https://private.example/cover.png", null)).isNull();
    }

    @Test
    void boundNeteaseCoversUseThePublicCdnDirectly() {
        var alice = bind("netease", "alice");
        var album = new AlbumSummary(new ResourceRef("netease", null, ResourceKind.ALBUM, "123"),
            "Album", N_ORIGINAL, null, null);

        var safeAlbum = access.withCoverUrl(personal("netease", alice), album);
        assertThat(safeAlbum.coverUrl()).isEqualTo(N_ORIGINAL);
        assertThat(safeAlbum.coverUrl()).startsWith("https://p2.music.126.net/")
            .doesNotContain("ticket=", "#halo-cover", "exp=");
        assertThat(safeAlbum.coverProxyRef()).isNull();

        var playlist = new PlaylistSummary(new ResourceRef("netease", null, ResourceKind.PLAYLIST, "456"),
            "My playlist", null, N_ORIGINAL, null, "alice", "1", 3, true, true, "5", null);
        var safePlaylist = access.withCoverUrl(personal("netease", alice), playlist);
        assertThat(safePlaylist.coverUrl()).isEqualTo(N_ORIGINAL);
        assertThat(safePlaylist.coverProxyRef()).isNull();

        var track = new Track(new ResourceRef("netease", null, ResourceKind.TRACK, "789"), "Song",
            List.of(), album, 1000, N_ORIGINAL, null, false, null, Map.of());
        var safeTrack = access.withCoverUrl(personal("netease", alice), track);
        assertThat(safeTrack.coverUrl()).isEqualTo(N_ORIGINAL);
        assertThat(safeTrack.coverProxyRef()).isNull();
        assertThat(safeTrack.album().coverUrl()).isEqualTo(N_ORIGINAL);

        // 只升级已知 CDN 的协议；私有/非白名单地址仍不进直连，个人绑定下也不暴露。
        assertThat(access.resolveCoverUrl(personal("netease", alice), "http://p2.music.126.net/hash/example.jpg", null))
            .startsWith("https://p2.music.126.net/hash/example.jpg");
        assertThat(access.resolveCoverUrl(personal("netease", alice), "https://private.example/cover.png", null)).isNull();

        // 访客读取公开目录里的同一张封面也直连，且服务端不代取这张图。
        var guest = guestAccess("netease", new ResourceRef("netease", null, ResourceKind.ALBUM, "123"));
        assertThat(access.resolveCoverUrl(guest, N_ORIGINAL, null)).isEqualTo(N_ORIGINAL);
        assertThat(cdnRequests).isEmpty();
        verifyNoInteractions(traffic);
    }

    @Test
    void nonstandardJpgUpstreamTypeIsAcceptedAsJpegAndSpoofsAreStillRejected() {
        AtomicReference<String> declared = new AtomicReference<>("image/jpg");
        AtomicReference<byte[]> body = new AtomicReference<>(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0});
        SafeHttpClient images = req -> Mono.fromCallable(() ->
            new SafeHttpClient.Response(200, Map.of("Content-Type", List.of(declared.get())), body.get()));
        var alice = bind("kugou", "alice");
        var web = browserOn(mediaRouter(images), alice);

        ResourceRef coverRef = rawCover("kugou", KG_SMALL);
        String cover = access.resolveCoverUrl(personal("kugou", alice), KG_SMALL, coverRef);
        web.get().uri(request(cover, "256")).exchange().expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CONTENT_TYPE, "image/jpeg")
            .expectBody(byte[].class).isEqualTo(body.get());
        verify(traffic).record("kugou", "COVER", 4);

        body.set("<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8));
        web.get().uri(request(cover, "256")).exchange().expectStatus().isEqualTo(415);
        body.set(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        web.get().uri(request(cover, "256")).exchange().expectStatus().isEqualTo(415);
        verifyNoMoreInteractions(traffic);
    }

    @Test
    void privateCoverAlreadyInFlightIsRejectedIfItsBindingChanges() throws Exception {
        var alice = bind("kugou", "alice");
        ResourceRef coverRef = rawCover("kugou", KG_SMALL);
        String url = access.resolveCoverUrl(personal("kugou", alice), KG_SMALL, coverRef);
        var pendingImage = Sinks.<SafeHttpClient.Response>one();
        deferredImage.set(pendingImage);
        var pendingRequest = CompletableFuture.runAsync(() ->
            browser(alice).get().uri(request(url, "256")).exchange().expectStatus().isForbidden());
        try {
            assertThat(upstreamStarted.await(5, TimeUnit.SECONDS)).isTrue();
            rotateBinding("kugou", alice);
        } finally {
            pendingImage.tryEmitValue(image(256));
        }
        pendingRequest.get(5, TimeUnit.SECONDS);
        assertThat(cdnRequests).extracting(SafeHttpClient.Request::url).containsExactly(KG_SMALL);
        verifyNoInteractions(traffic);
    }

    @Test
    void coverRenewalIsBoundedToOriginalResourceAndCurrentBinding() {
        var alice = bind("netease", "alice");
        String upstream = N_ORIGINAL;
        ResourceRef nativeRef = rawCover("netease", upstream);
        var summary = new AlbumSummary(new ResourceRef("netease", null, ResourceKind.ALBUM, "123"),
            "Private album", upstream, nativeRef, null);
        String first = access.withCoverUrl(personal("netease", alice), summary).coverUrl();

        AtomicReference<String> renewed = new AtomicReference<>();
        browser(alice).get().uri(renewRequest(first)).exchange().expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectBody().jsonPath("$.coverUrl").value(value -> renewed.set((String) value));
        assertThat(renewed.get()).contains("/music/v1/media/", "ticket=");
        assertThat(URI.create(renewed.get()).getPath()).isEqualTo(URI.create(first).getPath());

        // 票据过期后十分钟内仍可续签一次展示地址，但绝不返回字节。
        now.set(NOW.plusSeconds(15 * 60));
        browser(alice).get().uri(renewRequest(first)).exchange().expectStatus().isOk();
        now.set(NOW.plusSeconds(21 * 60));
        browser(alice).get().uri(renewRequest(first)).exchange().expectStatus().isUnauthorized();

        now.set(NOW);
        browser(null).get().uri(renewRequest(first)).exchange().expectStatus().isForbidden();
        browser(alice).get().uri(renewRequest(first)).exchange().expectHeader()
            .valueEquals(HttpHeaders.CONTENT_TYPE, "application/json");
        browser(alice).get().uri(renewRequest(first)).header(HttpHeaders.RANGE, "bytes=0-1")
            .exchange().expectStatus().isBadRequest();

        rotateBinding("netease", alice);
        browser(alice).get().uri(renewRequest(first)).exchange().expectStatus().isForbidden();

        // 非 COVER 资源与非法参数不能签发任何地址。
        ResourceRef media = new ResourceRef("netease", null, ResourceKind.MEDIA, "audio");
        browser(alice).get().uri("/music/v1/media/" + encoded(media) + "?ticket=fixture&renewCover=1")
            .exchange().expectStatus().isForbidden();
        browser(alice).get().uri(URI.create(first).getRawPath() + "?"
                + URI.create(first).getRawQuery() + "&renewCover=2")
            .exchange().expectStatus().isBadRequest();
        assertThat(cdnRequests).isEmpty();
        verifyNoInteractions(traffic);
    }

    private static String renewRequest(String coverUrl) {
        URI uri = URI.create(coverUrl);
        return uri.getRawPath() + "?" + uri.getRawQuery() + "&renewCover=1";
    }

    private static String coverReadUrl(String displayUrl) {
        return URLDecoder.decode(URI.create(displayUrl).getRawFragment().substring("halo-cover-read=".length()),
            StandardCharsets.UTF_8);
    }

    private MusicAccessService.AuthorizedContext guestAccess(String provider, ResourceRef ref) {
        var pool = pools.getOrCreatePool(provider).block();
        pool.getSpec().setPublicReadMode(AudiencePolicy.Mode.ALL);
        pool.getSpec().setEnabled(true);
        fake.client().update(pool).block();
        return access.resolvePlaybackOrRead(provider, null, RequestGuard.ResolvedCaller.anonymous(), false, true, ref).block();
    }

    private record Member(UsernamePasswordAuthenticationToken auth, String owner) {
    }

    private Member bind(String provider, String username) {
        var user = new User();
        var metadata = new Metadata();
        metadata.setName(username);
        metadata.setCreationTimestamp(NOW);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        fake.client().create(user).block();
        String owner = AccountPoolService.deriveOwnerKey(user);
        String secretName = "cover-fixture-" + username;
        secrets.createImmutable(new V1SecretStore.SecretMeta(secretName, provider, "cred", owner, null, null, false, null),
            Map.of("account", username)).block();
        var pool = pools.getOrCreatePool(provider).block();
        pool.getSpec().setEnabled(true);
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName(secretName);
        binding.setBindingId(username + "-binding-a");
        pool.getSpec().getBindings().put(owner, binding);
        fake.client().update(pool).block();
        return new Member(new UsernamePasswordAuthenticationToken(username, "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated"))), owner);
    }

    private void rotateBinding(String provider, Member member) {
        var pool = pools.getOrCreatePool(provider).block();
        pool.getSpec().getBindings().get(member.owner()).setBindingId(member.auth().getName() + "-binding-b");
        fake.client().update(pool).block();
    }

    private MusicAccessService.AuthorizedContext personal(String provider, Member member) {
        return guard.resolveCaller(null).flatMap(caller -> access.resolvePersonal(provider, caller, false))
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(member.auth())).block();
    }

    private WebTestClient browser(Member member) {
        return browserOn(router, member);
    }

    private WebTestClient browserOn(RouterFunction<ServerResponse> function, Member member) {
        var web = WebTestClient.bindToRouterFunction(function);
        if (member != null) {
            web.webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(member.auth())));
        }
        return web.build();
    }

    private static void assertImage(WebTestClient web, String url, String size, int width) throws IOException {
        byte[] body = web.get().uri(request(url, size)).exchange().expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectHeader().valueEquals(HttpHeaders.CONTENT_TYPE, "image/png")
            .expectBody().returnResult().getResponseBody();
        assertThat(body).isNotEmpty();
        var decoded = ImageIO.read(new ByteArrayInputStream(body));
        assertThat(decoded.getWidth()).isEqualTo(width);
        assertThat(decoded.getHeight()).isEqualTo(width);
    }

    private static SafeHttpClient.Response image(int width) throws IOException {
        var image = new BufferedImage(width, width, BufferedImage.TYPE_BYTE_GRAY);
        var body = new ByteArrayOutputStream();
        ImageIO.write(image, "png", body);
        return new SafeHttpClient.Response(200, Map.of("Content-Type", List.of("image/png")), body.toByteArray());
    }

    private static String request(String url, String size) {
        URI uri = URI.create(url);
        return uri.getRawPath() + "?" + uri.getRawQuery() + "&size=" + size;
    }

    private static ResourceRef rawCover(String provider, String url) {
        String item = Base64.getUrlEncoder().withoutPadding().encodeToString(url.getBytes(StandardCharsets.UTF_8));
        return new ResourceRef(provider, null, ResourceKind.COVER, "u:" + item);
    }

    private static String encoded(ResourceRef ref) {
        return ResourceRefCodec.encode(ref);
    }

    private static ResourceRef pathRef(String url) {
        return ResourceRefCodec.decode(URI.create(url).getPath().substring("/music/v1/media/".length()));
    }

    private static String fragmentWithoutExp(String url) {
        return URI.create(url).getFragment().replaceAll("&exp=\\d+$", "");
    }

    private static long expOf(String url) {
        String fragment = URI.create(url).getFragment();
        return Long.parseLong(fragment.substring(fragment.lastIndexOf("exp=") + 4));
    }

    private static String identity(String url) {
        return List.of(URI.create(url).getFragment().split("&")).stream()
            .filter(part -> part.startsWith("key=")).findFirst().orElseThrow();
    }
}
