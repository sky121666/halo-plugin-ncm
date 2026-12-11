package cn.sky.music.spi.model;

import cn.sky.music.spi.ResourceRef;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 强类型统一产品领域模型（不暴露上游未归一化结构；平台扩展 ID 统一收口于 {@code opaqueIds}）。
 */
public final class MusicModels {

    private MusicModels() {
    }

    public record ArtistSummary(
        ResourceRef ref, String name, String avatarUrl, ResourceRef avatarProxyRef,
        @JsonInclude(JsonInclude.Include.NON_NULL) CollectionMetadata metadata
    ) {
        public ArtistSummary(ResourceRef ref, String name, String avatarUrl, ResourceRef avatarProxyRef) {
            this(ref, name, avatarUrl, avatarProxyRef, null);
        }
    }

    public record AlbumSummary(
        ResourceRef ref, String title, String coverUrl, ResourceRef coverProxyRef, Long publishTimeMs,
        @JsonInclude(JsonInclude.Include.NON_NULL) CollectionMetadata metadata
    ) {
        public AlbumSummary(ResourceRef ref, String title, String coverUrl, ResourceRef coverProxyRef, Long publishTimeMs) {
            this(ref, title, coverUrl, coverProxyRef, publishTimeMs, null);
        }
    }

    public record Track(
        ResourceRef ref,
        String title,
        List<ArtistSummary> artists,
        AlbumSummary album,
        long durationMs,
        String coverUrl,
        ResourceRef coverProxyRef,
        boolean explicit,
        AvailabilityHint availabilityHint,
        Map<String, String> opaqueIds,
        @JsonInclude(JsonInclude.Include.NON_NULL) TrackMetadata metadata
    ) {
        public Track {
            artists = artists == null ? List.of() : List.copyOf(artists);
            opaqueIds = opaqueIds == null ? Map.of() : Map.copyOf(opaqueIds);
        }

        public Track(
            ResourceRef ref, String title, List<ArtistSummary> artists, AlbumSummary album, long durationMs,
            String coverUrl, ResourceRef coverProxyRef, boolean explicit, AvailabilityHint availabilityHint,
            Map<String, String> opaqueIds
        ) {
            this(ref, title, artists, album, durationMs, coverUrl, coverProxyRef, explicit, availabilityHint, opaqueIds, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TrackMetadata(
        List<String> aliases,
        List<String> translatedTitles,
        String alternateArtistName,
        Long listenCount,
        String pageUrl,
        String availabilityLabel
    ) {
        public TrackMetadata {
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
            translatedTitles = translatedTitles == null ? List.of() : List.copyOf(translatedTitles);
        }

        public TrackMetadata(List<String> aliases, List<String> translatedTitles, String alternateArtistName,
            Long listenCount, String pageUrl) {
            this(aliases, translatedTitles, alternateArtistName, listenCount, pageUrl, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CollectionMetadata(
        Integer trackCount,
        Integer albumCount,
        List<String> aliases,
        String publisher,
        Long playCount,
        Long updatedAt,
        Long tracksUpdatedAt,
        Boolean liked,
        PersonalFmRequest personalFm
    ) {
        public CollectionMetadata {
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
        }
    }

    public enum AvailabilityHint {
        UNKNOWN,
        FREE_FULL,
        TRIAL_ONLY,
        VIP_OR_PAID,
        UNAVAILABLE,
        TAKEN_DOWN
    }

    public enum PlaylistKind {
        OWNED_ORDINARY, OWNED_SYSTEM, LIKED, ALGORITHMIC, TOPLIST, RADIO, RECOMMENDATION
    }

    public record PlaylistSummary(
        ResourceRef ref,
        String title,
        String description,
        String coverUrl,
        ResourceRef coverProxyRef,
        String creatorName,
        String creatorId,
        int trackCount,
        boolean ownedByCaller,
        boolean isPrivate,
        String revision,
        @JsonInclude(JsonInclude.Include.NON_NULL) CollectionMetadata metadata,
        @JsonInclude(JsonInclude.Include.NON_NULL) PlaylistKind playlistKind
    ) {
        public PlaylistSummary(
            ResourceRef ref, String title, String description, String coverUrl, ResourceRef coverProxyRef,
            String creatorName, String creatorId, int trackCount, boolean ownedByCaller, boolean isPrivate, String revision,
            CollectionMetadata metadata
        ) {
            this(ref, title, description, coverUrl, coverProxyRef, creatorName, creatorId, trackCount,
                ownedByCaller, isPrivate, revision, metadata, null);
        }

        public PlaylistSummary(
            ResourceRef ref, String title, String description, String coverUrl, ResourceRef coverProxyRef,
            String creatorName, String creatorId, int trackCount, boolean ownedByCaller, boolean isPrivate, String revision
        ) {
            this(ref, title, description, coverUrl, coverProxyRef, creatorName, creatorId, trackCount,
                ownedByCaller, isPrivate, revision, null);
        }
    }

    public record PlaylistDetail(
        PlaylistSummary summary,
        List<Track> tracks,
        boolean hasMore,
        int total,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer nextOffset
    ) {
        public PlaylistDetail {
            tracks = tracks == null ? List.of() : List.copyOf(tracks);
        }

        public PlaylistDetail(PlaylistSummary summary, List<Track> tracks, boolean hasMore, int total) {
            this(summary, tracks, hasMore, total, null);
        }
    }

    public record AlbumDetail(AlbumSummary summary, List<ArtistSummary> artists, String description, List<Track> tracks) {
        public AlbumDetail {
            artists = artists == null ? List.of() : List.copyOf(artists);
            tracks = tracks == null ? List.of() : List.copyOf(tracks);
        }
    }

    public record ArtistDetail(ArtistSummary summary, String bio, List<Track> hotTracks, List<AlbumSummary> albums) {
        public ArtistDetail {
            hotTracks = hotTracks == null ? List.of() : List.copyOf(hotTracks);
            albums = albums == null ? List.of() : List.copyOf(albums);
        }
    }

    public enum SearchScope {
        TRACK, ALBUM, ARTIST, PLAYLIST
    }

    public record PageResult<T>(
        List<T> items,
        int offset,
        int limit,
        int total,
        boolean hasMore,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer nextOffset
    ) {
        public PageResult {
            items = items == null ? List.of() : List.copyOf(items);
        }

        public PageResult(List<T> items, int offset, int limit, int total, boolean hasMore) {
            this(items, offset, limit, total, hasMore, null);
        }

        public <R> PageResult<R> map(Function<T, R> mapper) {
            return new PageResult<>(items.stream().map(mapper).toList(), offset, limit, total, hasMore, nextOffset);
        }
    }

    public record SearchResult(
        SearchScope scope,
        PageResult<Track> tracks,
        PageResult<AlbumSummary> albums,
        PageResult<ArtistSummary> artists,
        PageResult<PlaylistSummary> playlists
    ) {
    }

    public record SuggestItem(String text, SearchScope scope, ResourceRef ref) {
    }

    public record ExploreBlock(
        String id,
        String title,
        String kind, // "playlists" | "tracks" | "albums" | "charts"
        List<PlaylistSummary> playlists,
        List<Track> tracks,
        List<AlbumSummary> albums
    ) {
        public ExploreBlock {
            playlists = playlists == null ? List.of() : List.copyOf(playlists);
            tracks = tracks == null ? List.of() : List.copyOf(tracks);
            albums = albums == null ? List.of() : List.copyOf(albums);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExploreItem(
        String kind, Track song, PlaylistSummary playlist, AlbumSummary album,
        String wideCoverUrl, boolean isMix, String subtitle
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExploreSection(
        String id, String title, List<ExploreItem> items, String moreCursor, boolean changesWithRead
    ) {
        public ExploreSection {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExplorePage(List<ExploreSection> sections, String nextCursor, boolean refreshReadsAnew) {
        public ExplorePage {
            sections = sections == null ? List.of() : List.copyOf(sections);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExploreItemsPage(List<ExploreItem> items, String moreCursor) {
        public ExploreItemsPage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record UserProfile(
        String accountId,
        String nickname,
        String avatarUrl,
        boolean vip,
        Map<String, String> extras
    ) {
        public UserProfile {
            extras = extras == null ? Map.of() : Map.copyOf(extras);
        }
    }

    public record LikedTracks(Set<String> ids, boolean whole) {
        public LikedTracks {
            ids = Set.copyOf(ids);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BoundServerProfile(
        String apiVersion,
        String serverType,
        String serverVersion,
        boolean openSubsonic,
        List<ServerExtension> extensions,
        Integer musicFolderCount,
        String username
    ) {
        public BoundServerProfile {
            extensions = List.copyOf(extensions);
        }
    }

    public record ServerExtension(String name, List<Integer> versions) {
        public ServerExtension {
            versions = List.copyOf(versions);
        }
    }

    public record CloudCollection(String id, String title, String description, String coverUrl, int trackCount) {
    }

    public enum ListeningRankRange {
        @JsonProperty("week") WEEK,
        @JsonProperty("all") ALL
    }

    public record ListeningRankCollection(
        ListeningRankRange range, String title, String description, String coverUrl, int trackCount
    ) {
    }

    public record HistoryEntry(String id, String label) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PersonalFmRequest(String mode, String submode, String station) {
    }

    public record PersonalFmCatalog(
        List<FmMode> modes, List<FmScene> scenes, List<FmCategory> categories,
        @JsonInclude(JsonInclude.Include.NON_NULL) RecommendationPreferenceLabel name
    ) {
        public PersonalFmCatalog {
            modes = List.copyOf(modes);
            scenes = List.copyOf(scenes);
            categories = List.copyOf(categories);
        }

        public PersonalFmCatalog(List<FmMode> modes, List<FmScene> scenes, List<FmCategory> categories) {
            this(modes, scenes, categories, null);
        }
    }

    public record FmMode(String id, String label, boolean requiresScene, List<String> keywords) {
        public FmMode {
            keywords = List.copyOf(keywords);
        }

        public FmMode(String id, String label, boolean requiresScene) {
            this(id, label, requiresScene, List.of());
        }
    }

    public record FmScene(String id, String category, String label, List<String> keywords) {
        public FmScene {
            keywords = List.copyOf(keywords);
        }
    }

    public record FmCategory(String id, String label) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DailyDislikeResult(Track replacement, boolean limitReached, boolean removed) {
    }

    public record DailyStyleTag(String id, String name) {
    }

    public record DailyStyleGroup(String id, String name, List<DailyStyleTag> tags) {
        public DailyStyleGroup {
            tags = List.copyOf(tags);
        }
    }

    public record DailyStyleSelection(String groupId, List<String> tagIds) {
        public DailyStyleSelection {
            tagIds = List.copyOf(tagIds);
        }
    }

    public record DailyStyleTracks(List<Track> songs, DailyStyleSelection selection) {
        public DailyStyleTracks {
            songs = List.copyOf(songs);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecommendationPreferenceLabel(String labelKey, String labelFallback) {
    }

    public record RecommendationPreferenceOption(String value, RecommendationPreferenceLabel label) {
    }

    public sealed interface RecommendationPreferenceItem permits RecommendationPreferenceChoice, RecommendationPreferenceRatio {
        @JsonProperty("kind")
        String kind();
    }

    public record RecommendationPreferenceChoice(
        String key, RecommendationPreferenceLabel label, List<RecommendationPreferenceOption> options,
        String value, String defaultValue
    ) implements RecommendationPreferenceItem {
        public RecommendationPreferenceChoice {
            options = List.copyOf(options);
        }

        @Override
        public String kind() {
            return "choice";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecommendationPreferenceRatio(
        String key, RecommendationPreferenceLabel label, double min, double max, double defaultValue,
        Double snapWithin, double value
    ) implements RecommendationPreferenceItem {
        @Override
        public String kind() {
            return "ratio";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecommendationPreferences(
        List<RecommendationPreferenceItem> items, RecommendationPreferenceLabel note, List<String> entries
    ) {
        public RecommendationPreferences {
            items = List.copyOf(items);
            entries = List.copyOf(entries);
        }
    }

    public record RecommendationPreferenceChanges(Map<String, String> choices, Map<String, Double> ratios) {
        public RecommendationPreferenceChanges {
            choices = Map.copyOf(choices);
            ratios = Map.copyOf(ratios);
        }
    }

    public record RecommendationPreferencesSaveResult(boolean confirmed) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TrackReplacement(Track song, String label) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LyricSearchAlias(String title, String artist, String album) {
    }

    /** Provider chorus interval on the original track clock, in milliseconds. */
    public record ChorusRange(long startTime, long endTime) {
    }

    public record PlaybackReport(double playedSeconds, Double totalSeconds, String quality) {
    }

    public record LyricTrack(
        String language,      // e.g. "orig", "zh-CN", "ja", "und"
        String role,          // "main" | "translation" | "romanization"
        String format,        // "lrc" | "yrc" | "qrc" | "krc" | "folia" | "plain"
        String formatVersion, // e.g. "1"
        String timeBase,      // "ms" | "s" | "line"
        String content,       // raw structured or timed content
        String fallbackText,  // safe plain-text fallback
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String appliesTo      // "wordByWord" for a companion of the word-timed main track
    ) {
        public LyricTrack(String language, String role, String format, String formatVersion, String timeBase,
            String content, String fallbackText) {
            this(language, role, format, formatVersion, timeBase, content, fallbackText, null);
        }
    }

    public record LyricDocument(
        ResourceRef trackRef,
        boolean instrumental,
        boolean unverifiedFormat,
        List<LyricTrack> tracks
    ) {
        public LyricDocument {
            tracks = tracks == null ? List.of() : List.copyOf(tracks);
        }
    }
}
