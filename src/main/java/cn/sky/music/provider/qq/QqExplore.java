package cn.sky.music.provider.qq;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.MusicClock;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.ExploreSeeds;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.CollectionMetadata;
import cn.sky.music.spi.model.MusicModels.ExploreItem;
import cn.sky.music.spi.model.MusicModels.ExploreItemsPage;
import cn.sky.music.spi.model.MusicModels.ExplorePage;
import cn.sky.music.spi.model.MusicModels.ExploreSection;
import cn.sky.music.spi.model.MusicModels.PageResult;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.PlaylistKind;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.Track;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** QQ's public and account-specific shelves, with continuation bound to the identity that opened them. */
final class QqExplore {

    private static final int SHELF_SIZE = 10;
    private static final int CURSOR_LIMIT = 1024;
    private static final int LAST_PART = 4;
    private static final int MIN_SIMILAR_SONGS = 4;
    private static final Duration CURSOR_TTL = Duration.ofMinutes(20);
    private static final Pattern CATALOG_ID = Pattern.compile("[A-Za-z0-9]{1,64}");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final QqProvider provider;
    private final MusicClock clock;
    private final Map<String, Cursor> cursors = new LinkedHashMap<>(16, 0.75f, true);

    QqExplore(QqProvider provider, MusicClock clock) {
        this.provider = provider;
        this.clock = clock;
    }

    void clearBinding(CallerContext ctx) {
        if (!isBound(ctx)) return;
        synchronized (cursors) {
            cursors.values().removeIf(cursor -> cursor.scope().kind() == IdentityKind.USER
                && Objects.equals(cursor.scope().bindingId(), ctx.bindingId())
                && Objects.equals(cursor.scope().ownerKey(), ctx.ownerKey()));
        }
    }

    Mono<ExplorePage> feed(CallerContext ctx, String key) {
        return Mono.defer(() -> {
            if (key == null || key.isBlank()) return start(ctx, null);
            Cursor cursor = getCursor(ctx, key);
            if (cursor.part() < 0) return Mono.error(badCursor());
            return readFrom(ctx, cursor.part(), cursor.seeds());
        });
    }

    Mono<ExplorePage> start(CallerContext ctx, List<ResourceRef> references) {
        return Mono.defer(() -> {
            scope(ctx);
            if (references == null) return readFrom(ctx, 0, null);
            List<ResourceRef> seeds = isBound(ctx) ? ExploreSeeds.catalogRefs(QqProvider.ID, references) : List.of();
            return readFrom(ctx, 0, seeds);
        });
    }

    Mono<ExploreItemsPage> section(CallerContext ctx, String key) {
        return Mono.defer(() -> {
            Cursor cursor = getCursor(ctx, key);
            return cursor.section() == null ? Mono.error(badCursor()) : cursor.section().apply(ctx);
        });
    }

    private Mono<ExplorePage> readFrom(CallerContext ctx, int part, List<ResourceRef> seeds) {
        return readPart(ctx, part, seeds).flatMap(sections -> {
            if (sections.isEmpty() && part < LAST_PART) return readFrom(ctx, part + 1, seeds);
            return Mono.just(new ExplorePage(sections,
                part < LAST_PART ? remember(ctx, part + 1, null, part == 0 ? seeds : null) : null, true));
        });
    }

    private Mono<List<ExploreSection>> readPart(CallerContext ctx, int part, List<ResourceRef> seeds) {
        return switch (part) {
            case 0 -> firstPage(ctx);
            case 1 -> combine(List.of(newSongs(ctx), newAlbums(ctx, 0).map(page -> fromPage("qq-new-albums", "新碟速递", page)),
                isBound(ctx) ? similar(ctx, seeds) : Mono.just(List.of())));
            case 2 -> chartShelves(ctx);
            case 3 -> categoryShelves(ctx);
            case LAST_PART -> isBound(ctx) ? radioShelves(ctx) : Mono.just(List.of());
            default -> Mono.error(badCursor());
        };
    }

