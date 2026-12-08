package cn.sky.music.spi.model;

import cn.sky.music.spi.ResourceRef;
import java.util.List;
import java.util.Map;

/**
 * 强类型统一产品领域模型（不暴露上游未归一化结构；平台扩展 ID 统一收口于 {@code opaqueIds}）。
 */
public final class MusicModels {

    private MusicModels() {
    }

    public record ArtistSummary(ResourceRef ref, String name, String avatarUrl, ResourceRef avatarProxyRef) {
    }

    public record AlbumSummary(ResourceRef ref, String title, String coverUrl, ResourceRef coverProxyRef, Long publishTimeMs) {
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
        Map<String, String> opaqueIds
    ) {
        public Track {
            artists = artists == null ? List.of() : List.copyOf(artists);
            opaqueIds = opaqueIds == null ? Map.of() : Map.copyOf(opaqueIds);
        }
    }

    public enum AvailabilityHint {
        UNKNOWN,
        FREE_FULL,
        TRIAL_ONLY,
        VIP_OR_PAID,
        UNAVAILABLE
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
        String revision
    ) {
    }

    public record PlaylistDetail(PlaylistSummary summary, List<Track> tracks, boolean hasMore, int total) {
        public PlaylistDetail {
            tracks = tracks == null ? List.of() : List.copyOf(tracks);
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

    public record PageResult<T>(List<T> items, int offset, int limit, int total, boolean hasMore) {
        public PageResult {
            items = items == null ? List.of() : List.copyOf(items);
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

    public record LyricTrack(
        String language,      // e.g. "orig", "zh-CN", "ja", "und"
        String role,          // "main" | "translation" | "romanization"
        String format,        // "lrc" | "yrc" | "qrc" | "krc" | "folia" | "plain"
        String formatVersion, // e.g. "1"
        String timeBase,      // "ms" | "s" | "line"
        String content,       // raw structured or timed content
        String fallbackText   // safe plain-text fallback
    ) {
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
