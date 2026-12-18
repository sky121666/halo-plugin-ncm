package cn.sky.music.provider.subsonic;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.AuthModels.AuthConfirmResult;
import cn.sky.music.spi.model.AuthModels.AuthStartResult;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import cn.sky.music.spi.model.MediaModels.UpstreamMediaRequest;
import cn.sky.music.spi.model.MusicModels.AlbumDetail;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.ArtistDetail;
import cn.sky.music.spi.model.MusicModels.ArtistSummary;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.BoundServerProfile;
import cn.sky.music.spi.model.MusicModels.CollectionMetadata;
import cn.sky.music.spi.model.MusicModels.LyricDocument;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import cn.sky.music.spi.model.MusicModels.PageResult;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.SearchResult;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.ServerExtension;
import cn.sky.music.spi.model.MusicModels.Track;
import cn.sky.music.spi.model.MusicModels.UserProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * OpenSubsonic / Navidrome 产品级音源实现（MIT，仅依赖 {@code cn.sky.music.spi}）。
 * <ul>
 *   <li>支持标准 MD5 {@code salt + token} 与 OpenSubsonic {@code apiKey} 认证；</li>
 *   <li>保留同名可重复多值参数顺序（如 {@code updatePlaylist} 的重复 {@code songIdToAdd} / {@code songIndexToRemove}）；</li>
 *   <li>{@code getPlaylists} 查询本人时<b>严格省略 {@code username} 参数</b>（上游规范：带该参数即要求 {@code adminRole}）；</li>
 *   <li>所有音频与封面一律通过 {@link SameOriginMediaRef} 经 Halo 同源受控代理交付，绝不向浏览器暴露凭据；</li>
 *   <li>支持独立只读 Showcase 展示账号（{@link AccessModel#ACCOUNT_ONLY_WITH_SHOWCASE}）；</li>
 *   <li>Navidrome {@code v0.65.0} 将 {@code hls}/{@code getCaptions} 映射为 {@code 410 GONE}。</li>
 * </ul>
 */
@Component
public class SubsonicProvider implements
    MusicProvider,
    MusicProvider.CatalogCapability,
    MusicProvider.SearchCapability,
    MusicProvider.PlaybackCapability,
    MusicProvider.LyricsCapability,
    MusicProvider.AuthCapability,
    MusicProvider.LibraryReadCapability,
    MusicProvider.LibraryWriteCapability,
    MusicProvider.MediaProxyCapability {

    public static final String ID = "subsonic";
    private static final String CLIENT_NAME = "halo-music";
    private static final String API_VERSION = "1.16.1";
    private static final long MAX_COVER_BYTES = 5L * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SERVER_LABEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.+\\-]{0,79}");
    private static final Pattern SERVER_VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.+() \\-]{0,79}");
    private static final Pattern LRC_TIMESTAMP = Pattern.compile("(?m)^\\h*\\[\\d{1,4}:\\d{2}(?:[.:]\\d{1,3})?]");

    private static final ProviderDescriptor DESCRIPTOR = new ProviderDescriptor(
        ID,
        "OpenSubsonic / Navidrome",
        new Badge("S", "#2563EB"),
        20,
        ProviderDescriptor.SURFACE_AUDIO,
        AccessModel.ACCOUNT_ONLY_WITH_SHOWCASE,
        ServerModel.ADMIN_MANAGED_SERVER,
        Set.of(
            CapabilityFamily.CATALOG,
            CapabilityFamily.SEARCH,
            CapabilityFamily.PLAYBACK,
            CapabilityFamily.LYRICS,
            CapabilityFamily.AUTH,
            CapabilityFamily.LIBRARY_READ,
            CapabilityFamily.LIBRARY_WRITE,
            CapabilityFamily.MEDIA_PROXY
        ),
        List.of(
            new AuthFlowDescriptor("password", AuthFlowKind.SERVER_FORM, "账号与密码（MD5 Token）", true, true, List.of("username", "password")),
            new AuthFlowDescriptor("apikey", AuthFlowKind.SERVER_FORM, "OpenSubsonic API Key", true, true, List.of("apiKey"))
        ),
        Set.of("lrc", "plain"),
        false,
        List.of()
    );

    private static final Set<Operation> OPERATIONS = Set.of(
        Operation.ALBUM_TRACKS, Operation.ARTIST_TRACKS, Operation.ARTIST_ALBUMS,
        Operation.SEARCH_ALBUMS, Operation.SEARCH_ARTISTS, Operation.SAVED_ALBUMS,
        Operation.ALBUM_SUBSCRIPTION_STATUS, Operation.ALBUM_SUBSCRIBE,
        Operation.BOUND_SERVER_PROFILE, Operation.BOUND_ALBUMS, Operation.BOUND_ARTISTS, Operation.BOUND_RANDOM_TRACKS,
        Operation.PLAYLIST_RENAME,
        Operation.USER_PLAYLIST_PAGE, Operation.LIKED_TRACK_IDS, Operation.LIKED_TRACK_COUNT, Operation.TRACK_LIKE_STATUS,
        Operation.PLAYLIST_CREATE, Operation.PLAYLIST_DELETE, Operation.PLAYLIST_ADD_TRACKS, Operation.PLAYLIST_REMOVE_TRACKS
    );

    private final SafeHttpClient http;
    private final MusicClock clock;

    public SubsonicProvider(SafeHttpClient http, MusicClock clock) {
        this.http = http;
        this.clock = clock;
    }

    @Override
    public ProviderDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public Set<Operation> operations() {
        return OPERATIONS;
    }

    @Override
    public List<String> audioQualityLevels() {
        return List.of("standard");
    }

    /** 有序可重复键值对，绝不使用单值 Map 吞掉同名参数。 */
    public record Param(String key, String value) {
    }

    @Override
    public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) return Mono.just(List.of());
        return Flux.fromIterable(trackIds)
            .concatMap(id -> readItem(ctx, "getSong", "song", id).map(song -> mapTrack(ctx, song)))
            .collectList();
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        return readItem(ctx, "getAlbum", "album", albumId)
            .map(al -> {
                AlbumSummary summary = mapAlbum(ctx, al);
                String artistId = al.path("artistId").asText("");
                List<ArtistSummary> artists = !artistId.isBlank()
                    ? List.of(new ArtistSummary(new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, artistId),
                        al.path("artist").asText(""), null, null))
                    : List.of();
                List<Track> songs = new ArrayList<>();
                for (JsonNode s : rows(al, "song")) songs.add(mapTrack(ctx, s));
                return new AlbumDetail(summary, artists, "", songs);
            });
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        return readItem(ctx, "getArtist", "artist", artistId)
            .map(ar -> {
                List<AlbumSummary> albums = new ArrayList<>();
                for (JsonNode al : rows(ar, "album")) albums.add(mapAlbum(ctx, al));
                return new ArtistDetail(mapArtist(ctx, ar), "", List.of(), albums);
            });
    }

    @Override
    public Mono<PageResult<Track>> getAlbumTracks(CallerContext ctx, String albumId, int offset, int limit) {
        return readItem(ctx, "getAlbum", "album", albumId)
            .map(album -> slice(rows(album, "song"), offset, Math.clamp(limit, 1, 200), s -> mapTrack(ctx, s)));
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getArtistAlbums(CallerContext ctx, String artistId, int offset, int limit) {
        return readItem(ctx, "getArtist", "artist", artistId)
            .map(artist -> slice(rows(artist, "album"), offset, Math.clamp(limit, 1, 200), a -> mapAlbum(ctx, a)));
    }

    @Override
    public Mono<PageResult<Track>> getArtistTracks(CallerContext ctx, String artistId, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.clamp(limit, 1, 200);
        // getArtist returns album IDs. getTopSongs without an ID uses an artist's name and Last.fm.
        return readItem(ctx, "getArtist", "artist", artistId)
            .flatMapMany(artist -> Flux.fromIterable(rows(artist, "album")))
            .map(SubsonicProvider::itemId)
            .distinct()
            .concatMap(id -> readItem(ctx, "getAlbum", "album", id).flatMapIterable(album -> rows(album, "song")))
            .filter(song -> hasArtist(song, artistId))
            .distinct(SubsonicProvider::itemId)
            .skip(safeOffset)
            .take(safeLimit + 1L)
            .map(song -> mapTrack(ctx, song))
            .collectList()
            .map(items -> withLookahead(items, safeOffset, safeLimit));
    }

    private static boolean hasArtist(JsonNode song, String artistId) {
        String primary = song.path("artistId").asText("");
        if (artistId.equals(primary)) return true;
        JsonNode artists = rows(song, "artists");
        for (JsonNode artist : artists) {
            if (artistId.equals(artist.path("id").asText())) return true;
        }
        // Base servers can omit the performer ID. The album is already linked to this artist by ID.
        return primary.isEmpty() && artists.isEmpty();
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        return readItem(ctx, "getPlaylist", "playlist", playlistId)
            .flatMap(playlist -> playlistIdentity(ctx, !playlist.path("owner").asText("").isBlank())
                .map(username -> {
                    JsonNode entries = rows(playlist, "entry");
                    PlaylistSummary summary = mapPlaylist(ctx, playlist, username);
                    boolean editable = summary.ownedByCaller() && hasCompletePlaylistEntries(playlist, entries);
                    String playlistRef = editable ? ResourceRefCodec.encode(summary.ref()) : null;
                    String revision = editable ? playlistRowRevision(playlist, entries) : null;
                    var page = sliceAtIndex(entries, offset, Math.clamp(limit, 1, 500), (song, index) ->
                        mapTrack(ctx, song, editable ? Map.of("playlistRowRef", playlistRef,
                            "playlistRowIndex", String.valueOf(index), "playlistRowRevision", revision) : Map.of()));
                    return new PlaylistDetail(summary, page.items(), page.hasMore(), page.total(), page.nextOffset());
                }));
    }

    @Override
    public boolean requiresAccountForSearch() {
        return true;
    }

    @Override
    public Mono<SearchResult> search(CallerContext ctx, String query, SearchScope scope, int offset, int limit) {
        if (scope == SearchScope.PLAYLIST) {
            return Mono.error(Operation.SEARCH_PLAYLISTS.unsupported());
        }
        requirePersonal(ctx);
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.clamp(limit, 1, 100);
        String fetchSize = String.valueOf(safeLimit + 1);
        List<Param> params = new ArrayList<>();
        params.add(new Param("query", query));
        params.add(new Param("songCount", scope == SearchScope.TRACK ? fetchSize : "0"));
        params.add(new Param("songOffset", String.valueOf(safeOffset)));
        params.add(new Param("albumCount", scope == SearchScope.ALBUM ? fetchSize : "0"));
        params.add(new Param("albumOffset", String.valueOf(safeOffset)));
        params.add(new Param("artistCount", scope == SearchScope.ARTIST ? fetchSize : "0"));
        params.add(new Param("artistOffset", String.valueOf(safeOffset)));
        addMusicFolder(ctx, params);
        return callGet(ctx, "search3", params).map(r -> {
            JsonNode sr = requiredObject(r, "searchResult3");
            return switch (scope) {
                case TRACK -> new SearchResult(scope,
                    withLookahead(rows(sr, "song"), safeOffset, safeLimit, s -> mapTrack(ctx, s)), null, null, null);
                case ALBUM -> new SearchResult(scope, null,
                    withLookahead(rows(sr, "album"), safeOffset, safeLimit, a -> mapAlbum(ctx, a)), null, null);
                case ARTIST -> new SearchResult(scope, null, null,
                    withLookahead(rows(sr, "artist"), safeOffset, safeLimit, a -> mapArtist(ctx, a)), null);
                case PLAYLIST -> throw Operation.SEARCH_PLAYLISTS.unsupported();
            };
        });
    }

    @Override
    public Optional<AudioDelivery> trackDelivery() {
        return Optional.of(AudioDelivery.PROXY);
    }

    @Override
    public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
        requireServerAndAuth(ctx);
        ResourceRef mediaRef = new ResourceRef(ID, ctx.serverId(), ResourceKind.MEDIA, trackId);
        // 所有含凭据/可撤权 Subsonic 媒体强制走同源 Halo 受控代理（绝不泄漏 token/apiKey 给浏览器）
        return readItem(ctx, "getSong", "song", trackId)
            .map(song -> {
                String suffix = song.path("suffix").asText("mp3");
                String contentType = song.path("contentType").asText("audio/mpeg");
                long br = song.path("bitRate").asLong(0L) * 1000L;
                return new PlayResolution(
                    PlayStatus.FULL,
                    new SameOriginMediaRef(mediaRef, contentType, true),
                    null,
                    requestedQuality == null ? "original" : requestedQuality,
                    "original",
                    suffix,
                    suffix,
                    br,
                    null,
                    clock.now().plus(Duration.ofMinutes(15)),
                    ctx.identityKind(),
                    null);
            });
    }

    @Override
    public Mono<LyricDocument> getLyrics(CallerContext ctx, String trackId) {
        ResourceRef ref = new ResourceRef(ID, ctx.serverId(), ResourceKind.TRACK, trackId);
        return callGet(ctx, "getLyricsBySongId", List.of(new Param("id", trackId), new Param("enhanced", "true")))
            .map(r -> {
                List<LyricTrack> tracks = new ArrayList<>();
                for (JsonNode sl : r.path("lyricsList").path("structuredLyrics")) {
                    String lang = sl.path("lang").asText("und");
                    long offset = sl.path("offset").asLong(0L);
                    String role = switch (sl.path("kind").asText("")) {
                        case "translation" -> "translation";
                        case "pronunciation" -> "romanization";
                        default -> "main";
                    };
                    boolean synced = sl.path("synced").asBoolean(false);
                    StringBuilder content = new StringBuilder();
                    StringBuilder plain = new StringBuilder();
                    for (JsonNode line : sl.path("line")) {
                        String val = line.path("value").asText("");
                        if (synced && line.has("start")) {
                            long adjusted = Math.max(0L, line.path("start").asLong() - offset);
                            content.append(formatLrcTimestamp(adjusted)).append(val).append('\n');
                        } else {
                            content.append(val).append('\n');
                        }
                        plain.append(val).append('\n');
                    }
                    if (!plain.toString().isBlank()) {
                        tracks.add(new LyricTrack(lang, role, synced ? "lrc" : "plain", "1",
                            synced ? "ms" : "line", content.toString(), plain.toString().trim()));
                    }
                }
                return tracks;
            })
            .onErrorResume(SubsonicProvider::endpointOrItemMissing, e -> Mono.just(List.of()))
            .filter(tracks -> !tracks.isEmpty())
            .switchIfEmpty(Mono.defer(() -> getLegacyLyrics(ctx, trackId)))
            .map(tracks -> new LyricDocument(ref, false, false, tracks));
    }

    private Mono<List<LyricTrack>> getLegacyLyrics(CallerContext ctx, String trackId) {
        return readItem(ctx, "getSong", "song", trackId).flatMap(song -> {
            String artist = song.path("artist").asText("");
            if (artist.isBlank()) artist = song.path("artists").path(0).path("name").asText("");
            String title = song.path("title").asText("");
            if (artist.isBlank() || title.isBlank()) return Mono.just(List.<LyricTrack>of());
            return callGet(ctx, "getLyrics", List.of(new Param("artist", artist), new Param("title", title)))
                .map(r -> {
                    String text = r.path("lyrics").path("value").asText("");
                    if (text.isBlank()) return List.<LyricTrack>of();
                    boolean timed = LRC_TIMESTAMP.matcher(text).find();
                    String plain = timed ? LRC_TIMESTAMP.matcher(text).replaceAll("").trim() : text.trim();
                    return List.of(new LyricTrack("und", "main", timed ? "lrc" : "plain", "1",
                        timed ? "ms" : "line", text, plain));
                });
        }).onErrorResume(SubsonicProvider::endpointOrItemMissing, e -> Mono.just(List.of()));
    }

    private static boolean endpointOrItemMissing(Throwable error) {
        return error instanceof MusicException ex
            && (ex.errorCode() == MusicErrorCode.GONE || ex.errorCode() == MusicErrorCode.NOT_FOUND);
    }

    @Override
    public Mono<AuthStartResult> startAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> input, Map<String, String> deviceFields
    ) {
        if (isBlank(serverId) || isBlank(serverBaseUrl)) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "serverId and serverBaseUrl are required"));
        }
        if (!"password".equals(flowId) && !"apikey".equals(flowId)) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported flow: " + flowId));
        }
        return Mono.just(new AuthStartResult(flowId, null, null, null, false, true,
            clock.now().plus(Duration.ofMinutes(5)), Map.of("serverId", serverId), "请填写 OpenSubsonic 凭据"));
    }

    @Override
    public Mono<AuthConfirmResult> confirmAuth(
        String flowId, String serverId, String serverBaseUrl,
        Map<String, String> input, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        if (isBlank(serverId) || isBlank(serverBaseUrl)) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "serverId and serverBaseUrl are required"));
        }
        Map<String, String> creds = new LinkedHashMap<>();
        if ("apikey".equals(flowId)) {
            String apiKey = require(input, "apiKey").trim();
            creds.put("authType", "apiKey");
            creds.put("apiKey", apiKey);
        } else if ("password".equals(flowId)) {
            creds.put("authType", "password");
            creds.put("username", require(input, "username").trim());
            creds.put("password", require(input, "password"));
        } else {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported flow: " + flowId));
        }
        CallerContext temp = CallerContext.user("pending", "pending", serverId, serverBaseUrl, null, creds, Map.of());
        return callGet(temp, "ping", List.of())
            .then(Mono.defer(() -> getProfile(temp)))
            .map(profile -> {
                Map<String, String> confirmedCreds = new LinkedHashMap<>(creds);
                confirmedCreds.putIfAbsent("username", profile.accountId());
                confirmedCreds.put("accountUsername", profile.accountId());
                return new AuthConfirmResult(profile.accountId(), profile, confirmedCreds, Map.of(), false, false, null);
            })
            .onErrorMap(MusicException.class, e -> e.errorCode() == MusicErrorCode.REBIND_REQUIRED
                ? new MusicException(MusicErrorCode.AUTH_REQUIRED, e.getMessage(), e) : e);
    }

    @Override
    public Mono<UserProfile> getProfile(CallerContext ctx) {
        requirePersonal(ctx);
        return accountUsername(ctx).flatMap(username ->
            callGet(ctx, "getUser", List.of(new Param("username", username)))
                .map(r -> {
                    JsonNode user = requiredObject(r, "user");
                    String actual = requiredText(user, "username");
                    if ("apiKey".equals(ctx.credentials().get("authType")) && !username.equals(actual)) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "OpenSubsonic returned a different API key owner");
                    }
                    return new UserProfile(actual, actual, null, false,
                        Map.of("adminRole", String.valueOf(user.path("adminRole").asBoolean(false))));
                }));
    }

    private Mono<String> accountUsername(CallerContext ctx) {
        String username = ctx.credentials().getOrDefault("accountUsername", ctx.credentials().get("username"));
        if (!isBlank(username)) return Mono.just(username);
        return callGet(ctx, "tokenInfo", List.of())
            .map(r -> requiredText(requiredObject(r, "tokenInfo"), "username"));
    }

    @Override
    public Mono<BoundServerProfile> getBoundServerProfile(CallerContext ctx) {
        requirePersonal(ctx);
        return callGet(ctx, "ping", List.of()).flatMap(ping -> Mono.zip(
            getProfile(ctx), readOpenSubsonicExtensions(ctx).map(SubsonicProvider::serverExtensions)
                .onErrorResume(SubsonicProvider::endpointOrItemMissing, e -> Mono.just(List.of())),
            readMusicFolderCount(ctx)
        ).map(data -> new BoundServerProfile(serverLabel(ping, "version"), serverLabel(ping, "type"),
            serverVersion(ping), ping.path("openSubsonic").asBoolean(false) || !data.getT2().isEmpty(),
            data.getT2(), data.getT3().orElse(null), data.getT1().accountId())));
    }

    private Mono<Optional<Integer>> readMusicFolderCount(CallerContext ctx) {
        return callGet(ctx, "getMusicFolders", List.of()).map(r -> {
            JsonNode folders = rows(requiredObject(r, "musicFolders"), "musicFolder");
            int count = 0;
            for (JsonNode folder : folders) {
                if (isBlank(ctx.musicFolderId()) || ctx.musicFolderId().equals(folder.path("id").asText())) count++;
            }
            return Optional.of(count);
        }).onErrorResume(SubsonicProvider::endpointOrItemMissing, e -> Mono.just(Optional.empty()));
    }

    private static List<ServerExtension> serverExtensions(JsonNode envelope) {
        List<ServerExtension> extensions = new ArrayList<>();
        for (JsonNode extension : rows(envelope, "openSubsonicExtensions")) {
            String name = serverLabel(extension, "name");
            if (name == null) continue;
            List<Integer> versions = new ArrayList<>();
            for (JsonNode version : rows(extension, "versions")) {
                if (version.isIntegralNumber() && version.canConvertToInt() && version.intValue() > 0) {
                    versions.add(version.intValue());
                }
            }
            extensions.add(new ServerExtension(name, versions));
        }
        return extensions;
    }

    private static String serverLabel(JsonNode node, String field) {
        String text = node.path(field).asText("");
        return SERVER_LABEL.matcher(text).matches() ? text : null;
    }

    private static String serverVersion(JsonNode ping) {
        String version = ping.path("serverVersion").asText("");
        return SERVER_VERSION.matcher(version).matches() ? version : null;
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getBoundAlbums(CallerContext ctx, int offset, int limit) {
        return readAlbumPage(ctx, "alphabeticalByName", offset, limit);
    }

    @Override
    public Mono<PageResult<ArtistSummary>> getBoundArtists(CallerContext ctx, int offset, int limit) {
        requirePersonal(ctx);
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.clamp(limit, 1, 200);
        List<Param> params = new ArrayList<>();
        addMusicFolder(ctx, params);
        return callGet(ctx, "getArtists", params).flatMapMany(r -> Flux.fromIterable(rows(requiredObject(r, "artists"), "index")))
            .concatMapIterable(index -> rows(index, "artist"))
            .skip(safeOffset).take(safeLimit + 1L)
            .map(artist -> mapArtist(ctx, artist)).collectList()
            .map(items -> withLookahead(items, safeOffset, safeLimit));
    }

    @Override
    public Mono<List<Track>> getBoundRandomTracks(CallerContext ctx, int limit) {
        requirePersonal(ctx);
        int size = Math.clamp(limit, 1, 200);
        List<Param> params = new ArrayList<>(List.of(new Param("size", String.valueOf(size))));
        addMusicFolder(ctx, params);
        return callGet(ctx, "getRandomSongs", params)
            .map(r -> slice(rows(requiredObject(r, "randomSongs"), "song"), 0, size, song -> mapTrack(ctx, song)).items());
    }

    private Mono<String> playlistIdentity(CallerContext ctx, boolean hasKnownOwner) {
        return ctx.identityKind() == IdentityKind.USER && hasKnownOwner ? accountUsername(ctx) : Mono.just("");
    }

    @Override
    public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
        return readPlaylists(ctx).flatMap(playlists -> playlistIdentity(ctx, hasPlaylistOwner(playlists))
            .map(username -> {
                List<PlaylistSummary> items = new ArrayList<>();
                for (JsonNode playlist : playlists) items.add(mapPlaylist(ctx, playlist, username));
                return items;
            }));
    }

    @Override
    public Mono<PageResult<PlaylistSummary>> getUserPlaylistPage(CallerContext ctx, int offset, int limit) {
        return readPlaylists(ctx).flatMap(playlists -> playlistIdentity(ctx, hasPlaylistOwner(playlists))
            .map(username -> slice(playlists, offset, Math.clamp(limit, 1, 200), p -> mapPlaylist(ctx, p, username))));
    }

    private Mono<JsonNode> readPlaylists(CallerContext ctx) {
        requirePersonal(ctx);
        // The extra username parameter selects another account and requires adminRole.
        return callGet(ctx, "getPlaylists", List.of()).map(r -> rows(requiredObject(r, "playlists"), "playlist"));
    }

    private static boolean hasPlaylistOwner(JsonNode playlists) {
        for (JsonNode playlist : playlists) {
            if (!playlist.path("owner").asText("").isBlank()) return true;
        }
        return false;
    }

    @Override
    public Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
        requirePersonal(ctx);
        List<Param> params = new ArrayList<>();
        addMusicFolder(ctx, params);
        return callGet(ctx, "getStarred2", params)
            .map(r -> {
                Set<String> ids = new LinkedHashSet<>();
                for (JsonNode song : rows(requiredObject(r, "starred2"), "song")) ids.add(itemId(song));
                return Set.copyOf(ids);
            });
    }

    @Override
    public Mono<Long> getLikedTrackCount(CallerContext ctx) {
        return getLikedTrackIds(ctx).map(ids -> (long) ids.size());
    }

    @Override
    public Mono<Map<String, Boolean>> areTracksLiked(CallerContext ctx, List<String> trackIds) {
        return getLikedTrackIds(ctx).map(liked -> {
            Map<String, Boolean> states = new LinkedHashMap<>();
            for (String id : trackIds) states.put(requiredId(id), liked.contains(id));
            return states;
        });
    }

    @Override
    public Mono<List<AlbumSummary>> getSavedAlbums(CallerContext ctx, int offset, int limit) {
        return getSavedAlbumPage(ctx, offset, limit).map(PageResult::items);
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getSavedAlbumPage(CallerContext ctx, int offset, int limit) {
        return readAlbumPage(ctx, "starred", offset, limit);
    }

    private Mono<PageResult<AlbumSummary>> readAlbumPage(CallerContext ctx, String type, int offset, int limit) {
        requirePersonal(ctx);
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.clamp(limit, 1, 200);
        List<Param> params = new ArrayList<>(List.of(
            new Param("type", type),
            new Param("size", String.valueOf(safeLimit + 1)),
            new Param("offset", String.valueOf(safeOffset))));
        addMusicFolder(ctx, params);
        return callGet(ctx, "getAlbumList2", params)
            .map(r -> withLookahead(rows(requiredObject(r, "albumList2"), "album"),
                safeOffset, safeLimit, a -> mapAlbum(ctx, a)));
    }

    @Override
    public Mono<Boolean> getSubscriptionStatus(CallerContext ctx, ResourceKind kind, String itemId) {
        if (kind != ResourceKind.ALBUM) {
            return Mono.error(Operation.PLAYLIST_SUBSCRIPTION_STATUS.unsupported());
        }
        requirePersonal(ctx);
        return readItem(ctx, "getAlbum", "album", itemId)
            .map(album -> {
                JsonNode starred = album.path("starred");
                if (starred.isMissingNode() || starred.isNull()) return false;
                if (!starred.isTextual()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid OpenSubsonic album bookmark");
                }
                return !starred.asText().isBlank();
            });
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        requirePersonal(ctx);
        return callGet(ctx, liked ? "star" : "unstar", List.of(new Param("id", requiredId(trackId)))).then();
    }

    @Override
    public Mono<Void> setAlbumSubscribed(CallerContext ctx, String albumId, boolean subscribed) {
        requirePersonal(ctx);
        return callGet(ctx, subscribed ? "star" : "unstar", List.of(new Param("albumId", requiredId(albumId)))).then();
    }

    @Override
    public Mono<PlaylistSummary> createPlaylist(CallerContext ctx, String title, boolean isPrivate) {
        requirePersonal(ctx);
        if (isBlank(title)) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist title is required"));
        }
        return accountUsername(ctx).flatMap(username -> callPlaylistWrite(ctx, "createPlaylist", List.of(new Param("name", title.trim())))
            .map(r -> mapPlaylist(ctx, requiredObject(r, "playlist"), username)));
    }

    @Override
    public Mono<PlaylistSummary> renamePlaylist(CallerContext ctx, String playlistId, String title) {
        requirePersonal(ctx);
        if (isBlank(title)) return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist title is required"));
        String id = requiredId(playlistId);
        String wanted = title.trim();
        return accountUsername(ctx).flatMap(username -> readItem(ctx, "getPlaylist", "playlist", id)
            .map(playlist -> mapPlaylist(ctx, playlist, username)).flatMap(playlist -> {
                if (!playlist.ownedByCaller()) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Only your writable playlists can be renamed"));
                }
                if (wanted.equals(playlist.title())) return Mono.just(playlist);
                return callPlaylistWrite(ctx, "updatePlaylist", List.of(new Param("playlistId", id), new Param("name", wanted)))
                    .then(Mono.defer(() -> readItem(ctx, "getPlaylist", "playlist", id)))
                    .map(updated -> {
                        PlaylistSummary confirmed = mapPlaylist(ctx, updated, username);
                        if (!confirmed.ownedByCaller() || !wanted.equals(confirmed.title())) {
                            throw new MusicException(MusicErrorCode.CONFLICT, "Could not confirm the new playlist name from the NAS. Refresh the playlist.");
                        }
                        return confirmed;
                    });
            }));
    }

    @Override
    public Mono<Void> deletePlaylist(CallerContext ctx, String playlistId) {
        return readWritablePlaylist(ctx, playlistId)
            .flatMap(playlist -> callGet(ctx, "deletePlaylist", List.of(new Param("id", playlistId))))
            .then();
    }

    @Override
    public Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
        requirePersonal(ctx);
        if (trackIds == null || trackIds.isEmpty()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist track IDs are required"));
        }
        List<Param> params = new ArrayList<>();
        params.add(new Param("playlistId", requiredId(playlistId)));
        for (String id : trackIds) {
            params.add(new Param("songIdToAdd", requiredId(id)));
        }
        return readWritablePlaylist(ctx, playlistId)
            .flatMap(playlist -> callPlaylistWrite(ctx, "updatePlaylist", params))
            .then();
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices) {
        return removeTracksFromPlaylist(ctx, playlistId, trackIds, indices, null);
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(
        CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices, String expectedPlaylistRevision
    ) {
        requirePersonal(ctx);
        String id = requiredId(playlistId);
        List<String> selectedIds = trackIds == null ? List.of() : trackIds.stream().map(SubsonicProvider::requiredId).toList();
        List<Integer> selectedPositions = indices == null ? List.of() : new ArrayList<>(indices);
        if (selectedIds.isEmpty() && selectedPositions.isEmpty()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist track IDs or indices are required"));
        }
        // Discover the transport before the positional read to keep the read/write window as short as possible.
        return supportsFormPost(ctx).flatMap(formPost -> readWritablePlaylist(ctx, id).flatMap(playlist -> {
            JsonNode entries = rows(playlist, "entry");
            if (!hasCompletePlaylistEntries(playlist, entries)) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "OpenSubsonic returned incomplete playlist entries");
            }
            if (expectedPlaylistRevision != null && !expectedPlaylistRevision.equals(playlistRowRevision(playlist, entries))) {
                throw new MusicException(MusicErrorCode.CONFLICT, "OpenSubsonic playlist revision changed. Refresh the playlist.");
            }
            List<Param> params = new ArrayList<>();
            params.add(new Param("playlistId", id));
            for (int index : removalIndices(entries, selectedIds, selectedPositions)) {
                params.add(new Param("songIndexToRemove", String.valueOf(index)));
            }
            return (formPost ? callPostForm(ctx, "updatePlaylist", params) : callGet(ctx, "updatePlaylist", params)).then();
        }));
    }

    private Mono<JsonNode> readWritablePlaylist(CallerContext ctx, String playlistId) {
        requirePersonal(ctx);
        return readItem(ctx, "getPlaylist", "playlist", playlistId).flatMap(playlist -> {
            if (playlist.path("readonly").asBoolean(false)) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "OpenSubsonic playlist is read-only"));
            }
            String owner = playlist.path("owner").asText("");
            return playlistIdentity(ctx, !owner.isBlank()).flatMap(username -> {
                if (!owner.isBlank() && !owner.equals(username)) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "OpenSubsonic playlist belongs to another account"));
                }
                return Mono.just(playlist);
            });
        });
    }

    private static List<Integer> removalIndices(JsonNode entries, List<String> trackIds, List<Integer> indices) {
        if (!indices.isEmpty()) {
            if (!trackIds.isEmpty() && trackIds.size() != indices.size()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist track IDs and indices must have the same number of rows");
            }
            Set<Integer> distinct = new LinkedHashSet<>();
            for (int i = 0; i < indices.size(); i++) {
                Integer index = indices.get(i);
                if (index == null || index < 0 || !distinct.add(index)) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid playlist track index");
                }
                if (index >= entries.size()) {
                    throw new MusicException(MusicErrorCode.CONFLICT, "OpenSubsonic playlist positions changed");
                }
                if (!trackIds.isEmpty() && !trackIds.get(i).equals(itemId(entries.get(index)))) {
                    throw new MusicException(MusicErrorCode.CONFLICT, "OpenSubsonic playlist entries changed");
                }
            }
            return indices;
        }
        Set<String> wanted = new LinkedHashSet<>(trackIds);
        if (wanted.size() != trackIds.size()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Duplicate playlist track IDs require distinct indices");
        }
        Map<String, Integer> matched = new LinkedHashMap<>();
        for (int i = 0; i < entries.size(); i++) {
            String trackId = itemId(entries.get(i));
            if (wanted.contains(trackId) && matched.putIfAbsent(trackId, i) != null) {
                throw new MusicException(MusicErrorCode.CONFLICT, "OpenSubsonic playlist contains multiple copies of a requested track; specify an index");
            }
        }
        if (matched.size() != wanted.size()) {
            throw new MusicException(MusicErrorCode.NOT_FOUND, "OpenSubsonic playlist is missing a requested track");
        }
        return List.copyOf(matched.values());
    }

    private static boolean hasCompletePlaylistEntries(JsonNode playlist, JsonNode entries) {
        int songCount = playlist.path("songCount").asInt(-1);
        return songCount < 0 || songCount == entries.size();
    }

    private static String playlistRowRevision(JsonNode playlist, JsonNode entries) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            ByteBuffer length = ByteBuffer.allocate(Integer.BYTES);
            addRevisionValue(digest, length, playlist.path("changed").asText(""));
            for (JsonNode entry : entries) addRevisionValue(digest, length, itemId(entry));
            return HEX.formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void addRevisionValue(MessageDigest digest, ByteBuffer length, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        length.putInt(0, bytes.length);
        digest.update(length.array());
        digest.update(bytes);
    }

    @Override
    public Mono<UpstreamMediaRequest> buildMediaRequest(
        CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant
    ) {
        requireServerAndAuth(ctx);
        if (!ID.equals(ref.provider()) || !Objects.equals(ctx.serverId(), ref.serverId())
            || (ref.kind() != ResourceKind.COVER && ref.kind() != ResourceKind.MEDIA)) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "OpenSubsonic media ref must match the bound server");
        }
        boolean isCover = ref.kind() == ResourceKind.COVER;
        String endpoint = isCover ? "getCoverArt" : "stream";
        List<Param> params = new ArrayList<>();
        params.add(new Param("id", ref.itemId()));
        if (!isCover) {
            params.add(new Param("format", "raw"));
        } else if (sizeVariant != null && sizeVariant.matches("^\\d{2,4}$")) {
            params.add(new Param("size", sizeVariant));
        }
        String url = buildRestUrl(ctx, endpoint, buildAuthParams(ctx, params));
        Map<String, List<String>> headers = new LinkedHashMap<>();
        if (!isCover && rangeHeader != null && !rangeHeader.isBlank()) {
            headers.put("Range", List.of(rangeHeader));
        }
        if (!isCover && ifRangeHeader != null && !ifRangeHeader.isBlank()) {
            headers.put("If-Range", List.of(ifRangeHeader));
        }
        return Mono.just(new UpstreamMediaRequest("GET", url, headers, isCover, isCover ? MAX_COVER_BYTES : Long.MAX_VALUE));
    }

    /** 构建包含认证与有序可重复参数的查询串（同时支持单元测试直接校验重复参数顺序）。 */
    public static String encodeOrderedParams(List<Param> params) {
        StringBuilder sb = new StringBuilder();
        for (Param p : params) {
            if (!sb.isEmpty()) sb.append('&');
            sb.append(URLEncoder.encode(p.key(), StandardCharsets.UTF_8))
                .append('=')
                .append(URLEncoder.encode(p.value() == null ? "" : p.value(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private Mono<JsonNode> callGet(CallerContext ctx, String endpoint, List<Param> extra) {
        requireServerAndAuth(ctx);
        String url = buildRestUrl(ctx, endpoint, buildAuthParams(ctx, extra));
        return executeJson(SafeHttpClient.Request.get(url, Map.of("Accept", List.of("application/json")), ctx.serverId()));
    }

    private Mono<JsonNode> readItem(CallerContext ctx, String endpoint, String field, String id) {
        return callGet(ctx, endpoint, List.of(new Param("id", requiredId(id))))
            .map(r -> {
                JsonNode item = requiredObject(r, field);
                if (!id.equals(itemId(item))) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "OpenSubsonic returned a different " + field);
                }
                return item;
            });
    }

    private Mono<JsonNode> callPlaylistWrite(CallerContext ctx, String endpoint, List<Param> params) {
        return supportsFormPost(ctx)
            .flatMap(formPost -> formPost ? callPostForm(ctx, endpoint, params) : callGet(ctx, endpoint, params));
    }

    private Mono<Boolean> supportsFormPost(CallerContext ctx) {
        return readOpenSubsonicExtensions(ctx)
            .map(SubsonicProvider::hasFormPost)
            .onErrorReturn(MusicException.class, false);
    }

    private Mono<JsonNode> readOpenSubsonicExtensions(CallerContext ctx) {
        String url = buildRestUrl(ctx, "getOpenSubsonicExtensions", clientParams());
        return executeJson(SafeHttpClient.Request.get(url, Map.of("Accept", List.of("application/json")), ctx.serverId()));
    }

    private static boolean hasFormPost(JsonNode envelope) {
        for (JsonNode extension : envelope.path("openSubsonicExtensions")) {
            if (!"formPost".equals(extension.path("name").asText())) continue;
            for (JsonNode version : extension.path("versions")) {
                if (version.asInt() == 1) return true;
            }
        }
        return false;
    }

    private Mono<JsonNode> callPostForm(CallerContext ctx, String endpoint, List<Param> extra) {
        requireServerAndAuth(ctx);
        String base = trimTrailingSlash(ctx.serverBaseUrl()) + "/rest/" + endpoint + ".view";
        byte[] body = encodeOrderedParams(buildAuthParams(ctx, extra)).getBytes(StandardCharsets.UTF_8);
        return executeJson(SafeHttpClient.Request.post(base,
            Map.of("Content-Type", List.of("application/x-www-form-urlencoded"), "Accept", List.of("application/json")),
            body, ctx.serverId()));
    }

    private Mono<JsonNode> executeJson(SafeHttpClient.Request request) {
        return http.execute(request)
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "OpenSubsonic HTTP response is missing")))
            .map(SubsonicProvider::parseSubsonicJson);
    }

    private static List<Param> buildAuthParams(CallerContext ctx, List<Param> extra) {
        List<Param> all = new ArrayList<>();
        String authType = ctx.credentials().getOrDefault("authType", "password");
        if ("apiKey".equals(authType)) {
            all.add(new Param("apiKey", ctx.credentials().get("apiKey")));
        } else {
            String salt = randomSalt();
            String token = md5Hex(ctx.credentials().get("password") + salt);
            all.add(new Param("u", ctx.credentials().get("username")));
            all.add(new Param("t", token));
            all.add(new Param("s", salt));
        }
        all.addAll(clientParams());
        all.addAll(extra);
        return all;
    }

    private static List<Param> clientParams() {
        return List.of(new Param("v", API_VERSION), new Param("c", CLIENT_NAME), new Param("f", "json"));
    }

    private static void addMusicFolder(CallerContext ctx, List<Param> params) {
        if (!isBlank(ctx.musicFolderId())) params.add(new Param("musicFolderId", ctx.musicFolderId()));
    }

    private static String buildRestUrl(CallerContext ctx, String endpoint, List<Param> params) {
        return trimTrailingSlash(ctx.serverBaseUrl()) + "/rest/" + endpoint + ".view?" + encodeOrderedParams(params);
    }

    private static JsonNode parseSubsonicJson(SafeHttpClient.Response resp) {
        if (resp.status() == 401) {
            throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "OpenSubsonic authentication required (401)");
        }
        if (resp.status() == 403) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "OpenSubsonic operation forbidden (403)");
        }
        if (resp.status() == 404) {
            throw new MusicException(MusicErrorCode.NOT_FOUND, "OpenSubsonic resource not found (404)");
        }
        if (resp.status() == 410) {
            throw new MusicException(MusicErrorCode.GONE, "OpenSubsonic endpoint unsupported (410 Gone)");
        }
        if (resp.status() == 429) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "Subsonic rate limited");
        }
        if (resp.status() >= 500) {
            throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Subsonic server HTTP " + resp.status());
        }
        if (resp.status() < 200 || resp.status() >= 300) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Unexpected OpenSubsonic HTTP " + resp.status());
        }
        final JsonNode envelope;
        try {
            envelope = MAPPER.readTree(resp.bodyUtf8()).path("subsonic-response");
        } catch (Exception e) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid Subsonic JSON response", e);
        }
        String status = envelope.path("status").asText();
        if ("failed".equals(status)) {
            int code = envelope.path("error").path("code").asInt(0);
            MusicErrorCode error = switch (code) {
                case 40, 44 -> MusicErrorCode.REBIND_REQUIRED;
                case 41 -> throw new MusicException(MusicErrorCode.UNSUPPORTED_OPERATION,
                    "LDAP 用户不支持令牌认证 (41)，请改用 API Key 或联系服务器管理员");
                case 42 -> throw new MusicException(MusicErrorCode.UNSUPPORTED_OPERATION,
                    "服务器不支持当前认证方式 (42)，请切换登录方式或联系服务器管理员");
                case 50, 60 -> MusicErrorCode.FORBIDDEN;
                case 70 -> MusicErrorCode.NOT_FOUND;
                default -> MusicErrorCode.PROTOCOL_ERROR;
            };
            throw new MusicException(error, "OpenSubsonic request failed (code=" + code + ")");
        }
        if (!"ok".equals(status)) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "OpenSubsonic response missing a valid status");
        }
        return envelope;
    }

    private static Track mapTrack(CallerContext ctx, JsonNode s) {
        return mapTrack(ctx, s, Map.of());
    }

    private static Track mapTrack(CallerContext ctx, JsonNode s, Map<String, String> opaqueIds) {
        String id = itemId(s);
        ResourceRef cover = s.has("coverArt") ? coverRef(ctx, s.path("coverArt").asText()) : null;
        String albumId = s.path("albumId").asText("");
        AlbumSummary album = !albumId.isBlank()
            ? new AlbumSummary(new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, albumId),
                s.path("album").asText(""), null, cover, null)
            : null;
        List<ArtistSummary> artists = new ArrayList<>();
        for (JsonNode artist : rows(s, "artists")) artists.add(mapArtist(ctx, artist));
        if (artists.isEmpty() && s.hasNonNull("artist")) {
            String artistId = s.path("artistId").asText("");
            artists.add(new ArtistSummary(artistId.isBlank() ? null
                : new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, artistId),
                s.path("artist").asText(""), null, null));
        }
        return new Track(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.TRACK, id),
            s.path("title").asText(""),
            artists,
            album,
            s.path("duration").asLong(0L) * 1000L,
            null,
            cover,
            false,
            AvailabilityHint.FREE_FULL,
            opaqueIds);
    }

    private static AlbumSummary mapAlbum(CallerContext ctx, JsonNode al) {
        return new AlbumSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, itemId(al)),
            al.path("name").asText(al.path("title").asText("")),
            null,
            al.has("coverArt") ? coverRef(ctx, al.path("coverArt").asText()) : null,
            null,
            collectionCounts(al.path("songCount").asInt(-1), -1));
    }

    private static ArtistSummary mapArtist(CallerContext ctx, JsonNode ar) {
        return new ArtistSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, itemId(ar)),
            ar.path("name").asText(""), null, coverRef(ctx, ar.path("coverArt").asText("")),
            collectionCounts(-1, ar.path("albumCount").asInt(-1)));
    }

    private static CollectionMetadata collectionCounts(int tracks, int albums) {
        if (tracks < 0 && albums < 0) return null;
        return new CollectionMetadata(tracks < 0 ? null : tracks, albums < 0 ? null : albums,
            List.of(), null, null, null, null, null, null);
    }

    private static PlaylistSummary mapPlaylist(CallerContext ctx, JsonNode pl, String username) {
        String owner = pl.path("owner").asText("");
        return new PlaylistSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.PLAYLIST, itemId(pl)),
            pl.path("name").asText(""),
            pl.path("comment").asText(""),
            null,
            pl.has("coverArt") ? coverRef(ctx, pl.path("coverArt").asText()) : null,
            owner,
            owner,
            pl.path("songCount").asInt(0),
            !owner.isBlank() && username.equals(owner) && !pl.path("readonly").asBoolean(false),
            !pl.path("public").asBoolean(false),
            pl.path("changed").asText(""));
    }

    private static ResourceRef coverRef(CallerContext ctx, String coverArtId) {
        return (coverArtId == null || coverArtId.isBlank()) ? null
            : new ResourceRef(ID, ctx.serverId(), ResourceKind.COVER, coverArtId);
    }

    private static void requireServerAndAuth(CallerContext ctx) {
        if (ctx.identityKind() == IdentityKind.GUEST || isBlank(ctx.serverId()) || isBlank(ctx.serverBaseUrl())) {
            throw new MusicException(MusicErrorCode.AUTH_REQUIRED, "OpenSubsonic requires server binding or Showcase account");
        }
        var creds = ctx.credentials();
        boolean valid = "apiKey".equals(creds.get("authType"))
            ? !isBlank(creds.get("apiKey"))
            : !isBlank(creds.get("username")) && !isBlank(creds.get("password"));
        if (!valid) {
            throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "OpenSubsonic binding is missing credentials");
        }
    }

    private static void requirePersonal(CallerContext ctx) {
        if (ctx.identityKind() == IdentityKind.SHOWCASE) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "OpenSubsonic Showcase is read-only and has no personal library");
        }
        requireServerAndAuth(ctx);
    }

    private static JsonNode requiredObject(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isObject()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "OpenSubsonic response missing " + field);
        }
        return value;
    }

    private static JsonNode rows(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) return MAPPER.createArrayNode();
        if (!value.isArray()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid OpenSubsonic list " + field);
        }
        return value;
    }

    private static <T> PageResult<T> slice(JsonNode rows, int offset, int limit, Function<JsonNode, T> mapper) {
        return sliceAtIndex(rows, offset, limit, (row, index) -> mapper.apply(row));
    }

    private static <T> PageResult<T> sliceAtIndex(JsonNode rows, int offset, int limit, BiFunction<JsonNode, Integer, T> mapper) {
        int safeOffset = Math.max(0, offset);
        int start = Math.min(safeOffset, rows.size());
        int end = start + Math.min(limit, rows.size() - start);
        List<T> items = new ArrayList<>();
        for (int i = start; i < end; i++) items.add(mapper.apply(rows.get(i), i));
        return new PageResult<>(items, safeOffset, limit, rows.size(), end < rows.size(), safeOffset + items.size());
    }

    private static <T> PageResult<T> withLookahead(JsonNode rows, int offset, int limit, Function<JsonNode, T> mapper) {
        List<T> items = new ArrayList<>();
        for (int i = 0; i < Math.min(rows.size(), limit); i++) items.add(mapper.apply(rows.get(i)));
        return new PageResult<>(items, offset, limit, -1, rows.size() > limit, offset + items.size());
    }

    private static <T> PageResult<T> withLookahead(List<T> rows, int offset, int limit) {
        List<T> items = rows.subList(0, Math.min(rows.size(), limit));
        return new PageResult<>(items, offset, limit, -1, rows.size() > limit, offset + items.size());
    }

    private static String itemId(JsonNode node) {
        return requiredText(node, "id");
    }

    private static String requiredText(JsonNode node, String field) {
        String value = node.path(field).asText("");
        if (value.isBlank()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "OpenSubsonic response missing " + field);
        }
        return value;
    }

    private static String requiredId(String id) {
        if (isBlank(id)) throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Resource ID is required");
        return id;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String randomSalt() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return HEX.formatHex(b);
    }

    private static String md5Hex(String s) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String formatLrcTimestamp(long ms) {
        long safe = Math.max(0L, ms);
        long min = safe / 60_000L;
        long sec = (safe % 60_000L) / 1000L;
        long rem = safe % 1000L;
        return String.format("[%02d:%02d.%03d]", min, sec, rem);
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String require(Map<String, String> input, String key) {
        String v = input == null ? null : input.get(key);
        if (v == null || v.isBlank()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing field: " + key);
        }
        return v;
    }
}
