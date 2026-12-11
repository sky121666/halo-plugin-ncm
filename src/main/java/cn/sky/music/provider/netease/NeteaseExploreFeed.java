package cn.sky.music.provider.netease;

import static cn.sky.music.provider.netease.NeteaseProvider.firstText;
import static cn.sky.music.provider.netease.NeteaseProvider.isCatalogSong;
import static cn.sky.music.provider.netease.NeteaseProvider.isPositiveId;
import static cn.sky.music.provider.netease.NeteaseProvider.mapAlbum;
import static cn.sky.music.provider.netease.NeteaseProvider.mapPlaylist;
import static cn.sky.music.provider.netease.NeteaseProvider.mapTrack;
import static cn.sky.music.provider.netease.NeteaseProvider.mapTracksWithPrivileges;
import static cn.sky.music.provider.netease.NeteaseProvider.requireArray;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.MusicClock;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.ExploreSeeds;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.ExploreItem;
import cn.sky.music.spi.model.MusicModels.ExploreItemsPage;
import cn.sky.music.spi.model.MusicModels.ExplorePage;
import cn.sky.music.spi.model.MusicModels.ExploreSection;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.Track;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;

/** Folia exploration shelves and short-lived continuations scoped to the current binding. */
final class NeteaseExploreFeed {

    private static final int BATCH = 12;
    private static final int MAX_HOME_PAGES = 6;
    private static final int MAX_CURSORS = 512;
    private static final Duration CURSOR_TTL = Duration.ofMinutes(15);

    private final NeteaseProvider provider;
    private final MusicClock clock;
    private final Map<String, Cursor> cursors = new LinkedHashMap<>();

    NeteaseExploreFeed(NeteaseProvider provider, MusicClock clock) {
        this.provider = provider;
        this.clock = clock;
    }

    Mono<ExplorePage> feed(CallerContext ctx, String cursor) {
        return Mono.defer(() -> {
            Scope scope = scope(ctx);
            if (cursor == null || cursor.isBlank()) {
                return start(ctx, scope, List.of());
            }
            FeedStep step = read(scope, cursor, FeedStep.class);
            return step.homeCursor() == null ? supplements(ctx, scope, step) : continueHome(ctx, scope, step);
        });
    }

    Mono<ExplorePage> start(CallerContext ctx, List<ResourceRef> references) {
        return Mono.defer(() -> start(ctx, scope(ctx), references));
    }

    Mono<ExploreItemsPage> section(CallerContext ctx, String cursor) {
        return Mono.defer(() -> {
            Scope scope = scope(ctx);
            ShelfStep step = read(scope, cursor, ShelfStep.class);
            return readShelf(ctx, scope, step);
        });
    }

    private Mono<ExplorePage> start(CallerContext ctx, Scope scope, List<ResourceRef> references) {
        boolean personal = ctx.identityKind() == IdentityKind.USER;
        Mono<List<Track>> daily = personal ? provider.getDailyTracks(ctx, false) : Mono.just(List.of());
        Mono<List<PlaylistSummary>> recommended = personal
            ? provider.weapi(ctx, "/weapi/v1/discovery/recommend/resource", Map.of())
                .map(root -> NeteaseProvider.mapPlaylists(requireArray(root.path("recommend"), "日推歌单"), null))
            : Mono.just(List.of());
        List<String> ids = ExploreSeeds.catalogRefs(NeteaseProvider.ID, references).stream().map(ResourceRef::itemId)
            .filter(NeteaseProvider::isPositiveId).toList();
        var listened = provider.getTracks(CallerContext.guest(Map.of()), ids).onErrorReturn(MusicException.class, List.of());
        return Mono.zip(home(ctx, null).materialize(), charts(ctx).materialize(), daily.materialize(),
            recommended.materialize(), listened).flatMap(result -> {
            var home = result.getT1().get();
            var charts = result.getT2().get();
            List<Track> dailySongs = valueOr(result.getT3(), List.of());
            List<ExploreSection> sections = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            List<Track> seeds = new ArrayList<>(result.getT5());
            seeds.addAll(dailySongs);
            addSection(sections, heldSection(scope, "netease-daily-songs", "每日推荐", songs(dailySongs), false));
            if (home != null) sections.addAll(homeSections(scope, home, seen, seeds));
            addSection(sections, heldSection(scope, "netease-daily-playlists", "每日推荐歌单",
                valueOr(result.getT4(), List.of()).stream().map(NeteaseExploreFeed::playlist).toList(), false));
            if (charts != null) addSection(sections, heldSection(scope, "netease-charts", "排行榜", charts.menu(), false));
            FeedStep step = new FeedStep(home == null ? null : nextHomeCursor(home, null), 1, 0, Set.copyOf(seen),
                seedList(seeds), charts == null ? List.of() : charts.shelves());
            if (!sections.isEmpty()) return Mono.just(new ExplorePage(sections, remember(scope, step), true));

            Throwable failure = Stream.of(result.getT1(), result.getT2(), result.getT3(), result.getT4())
                .map(Signal::getThrowable).filter(Objects::nonNull).findFirst().orElse(null);
            if (failure != null && home == null && charts == null) return Mono.error(failure);
            Mono<ExplorePage> further = step.homeCursor() == null ? supplements(ctx, scope, step) : continueHome(ctx, scope, step);
            return failure == null ? further : further.filter(page -> !page.sections().isEmpty()).switchIfEmpty(Mono.error(failure));
        });
    }