    private Mono<List<ExploreSection>> firstPage(CallerContext ctx) {
        var reads = new ArrayList<Mono<List<ExploreSection>>>();
        reads.add(radar(ctx, 1).map(page -> fromPage("qq-radar", "雷达推荐", page)));
        if (isBound(ctx)) {
            reads.add(provider.getDailyTracks(ctx, false).map(items -> shelf(ctx, "qq-daily", "每日 30 首", songItems(items))));
            reads.add(accountFeed(ctx));
        }
        reads.add(provider.readRecommendedPlaylists(ctx, 40)
            .map(items -> shelf(ctx, "qq-recommended", "推荐歌单", playlistItems(items))));
        reads.add(provider.charts(ctx).map(items -> shelf(ctx, "qq-charts", "排行榜", playlistItems(items))));
        return combine(reads);
    }

    private static Mono<List<ExploreSection>> combine(List<Mono<List<ExploreSection>>> reads) {
        return Flux.mergeSequential(reads.stream().map(Mono::materialize).toList(), 4, 1).collectList().map(answers -> {
            List<ExploreSection> sections = new ArrayList<>();
            Throwable failure = null;
            for (var answer : answers) {
                if (answer.isOnNext()) sections.addAll(answer.get());
                if (answer.isOnError() && failure == null) failure = answer.getThrowable();
            }
            if (sections.isEmpty() && failure != null) throw reactor.core.Exceptions.propagate(failure);
            return sections;
        });
    }

    private Mono<ExploreItemsPage> radar(CallerContext ctx, int page) {
        return provider.readRadar(ctx, page).map(batch -> new ExploreItemsPage(songItems(batch.tracks()),
            batch.hasMore() && !batch.tracks().isEmpty() && page < 100
                ? remember(ctx, -1, next -> radar(next, page + 1)) : null));
    }

    private Mono<List<ExploreSection>> newSongs(CallerContext ctx) {
        return provider.publicMusicu("req", "newsong.NewSongServer", "get_new_song_info", Map.of("type", 5))
            .map(data -> shelf(ctx, "qq-new-songs", "新歌速递",
                songItems(provider.readRecommendationTracks(QqProvider.optionalRows(data, "songlist"), 100))));
    }

    private Mono<ExploreItemsPage> newAlbums(CallerContext ctx, int offset) {
        return provider.publicMusicu("req", "newalbum.NewAlbumServer", "get_new_album_info",
            Map.of("area", 1, "sin", 0, "start", offset, "num", SHELF_SIZE))
            .map(data -> {
                JsonNode rows = QqProvider.optionalRows(data, "albums");
                int next = offset + rows.size();
                List<ExploreItem> items = new ArrayList<>();
                for (JsonNode row : rows) {
                    AlbumSummary album = QqProvider.mapAlbum(row);
                    if (album != null) items.add(new ExploreItem("collection", null, null, album, null, false, null));
                }
                requireUsableRows(rows, items);
                return new ExploreItemsPage(items, next > offset && next < QqProvider.countOf(data.path("total"))
                    ? remember(ctx, -1, context -> newAlbums(context, next)) : null);
            });
    }

