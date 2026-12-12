package cn.sky.music.app;

import cn.sky.music.app.dto.MusicApiDtos;
import cn.sky.music.core.GenerationLabels;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.UserLibraryData;
import cn.sky.music.core.model.UserLibraryManifest;
import cn.sky.music.core.model.UserLibraryNotes;
import cn.sky.music.core.model.UserLibraryPlaylist;
import cn.sky.music.core.model.UserLibraryScratchpad;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.SafeNetworkGuard;
import cn.sky.music.spi.CoverMediaVariants;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.CatalogCapability;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MusicModels.Track;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 个人资料库云端分片存储服务（Manifest / Playlist / Scratchpad / SongNotes 0..3）。
 * <p>
 * 强制约束：
 * <ul>
 *   <li>全部读写均按 {@code ownerKey} 二次核验归属，防御 96-bit {@code ownerHash} 碰撞；</li>
 *   <li>{@code GET/PUT} 受 {@code librarySync} 开关与受众策略（含双边 PAT 交集）约束；</li>
 *   <li>{@code DELETE} 始终对本人放行（即使资格被撤回或功能关闭，仍允许自助清空云端数据）；</li>
 *   <li>写入严格校验 {@code expectedRevision} 乐观锁，并将底层 {@code OptimisticLockingFailureException} /
 *       {@code DuplicateKeyException} 映射为 {@code 409 CONFLICT}（绝不返回 503）；</li>
 *   <li>单次请求体硬上限 {@value #MAX_BODY_BYTES} 字节（200 KiB），先于 JSON 解析拦截。</li>
 * </ul>
 */
@Service
public class UserLibraryService {

    public static final int MAX_BODY_BYTES = 204_800; // 200 KiB (below Spring WebFlux 256 KiB cap)
    public static final int MAX_TAGS = 200;
    public static final int MAX_SCRATCHPAD_ENTRIES = 500;
    public static final int MAX_NOTES_PER_SHARD = 250;
    public static final int MAX_TAGS_PER_SONG = 32;
    public static final int MAX_COMMENTS_PER_SONG = 50;
    public static final int MAX_COMMENT_LENGTH = 2000;
    public static final int MAX_COVER_URL_LENGTH = 512;
    public static final int NOTE_SHARD_COUNT = 4;

    private static final int MAX_ARTISTS_PER_TRACK = 16;
    private static final int MAX_OPAQUE_IDS = 8;
    private static final int MAX_OPAQUE_KEY_LEN = 32;
    private static final int MAX_OPAQUE_VAL_LEN = 128;
    private static final int MAX_MANIFEST_SYNC_RETRIES = 3;

    private static final String FORBIDDEN_MSG = "当前账号未开通资料库存储";
    private static final String OWNERSHIP_MISMATCH_MSG = "Library resource ownership mismatch";
    private static final String CONFLICT_MSG = "Revision conflict";

    private static final Pattern PLAYLIST_ID_PATTERN = Pattern.compile("^(favorites|[a-zA-Z0-9_-]{1,48})$");
    private static final Pattern SAFE_SERVER_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern HEX_IP_HOST_PATTERN = Pattern.compile("^0[xX][0-9a-fA-F.]+$");
    private static final Pattern CONTROL_AND_BIDI = Pattern.compile("[\\p{Cc}\\u202A-\\u202E\\u2066-\\u2069]");
    private static final Pattern MULTILINE_CONTROL_AND_BIDI =
        Pattern.compile("[\\p{Cc}\\u202A-\\u202E\\u2066-\\u2069&&[^\\n]]");

    private static final Set<String> FORBIDDEN_OBJECT_KEYS = Set.of("__proto__", "constructor", "prototype");
    private static final List<String> FORBIDDEN_COVER_QUERY_TOKENS = List.of(
        "ticket", "token", "apikey", "api_key", "password", "secret", "cookie");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ReactiveExtensionClient client;
    private final ProviderRegistry registry;
    private final MusicAccessService access;
    private final MusicSettings settings;
    private final MusicProvider.MusicClock clock;
    private final ConcurrentHashMap<String, CompletableFuture<Void>> ownerLocks = new ConcurrentHashMap<>();

    public UserLibraryService(
        ReactiveExtensionClient client,
        ProviderRegistry registry,
        MusicAccessService access,
        MusicSettings settings,
        MusicProvider.MusicClock clock
    ) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
        this.access = access;
        this.settings = settings == null ? new MusicSettings(null) : settings;
        this.clock = clock == null ? java.time.Instant::now : clock;
    }

    /** 确定性 32 位无符号 FNV-1a 歌曲笔记分片（UTF-8 字节，{@code & 3}）。 */
    public static int noteShardForKey(String key) {
        int h = 0x811c9dc5;
        for (byte b : key.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x01000193;
        }
        return h & 3;
    }

    /** 判定异常及其因果链是否属于乐观锁/唯一键并发冲突。 */
    public static boolean isConcurrencyConflict(Throwable err) {
        Throwable cur = err;
        for (int depth = 0; cur != null && depth < 6; depth++) {
            if (cur instanceof OptimisticLockingFailureException || cur instanceof DuplicateKeyException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /** 先按字节上限流式读取原始请求体，再解析为 JSON 对象，防止 OOM 及触发 WebFlux 默认 256 KiB 异常。 */
    public static Mono<JsonNode> readBoundedJsonObject(ServerRequest req, int maxBytes) {
        long declaredLen = req.headers().contentLength().orElse(-1L);
        if (declaredLen > maxBytes) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "请求体超过 " + (maxBytes / 1024) + " KiB 上限"));
        }
        return req.bodyToFlux(DataBuffer.class)
            .collect(() -> new BoundedByteAccumulator(maxBytes), BoundedByteAccumulator::appendAndRelease)
            .doOnDiscard(DataBuffer.class, DataBufferUtils::release)
            .map(acc -> {
                byte[] bytes = acc.toByteArray();
                if (bytes.length == 0) {
                    return MAPPER.createObjectNode();
                }
                final JsonNode root;
                try {
                    root = MAPPER.readTree(bytes);
                } catch (Exception e) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid JSON body", e);
                }
                if (root == null || !root.isObject()) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "JSON body must be an object");
                }
                return root;
            });
    }

    public static boolean isAllowed(MusicSettings.LibrarySync cfg, RequestGuard.ResolvedCaller caller) {
        if (cfg == null || !cfg.enabled() || caller == null || !caller.authenticated()) {
            return false;
        }
        return AudiencePolicy.matches(
            cfg.toAudienceRule(),
            AudiencePolicy.RuleAction.LIBRARY_WRITE,
            caller.roles(),
            RequestGuard.DEFAULT_ROLE_CONTAINS);
    }

    // ---------- 1) Status ----------

    public Mono<MusicApiDtos.LibraryStatusResponse> getStatus(RequestGuard.ResolvedCaller caller) {
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        return settings.librarySync().flatMap(cfg -> {
            boolean allowed = isAllowed(cfg, caller);
            return fetchOwnedManifest(ownerKey, ownerHash)
                .map(ext -> {
                    var s = ext.getSpec();
                    int playlistCount = s.getPlaylists() == null ? 0 : s.getPlaylists().size();
                    return new MusicApiDtos.LibraryStatusResponse(
                        cfg.enabled(),
                        allowed,
                        cfg.audience(),
                        cfg.maxPlaylistsPerUser(),
                        cfg.maxTracksPerPlaylist(),
                        cfg.maxBytes(),
                        Math.max(0L, s.getUsedBytes()),
                        playlistCount,
                        s.getRevision(),
                        s.isCleared(),
                        s.getScratchpadRevision(),
                        normalizeNotesRevisions(s.getNotesRevisions()));
                })
                .defaultIfEmpty(new MusicApiDtos.LibraryStatusResponse(
                    cfg.enabled(),
                    allowed,
                    cfg.audience(),
                    cfg.maxPlaylistsPerUser(),
                    cfg.maxTracksPerPlaylist(),
                    cfg.maxBytes(),
                    0L,
                    0,
                    0L,
                    false,
                    0L,
                    UserLibraryData.emptyNotesRevisions()));
        });
    }

    // ---------- 2) Console read-only status ----------

    public Mono<MusicApiDtos.LibrarySyncConsoleStatusResponse> getConsoleStatus() {
        return settings.librarySync().flatMap(cfg ->
            client.listAll(UserLibraryManifest.class, ListOptions.builder().build(), Sort.unsorted())
                .filter(m -> m.getMetadata() != null
                    && m.getMetadata().getDeletionTimestamp() == null
                    && GenerationLabels.isOwnedV1(m.getMetadata().getLabels())
                    && m.getSpec() != null && !m.getSpec().isCleared())
                .collectList()
                .map(list -> {
                    long totalBytes = 0L;
                    for (UserLibraryManifest m : list) {
                        totalBytes += Math.max(0L, m.getSpec().getUsedBytes());
                    }
                    return new MusicApiDtos.LibrarySyncConsoleStatusResponse(
                        cfg.enabled(),
                        cfg.audience(),
                        cfg.maxPlaylistsPerUser(),
                        cfg.maxTracksPerPlaylist(),
                        cfg.maxLibraryKiBPerUser(),
                        list.size(),
                        totalBytes);
                }));
    }

    // ---------- 3) Manifest ----------

    public Mono<MusicApiDtos.LibraryManifestView> getManifest(RequestGuard.ResolvedCaller caller) {
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        return requireAllowed(caller)
            .then(fetchOwnedManifest(ownerKey, ownerHash))
            .map(ext -> toManifestView(ext.getSpec()))
            .defaultIfEmpty(new MusicApiDtos.LibraryManifestView(
                0L,
                null,
                List.of(),
                List.of(),
                0L,
                UserLibraryData.emptyNotesRevisions(),
                0L));
    }

    public Mono<MusicApiDtos.LibraryManifestView> putManifest(RequestGuard.ResolvedCaller caller, JsonNode body) {
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        long expectedRevision = requireExpectedRevision(body);
        return serializeForOwner(ownerKey, () -> requireAllowed(caller).flatMap(cfg -> {
            boolean resume = body.has("resumeAfterClear")
                && readStrictBoolean(body.get("resumeAfterClear"), "resumeAfterClear");
            if (resume && (!body.path("playlists").isArray() || !body.path("playlists").isEmpty()
                || !body.path("tags").isArray() || !body.path("tags").isEmpty())) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                    "resumeAfterClear requires empty playlists and tags arrays"));
            }
            List<UserLibraryManifest.PlaylistHeader> incomingPlaylists = parseManifestPlaylists(body, cfg.maxPlaylistsPerUser());
            List<UserLibraryManifest.TagDef> incomingTags = parseManifestTags(body);
            return Mono.zip(
                fetchOwnedManifest(ownerKey, ownerHash).map(Optional::of).defaultIfEmpty(Optional.empty()),
                scanOwnedShards(ownerKey, ownerHash)
            ).flatMap(tuple -> {
                Optional<UserLibraryManifest> existingOpt = tuple.getT1();
                OwnedShardStats shardStats = tuple.getT2();

                UserLibraryManifest target = existingOpt
                    .orElseGet(() -> UserLibraryManifest.create(ownerKey, ownerHash));
                UserLibraryManifest.Spec spec = target.getSpec();
                long currentRev = spec.getRevision();
                if (expectedRevision != currentRev || resume != spec.isCleared()
                    || (resume && !shardStats.shardBytes.isEmpty())) {
                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG));
                }

                // 分片写入返回的最新修订不代表客户端已读过全部歌单。只有单独 DELETE 才移除歌单头。
                Set<String> allPlaylistIds = new LinkedHashSet<>();
                for (var header : incomingPlaylists) {
                    allPlaylistIds.add(header.getId());
                }
                if (spec.getPlaylists() != null) {
                    for (var header : spec.getPlaylists()) {
                        if (header != null && header.getId() != null && allPlaylistIds.add(header.getId())) {
                            incomingPlaylists.add(header);
                        }
                    }
                }

                // 结合真实已存储歌单分片，防止通过清空清单绕过歌单数量上限或篡改 revision/trackCount
                allPlaylistIds.addAll(shardStats.playlists.keySet());
                for (UserLibraryManifest.PlaylistHeader h : incomingPlaylists) {
                    UserLibraryPlaylist.Spec stored = shardStats.playlists.get(h.getId());
                    if (stored != null) {
                        h.setRevision(stored.getRevision());
                        h.setTrackCount(stored.getEntries() == null ? 0 : stored.getEntries().size());
                    } else {
                        h.setRevision(0L);
                        h.setTrackCount(0);
                    }
                }
                if (allPlaylistIds.size() > cfg.maxPlaylistsPerUser()) {
                    return Mono.error(new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                        "歌单数量超过上限（最多 " + cfg.maxPlaylistsPerUser() + " 个）"));
                }

                spec.setOwnerKey(ownerKey);
                spec.setSchemaVersion(1);
                spec.setCleared(false);
                spec.setRevision(currentRev + 1);
                spec.setUpdatedAt(clock.now().toEpochMilli());
                spec.setPlaylists(incomingPlaylists);
                spec.setTags(incomingTags);
                spec.setScratchpadRevision(shardStats.scratchpadRevision);
                spec.setNotesRevisions(shardStats.notesRevisions);
                spec.setShardBytes(shardStats.shardBytes);
                long usedBytes = computeAndApplyUsedBytes(spec);
                if (usedBytes > cfg.maxBytes()) {
                    return Mono.error(new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                        "个人资料库容量超过上限（最多 " + cfg.maxLibraryKiBPerUser() + " KiB）"));
                }

                Mono<UserLibraryManifest> persist = existingOpt.isPresent()
                    ? client.update(target)
                    : client.create(target);
                return persist
                    .onErrorMap(UserLibraryService::isConcurrencyConflict,
                        e -> new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG))
                    .map(saved -> toManifestView(saved.getSpec()));
            });
        }));
    }

    /** 始终允许已认证本人自助清空全量资料库（即使 {@code allowed == false}）；任一分片删除失败立即中止并保留 Manifest 供重试。 */
    public Mono<MusicApiDtos.LibraryDeleteResponse> deleteAll(RequestGuard.ResolvedCaller caller) {
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        return serializeForOwner(ownerKey, () -> {
            Mono<Void> deletePlaylists = client.listAll(UserLibraryPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
                .filter(ext -> isActiveOwnedV1(ext.getMetadata(), ext.getSpec() == null ? null : ext.getSpec().getOwnerKey(), ownerKey))
                .concatMap(ext -> client.delete(ext).then())
                .then();

            Mono<Void> deleteNotes = client.listAll(UserLibraryNotes.class, ListOptions.builder().build(), Sort.unsorted())
                .filter(ext -> isActiveOwnedV1(ext.getMetadata(), ext.getSpec() == null ? null : ext.getSpec().getOwnerKey(), ownerKey))
                .concatMap(ext -> client.delete(ext).then())
                .then();

            Mono<Void> deleteScratchpad = fetchOwnedScratchpad(ownerKey, ownerHash)
                .flatMap(ext -> client.delete(ext).then())
                .then();

            // 先核验归属并固定 CAS 版本。分片全部删除后才用全新的空 Spec 替换个人内容。
            return fetchOwnedManifest(ownerKey, ownerHash).map(Optional::of).defaultIfEmpty(Optional.empty())
                .flatMap(existing -> deletePlaylists.then(deleteNotes).then(deleteScratchpad)
                    .then(Mono.defer(() -> markCleared(ownerKey, ownerHash, existing))))
                .onErrorMap(UserLibraryService::isConcurrencyConflict,
                    e -> new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG))
                .map(revision -> new MusicApiDtos.LibraryDeleteResponse(true, revision));
        });
    }

    private Mono<Long> markCleared(String ownerKey, String ownerHash, Optional<UserLibraryManifest> existing) {
        var marker = UserLibraryManifest.create(ownerKey, ownerHash);
        if (existing.isPresent()) {
            var previous = existing.get();
            if (previous.getSpec().isCleared()) {
                return Mono.just(previous.getSpec().getRevision());
            }
            marker.setMetadata(previous.getMetadata());
        }
        marker.getSpec().setRevision(existing.map(m -> m.getSpec().getRevision()).orElse(0L) + 1);
        marker.getSpec().setCleared(true);
        return (existing.isPresent() ? client.update(marker) : client.create(marker))
            .map(saved -> saved.getSpec().getRevision());
    }

    // ---------- 4) Playlists ----------

    public Mono<MusicApiDtos.LibraryPlaylistView> getPlaylist(RequestGuard.ResolvedCaller caller, String playlistId) {
        validatePlaylistId(playlistId);
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        return requireAllowed(caller)
            .then(fetchOwnedPlaylist(ownerKey, ownerHash, playlistId))
            .flatMap(ext -> toPlaylistView(ext.getSpec(), null, caller, true))
            .switchIfEmpty(Mono.fromSupplier(() -> new MusicApiDtos.LibraryPlaylistView(
                playlistId,
                0L,
                "",
                "favorites".equals(playlistId),
                1024,
                0L,
                null,
                List.of(),
                null)));
    }

    public Mono<MusicApiDtos.LibraryPlaylistView> putPlaylist(
        RequestGuard.ResolvedCaller caller,
        String playlistId,
        JsonNode body
    ) {
        validatePlaylistId(playlistId);
        long expectedRevision = requireExpectedRevision(body);
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        boolean isFavoritesId = "favorites".equals(playlistId);

        return serializeForOwner(ownerKey, () -> requireAllowed(caller).flatMap(cfg -> {
            String name = clampClean(body.path("name").asText(""), 128);
            boolean bodyFavorite = body.has("isFavorite") && !body.get("isFavorite").isNull()
                && readStrictBoolean(body.get("isFavorite"), "isFavorite");
            if (!isFavoritesId && bodyFavorite) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                    "Only playlist id 'favorites' may set isFavorite=true"));
            }
            boolean favorite = isFavoritesId;
            double rank = readFiniteDouble(body.get("rank"), 1024.0, "rank");
            long nowMs = clock.now().toEpochMilli();
            long updatedAt = readNonNegativeLong(body.get("updatedAt"), nowMs, "updatedAt");
            Long optionalCreatedAt = (body.has("createdAt") && !body.get("createdAt").isNull())
                ? readNonNegativeLong(body.get("createdAt"), updatedAt, "createdAt")
                : null;
            boolean hasBodyCover = body.has("coverUrl");
            String bodyCoverUrl = hasBodyCover ? sanitizeCoverUrl(body.path("coverUrl").asText(null)) : null;
            UserLibraryData.PlaylistOrigin origin = sanitizePlaylistOrigin(body.get("origin"));
            List<UserLibraryPlaylist.Entry> entries = parsePlaylistEntries(body.get("entries"), cfg.maxTracksPerPlaylist());

            return Mono.zip(
                fetchOwnedPlaylist(ownerKey, ownerHash, playlistId).map(Optional::of).defaultIfEmpty(Optional.empty()),
                fetchWritableManifest(ownerKey, ownerHash).map(Optional::of).defaultIfEmpty(Optional.empty()),
                listOwnedPlaylistIds(ownerKey)
            ).flatMap(tuple -> {
                Optional<UserLibraryPlaylist> existingOpt = tuple.getT1();
                Optional<UserLibraryManifest> manifestOpt = tuple.getT2();
                Set<String> storedPlaylistIds = tuple.getT3();

                long currentRev = existingOpt.map(e -> e.getSpec().getRevision()).orElse(0L);
                if (expectedRevision != currentRev) {
                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG));
                }

                // 仅当新增歌单时拦截超出 maxPlaylistsPerUser（防止调低上限后锁死已有歌单编辑）
                Set<String> knownIds = new LinkedHashSet<>(storedPlaylistIds);
                manifestOpt.ifPresent(m -> {
                    if (m.getSpec().getPlaylists() != null) {
                        for (UserLibraryManifest.PlaylistHeader h : m.getSpec().getPlaylists()) {
                            if (h != null && h.getId() != null) knownIds.add(h.getId());
                        }
                    }
                });
                if (!knownIds.contains(playlistId) && knownIds.size() + 1 > cfg.maxPlaylistsPerUser()) {
                    return Mono.error(new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                        "歌单数量超过上限（最多 " + cfg.maxPlaylistsPerUser() + " 个）"));
                }

                UserLibraryPlaylist target = existingOpt
                    .orElseGet(() -> UserLibraryPlaylist.create(ownerKey, ownerHash, playlistId));
                UserLibraryPlaylist.Spec spec = target.getSpec();
                spec.setOwnerKey(ownerKey);
                spec.setId(playlistId);
                spec.setRevision(currentRev + 1);
                spec.setName(name);
                spec.setFavorite(favorite);
                spec.setRank(rank);
                spec.setUpdatedAt(updatedAt);
                spec.setOrigin(origin);
                spec.setEntries(entries);

                long shardSize = measureJsonBytes(spec);
                String shardKey = "pl:" + playlistId;
                String fallbackCover = entries.isEmpty() ? null : entries.get(0).getTrack().getCoverUrl();
                Consumer<UserLibraryManifest.Spec> applyHeader = mSpec -> {
                    if (upsertPlaylistHeader(mSpec, playlistId, name, favorite, rank,
                        entries.size(), spec.getRevision(), optionalCreatedAt, updatedAt,
                        hasBodyCover, bodyCoverUrl, fallbackCover, origin)) {
                        mSpec.getShardBytes().put(shardKey, shardSize);
                    }
                };

                long projectedBytes = estimateTotalBytesAfterManifestMutation(
                    ownerKey, manifestOpt.map(UserLibraryManifest::getSpec).orElse(null), applyHeader);
                if (projectedBytes > cfg.maxBytes()) {
                    return Mono.error(new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                        "个人资料库容量超过上限（最多 " + cfg.maxLibraryKiBPerUser() + " KiB）"));
                }

                Mono<UserLibraryPlaylist> persist = existingOpt.isPresent()
                    ? client.update(target)
                    : client.create(target);
                return persist
                    .onErrorMap(UserLibraryService::isConcurrencyConflict,
                        e -> new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG))
                    .flatMap(saved -> syncManifestWithRetry(ownerKey, ownerHash, saved, applyHeader)
                        .flatMap(manifestRev -> toPlaylistView(saved.getSpec(), manifestRev, caller, false)));
            });
        }));
    }

    /** 始终允许已认证本人自助删除单个歌单分片。 */
    public Mono<MusicApiDtos.LibraryDeleteResponse> deletePlaylist(
        RequestGuard.ResolvedCaller caller,
        String playlistId
    ) {
        validatePlaylistId(playlistId);
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        return serializeForOwner(ownerKey, () -> fetchOwnedPlaylist(ownerKey, ownerHash, playlistId)
            .flatMap(ext -> client.delete(ext).thenReturn(true))
            .defaultIfEmpty(false)
            .flatMap(deletedShard -> syncManifestIfChangedWithRetry(ownerKey, ownerHash, mSpec -> {
                boolean removedHeader = mSpec.getPlaylists() != null
                    && mSpec.getPlaylists().removeIf(h -> h != null && playlistId.equals(h.getId()));
                boolean removedBytes = mSpec.getShardBytes().remove("pl:" + playlistId) != null;
                return deletedShard || removedHeader || removedBytes;
            }))
            .map(manifestRev -> new MusicApiDtos.LibraryDeleteResponse(true, manifestRev)));
    }

    // ---------- 5) Scratchpad ----------

    public Mono<MusicApiDtos.LibraryScratchpadView> getScratchpad(RequestGuard.ResolvedCaller caller) {
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        return requireAllowed(caller)
            .then(fetchOwnedScratchpad(ownerKey, ownerHash))
            .flatMap(ext -> toScratchpadView(ext.getSpec(), null, caller, true))
            .switchIfEmpty(Mono.fromSupplier(() -> new MusicApiDtos.LibraryScratchpadView(0L, 0L, List.of(), null)));
    }

    public Mono<MusicApiDtos.LibraryScratchpadView> putScratchpad(
        RequestGuard.ResolvedCaller caller,
        JsonNode body
    ) {
        long expectedRevision = requireExpectedRevision(body);
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        return serializeForOwner(ownerKey, () -> requireAllowed(caller).flatMap(cfg -> {
            long updatedAt = readNonNegativeLong(body.get("updatedAt"), clock.now().toEpochMilli(), "updatedAt");
            List<UserLibraryScratchpad.Entry> entries = parseScratchpadEntries(body.get("entries"));

            return Mono.zip(
                fetchOwnedScratchpad(ownerKey, ownerHash).map(Optional::of).defaultIfEmpty(Optional.empty()),
                fetchWritableManifest(ownerKey, ownerHash).map(Optional::of).defaultIfEmpty(Optional.empty())
            ).flatMap(tuple -> {
                Optional<UserLibraryScratchpad> existingOpt = tuple.getT1();
                Optional<UserLibraryManifest> manifestOpt = tuple.getT2();

                long currentRev = existingOpt.map(e -> e.getSpec().getRevision()).orElse(0L);
                if (expectedRevision != currentRev) {
                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG));
                }

                UserLibraryScratchpad target = existingOpt
                    .orElseGet(() -> UserLibraryScratchpad.create(ownerKey, ownerHash));
                UserLibraryScratchpad.Spec spec = target.getSpec();
                spec.setOwnerKey(ownerKey);
                spec.setRevision(currentRev + 1);
                spec.setUpdatedAt(updatedAt);
                spec.setEntries(entries);

                long shardSize = measureJsonBytes(spec);
                Consumer<UserLibraryManifest.Spec> applySync = mSpec -> {
                    if (spec.getRevision() < mSpec.getScratchpadRevision()) {
                        return;
                    }
                    mSpec.setScratchpadRevision(spec.getRevision());
                    mSpec.getShardBytes().put("scratchpad", shardSize);
                };
                long projected = estimateTotalBytesAfterManifestMutation(
                    ownerKey, manifestOpt.map(UserLibraryManifest::getSpec).orElse(null), applySync);
                if (projected > cfg.maxBytes()) {
                    return Mono.error(new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                        "个人资料库容量超过上限（最多 " + cfg.maxLibraryKiBPerUser() + " KiB）"));
                }

                Mono<UserLibraryScratchpad> persist = existingOpt.isPresent()
                    ? client.update(target)
                    : client.create(target);
                return persist
                    .onErrorMap(UserLibraryService::isConcurrencyConflict,
                        e -> new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG))
                    .flatMap(saved -> syncManifestWithRetry(ownerKey, ownerHash, saved, applySync)
                        .flatMap(manifestRev -> toScratchpadView(saved.getSpec(), manifestRev, caller, false)));
            });
        }));
    }

    /** 始终允许已认证本人自助清空暂存列表。 */
    public Mono<MusicApiDtos.LibraryDeleteResponse> deleteScratchpad(RequestGuard.ResolvedCaller caller) {
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        return serializeForOwner(ownerKey, () -> fetchOwnedScratchpad(ownerKey, ownerHash)
            .flatMap(ext -> client.delete(ext).thenReturn(true))
            .defaultIfEmpty(false)
            .flatMap(deletedShard -> syncManifestIfChangedWithRetry(ownerKey, ownerHash, mSpec -> {
                boolean hadRev = mSpec.getScratchpadRevision() != 0L;
                mSpec.setScratchpadRevision(0L);
                boolean hadBytes = mSpec.getShardBytes().remove("scratchpad") != null;
                return deletedShard || hadRev || hadBytes;
            }))
            .map(manifestRev -> new MusicApiDtos.LibraryDeleteResponse(true, manifestRev)));
    }

    // ---------- 6) Song Notes Shards (0..3) ----------

    public Mono<MusicApiDtos.LibraryNotesView> getNotes(RequestGuard.ResolvedCaller caller, String rawShard) {
        int shard = parseShard(rawShard);
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        return requireAllowed(caller)
            .then(fetchOwnedNotes(ownerKey, ownerHash, shard))
            .flatMap(ext -> toNotesView(ext.getSpec(), null, caller, true))
            .switchIfEmpty(Mono.fromSupplier(() -> new MusicApiDtos.LibraryNotesView(shard, 0L, 0L, List.of(), null)));
    }

    public Mono<MusicApiDtos.LibraryNotesView> putNotes(
        RequestGuard.ResolvedCaller caller,
        String rawShard,
        JsonNode body
    ) {
        int shard = parseShard(rawShard);
        long expectedRevision = requireExpectedRevision(body);
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        return serializeForOwner(ownerKey, () -> requireAllowed(caller).flatMap(cfg -> {
            long updatedAt = readNonNegativeLong(body.get("updatedAt"), clock.now().toEpochMilli(), "updatedAt");
            List<UserLibraryNotes.SongNote> songs = parseSongNotes(body.get("songs"), shard);

            return Mono.zip(
                fetchOwnedNotes(ownerKey, ownerHash, shard).map(Optional::of).defaultIfEmpty(Optional.empty()),
                fetchWritableManifest(ownerKey, ownerHash).map(Optional::of).defaultIfEmpty(Optional.empty())
            ).flatMap(tuple -> {
                Optional<UserLibraryNotes> existingOpt = tuple.getT1();
                Optional<UserLibraryManifest> manifestOpt = tuple.getT2();

                long currentRev = existingOpt.map(e -> e.getSpec().getRevision()).orElse(0L);
                if (expectedRevision != currentRev) {
                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG));
                }

                UserLibraryNotes target = existingOpt
                    .orElseGet(() -> UserLibraryNotes.create(ownerKey, ownerHash, shard));
                UserLibraryNotes.Spec spec = target.getSpec();
                spec.setOwnerKey(ownerKey);
                spec.setShard(shard);
                spec.setRevision(currentRev + 1);
                spec.setUpdatedAt(updatedAt);
                spec.setSongs(songs);

                long shardSize = measureJsonBytes(spec);
                String shardStr = String.valueOf(shard);
                Consumer<UserLibraryManifest.Spec> applySync = mSpec -> {
                    Map<String, Long> revs = normalizeNotesRevisions(mSpec.getNotesRevisions());
                    if (spec.getRevision() < revs.getOrDefault(shardStr, 0L)) {
                        return;
                    }
                    revs.put(shardStr, spec.getRevision());
                    mSpec.setNotesRevisions(revs);
                    mSpec.getShardBytes().put("notes:" + shardStr, shardSize);
                };
                long projected = estimateTotalBytesAfterManifestMutation(
                    ownerKey, manifestOpt.map(UserLibraryManifest::getSpec).orElse(null), applySync);
                if (projected > cfg.maxBytes()) {
                    return Mono.error(new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                        "个人资料库容量超过上限（最多 " + cfg.maxLibraryKiBPerUser() + " KiB）"));
                }

                Mono<UserLibraryNotes> persist = existingOpt.isPresent()
                    ? client.update(target)
                    : client.create(target);
                return persist
                    .onErrorMap(UserLibraryService::isConcurrencyConflict,
                        e -> new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG))
                    .flatMap(saved -> syncManifestWithRetry(ownerKey, ownerHash, saved, applySync)
                        .flatMap(manifestRev -> toNotesView(saved.getSpec(), manifestRev, caller, false)));
            });
        }));
    }

    /** 始终允许已认证本人自助删除单个笔记分片。 */
    public Mono<MusicApiDtos.LibraryDeleteResponse> deleteNotes(
        RequestGuard.ResolvedCaller caller,
        String rawShard
    ) {
        int shard = parseShard(rawShard);
        String ownerKey = caller.ownerKey();
        String ownerHash = UserLibraryData.ownerHash(ownerKey);
        String shardStr = String.valueOf(shard);
        return serializeForOwner(ownerKey, () -> fetchOwnedNotes(ownerKey, ownerHash, shard)
            .flatMap(ext -> client.delete(ext).thenReturn(true))
            .defaultIfEmpty(false)
            .flatMap(deletedShard -> syncManifestIfChangedWithRetry(ownerKey, ownerHash, mSpec -> {
                Map<String, Long> revs = normalizeNotesRevisions(mSpec.getNotesRevisions());
                boolean hadRev = revs.getOrDefault(shardStr, 0L) != 0L;
                revs.put(shardStr, 0L);
                mSpec.setNotesRevisions(revs);
                boolean hadBytes = mSpec.getShardBytes().remove("notes:" + shardStr) != null;
                return deletedShard || hadRev || hadBytes;
            }))
            .map(manifestRev -> new MusicApiDtos.LibraryDeleteResponse(true, manifestRev)));
    }

    // ---------- Internal Storage & CAS Helpers ----------

    /** 按 {@code ownerKey} 非阻塞严格串行化全部资料库读写突变，保证多端并发写入时配额核算与 Manifest 一致性。 */
    private <T> Mono<T> serializeForOwner(String ownerKey, Supplier<Mono<T>> action) {
        return Mono.defer(() -> {
            CompletableFuture<Void> mine = new CompletableFuture<>();
            CompletableFuture<Void> prev = ownerLocks.put(ownerKey, mine);
            Mono<Void> waitPrev = prev == null
                ? Mono.empty()
                : Mono.<Void>create(sink -> prev.whenComplete((v, e) -> sink.success()));
            return waitPrev
                .then(Mono.defer(action))
                .doFinally(sig -> {
                    if (prev == null || prev.isDone()) {
                        mine.complete(null);
                        ownerLocks.remove(ownerKey, mine);
                    } else {
                        prev.whenComplete((v, e) -> {
                            mine.complete(null);
                            ownerLocks.remove(ownerKey, mine);
                        });
                    }
                });
        });
    }

    private Mono<MusicSettings.LibrarySync> requireAllowed(RequestGuard.ResolvedCaller caller) {
        return settings.librarySync().flatMap(cfg -> isAllowed(cfg, caller)
            ? Mono.just(cfg)
            : Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, FORBIDDEN_MSG)));
    }

    private Mono<UserLibraryManifest> fetchOwnedManifest(String ownerKey, String ownerHash) {
        return client.fetch(UserLibraryManifest.class, UserLibraryManifest.extensionName(ownerHash))
            .filter(ext -> ext.getMetadata() == null || ext.getMetadata().getDeletionTimestamp() == null)
            .flatMap(ext -> verifyOwnership(ext, ext.getSpec() == null ? null : ext.getSpec().getOwnerKey(), ownerKey));
    }

    private Mono<UserLibraryManifest> fetchWritableManifest(String ownerKey, String ownerHash) {
        return fetchOwnedManifest(ownerKey, ownerHash).flatMap(manifest -> manifest.getSpec().isCleared()
            ? Mono.error(new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG))
            : Mono.just(manifest));
    }

    private Mono<UserLibraryPlaylist> fetchOwnedPlaylist(String ownerKey, String ownerHash, String playlistId) {
        return client.fetch(UserLibraryPlaylist.class, UserLibraryPlaylist.extensionName(ownerHash, playlistId))
            .filter(ext -> ext.getMetadata() == null || ext.getMetadata().getDeletionTimestamp() == null)
            .flatMap(ext -> verifyOwnership(ext, ext.getSpec() == null ? null : ext.getSpec().getOwnerKey(), ownerKey))
            .flatMap(ext -> {
                if (!playlistId.equals(ext.getSpec().getId())) {
                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "Playlist id mismatch"));
                }
                return Mono.just(ext);
            });
    }

    private Mono<UserLibraryScratchpad> fetchOwnedScratchpad(String ownerKey, String ownerHash) {
        return client.fetch(UserLibraryScratchpad.class, UserLibraryScratchpad.extensionName(ownerHash))
            .filter(ext -> ext.getMetadata() == null || ext.getMetadata().getDeletionTimestamp() == null)
            .flatMap(ext -> verifyOwnership(ext, ext.getSpec() == null ? null : ext.getSpec().getOwnerKey(), ownerKey));
    }

    private Mono<UserLibraryNotes> fetchOwnedNotes(String ownerKey, String ownerHash, int shard) {
        return client.fetch(UserLibraryNotes.class, UserLibraryNotes.extensionName(ownerHash, shard))
            .filter(ext -> ext.getMetadata() == null || ext.getMetadata().getDeletionTimestamp() == null)
            .flatMap(ext -> verifyOwnership(ext, ext.getSpec() == null ? null : ext.getSpec().getOwnerKey(), ownerKey));
    }

    private static <T> Mono<T> verifyOwnership(T ext, String storedOwnerKey, String callerOwnerKey) {
        if (storedOwnerKey == null || !storedOwnerKey.equals(callerOwnerKey)) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, OWNERSHIP_MISMATCH_MSG));
        }
        return Mono.just(ext);
    }

    private static boolean isActiveOwnedV1(
        run.halo.app.extension.MetadataOperator md,
        String storedOwnerKey,
        String callerOwnerKey
    ) {
        return md != null
            && md.getDeletionTimestamp() == null
            && GenerationLabels.isOwnedV1(md.getLabels())
            && callerOwnerKey.equals(storedOwnerKey);
    }

    private Mono<Set<String>> listOwnedPlaylistIds(String ownerKey) {
        return client.listAll(UserLibraryPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(ext -> isActiveOwnedV1(ext.getMetadata(), ext.getSpec() == null ? null : ext.getSpec().getOwnerKey(), ownerKey))
            .mapNotNull(ext -> ext.getSpec().getId())
            .collect(LinkedHashSet::new, Set::add);
    }

    private record OwnedShardStats(
        Map<String, UserLibraryPlaylist.Spec> playlists,
        long scratchpadRevision,
        Map<String, Long> notesRevisions,
        Map<String, Long> shardBytes
    ) {
    }

    private Mono<OwnedShardStats> scanOwnedShards(String ownerKey, String ownerHash) {
        Mono<List<UserLibraryPlaylist>> playlistsMono = client
            .listAll(UserLibraryPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(ext -> isActiveOwnedV1(ext.getMetadata(), ext.getSpec() == null ? null : ext.getSpec().getOwnerKey(), ownerKey))
            .collectList();
        Mono<Optional<UserLibraryScratchpad>> padMono = fetchOwnedScratchpad(ownerKey, ownerHash)
            .map(Optional::of)
            .defaultIfEmpty(Optional.empty());
        Mono<List<UserLibraryNotes>> notesMono = Flux.range(0, NOTE_SHARD_COUNT)
            .concatMap(shard -> fetchOwnedNotes(ownerKey, ownerHash, shard))
            .collectList();

        return Mono.zip(playlistsMono, padMono, notesMono).map(t -> {
            Map<String, UserLibraryPlaylist.Spec> plMap = new LinkedHashMap<>();
            Map<String, Long> shardBytes = new LinkedHashMap<>();
            for (UserLibraryPlaylist pl : t.getT1()) {
                UserLibraryPlaylist.Spec s = pl.getSpec();
                if (s != null && s.getId() != null) {
                    plMap.put(s.getId(), s);
                    shardBytes.put("pl:" + s.getId(), measureJsonBytes(s));
                }
            }
            long padRev = 0L;
            if (t.getT2().isPresent() && t.getT2().get().getSpec() != null) {
                UserLibraryScratchpad.Spec ps = t.getT2().get().getSpec();
                padRev = ps.getRevision();
                shardBytes.put("scratchpad", measureJsonBytes(ps));
            }
            Map<String, Long> notesRevs = UserLibraryData.emptyNotesRevisions();
            for (UserLibraryNotes n : t.getT3()) {
                UserLibraryNotes.Spec ns = n.getSpec();
                if (ns != null && ns.getShard() >= 0 && ns.getShard() < NOTE_SHARD_COUNT) {
                    String key = String.valueOf(ns.getShard());
                    notesRevs.put(key, ns.getRevision());
                    shardBytes.put("notes:" + key, measureJsonBytes(ns));
                }
            }
            return new OwnedShardStats(plMap, padRev, notesRevs, shardBytes);
        });
    }

    private Mono<Long> syncManifestIfChangedWithRetry(
        String ownerKey,
        String ownerHash,
        Predicate<UserLibraryManifest.Spec> mutatorReturnsChanged
    ) {
        return Mono.defer(() -> fetchOwnedManifest(ownerKey, ownerHash)
            .flatMap(existing -> {
                UserLibraryManifest.Spec spec = existing.getSpec();
                if (spec.isCleared()) {
                    return Mono.just(spec.getRevision());
                }
                ensureManifestCollections(spec);
                if (!mutatorReturnsChanged.test(spec)) {
                    return Mono.just(spec.getRevision());
                }
                spec.setRevision(spec.getRevision() + 1);
                spec.setUpdatedAt(clock.now().toEpochMilli());
                computeAndApplyUsedBytes(spec);
                return client.update(existing).map(saved -> saved.getSpec().getRevision());
            })
            .defaultIfEmpty(0L))
            .retryWhen(Retry.max(MAX_MANIFEST_SYNC_RETRIES).filter(UserLibraryService::isConcurrencyConflict))
            .onErrorMap(UserLibraryService::isConcurrencyConflict,
                e -> new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG));
    }

    private Mono<Long> syncManifestWithRetry(
        String ownerKey,
        String ownerHash,
        Extension savedShard,
        Consumer<UserLibraryManifest.Spec> mutator
    ) {
        return Mono.defer(() -> fetchOwnedManifest(ownerKey, ownerHash)
            .flatMap(existing -> {
                UserLibraryManifest.Spec spec = existing.getSpec();
                if (spec.isCleared()) {
                    // 另一实例在预检后清空了备份。只撤销本次迟到的写入，不能删除后续版本。
                    var metadata = savedShard.getMetadata();
                    return client.fetch(savedShard.getClass(), metadata.getName())
                        .filter(current -> current.getMetadata().getDeletionTimestamp() == null
                            && Objects.equals(current.getMetadata().getCreationTimestamp(), metadata.getCreationTimestamp())
                            && Objects.equals(current.getMetadata().getVersion(), metadata.getVersion()))
                        .flatMap(current -> client.delete(savedShard))
                        .onErrorMap(UserLibraryService::isConcurrencyConflict,
                            e -> new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG))
                        .then(Mono.<Long>error(new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG)));
                }
                ensureManifestCollections(spec);
                mutator.accept(spec);
                spec.setRevision(spec.getRevision() + 1);
                spec.setUpdatedAt(clock.now().toEpochMilli());
                computeAndApplyUsedBytes(spec);
                return client.update(existing).map(saved -> saved.getSpec().getRevision());
            })
            .switchIfEmpty(Mono.defer(() -> {
                UserLibraryManifest fresh = UserLibraryManifest.create(ownerKey, ownerHash);
                UserLibraryManifest.Spec spec = fresh.getSpec();
                ensureManifestCollections(spec);
                mutator.accept(spec);
                spec.setRevision(1L);
                spec.setUpdatedAt(clock.now().toEpochMilli());
                computeAndApplyUsedBytes(spec);
                return client.create(fresh).map(saved -> saved.getSpec().getRevision());
            })))
            .retryWhen(Retry.max(MAX_MANIFEST_SYNC_RETRIES).filter(UserLibraryService::isConcurrencyConflict))
            .onErrorMap(UserLibraryService::isConcurrencyConflict,
                e -> new MusicException(MusicErrorCode.CONFLICT, CONFLICT_MSG));
    }

    private long estimateTotalBytesAfterManifestMutation(
        String ownerKey,
        UserLibraryManifest.Spec existing,
        Consumer<UserLibraryManifest.Spec> mutator
    ) {
        UserLibraryManifest.Spec copy;
        if (existing == null) {
            copy = new UserLibraryManifest.Spec();
            copy.setOwnerKey(ownerKey);
            copy.setSchemaVersion(1);
            copy.setRevision(1L);
            copy.setUpdatedAt(clock.now().toEpochMilli());
            ensureManifestCollections(copy);
        } else {
            copy = deepCopy(existing, UserLibraryManifest.Spec.class);
            ensureManifestCollections(copy);
            copy.setRevision(copy.getRevision() + 1);
            copy.setUpdatedAt(clock.now().toEpochMilli());
        }
        mutator.accept(copy);
        return computeAndApplyUsedBytes(copy);
    }

    private static void ensureManifestCollections(UserLibraryManifest.Spec spec) {
        if (spec.getPlaylists() == null) spec.setPlaylists(new ArrayList<>());
        if (spec.getTags() == null) spec.setTags(new ArrayList<>());
        spec.setNotesRevisions(normalizeNotesRevisions(spec.getNotesRevisions()));
        if (spec.getShardBytes() == null) spec.setShardBytes(new LinkedHashMap<>());
    }

    private static boolean upsertPlaylistHeader(
        UserLibraryManifest.Spec mSpec,
        String playlistId,
        String name,
        boolean favorite,
        double rank,
        int trackCount,
        long revision,
        Long optionalCreatedAt,
        long updatedAt,
        boolean hasBodyCover,
        String bodyCoverUrl,
        String fallbackCover,
        UserLibraryData.PlaylistOrigin origin
    ) {
        List<UserLibraryManifest.PlaylistHeader> headers = mSpec.getPlaylists();
        UserLibraryManifest.PlaylistHeader target = null;
        for (UserLibraryManifest.PlaylistHeader h : headers) {
            if (h != null && playlistId.equals(h.getId())) {
                target = h;
                break;
            }
        }
        if (target != null && target.getRevision() > revision) {
            return false;
        }
        if (target == null) {
            target = new UserLibraryManifest.PlaylistHeader();
            target.setId(playlistId);
            target.setCreatedAt(optionalCreatedAt != null ? optionalCreatedAt : updatedAt);
            target.setCoverUrl(hasBodyCover ? bodyCoverUrl : fallbackCover);
            headers.add(target);
        } else {
            if (target.getCreatedAt() <= 0 && optionalCreatedAt != null) {
                target.setCreatedAt(optionalCreatedAt);
            }
            if (hasBodyCover) {
                target.setCoverUrl(bodyCoverUrl);
            } else if (target.getCoverUrl() == null && fallbackCover != null) {
                target.setCoverUrl(fallbackCover);
            }
        }
        target.setName(name);
        target.setFavorite(favorite);
        target.setRank(rank);
        target.setTrackCount(trackCount);
        target.setRevision(revision);
        target.setUpdatedAt(updatedAt);
        target.setOrigin(origin);
        return true;
    }

    private static long computeAndApplyUsedBytes(UserLibraryManifest.Spec spec) {
        spec.setUsedBytes(0L);
        long manifestBytes = measureJsonBytes(spec);
        long shardsSum = 0L;
        if (spec.getShardBytes() != null) {
            for (Long v : spec.getShardBytes().values()) {
                if (v != null && v > 0) shardsSum += v;
            }
        }
        long total = manifestBytes + shardsSum;
        spec.setUsedBytes(total);
        return total;
    }

    static long measureJsonBytes(Object obj) {
        try {
            return MAPPER.writeValueAsBytes(obj).length;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize library document", e);
        }
    }

    private static <T> T deepCopy(T obj, Class<T> type) {
        try {
            return MAPPER.readValue(MAPPER.writeValueAsBytes(obj), type);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to copy library spec", e);
        }
    }

    // ---------- Parsing & Sanitization ----------

    static void validatePlaylistId(String id) {
        if (id == null || !PLAYLIST_ID_PATTERN.matcher(id).matches()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "Invalid playlist id (expected favorites or [a-zA-Z0-9_-]{1,48})");
        }
    }

    static int parseShard(String rawShard) {
        if (rawShard == null) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid notes shard (expected 0..3)");
        }
        return switch (rawShard) {
            case "0" -> 0;
            case "1" -> 1;
            case "2" -> 2;
            case "3" -> 3;
            default -> throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid notes shard (expected 0..3)");
        };
    }

    private static long requireExpectedRevision(JsonNode body) {
        if (body == null || !body.has("expectedRevision")) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "expectedRevision is required");
        }
        JsonNode rev = body.get("expectedRevision");
        if (rev == null || rev.isNull() || !rev.isIntegralNumber() || !rev.canConvertToLong()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "expectedRevision must be a non-negative integer");
        }
        long val = rev.asLong();
        if (val < 0L) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "expectedRevision must be >= 0");
        }
        return val;
    }

    private List<UserLibraryManifest.PlaylistHeader> parseManifestPlaylists(JsonNode body, int maxPlaylists) {
        JsonNode arr = body.get("playlists");
        if (arr == null || arr.isNull()) {
            return new ArrayList<>();
        }
        if (!arr.isArray()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "playlists must be an array");
        }
        if (arr.size() > maxPlaylists) {
            throw new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                "歌单数量超过上限（最多 " + maxPlaylists + " 个）");
        }
        List<UserLibraryManifest.PlaylistHeader> out = new ArrayList<>(arr.size());
        Set<String> seenIds = new LinkedHashSet<>();
        boolean sawFavorite = false;
        for (JsonNode item : arr) {
            if (!item.isObject()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Each playlist header must be an object");
            }
            String id = item.path("id").asText("");
            validatePlaylistId(id);
            if (!seenIds.add(id)) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Duplicate playlist id: " + id);
            }
            boolean requestedFav = item.has("isFavorite") && !item.get("isFavorite").isNull()
                && readStrictBoolean(item.get("isFavorite"), "playlists[].isFavorite");
            boolean isFavId = "favorites".equals(id);
            if (!isFavId && requestedFav) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                    "Only playlist id 'favorites' may set isFavorite=true");
            }
            boolean isFav = isFavId;
            if (isFav) {
                if (sawFavorite) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "At most one favorite playlist allowed");
                }
                sawFavorite = true;
            }
            UserLibraryManifest.PlaylistHeader h = new UserLibraryManifest.PlaylistHeader();
            h.setId(id);
            h.setName(clampClean(item.path("name").asText(""), 128));
            h.setFavorite(isFav);
            h.setRank(readFiniteDouble(item.get("rank"), 1024.0, "playlists[].rank"));
            h.setTrackCount(0);
            h.setRevision(0L);
            h.setCreatedAt(readNonNegativeLong(item.get("createdAt"), 0L, "playlists[].createdAt"));
            h.setUpdatedAt(readNonNegativeLong(item.get("updatedAt"), 0L, "playlists[].updatedAt"));
            h.setCoverUrl(sanitizeCoverUrl(item.path("coverUrl").asText(null)));
            h.setOrigin(sanitizePlaylistOrigin(item.get("origin")));
            out.add(h);
        }
        return out;
    }

    private List<UserLibraryManifest.TagDef> parseManifestTags(JsonNode body) {
        JsonNode arr = body.get("tags");
        if (arr == null || arr.isNull()) {
            return new ArrayList<>();
        }
        if (!arr.isArray()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "tags must be an array");
        }
        if (arr.size() > MAX_TAGS) {
            throw new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                "标签数量超过上限（最多 " + MAX_TAGS + " 个）");
        }
        List<UserLibraryManifest.TagDef> out = new ArrayList<>(arr.size());
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode item : arr) {
            if (!item.isObject()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Each tag must be an object");
            }
            String key = requireSafeKey(item.path("key").asText(null), 64, "tags[].key");
            if (!seen.add(key)) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Duplicate tag key: " + key);
            }
            UserLibraryManifest.TagDef tag = new UserLibraryManifest.TagDef();
            tag.setKey(key);
            tag.setName(clampClean(item.path("name").asText(""), 128));
            tag.setOrder(readInt(item.get("order"), 0, "tags[].order"));
            tag.setCreatedAt(readNonNegativeLong(item.get("createdAt"), 0L, "tags[].createdAt"));
            out.add(tag);
        }
        return out;
    }

    private List<UserLibraryPlaylist.Entry> parsePlaylistEntries(JsonNode arr, int maxTracks) {
        if (arr == null || arr.isNull()) {
            return new ArrayList<>();
        }
        if (!arr.isArray()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "entries must be an array");
        }
        if (arr.size() > maxTracks) {
            throw new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                "歌单曲目数量超过上限（最多 " + maxTracks + " 首）");
        }
        List<UserLibraryPlaylist.Entry> out = new ArrayList<>(arr.size());
        for (JsonNode item : arr) {
            if (!item.isObject()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Each playlist entry must be an object");
            }
            String key = requireTrackKey(item.path("key").asText(null), "entries[].key");
            JsonNode trackNode = item.get("track");
            if (trackNode == null || !trackNode.isObject()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "entries[].track is required");
            }
            UserLibraryPlaylist.Entry e = new UserLibraryPlaylist.Entry();
            e.setKey(key);
            e.setPos(readFiniteDouble(item.get("pos"), 0.0, "entries[].pos"));
            e.setAddedAt(readNonNegativeLong(item.get("addedAt"), 0L, "entries[].addedAt"));
            e.setFromOrigin(item.has("fromOrigin") && !item.get("fromOrigin").isNull()
                && readStrictBoolean(item.get("fromOrigin"), "entries[].fromOrigin"));
            e.setTrack(sanitizeTrack(trackNode, key));
            out.add(e);
        }
        return out;
    }

    private List<UserLibraryScratchpad.Entry> parseScratchpadEntries(JsonNode arr) {
        if (arr == null || arr.isNull()) {
            return new ArrayList<>();
        }
        if (!arr.isArray()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "entries must be an array");
        }
        if (arr.size() > MAX_SCRATCHPAD_ENTRIES) {
            throw new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                "暂存列表曲目超过上限（最多 " + MAX_SCRATCHPAD_ENTRIES + " 首）");
        }
        List<UserLibraryScratchpad.Entry> out = new ArrayList<>(arr.size());
        for (JsonNode item : arr) {
            if (!item.isObject()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Each scratchpad entry must be an object");
            }
            String key = requireTrackKey(item.path("key").asText(null), "entries[].key");
            JsonNode trackNode = item.get("track");
            if (trackNode == null || !trackNode.isObject()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "entries[].track is required");
            }
            UserLibraryScratchpad.Entry e = new UserLibraryScratchpad.Entry();
            e.setKey(key);
            e.setAddedAt(readNonNegativeLong(item.get("addedAt"), 0L, "entries[].addedAt"));
            JsonNode ol = item.get("originLabel");
            e.setOriginLabel(ol == null || ol.isNull() ? null : clampClean(ol.asText(""), 128));
            e.setTrack(sanitizeTrack(trackNode, key));
            out.add(e);
        }
        return out;
    }

    private List<UserLibraryNotes.SongNote> parseSongNotes(JsonNode arr, int expectedShard) {
        if (arr == null || arr.isNull()) {
            return new ArrayList<>();
        }
        if (!arr.isArray()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "songs must be an array");
        }
        if (arr.size() > MAX_NOTES_PER_SHARD) {
            throw new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                "单分片歌曲笔记超过上限（最多 " + MAX_NOTES_PER_SHARD + " 首）");
        }
        List<UserLibraryNotes.SongNote> out = new ArrayList<>(arr.size());
        Set<String> seenKeys = new LinkedHashSet<>();
        for (JsonNode item : arr) {
            if (!item.isObject()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Each song note must be an object");
            }
            String key = requireTrackKey(item.path("key").asText(null), "songs[].key");
            if (noteShardForKey(key) != expectedShard) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                    "Song key does not belong to shard " + expectedShard);
            }
            if (!seenKeys.add(key)) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Duplicate song note key: " + key);
            }
            UserLibraryNotes.SongNote note = new UserLibraryNotes.SongNote();
            note.setKey(key);

            // tags
            List<String> tags = new ArrayList<>();
            JsonNode tagsNode = item.get("tags");
            if (tagsNode != null && !tagsNode.isNull()) {
                if (!tagsNode.isArray()) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "songs[].tags must be an array");
                }
                if (tagsNode.size() > MAX_TAGS_PER_SONG) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                        "单曲标签数量超过上限（最多 " + MAX_TAGS_PER_SONG + " 个）");
                }
                Set<String> dedupTags = new LinkedHashSet<>();
                for (JsonNode tn : tagsNode) {
                    if (!tn.isTextual()) {
                        throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "songs[].tags elements must be strings");
                    }
                    String tKey = requireSafeKey(tn.asText(), 64, "songs[].tags[]");
                    if (dedupTags.add(tKey)) {
                        tags.add(tKey);
                    }
                }
            }
            note.setTags(tags);

            // tagAddedAt
            Map<String, Long> tagAddedAt = new LinkedHashMap<>();
            JsonNode addedNode = item.get("tagAddedAt");
            if (addedNode != null && !addedNode.isNull()) {
                if (!addedNode.isObject()) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "songs[].tagAddedAt must be an object");
                }
                if (addedNode.size() > MAX_TAGS_PER_SONG) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                        "songs[].tagAddedAt exceeds max " + MAX_TAGS_PER_SONG + " entries");
                }
                Iterator<Map.Entry<String, JsonNode>> it = addedNode.fields();
                while (it.hasNext()) {
                    var entry = it.next();
                    String tk = requireSafeKey(entry.getKey(), 64, "songs[].tagAddedAt key");
                    long ts = readNonNegativeLong(entry.getValue(), 0L, "songs[].tagAddedAt value");
                    tagAddedAt.put(tk, ts);
                }
            }
            note.setTagAddedAt(tagAddedAt);

            note.setUpdatedAt(readNonNegativeLong(item.get("updatedAt"), 0L, "songs[].updatedAt"));

            JsonNode trackNode = item.get("track");
            if (trackNode != null && !trackNode.isNull()) {
                if (!trackNode.isObject()) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "songs[].track must be an object");
                }
                note.setTrack(sanitizeTrack(trackNode, key));
            }

            // comments
            List<UserLibraryNotes.Comment> comments = new ArrayList<>();
            JsonNode commentsNode = item.get("comments");
            if (commentsNode != null && !commentsNode.isNull()) {
                if (!commentsNode.isArray()) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "songs[].comments must be an array");
                }
                if (commentsNode.size() > MAX_COMMENTS_PER_SONG) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                        "单曲评论数量超过上限（最多 " + MAX_COMMENTS_PER_SONG + " 条）");
                }
                for (JsonNode cn : commentsNode) {
                    if (!cn.isObject()) {
                        throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Each comment must be an object");
                    }
                    String cid = stripControlAndBidi(cn.path("id").asText("")).trim();
                    if (cid.isEmpty() || cid.length() > 64) {
                        throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "comment.id is required (1..64 chars)");
                    }
                    String text = cleanMultiline(cn.path("text").asText(""));
                    if (text.length() > MAX_COMMENT_LENGTH) {
                        throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                            "单条评论超过长度上限（最多 " + MAX_COMMENT_LENGTH + " 字符）");
                    }
                    Double at = null;
                    JsonNode atNode = cn.get("at");
                    if (atNode != null && !atNode.isNull()) {
                        double atVal = readFiniteDouble(atNode, 0.0, "comment.at");
                        if (atVal < 0.0) {
                            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "comment.at must be >= 0");
                        }
                        at = atVal;
                    }
                    long createdAt = readNonNegativeLong(cn.get("createdAt"), 0L, "comment.createdAt");
                    Long editedAt = null;
                    JsonNode editedNode = cn.get("editedAt");
                    if (editedNode != null && !editedNode.isNull()) {
                        editedAt = readNonNegativeLong(editedNode, 0L, "comment.editedAt");
                    }
                    UserLibraryNotes.Comment c = new UserLibraryNotes.Comment();
                    c.setId(cid);
                    c.setText(text);
                    c.setAt(at);
                    c.setCreatedAt(createdAt);
                    c.setEditedAt(editedAt);
                    comments.add(c);
                }
            }
            note.setComments(comments);
            out.add(note);
        }
        return out;
    }

    UserLibraryData.TrackItem sanitizeTrack(JsonNode node, String fallbackKey) {
        String provider = node.path("provider").asText("").trim();
        if (provider.isEmpty() || "local".equalsIgnoreCase(provider)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "Invalid or unsupported track provider (local tracks cannot be stored)");
        }
        if (!ResourceRef.PROVIDER_ID_PATTERN.matcher(provider).matches()
            || ResourceRef.RESERVED_PROVIDER_IDS.contains(provider)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid track provider id: " + provider);
        }
        String mediaId = node.path("mediaId").asText("");
        if (mediaId.isBlank() || mediaId.length() > 256 || CONTROL_AND_BIDI.matcher(mediaId).find()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid or missing track mediaId");
        }
        String rawServerId = node.has("serverId") && !node.get("serverId").isNull()
            ? node.get("serverId").asText("").trim()
            : null;
        String serverId = (rawServerId == null || rawServerId.isEmpty()) ? null : rawServerId;

        Optional<MusicProvider> registered = registry.find(provider);
        boolean forcedNullServer = false;
        if (registered.isPresent()
            && registered.get().descriptor().serverModel() == MusicProvider.ServerModel.FIXED_UPSTREAM) {
            serverId = null;
            forcedNullServer = true;
        } else if (serverId != null && !SAFE_SERVER_ID_PATTERN.matcher(serverId).matches()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid track serverId format");
        }

        ResourceKind kind = ResourceKind.TRACK;
        if (node.has("encodedRef") && !node.get("encodedRef").isNull()) {
            String supplied = node.get("encodedRef").asText("").trim();
            if (!supplied.isEmpty()) {
                final ResourceRef decoded;
                try {
                    decoded = ResourceRefCodec.decode(supplied);
                } catch (MusicException e) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid track encodedRef", e);
                }
                boolean cloud = decoded.kind() == ResourceKind.CLOUD_TRACK;
                if (decoded.kind() != ResourceKind.TRACK && !cloud
                    || !provider.equals(decoded.provider())
                    || !mediaId.equals(decoded.itemId())
                    || ((!forcedNullServer || cloud) && !Objects.equals(serverId, decoded.serverId()))) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                        "track.encodedRef does not match provider/serverId/mediaId");
                }
                kind = decoded.kind();
            }
        }

        final String canonicalEncoded;
        try {
            canonicalEncoded = ResourceRefCodec.encode(new ResourceRef(provider, serverId, kind, mediaId));
        } catch (MusicException e) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid track ResourceRef: " + e.getMessage(), e);
        }

        String rawKey = node.has("key") && !node.get("key").isNull() ? node.get("key").asText("") : "";
        String key = rawKey.isBlank() ? fallbackKey : requireTrackKey(rawKey, "track.key");

        String title = clampClean(node.path("title").asText(""), 256);

        List<UserLibraryData.ArtistRef> artists = new ArrayList<>();
        JsonNode artistsNode = node.get("artists");
        if (artistsNode != null && !artistsNode.isNull()) {
            if (!artistsNode.isArray()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "track.artists must be an array");
            }
            int limit = Math.min(artistsNode.size(), MAX_ARTISTS_PER_TRACK);
            for (int i = 0; i < limit; i++) {
                JsonNode an = artistsNode.get(i);
                if (!an.isObject()) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Each artist must be an object");
                }
                UserLibraryData.ArtistRef ar = new UserLibraryData.ArtistRef();
                JsonNode idNode = an.get("id");
                ar.setId(idNode == null || idNode.isNull() ? null : clampClean(idNode.asText(""), 128));
                ar.setName(clampClean(an.path("name").asText(""), 128));
                artists.add(ar);
            }
        }

        UserLibraryData.AlbumRef album = null;
        JsonNode albumNode = node.get("album");
        if (albumNode != null && !albumNode.isNull()) {
            if (!albumNode.isObject()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "track.album must be an object");
            }
            album = new UserLibraryData.AlbumRef();
            JsonNode alId = albumNode.get("id");
            album.setId(alId == null || alId.isNull() ? null : clampClean(alId.asText(""), 128));
            album.setTitle(clampClean(albumNode.path("title").asText(""), 256));
        }

        long durationMs = 0L;
        JsonNode durNode = node.get("durationMs");
        if (durNode != null && !durNode.isNull() && durNode.isNumber()) {
            double d = durNode.asDouble();
            if (Double.isFinite(d) && d > 0) {
                durationMs = Math.round(d);
            }
        }

        String coverUrl = sanitizeCoverUrl(
            node.has("coverUrl") && !node.get("coverUrl").isNull() ? node.get("coverUrl").asText(null) : null);

        String coverRef = sanitizeCoverRef(
            node.has("coverRef") && !node.get("coverRef").isNull() ? node.get("coverRef").asText(null) : null,
            provider,
            serverId);

        Map<String, String> opaqueIds = new LinkedHashMap<>();
        JsonNode opaqueNode = node.get("opaqueIds");
        if (opaqueNode != null && !opaqueNode.isNull()) {
            if (!opaqueNode.isObject()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "track.opaqueIds must be an object");
            }
            if (opaqueNode.size() > MAX_OPAQUE_IDS) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                    "track.opaqueIds exceeds max " + MAX_OPAQUE_IDS + " entries");
            }
            Iterator<Map.Entry<String, JsonNode>> it = opaqueNode.fields();
            while (it.hasNext()) {
                var e = it.next();
                String ok = requireSafeKey(e.getKey(), MAX_OPAQUE_KEY_LEN, "track.opaqueIds key");
                JsonNode ovNode = e.getValue();
                if (ovNode == null || ovNode.isNull()) continue;
                if (!ovNode.isValueNode()) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                        "track.opaqueIds values must be scalar");
                }
                String ov = stripControlAndBidi(ovNode.asText(""));
                if (ov.length() > MAX_OPAQUE_VAL_LEN) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                        "track.opaqueIds value exceeds max " + MAX_OPAQUE_VAL_LEN + " chars");
                }
                opaqueIds.put(ok, ov);
            }
        }
        if (kind == ResourceKind.CLOUD_TRACK) {
            requireSafeKey(opaqueIds.get("haloBindingId"), MAX_OPAQUE_VAL_LEN, "track.opaqueIds.haloBindingId");
        }

        UserLibraryData.TrackItem out = new UserLibraryData.TrackItem();
        out.setKey(key);
        out.setEncodedRef(canonicalEncoded);
        out.setProvider(provider);
        out.setServerId(serverId);
        out.setMediaId(mediaId);
        out.setTitle(title);
        out.setArtists(artists);
        out.setAlbum(album);
        out.setDurationMs(durationMs);
        out.setCoverUrl(coverUrl);
        out.setCoverRef(coverRef);
        out.setOpaqueIds(opaqueIds);
        return out;
    }

    /** 仅保留公网 HTTPS 且不含同源媒体代理路径与敏感查询参数的封面 URL；其余一律置 {@code null}。 */
    public static String sanitizeCoverUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = stripControlAndBidi(raw).trim();
        if (cleaned.isEmpty() || cleaned.length() > MAX_COVER_URL_LENGTH) {
            return null;
        }
        final URI uri;
        try {
            uri = URI.create(cleaned);
        } catch (Exception e) {
            return null;
        }
        if (uri.getScheme() == null || !"https".equalsIgnoreCase(uri.getScheme())) {
            return null;
        }
        if (uri.getUserInfo() != null) {
            return null;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return null;
        }
        String bareHost = (host.startsWith("[") && host.endsWith("]"))
            ? host.substring(1, host.length() - 1)
            : host;
        String lowerHost = bareHost.toLowerCase(Locale.ROOT);
        while (lowerHost.endsWith(".")) {
            lowerHost = lowerHost.substring(0, lowerHost.length() - 1);
        }
        if (lowerHost.isEmpty()
            || (!lowerHost.contains(".") && lowerHost.indexOf(':') < 0)
            || lowerHost.endsWith(".local")
            || lowerHost.endsWith(".internal")
            || lowerHost.endsWith(".lan")
            || lowerHost.endsWith(".home")
            || lowerHost.endsWith(".home.arpa")
            || lowerHost.endsWith(".corp")
            || lowerHost.endsWith(".localdomain")
            || lowerHost.endsWith(".intranet")
            || lowerHost.endsWith(".private")
            || HEX_IP_HOST_PATTERN.matcher(lowerHost).matches()) {
            return null;
        }
        try {
            SafeNetworkGuard.assertHostLiteralAllowed(
                uri, new SafeNetworkGuard.ServerTrustPolicy(uri, false, List.of(), Set.of()));
        } catch (RuntimeException e) {
            return null;
        }
        String rawPath = uri.getRawPath() == null ? "" : uri.getRawPath().toLowerCase(Locale.ROOT);
        String decodedPath = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (rawPath.contains("/music/v1/media/")
            || decodedPath.contains("/music/v1/media/")
            || rawPath.contains("%2fmusic%2fv1%2fmedia")) {
            return null;
        }
        String rawQuery = uri.getRawQuery() == null ? "" : uri.getRawQuery().toLowerCase(Locale.ROOT);
        String decodedQuery = uri.getQuery() == null ? "" : uri.getQuery().toLowerCase(Locale.ROOT);
        for (String token : FORBIDDEN_COVER_QUERY_TOKENS) {
            if (rawQuery.contains(token) || decodedQuery.contains(token)) {
                return null;
            }
        }
        return cleaned;
    }

    private static String sanitizeCoverRef(String raw, String expectedProvider, String expectedServerId) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            ResourceRef decoded = ResourceRefCodec.decode(raw.trim());
            if (decoded.kind() != ResourceKind.COVER
                || !expectedProvider.equals(decoded.provider())
                || !Objects.equals(expectedServerId, decoded.serverId())) {
                return null;
            }
            return ResourceRefCodec.encode(decoded);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static UserLibraryData.PlaylistOrigin sanitizePlaylistOrigin(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "origin must be an object");
        }
        String type = stripControlAndBidi(node.path("collectionType").asText("")).trim().toLowerCase(Locale.ROOT);
        if (!"playlist".equals(type) && !"album".equals(type)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "origin.collectionType must be 'playlist' or 'album'");
        }
        UserLibraryData.PlaylistOrigin o = new UserLibraryData.PlaylistOrigin();
        o.setSourceId(clampClean(node.path("sourceId").asText(""), 64));
        o.setCollectionId(clampClean(node.path("collectionId").asText(""), 128));
        o.setName(clampClean(node.path("name").asText(""), 256));
        o.setCollectionType(type);
        return o;
    }

    private static String requireTrackKey(String raw, String field) {
        if (raw == null || raw.isBlank() || raw.length() > 256 || CONTROL_AND_BIDI.matcher(raw).find()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid or missing " + field);
        }
        return raw;
    }

    private static String requireSafeKey(String raw, int maxLen, String field) {
        if (raw == null) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing " + field);
        }
        String cleaned = stripControlAndBidi(raw).trim();
        if (cleaned.isEmpty() || cleaned.length() > maxLen) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                field + " must be 1.." + maxLen + " chars");
        }
        if (FORBIDDEN_OBJECT_KEYS.contains(cleaned)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Forbidden key in " + field);
        }
        return cleaned;
    }

    private static String stripControlAndBidi(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        return CONTROL_AND_BIDI.matcher(raw).replaceAll("");
    }

    private static String cleanMultiline(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String norm = raw.replace("\r\n", "\n");
        return MULTILINE_CONTROL_AND_BIDI.matcher(norm).replaceAll("");
    }

    private static String clampClean(String raw, int maxLen) {
        String cleaned = stripControlAndBidi(raw);
        return cleaned.length() <= maxLen ? cleaned : cleaned.substring(0, maxLen);
    }

    private static boolean readStrictBoolean(JsonNode node, String field) {
        if (!node.isBoolean()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, field + " must be a boolean");
        }
        return node.asBoolean();
    }

    private static double readFiniteDouble(JsonNode node, double defaultValue, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) return defaultValue;
        if (!node.isNumber()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, field + " must be a number");
        }
        double v = node.asDouble();
        if (!Double.isFinite(v)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, field + " must be finite");
        }
        return v;
    }

    private static int readInt(JsonNode node, int defaultValue, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) return defaultValue;
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, field + " must be an integer");
        }
        return node.asInt();
    }

    private static long readNonNegativeLong(JsonNode node, long defaultValue, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) return defaultValue;
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, field + " must be an integer");
        }
        long v = node.asLong();
        if (v < 0L) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, field + " must be >= 0");
        }
        return v;
    }

    private static Map<String, Long> normalizeNotesRevisions(Map<String, Long> raw) {
        Map<String, Long> out = UserLibraryData.emptyNotesRevisions();
        if (raw != null) {
            for (int i = 0; i < NOTE_SHARD_COUNT; i++) {
                String k = String.valueOf(i);
                Long v = raw.get(k);
                if (v != null && v > 0L) {
                    out.put(k, v);
                }
            }
        }
        return out;
    }

    // ---------- DTO Conversion & Fresh Cover Ticket Hydration ----------

    private MusicApiDtos.LibraryManifestView toManifestView(UserLibraryManifest.Spec spec) {
        List<MusicApiDtos.LibraryPlaylistHeaderView> playlists = new ArrayList<>();
        if (spec.getPlaylists() != null) {
            for (UserLibraryManifest.PlaylistHeader h : spec.getPlaylists()) {
                if (h == null) continue;
                playlists.add(new MusicApiDtos.LibraryPlaylistHeaderView(
                    h.getId(),
                    h.getName() == null ? "" : h.getName(),
                    "favorites".equals(h.getId()) || h.isFavorite(),
                    h.getRank(),
                    h.getTrackCount(),
                    h.getRevision(),
                    h.getCreatedAt(),
                    h.getUpdatedAt(),
                    h.getCoverUrl(),
                    toOriginDto(h.getOrigin())));
            }
        }
        List<MusicApiDtos.LibraryTagDef> tags = new ArrayList<>();
        if (spec.getTags() != null) {
            for (UserLibraryManifest.TagDef t : spec.getTags()) {
                if (t == null) continue;
                tags.add(new MusicApiDtos.LibraryTagDef(
                    t.getKey(),
                    t.getName() == null ? "" : t.getName(),
                    t.getOrder(),
                    t.getCreatedAt()));
            }
        }
        return new MusicApiDtos.LibraryManifestView(
            spec.getRevision(),
            spec.getUpdatedAt(),
            playlists,
            tags,
            spec.getScratchpadRevision(),
            normalizeNotesRevisions(spec.getNotesRevisions()),
            Math.max(0L, spec.getUsedBytes()));
    }

    private Mono<MusicApiDtos.LibraryPlaylistView> toPlaylistView(
        UserLibraryPlaylist.Spec spec,
        Long manifestRevision,
        RequestGuard.ResolvedCaller caller,
        boolean hydrateCovers
    ) {
        List<UserLibraryPlaylist.Entry> rawEntries = spec.getEntries() == null ? List.of() : spec.getEntries();
        CoverHydrator hydrator = hydrateCovers ? new CoverHydrator(caller) : null;
        return Flux.fromIterable(rawEntries)
            .concatMap(e -> toTrackDto(e.getTrack(), hydrator)
                .map(td -> new MusicApiDtos.LibraryPlaylistEntryView(
                    e.getKey(), e.getPos(), e.getAddedAt(), e.isFromOrigin(), td)))
            .collectList()
            .map(entries -> new MusicApiDtos.LibraryPlaylistView(
                spec.getId(),
                spec.getRevision(),
                spec.getName() == null ? "" : spec.getName(),
                "favorites".equals(spec.getId()) || spec.isFavorite(),
                spec.getRank(),
                spec.getUpdatedAt(),
                toOriginDto(spec.getOrigin()),
                entries,
                manifestRevision));
    }

    private Mono<MusicApiDtos.LibraryScratchpadView> toScratchpadView(
        UserLibraryScratchpad.Spec spec,
        Long manifestRevision,
        RequestGuard.ResolvedCaller caller,
        boolean hydrateCovers
    ) {
        List<UserLibraryScratchpad.Entry> rawEntries = spec.getEntries() == null ? List.of() : spec.getEntries();
        CoverHydrator hydrator = hydrateCovers ? new CoverHydrator(caller) : null;
        return Flux.fromIterable(rawEntries)
            .concatMap(e -> toTrackDto(e.getTrack(), hydrator)
                .map(td -> new MusicApiDtos.LibraryScratchpadEntryView(
                    e.getKey(), e.getAddedAt(), e.getOriginLabel(), td)))
            .collectList()
            .map(entries -> new MusicApiDtos.LibraryScratchpadView(
                spec.getRevision(),
                spec.getUpdatedAt(),
                entries,
                manifestRevision));
    }

    private Mono<MusicApiDtos.LibraryNotesView> toNotesView(
        UserLibraryNotes.Spec spec,
        Long manifestRevision,
        RequestGuard.ResolvedCaller caller,
        boolean hydrateCovers
    ) {
        List<UserLibraryNotes.SongNote> rawSongs = spec.getSongs() == null ? List.of() : spec.getSongs();
        CoverHydrator hydrator = hydrateCovers ? new CoverHydrator(caller) : null;
        return Flux.fromIterable(rawSongs)
            .concatMap(sn -> {
                Mono<Optional<MusicApiDtos.LibraryTrackItem>> trackMono = sn.getTrack() == null
                    ? Mono.just(Optional.empty())
                    : toTrackDto(sn.getTrack(), hydrator).map(Optional::of);
                List<MusicApiDtos.LibraryNoteCommentView> comments = new ArrayList<>();
                if (sn.getComments() != null) {
                    for (UserLibraryNotes.Comment c : sn.getComments()) {
                        if (c == null) continue;
                        comments.add(new MusicApiDtos.LibraryNoteCommentView(
                            c.getId(), c.getText() == null ? "" : c.getText(),
                            c.getAt(), c.getCreatedAt(), c.getEditedAt()));
                    }
                }
                List<String> tags = sn.getTags() == null ? List.of() : List.copyOf(sn.getTags());
                Map<String, Long> tagAddedAt = sn.getTagAddedAt() == null
                    ? Map.of() : new LinkedHashMap<>(sn.getTagAddedAt());
                return trackMono.map(tOpt -> new MusicApiDtos.LibrarySongNoteView(
                    sn.getKey(), tags, tagAddedAt, sn.getUpdatedAt(), tOpt.orElse(null), comments));
            })
            .collectList()
            .map(songs -> new MusicApiDtos.LibraryNotesView(
                spec.getShard(),
                spec.getRevision(),
                spec.getUpdatedAt(),
                songs,
                manifestRevision));
    }

    private Mono<MusicApiDtos.LibraryTrackItem> toTrackDto(
        UserLibraryData.TrackItem item,
        CoverHydrator hydrator
    ) {
        List<MusicApiDtos.LibraryArtistRef> artists = item.getArtists() == null
            ? List.of()
            : item.getArtists().stream()
                .filter(Objects::nonNull)
                .map(a -> new MusicApiDtos.LibraryArtistRef(a.getId(), a.getName() == null ? "" : a.getName()))
                .toList();
        MusicApiDtos.LibraryAlbumRef album = item.getAlbum() == null
            ? null
            : new MusicApiDtos.LibraryAlbumRef(item.getAlbum().getId(),
                item.getAlbum().getTitle() == null ? "" : item.getAlbum().getTitle());
        Map<String, String> opaqueIds = item.getOpaqueIds() == null
            ? Map.of() : new LinkedHashMap<>(item.getOpaqueIds());

        String storedCoverUrl = item.getCoverUrl();
        String coverRef = item.getCoverRef();
        if (storedCoverUrl != null || coverRef == null || hydrator == null || access == null) {
            return Mono.just(new MusicApiDtos.LibraryTrackItem(
                item.getKey(), item.getEncodedRef(), item.getProvider(), item.getServerId(),
                item.getMediaId(), item.getTitle() == null ? "" : item.getTitle(),
                artists, album, item.getDurationMs(), storedCoverUrl, coverRef, opaqueIds));
        }
        return hydrator.mintCoverUrl(item)
            .map(opt -> new MusicApiDtos.LibraryTrackItem(
                item.getKey(), item.getEncodedRef(), item.getProvider(), item.getServerId(),
                item.getMediaId(), item.getTitle() == null ? "" : item.getTitle(),
                artists, album, item.getDurationMs(), opt.orElse(null), coverRef, opaqueIds));
    }

    private static MusicApiDtos.LibraryPlaylistOrigin toOriginDto(UserLibraryData.PlaylistOrigin o) {
        if (o == null) return null;
        return new MusicApiDtos.LibraryPlaylistOrigin(
            o.getSourceId() == null ? "" : o.getSourceId(),
            o.getCollectionId() == null ? "" : o.getCollectionId(),
            o.getName() == null ? "" : o.getName(),
            o.getCollectionType() == null ? "playlist" : o.getCollectionType());
    }

    /** 单次 GET 内复用个人或游客身份和旧封面回读结果，Showcase 逐项复核白名单。 */
    private final class CoverHydrator {
        private final RequestGuard.ResolvedCaller caller;
        private final Map<String, Mono<Optional<MusicAccessService.AuthorizedContext>>> authCache =
            new ConcurrentHashMap<>();
        private final Map<ResourceRef, Mono<Optional<String>>> currentCoverCache = new ConcurrentHashMap<>();

        private CoverHydrator(RequestGuard.ResolvedCaller caller) {
            this.caller = caller;
        }

        Mono<Optional<String>> mintCoverUrl(UserLibraryData.TrackItem item) {
            String providerId = item.getProvider();
            String serverId = item.getServerId();
            final ResourceRef ref;
            try {
                ref = ResourceRefCodec.decode(item.getCoverRef());
            } catch (RuntimeException e) {
                return Mono.just(Optional.empty());
            }
            if (ref.kind() != ResourceKind.COVER
                || !ref.provider().equals(providerId)
                || !Objects.equals(serverId, ref.serverId())) {
                return Mono.just(Optional.empty());
            }
            Optional<MusicProvider> providerOpt = registry.find(providerId);
            if (providerOpt.isEmpty()) {
                return Mono.just(Optional.empty());
            }
            MusicProvider provider = providerOpt.get();
            if (provider.descriptor().serverModel() == MusicProvider.ServerModel.FIXED_UPSTREAM
                && CoverMediaVariants.supports(providerId) && ref.itemId().startsWith("u:")) {
                return refreshLegacyCover(provider, item, ref);
            }
            return reusableContext(provider, ref).<Optional<String>>flatMap(opt -> {
                if (opt.isPresent()) {
                    try {
                        return Mono.just(Optional.ofNullable(access.resolveCoverUrl(opt.get(), null, ref)));
                    } catch (RuntimeException e) {
                        return Mono.just(Optional.empty());
                    }
                }
                if (provider.descriptor().accessModel() == MusicProvider.AccessModel.ACCOUNT_ONLY_WITH_SHOWCASE
                    && serverId != null) {
                    return access.resolvePlaybackOrRead(providerId, serverId, caller, false, true, ref)
                        .map(auth -> Optional.ofNullable(access.resolveCoverUrl(auth, null, ref)))
                        .onErrorReturn(Optional.empty());
                }
                return Mono.just(Optional.empty());
            }).onErrorReturn(Optional.empty());
        }

        private Mono<Optional<String>> refreshLegacyCover(
            MusicProvider provider, UserLibraryData.TrackItem item, ResourceRef storedCover
        ) {
            final ResourceRef trackRef;
            try {
                // 旧 URL 型引用只用于识别待回读的封面，签发素材取自当前曲目元数据。
                CoverMediaVariants.read(storedCover.provider(), storedCover);
                trackRef = ResourceRefCodec.decode(item.getEncodedRef());
            } catch (MusicException e) {
                return Mono.just(Optional.empty());
            }
            boolean cloud = trackRef.kind() == ResourceKind.CLOUD_TRACK;
            if ((!cloud && trackRef.kind() != ResourceKind.TRACK)
                || !storedCover.provider().equals(trackRef.provider())
                || !Objects.equals(storedCover.serverId(), trackRef.serverId())
                || !trackRef.itemId().equals(item.getMediaId())) {
                return Mono.just(Optional.empty());
            }
            var opaqueIds = item.getOpaqueIds();
            String expectedBinding = opaqueIds == null ? null : opaqueIds.get("haloBindingId");
            return reusableContext(provider, storedCover)
                .flatMap(Mono::justOrEmpty)
                .filter(auth -> {
                    var ctx = auth.callerContext();
                    return Objects.equals(trackRef.serverId(), ctx.serverId())
                        && (!cloud || (ctx.identityKind() == IdentityKind.USER
                            && (expectedBinding == null || expectedBinding.equals(ctx.bindingId()))));
                })
                .flatMap(auth -> currentCoverCache.computeIfAbsent(trackRef, ref -> readCurrentCover(auth, ref).cache()))
                .defaultIfEmpty(Optional.empty())
                .onErrorReturn(Optional.empty());
        }

        private Mono<Optional<String>> readCurrentCover(MusicAccessService.AuthorizedContext auth, ResourceRef ref) {
            return Mono.defer(() -> {
                var ctx = auth.callerContext();
                if (ref.kind() == ResourceKind.CLOUD_TRACK) {
                    return auth.operation(Operation.CLOUD_TRACK_DETAIL, CatalogCapability.class)
                        .getCloudTrack(ctx, ref.itemId());
                }
                return auth.operation(Operation.TRACK_DETAIL, CatalogCapability.class)
                    .getTracks(ctx, List.of(ref.itemId()))
                    .flatMap(tracks -> tracks.size() == 1 ? Mono.justOrEmpty(tracks.getFirst()) : Mono.empty());
            })
                .filter(track -> ref.equals(track.ref()))
                .map(track -> Optional.ofNullable(resolveCurrentCover(auth, track)))
                .defaultIfEmpty(Optional.empty())
                .onErrorReturn(Optional.empty());
        }

        private String resolveCurrentCover(MusicAccessService.AuthorizedContext auth, Track track) {
            String cover = access.resolveCoverUrl(auth, track.coverUrl(), track.coverProxyRef());
            var album = track.album();
            return cover == null && album != null
                ? access.resolveCoverUrl(auth, album.coverUrl(), album.coverProxyRef()) : cover;
        }

        private Mono<Optional<MusicAccessService.AuthorizedContext>> reusableContext(
            MusicProvider provider, ResourceRef ref
        ) {
            String cacheKey = ref.provider() + "#" + Objects.toString(ref.serverId(), "");
            return authCache.computeIfAbsent(cacheKey, k ->
                resolveReusableContext(provider, ref.provider(), ref.serverId()).cache());
        }

        private Mono<Optional<MusicAccessService.AuthorizedContext>> resolveReusableContext(
            MusicProvider provider,
            String providerId,
            String serverId
        ) {
            Mono<MusicAccessService.AuthorizedContext> personal = access.resolvePersonal(providerId, caller, false)
                .filter(auth -> (serverId == null || Objects.equals(serverId, auth.callerContext().serverId()))
                    && AudiencePolicy.matches(auth.poolSpec().toBindRule(),
                        AudiencePolicy.RuleAction.LIBRARY_READ, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS))
                .onErrorResume(e -> Mono.empty());

            Mono<MusicAccessService.AuthorizedContext> guestFallback =
                provider.descriptor().accessModel() == MusicProvider.AccessModel.PUBLIC_GUEST_AND_ACCOUNT
                    ? access.resolvePlaybackOrRead(providerId, serverId, caller, false, false, null)
                        .onErrorResume(e -> Mono.empty())
                    : Mono.empty();

            return personal.switchIfEmpty(guestFallback)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .onErrorReturn(Optional.empty());
        }
    }

    private static final class BoundedByteAccumulator {
        private final int maxBytes;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private int total;

        private BoundedByteAccumulator(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        void appendAndRelease(DataBuffer buffer) {
            try {
                int readable = buffer.readableByteCount();
                if (readable <= 0) return;
                if (total + readable > maxBytes) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                        "请求体超过 " + (maxBytes / 1024) + " KiB 上限");
                }
                byte[] chunk = new byte[readable];
                buffer.read(chunk);
                out.write(chunk, 0, chunk.length);
                total += readable;
            } finally {
                DataBufferUtils.release(buffer);
            }
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }
    }
}