    private static <T> T valueOr(Signal<T> signal, T fallback) {
        return signal.hasValue() ? signal.get() : fallback;
    }

    private Mono<JsonNode> home(CallerContext ctx, String cursor) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("refresh", cursor == null);
        if (cursor != null) {
            parameters.put("cursor", cursor);
        }
        return provider.weapi(ctx, "/weapi/homepage/block/page", parameters).map(root -> {
            JsonNode data = root.path("data");
            requireArray(data.path("blocks"), "探索区块");
            return data;
        });
    }

    private Mono<ExplorePage> continueHome(CallerContext ctx, Scope scope, FeedStep step) {
        return home(ctx, step.homeCursor()).onErrorResume(MusicException.class, error -> Mono.empty()).flatMap(home -> {
            Set<String> seen = new LinkedHashSet<>(step.seenBlocks());
            List<Track> seeds = new ArrayList<>(step.seeds());
            List<ExploreSection> sections = homeSections(scope, home, seen, seeds);
            int pages = step.homePages() + 1;
            String upstream = pages >= MAX_HOME_PAGES ? null : nextHomeCursor(home, step.homeCursor());
            FeedStep next = new FeedStep(upstream, pages, step.part(), Set.copyOf(seen), seedList(seeds), step.charts());
            if (sections.isEmpty()) {
                return upstream == null ? supplements(ctx, scope, next) : continueHome(ctx, scope, next);
            }
            return Mono.just(new ExplorePage(sections, remember(scope, next), true));
        }).switchIfEmpty(Mono.defer(() -> supplements(ctx, scope, step)));
    }

    private Mono<ExplorePage> supplements(CallerContext ctx, Scope scope, FeedStep step) {
        int part = step.part();
        return switch (part) {
            case 0, 2, 4 -> {
                int seed = part / 2;
                yield seed < step.seeds().size() ? similar(ctx, scope, step.seeds().get(seed))
                    .onErrorReturn(MusicException.class, List.of())
                    .flatMap(sections -> supplementResult(ctx, scope, step, sections))
                    : supplementResult(ctx, scope, step, List.of());
            }
            case 1 -> Mono.zip(newSongs(ctx, scope).onErrorReturn(MusicException.class, List.of()),
                pagedSection(ctx, scope, "netease-new-albums", "新专辑",
                new ShelfStep(ShelfKind.NEW_ALBUMS, null, 0, List.of())).onErrorReturn(MusicException.class, List.of()))
                .flatMap(found ->
                    supplementResult(ctx, scope, step, Stream.concat(found.getT1().stream(), found.getT2().stream()).toList()));
            case 3 -> Flux.fromIterable(step.charts()).concatMap(chart ->
                pagedSection(ctx, scope, "netease-chart-" + chart.ref().itemId(), chart.title(),
                    new ShelfStep(ShelfKind.CHART_TRACKS, chart.ref().itemId(), 0, List.of()))
                    .onErrorReturn(MusicException.class, List.of())
                    .flatMapIterable(sections -> sections)).collectList()
                .flatMap(sections -> supplementResult(ctx, scope, step, sections));
            case 5 -> pagedSection(ctx, scope, "netease-hot-playlists", "热门歌单",
                new ShelfStep(ShelfKind.HOT_PLAYLISTS, null, 0, List.of()))
                .map(found -> new ExplorePage(found, null, true));
            default -> Mono.just(new ExplorePage(List.of(), null, true));
        };
    }

    private Mono<ExplorePage> supplementResult(CallerContext ctx, Scope scope, FeedStep step, List<ExploreSection> sections) {
        FeedStep next = new FeedStep(null, step.homePages(), step.part() + 1, step.seenBlocks(), step.seeds(), step.charts());
        return sections.isEmpty() ? supplements(ctx, scope, next)
            : Mono.just(new ExplorePage(sections, remember(scope, next), true));
    }

    private Mono<List<ExploreSection>> newSongs(CallerContext ctx, Scope scope) {
        return provider.weapi(ctx, "/weapi/v1/discovery/new/songs", Map.of("areaId", 0, "total", true))
            .map(root -> sectionOf(heldSection(scope, "netease-new-songs", "新歌速递",
                songs(mapTracksWithPrivileges(requireArray(root.path("data"), "新歌"), root.path("privileges"))), false)));
    }

    private Mono<List<ExploreSection>> similar(CallerContext ctx, Scope scope, Track seed) {
        String id = seed.ref().itemId();
        return provider.weapi(ctx, "/weapi/v1/discovery/simiSong", Map.of("songid", id, "limit", 5, "offset", 0))
            .map(root -> {
                List<Track> tracks = mapTracksWithPrivileges(requireArray(root.path("songs"), "相似歌曲"), root.path("privileges"))
                    .stream().filter(song -> !song.ref().itemId().equals(id)).toList();
                return tracks.size() < 3 ? List.of()
                    : List.of(heldSection(scope, "netease-similar-" + id, "与「" + seed.title() + "」相似",
                        songs(tracks), true));
            });
    }

    private static List<ExploreSection> sectionOf(ExploreSection section) {
        return section == null ? List.of() : List.of(section);
    }

    private Mono<List<ExploreSection>> pagedSection(CallerContext ctx, Scope scope, String id, String title, ShelfStep step) {
        return readShelf(ctx, scope, step).map(page -> {
            if (page.items().isEmpty() && page.moreCursor() == null) {
                return List.of();
            }
            return sectionOf(new ExploreSection(id, title, page.items(), page.moreCursor(), false));
        });
    }

    private Mono<ExploreItemsPage> readShelf(CallerContext ctx, Scope scope, ShelfStep step) {
        int offset = step.offset();
        return switch (step.kind()) {
            case HELD -> Mono.just(heldItems(scope, step.held(), offset));
            case NEW_ALBUMS -> provider.weapi(ctx, "/weapi/album/new",
                Map.of("offset", offset, "limit", BATCH, "area", "ALL", "total", true)).map(root -> {
                    JsonNode rows = requireArray(root.path("albums"), "新专辑");
                    List<ExploreItem> items = rows.valueStream().filter(row -> isPositiveId(row.path("id").asText()))
                        .map(row -> album(mapAlbum(row))).toList();
                    int next = offset + rows.size();
                    boolean more = root.path("more").asBoolean(next < root.path("total").asInt(next));
                    return pagedItems(scope, step, items, next, more);
                });
            case HOT_PLAYLISTS -> provider.categoryPlaylists(ctx, "全部", offset, BATCH)
                .map(page -> pagedItems(scope, step, page.items().stream().map(NeteaseExploreFeed::playlist).toList(),
                    page.nextOffset(), page.hasMore()));
            case CHART_TRACKS -> provider.getPlaylist(ctx, step.itemId(), offset, BATCH)
                .map(page -> pagedItems(scope, step, songs(page.tracks()), page.nextOffset(), page.hasMore()));
        };
    }

    private ExploreItemsPage pagedItems(Scope scope, ShelfStep step, List<ExploreItem> items, Integer next, boolean more) {
        String cursor = more && next != null && next > step.offset()
            ? remember(scope, new ShelfStep(step.kind(), step.itemId(), next, List.of())) : null;
        return new ExploreItemsPage(items, cursor);
    }

    private ExploreSection heldSection(Scope scope, String id, String title, List<ExploreItem> items, boolean changesWithRead) {
        if (items.isEmpty()) {
            return null;
        }
        ExploreItemsPage page = heldItems(scope, items, 0);
        return new ExploreSection(id, title, page.items(), page.moreCursor(), changesWithRead);
    }

    private ExploreItemsPage heldItems(Scope scope, List<ExploreItem> items, int offset) {
        int next = Math.min(items.size(), offset + BATCH);
        String cursor = next < items.size() ? remember(scope, new ShelfStep(ShelfKind.HELD, null, next, items)) : null;
        return new ExploreItemsPage(items.subList(offset, next), cursor);
    }

    private static void addSection(List<ExploreSection> sections, ExploreSection section) {
        if (section != null) {
            sections.add(section);
        }
    }

    private List<ExploreSection> homeSections(Scope scope, JsonNode data, Set<String> seen, List<Track> seeds) {
        List<ExploreSection> sections = new ArrayList<>();
        for (JsonNode block : requireArray(data.path("blocks"), "探索区块")) {
            String code = block.path("blockCode").asText();
            JsonNode captions = block.path("uiElement");
            String title = captions.path("subTitle").path("title").asText(captions.path("mainTitle").path("title").asText());
            if (title.isBlank() || code.isBlank() || code.equals("HOMEPAGE_BLOCK_TOPLIST")
                || code.contains("RECENT") || code.contains("HISTORY") || title.startsWith("最近")) {
                continue;
            }
            Map<String, ExploreItem> entries = new LinkedHashMap<>();
            for (JsonNode creative : block.path("creatives")) {
                for (JsonNode resource : creative.path("resources")) {
                    ExploreItem item = homeItem(resource);
                    if (item != null) {
                        String itemId = item.song() == null ? resource.path("resourceId").asText() : item.song().ref().itemId();
                        entries.putIfAbsent(resource.path("resourceType").asText() + ":" + itemId, item);
                    }
                }
            }
            String key = code + ":" + title;
            if (!entries.isEmpty() && seen.add(key)) {
                List<ExploreItem> items = List.copyOf(entries.values());
                items.stream().filter(item -> item.song() != null).map(ExploreItem::song).forEach(seeds::add);
                addSection(sections, heldSection(scope,
                    "netease-block-" + code + "-" + Integer.toUnsignedString(title.hashCode(), 36), title, items, false));
            }
        }
        return sections;
    }

    private static ExploreItem homeItem(JsonNode resource) {
        JsonNode captions = resource.path("uiElement");
        String cover = NeteaseCrypto.upgradeKnownCdnToHttps(firstText(captions.path("image"), "imageUrl"));
        JsonNode ext = resource.path("resourceExtInfo");
        if ("song".equals(resource.path("resourceType").asText())) {
            JsonNode song = ext.path("songData").isObject() ? ext.path("songData") : ext.path("song");
            if (!isPositiveId(song.path("id").asText()) || !isCatalogSong(song)) {
                return null;
            }
            JsonNode privilege = ext.path("songPrivilege").isObject() ? ext.path("songPrivilege") : song.path("privilege");
            return new ExploreItem("song", mapTrack(song, privilege), null, null, cover, false, null);
        }
        String id = resource.path("resourceId").asText();
        String name = captions.path("mainTitle").path("title").asText();
        if (!isPositiveId(id) || name.isBlank()) {
            return null;
        }
        var metadata = JsonNodeFactory.instance.objectNode().put("id", id).put("name", name).put("coverUrl", cover);
        return switch (resource.path("resourceType").asText()) {
            case "list" -> playlist(mapPlaylist(metadata.set("playCount", ext.path("playCount")), null));
            case "album" -> album(mapAlbum(metadata));
            default -> null;
        };
    }

    private Mono<ChartPage> charts(CallerContext ctx) {
        return provider.weapi(ctx, "/weapi/toplist", Map.of()).map(root -> {
            List<ExploreItem> menu = new ArrayList<>();
            List<PlaylistSummary> shelves = new ArrayList<>();
            List<PlaylistSummary> official = new ArrayList<>();
            for (JsonNode row : requireArray(root.path("list"), "排行榜")) {
                if (!isPositiveId(row.path("id").asText())) {
                    continue;
                }
                PlaylistSummary summary = mapPlaylist(row, null);
                menu.add(new ExploreItem("collection", null, summary, null, null, false, firstText(row, "updateFrequency")));
                shelves.add(summary);
                if (firstText(row, "ToplistType") != null) {
                    official.add(summary);
                }
            }
            return new ChartPage(menu, (official.isEmpty() ? shelves : official).stream().limit(3).toList());
        });
    }

    private static String nextHomeCursor(JsonNode data, String previous) {
        JsonNode node = data.path("cursor");
        if (!data.path("hasMore").asBoolean(false) || node.isMissingNode() || node.isNull()) {
            return null;
        }
        String cursor = node.isTextual() ? node.asText() : node.toString();
        return cursor.isBlank() || cursor.equals(previous) ? null : cursor;
    }

    private static List<Track> seedList(List<Track> tracks) {
        Map<String, Track> seeds = new LinkedHashMap<>();
        for (Track track : tracks) {
            if (seeds.size() >= 3) {
                break;
            }
            seeds.putIfAbsent(track.ref().itemId(), track);
        }
        return List.copyOf(seeds.values());
    }

    private static List<ExploreItem> songs(List<Track> tracks) {
        return tracks.stream().map(song -> new ExploreItem("song", song, null, null, null, false, null)).toList();
    }

    private static ExploreItem playlist(PlaylistSummary summary) {
        return new ExploreItem("collection", null, summary, null, null, false, null);
    }

    private static ExploreItem album(AlbumSummary summary) {
        return new ExploreItem("collection", null, null, summary, null, false, null);
    }

    private static Scope scope(CallerContext ctx) {
        if (ctx.identityKind() == IdentityKind.SHOWCASE) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "公开展示身份无法读取网易云探索");
        }
        return new Scope(ctx.identityKind(), ctx.ownerKey(), ctx.bindingId(), ctx.serverId());
    }

    private synchronized String remember(Scope scope, Continuation continuation) {
        Instant now = clock.now();
        cursors.values().removeIf(cursor -> !now.isBefore(cursor.expiresAt()));
        if (cursors.size() >= MAX_CURSORS) {
            cursors.remove(cursors.keySet().iterator().next());
        }
        String key = UUID.randomUUID().toString();
        cursors.put(key, new Cursor(scope, now.plus(CURSOR_TTL), continuation));
        return key;
    }

    private synchronized <T extends Continuation> T read(Scope scope, String key, Class<T> type) {
        Cursor cursor = cursors.get(key);
        if (cursor == null || !scope.equals(cursor.scope()) || !clock.now().isBefore(cursor.expiresAt())
            || !type.isInstance(cursor.continuation())) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "网易云探索分页已失效");
        }
        return type.cast(cursor.continuation());
    }

    private enum ShelfKind { HELD, NEW_ALBUMS, HOT_PLAYLISTS, CHART_TRACKS }

    private sealed interface Continuation permits FeedStep, ShelfStep {
    }

    private record FeedStep(String homeCursor, int homePages, int part, Set<String> seenBlocks, List<Track> seeds,
                            List<PlaylistSummary> charts) implements Continuation {
    }

    private record ShelfStep(ShelfKind kind, String itemId, int offset, List<ExploreItem> held) implements Continuation {
    }

    private record Scope(IdentityKind identityKind, String ownerKey, String bindingId, String serverId) {
    }

    private record Cursor(Scope scope, Instant expiresAt, Continuation continuation) {
    }

    private record ChartPage(List<ExploreItem> menu, List<PlaylistSummary> shelves) {
    }
}