    Mono<PageResult<PlaylistSummary>> category(CallerContext ctx, String id, int offset, int limit) {
        return Mono.defer(() -> {
            long category = QqProvider.positivePlaylistId(id);
            if (category == 0) return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid QQ exploration category"));
            int start = Math.max(0, offset);
            int size = Math.max(1, Math.min(40, limit));
            return provider.anonymousMusicuWithUin("req", "music.playlist.PlayListCategory", "get_category_content",
                Map.of("caller", "0", "category_id", category, "page", start / size, "size", size, "use_page", 1))
                .map(data -> {
                    if (!QqProvider.isZero(data.path("retcode"))) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ rejected the category playlist read");
                    }
                    JsonNode content = data.path("content");
                    JsonNode rows = QqProvider.requireArray(content, "v_item");
                    int begin = Math.min(start % size, rows.size());
                    int end = Math.min(size, rows.size());
                    List<PlaylistSummary> playlists = new ArrayList<>();
                    for (int i = begin; i < end; i++) {
                        PlaylistSummary playlist = QqProvider.mapDiscoveryPlaylist(rows.path(i).path("basic"));
                        if (playlist != null) playlists.add(playlist);
                    }
                    int next = start + end - begin;
                    int total = QqProvider.countOf(content.path("total_cnt"));
                    return new PageResult<>(playlists, start, size, total, next > start && next < total, next);
                });
        });
    }

    private Mono<List<ExploreSection>> categoryShelves(CallerContext ctx) {
        return provider.publicMusicu("req", "music.web_category_svr", "get_hot_category", Map.of("qq", ""))
            .flatMapMany(data -> Flux.fromIterable(QqProvider.optionalRows(data, "category")))
            .next().flatMapMany(group -> Flux.fromIterable(QqProvider.requireArray(group, "items")))
            .filter(row -> QqProvider.positivePlaylistId(row.path("item_id").asText()) > 0
                && !QqProvider.firstText(row, "item_name").isEmpty())
            .take(3)
            .concatMap(row -> {
                String id = row.path("item_id").asText();
                return categoryItems(ctx, id, 0).map(page -> fromPage("qq-category-" + id, row.path("item_name").asText(), page));
            })
            .concatMapIterable(Function.identity()).collectList();
    }

    private Mono<ExploreItemsPage> categoryItems(CallerContext ctx, String id, int offset) {
        return category(ctx, id, offset, SHELF_SIZE).map(page -> new ExploreItemsPage(playlistItems(page.items()),
            page.hasMore() ? remember(ctx, -1, next -> categoryItems(next, id, page.nextOffset())) : null));
    }

    private Mono<List<ExploreSection>> chartShelves(CallerContext ctx) {
        return provider.charts(ctx).flatMapMany(Flux::fromIterable).take(3)
            .concatMap(chart -> chartItems(ctx, chart.ref().itemId(), 0)
                .map(page -> fromPage("qq-chart-" + chart.ref().itemId(), chart.title(), page)))
            .concatMapIterable(Function.identity()).collectList();
    }

    private Mono<ExploreItemsPage> chartItems(CallerContext ctx, String id, int offset) {
        return provider.getPlaylist(ctx, id, offset, SHELF_SIZE).map(page -> new ExploreItemsPage(songItems(page.tracks()),
            page.hasMore() ? remember(ctx, -1, next -> chartItems(next, id, page.nextOffset())) : null));
    }

    private Mono<List<Track>> similarSeeds(CallerContext ctx, List<ResourceRef> references) {
        if (references == null) return provider.getRecentTracks(ctx, ExploreSeeds.LIMIT);
        List<String> ids = references.stream().map(ResourceRef::itemId).filter(id -> CATALOG_ID.matcher(id).matches()).toList();
        return provider.getTracks(CallerContext.guest(Map.of()), ids).onErrorReturn(MusicException.class, List.of())
            .flatMap(tracks -> {
                List<Track> listened = seedTracks(tracks.stream());
                return listened.size() == ExploreSeeds.LIMIT ? Mono.just(listened)
                    : provider.getDailyTracks(ctx, false).onErrorReturn(MusicException.class, List.of())
                        .map(daily -> seedTracks(Stream.concat(listened.stream(), daily.stream())));
            });
    }

    private static List<Track> seedTracks(Stream<Track> tracks) {
        Map<String, Track> seeds = new LinkedHashMap<>();
        tracks.filter(track -> track.opaqueIds().containsKey("songid") && !track.title().isBlank())
            .forEach(track -> seeds.putIfAbsent(track.opaqueIds().get("songid"), track));
        return seeds.values().stream().limit(ExploreSeeds.LIMIT).toList();
    }

    private Mono<List<ExploreSection>> similar(CallerContext ctx, List<ResourceRef> references) {
        return similarSeeds(ctx, references).flatMapMany(Flux::fromIterable)
            .filter(seed -> seed.opaqueIds().containsKey("songid"))
            .concatMap(seed -> provider.accountMusicu(ctx, QqProvider.requireLibraryBinding(ctx),
                "music.recommend.TrackRelationServer", "GetSimilarSongs", Map.of("songid", Integer.parseInt(seed.opaqueIds().get("songid"))))
                .map(data -> {
                    var songs = JSON.createArrayNode();
                    for (JsonNode group : QqProvider.optionalRows(data, "vecSongNew")) {
                        JsonNode rows = group.path("songs");
                        if (rows.isArray()) rows.forEach(songs::add);
                    }
                    return provider.readRecommendationTracks(songs, 50).stream()
                        .filter(song -> !song.ref().equals(seed.ref())
                            && !seed.opaqueIds().get("songid").equals(song.opaqueIds().get("songid"))).toList();
                })
                .map(items -> {
                    if (references != null && items.size() < MIN_SIMILAR_SONGS) return List.<ExploreSection>of();
                    var page = held(ctx, songItems(items), 0);
                    return page.items().isEmpty() ? List.<ExploreSection>of()
                        : List.of(new ExploreSection("qq-similar-" + seed.ref().itemId(), "相似歌曲 · " + seed.title(),
                            page.items(), page.moreCursor(), true));
                }).onErrorReturn(MusicException.class, List.of()))
            .concatMapIterable(Function.identity()).collectList();
    }

    private Mono<List<ExploreSection>> accountFeed(CallerContext ctx) {
        String uin = QqProvider.requireLibraryBinding(ctx);
        return provider.accountMusicu(ctx, uin, "music.recommend.RecommendFeed", "get_recommend_feed", Map.of(
            "page", 1, "direction", 0, "s_num", 0, "client_time", clock.now().getEpochSecond(), "v_cache", List.of(),
            "ext", Map.of("has_login", "1", "phone_language", "zh-TW", "client_time_zone", "Asia/Taipei")))
            .flatMap(data -> {
                if (!QqProvider.isZero(data.path("retcode"))) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ rejected the account discovery feed"));
                }
                JsonNode shelves = QqProvider.requireArray(data, "v_shelf");
                var ids = new LinkedHashSet<Integer>();
                for (JsonNode shelf : shelves) {
                    for (JsonNode card : cards(shelf)) {
                        int id = QqProvider.countOf(card.path("id"));
                        if (card.path("type").asInt() == 200 && id > 0) ids.add(id);
                    }
                }
                return Flux.fromIterable(ids).buffer(20)
                    .concatMap(batch -> provider.accountMusicu(ctx, uin, "music.trackInfo.UniformRuleCtrl", "CgiGetTrackInfo",
                        Map.of("ids", batch, "types", java.util.Collections.nCopies(batch.size(), 1))))
                    .flatMapIterable(dataPage -> QqProvider.requireArray(dataPage, "tracks"))
                    .filter(row -> ids.contains(QqProvider.countOf(row.path("id"))))
                    .collectMap(row -> row.path("id").asText(), Function.identity())
                    .map(tracks -> mapAccountShelves(ctx, shelves, tracks));
            });
    }

    private List<ExploreSection> mapAccountShelves(CallerContext ctx, JsonNode shelves, Map<String, JsonNode> tracks) {
        List<ExploreSection> result = new ArrayList<>();
        int index = 0;
        for (JsonNode value : shelves) {
            var items = new LinkedHashMap<ResourceRef, ExploreItem>();
            for (JsonNode card : cards(value)) {
                if (card.path("type").asInt() == 200) {
                    JsonNode raw = tracks.get(card.path("id").asText());
                    Track track = raw == null ? null : provider.mapTrack(raw);
                    if (track != null) items.putIfAbsent(track.ref(), songItem(track));
                } else if (card.path("type").asInt() == 500 && card.path("jumptype").asInt() == 3003
                    && card.path("subtype").asInt() == 513) {
                    PlaylistSummary playlist = QqProvider.accountPlaylist(card, "", false);
                    if (playlist != null) items.putIfAbsent(playlist.ref(), playlistItem(playlist));
                }
            }
            String template = QqProvider.firstText(value, "title_template").replace("$Greeting$", "").trim();
            String title = (template + " " + QqProvider.firstText(value, "title_content")).trim();
            result.addAll(shelf(ctx, "qq-feed-" + index++, title.isEmpty() ? "为你推荐" : title, List.copyOf(items.values())));
        }
        return result;
    }

    private static List<JsonNode> cards(JsonNode shelf) {
        List<JsonNode> cards = new ArrayList<>();
        for (JsonNode niche : shelf.path("v_niche")) {
            JsonNode entries = niche.path("v_card");
            if (entries.isArray()) entries.forEach(cards::add);
        }
        return cards;
    }

    private Mono<List<ExploreSection>> radioShelves(CallerContext ctx) {
        return readRadioGroups(ctx).map(groups -> {
            List<ExploreSection> shelves = new ArrayList<>();
            for (JsonNode group : groups) {
                String title = QqProvider.firstText(group, "title");
                if (title.isEmpty() || title.contains("最近") || title.contains("最近收听")) continue;
                List<ExploreItem> items = new ArrayList<>();
                for (JsonNode row : group.path("list")) {
                    long id = QqProvider.positivePlaylistId(row.path("id").asText());
                    if (id > 0 && id != 99 && !QqProvider.firstText(row, "title").isEmpty()) {
                        var radio = radioSummary(id, row);
                        items.add(new ExploreItem("collection", null, radio, null, null, true, null));
                    }
                }
                shelves.addAll(shelf(ctx, "qq-radio-group-" + group.path("id").asText(), title, items));
                if (shelves.size() == 3) break;
            }
            return shelves;
        });
    }

    Mono<PlaylistDetail> radio(CallerContext ctx, String ref, int offset, int limit) {
        return Mono.defer(() -> {
            String uin = QqProvider.requireLibraryBinding(ctx);
            long id = QqProvider.positivePlaylistId(ref.substring("radio-".length()));
            if (id <= 0 || id == 99) return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Invalid QQ radio reference"));
            return readRadioGroups(ctx).flatMapMany(Flux::fromIterable).concatMapIterable(group -> group.path("list"))
                .filter(row -> QqProvider.positivePlaylistId(row.path("id").asText()) == id).next()
                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "QQ radio not found")))
                .flatMap(row -> {
                    PlaylistSummary summary = radioSummary(id, row);
                    if (offset > 0) return Mono.just(new PlaylistDetail(summary, List.of(), false, -1, offset));
                    return provider.accountMusicu(ctx, uin, "pf.radiosvr", "GetRadiosonglist", Map.of("id", id, "firstplay", 0, "num", 9))
                        .map(data -> {
                            List<Track> songs = provider.readRecommendationTracks(QqProvider.optionalRows(data, "track_list"), limit);
                            return new PlaylistDetail(summary, songs, false, songs.size(), songs.size());
                        });
                });
        });
    }

    private Mono<JsonNode> readRadioGroups(CallerContext ctx) {
        String uin = QqProvider.requireLibraryBinding(ctx);
        return provider.accountMusicu(ctx, uin, "pf.radiosvr", "GetRadiolist", Map.of("uin", uin))
            .map(data -> QqProvider.optionalRows(data, "radio_list"));
    }

    private static PlaylistSummary radioSummary(long id, JsonNode row) {
        String cover = QqProvider.upgradeHttps(QqProvider.firstText(row, "pic_url"));
        long playCount = row.path("listenNum").asLong(-1);
        return new PlaylistSummary(new ResourceRef(QqProvider.ID, null, ResourceKind.PLAYLIST, "radio-" + id),
            QqProvider.firstText(row, "title"), "", cover, QqProvider.coverProxyRefForUrl(cover), "QQ 音乐", "", -1, false, false, "",
            new CollectionMetadata(null, null, List.of(), null, playCount < 0 ? null : playCount, null, null, null, null),
            PlaylistKind.RADIO);
    }

    private List<ExploreSection> shelf(CallerContext ctx, String id, String title, List<ExploreItem> items) {
        return fromPage(id, title, held(ctx, items, 0));
    }

    private ExploreItemsPage held(CallerContext ctx, List<ExploreItem> items, int offset) {
        int end = Math.min(items.size(), offset + SHELF_SIZE);
        return new ExploreItemsPage(items.subList(offset, end), end < items.size()
            ? remember(ctx, -1, next -> heldPage(next, items, end)) : null);
    }

    private Mono<ExploreItemsPage> heldPage(CallerContext ctx, List<ExploreItem> items, int offset) {
        return Mono.just(held(ctx, items, offset));
    }

    private static List<ExploreSection> fromPage(String id, String title, ExploreItemsPage page) {
        if (page.items().isEmpty() && page.moreCursor() == null) return List.of();
        return List.of(new ExploreSection(id, title, page.items(), page.moreCursor(), false));
    }

    private static List<ExploreItem> songItems(List<Track> tracks) {
        return tracks.stream().map(QqExplore::songItem).toList();
    }

    private static ExploreItem songItem(Track track) {
        return new ExploreItem("song", track, null, null, null, false, null);
    }

    private static List<ExploreItem> playlistItems(List<PlaylistSummary> playlists) {
        return playlists.stream().map(QqExplore::playlistItem).toList();
    }

    private static ExploreItem playlistItem(PlaylistSummary playlist) {
        return new ExploreItem("collection", null, playlist, null, null, false, null);
    }

    private static void requireUsableRows(JsonNode rows, List<?> items) {
        if (!rows.isEmpty() && items.isEmpty()) throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ discovery rows are unusable");
    }

    private String remember(CallerContext ctx, int part, Function<CallerContext, Mono<ExploreItemsPage>> section) {
        return remember(ctx, part, section, null);
    }

    private String remember(CallerContext ctx, int part, Function<CallerContext, Mono<ExploreItemsPage>> section,
        List<ResourceRef> seeds) {
        var cursor = new Cursor(scope(ctx), clock.now().plus(CURSOR_TTL), part, section, seeds);
        String key = UUID.randomUUID().toString();
        synchronized (cursors) {
            cursors.values().removeIf(value -> !clock.now().isBefore(value.expiresAt()));
            cursors.put(key, cursor);
            if (cursors.size() > CURSOR_LIMIT) cursors.remove(cursors.keySet().iterator().next());
        }
        return key;
    }

    private Cursor getCursor(CallerContext ctx, String key) {
        Scope actual = scope(ctx);
        synchronized (cursors) {
            Cursor cursor = cursors.get(key);
            if (cursor == null || !clock.now().isBefore(cursor.expiresAt()) || !Objects.equals(cursor.scope(), actual)) {
                throw badCursor();
            }
            return cursor;
        }
    }

    private static Scope scope(CallerContext ctx) {
        if (ctx.identityKind() == IdentityKind.SHOWCASE) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Showcase cannot read QQ exploration");
        }
        return new Scope(ctx.identityKind(), ctx.ownerKey(), ctx.bindingId(), ctx.serverId(),
            isBound(ctx) ? QqProvider.requireLibraryBinding(ctx) : null);
    }

    private static boolean isBound(CallerContext ctx) {
        return ctx.identityKind() == IdentityKind.USER;
    }

    private static MusicException badCursor() {
        return new MusicException(MusicErrorCode.INVALID_ARGUMENT, "QQ exploration cursor is expired or belongs to another binding");
    }

    private record Scope(IdentityKind kind, String ownerKey, String bindingId, String serverId, String account) {
    }

    private record Cursor(Scope scope, Instant expiresAt, int part, Function<CallerContext, Mono<ExploreItemsPage>> section,
                          List<ResourceRef> seeds) {
    }
}
