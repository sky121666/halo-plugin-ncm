package cn.sky.music.app;

import cn.sky.music.core.cache.HierarchicalCache;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.ExploreCapability;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.ExploreSeeds;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MusicModels.ExploreItemsPage;
import cn.sky.music.spi.model.MusicModels.ExplorePage;
import cn.sky.music.spi.model.MusicModels.ExploreSection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** Folia Web Explore reads. The short-lived rounds hold only opaque provider cursor handles. */
final class ExploreWebRequests {

    static final String SESSION_HEADER = "X-Music-Explore-Session";
    static final String SEEDS_HEADER = "X-Music-Explore-Seeds";
    private static final Pattern SESSION_ID = Pattern.compile("(?:guest|member)\\.[a-f0-9]{32}");
    private static final long ROUND_TTL = Duration.ofMinutes(15).toNanos();
    private static final int MAX_ROUNDS = 512;
    private static final int MAX_CURSORS = 128;

    private final LongSupplier time;
    private final AtomicLong sequence = new AtomicLong();
    private final LinkedHashMap<Scope, Round> rounds = new LinkedHashMap<>(16, 0.75f, true);

    ExploreWebRequests(LongSupplier time) {
        this.time = time;
    }

    static boolean requested(ServerRequest req) {
        return !req.headers().header(SESSION_HEADER).isEmpty() || !req.headers().header(SEEDS_HEADER).isEmpty();
    }

    Mono<ServerResponse> read(ServerRequest req, RequestGuard.ResolvedCaller caller,
        MusicAccessService.AuthorizedContext auth, MusicAccessService access) {
        String provider = auth.provider().descriptor().id();
        var ctx = auth.callerContext();
        if (ctx.identityKind() == IdentityKind.SHOWCASE || ctx.serverId() != null) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Explore session requires a fixed catalog source"));
        }
        // 会话层只按能力/操作准入，不按 providerId 分支：任何实现了 EXPLORE_FEED /
        // EXPLORE_SECTION_ITEMS 的第三方音源都可以使用会话游标；未声明操作的请求保持 404 unsupported_operation。
        boolean feed = "feed".equals(req.pathVariable("view"));
        var cap = auth.operation(feed ? Operation.EXPLORE_FEED : Operation.EXPLORE_SECTION_ITEMS, ExploreCapability.class);
        var scope = new Scope(provider, caller.ownerKey(), ctx.identityKind(), ctx.bindingId(), sessionId(req, caller));
        String key = HttpSupport.textQueryParam(req, "cursor", 2048, !feed);

        Mono<?> response;
        if (key == null) {
            List<ResourceRef> seeds = seedRefs(req, provider);
            long read = sequence.incrementAndGet();
            response = HttpSupport.requireResponse(cap.startExploreFeed(ctx, seeds))
                .map(page -> access.withCoverUrls(auth, page))
                .map(page -> start(scope, read, page));
        } else {
            if (!req.headers().header(SEEDS_HEADER).isEmpty()) {
                return Mono.error(invalid("Explore seeds are only accepted on the first page"));
            }
            Round round = round(scope);
            String upstream = cursor(scope, round, key, feed);
            response = feed
                ? HttpSupport.requireResponse(cap.getExploreFeed(ctx, upstream)).map(page -> access.withCoverUrls(auth, page))
                    .map(page -> next(scope, round, upstream, page))
                : HttpSupport.requireResponse(cap.getExploreSectionItems(ctx, upstream)).map(page -> access.withCoverUrls(auth, page))
                    .map(page -> more(scope, round, upstream, page));
        }
        return response.flatMap(page -> HttpSupport.okJsonWithScope(page, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE, "private"));
    }

    private static String sessionId(ServerRequest req, RequestGuard.ResolvedCaller caller) {
        List<String> values = req.headers().header(SESSION_HEADER);
        if (values.size() != 1 || !SESSION_ID.matcher(values.getFirst()).matches()) {
            throw invalid("Invalid explore session");
        }
        String session = values.getFirst();
        if (caller.authenticated() != session.startsWith("member.")) {
            throw new MusicException(MusicErrorCode.AUTH_REQUIRED, "Halo explore session has changed");
        }
        return session;
    }

    private static List<ResourceRef> seedRefs(ServerRequest req, String provider) {
        List<String> values = req.headers().header(SEEDS_HEADER);
        if (values.isEmpty()) return List.of();
        if (values.size() != 1 || values.getFirst().length() > ExploreSeeds.LIMIT * 684) {
            throw invalid("Too many explore seeds");
        }
        String[] refs = values.getFirst().split(",", -1);
        if (refs.length > ExploreSeeds.LIMIT) throw invalid("Too many explore seeds");
        List<ResourceRef> seeds = new ArrayList<>();
        for (String ref : refs) {
            try {
                seeds.add(ResourceRefCodec.decode(ref));
            } catch (MusicException ignored) {
                // Malformed or obsolete references are never forwarded or echoed.
            }
        }
        return ExploreSeeds.catalogRefs(provider, seeds);
    }

    private synchronized ExplorePage start(Scope scope, long read, ExplorePage page) {
        long now = time.getAsLong();
        rounds.values().removeIf(round -> now - round.startedAt >= ROUND_TTL);
        Round current = rounds.get(scope);
        if (current != null && current.read > read) throw expired();
        Round round = new Round(read, now);
        var result = wrap(round, page, null);
        rounds.put(scope, round);
        if (rounds.size() > MAX_ROUNDS) rounds.pollFirstEntry();
        return result;
    }

    private synchronized Round round(Scope scope) {
        Round round = rounds.get(scope);
        if (round == null || time.getAsLong() - round.startedAt >= ROUND_TTL) throw expired();
        return round;
    }

    private synchronized String cursor(Scope scope, Round round, String key, boolean feed) {
        requireCurrent(scope, round);
        Cursor cursor = round.cursors.get(key);
        if (cursor == null || cursor.feed() != feed) throw expired();
        return cursor.upstream();
    }

    private synchronized ExplorePage next(Scope scope, Round round, String upstream, ExplorePage page) {
        requireCurrent(scope, round);
        return wrap(round, page, upstream);
    }

    private synchronized ExploreItemsPage more(Scope scope, Round round, String upstream, ExploreItemsPage page) {
        requireCurrent(scope, round);
        String more = Objects.equals(upstream, page.moreCursor()) ? null : remember(round, page.moreCursor(), false);
        return new ExploreItemsPage(page.items(), more);
    }

    private void requireCurrent(Scope scope, Round expected) {
        if (round(scope) != expected) throw expired();
    }

    private static ExplorePage wrap(Round round, ExplorePage page, String previous) {
        List<ExploreSection> sections = page.sections().stream()
            .map(section -> new ExploreSection(section.id(), section.title(), section.items(),
                remember(round, section.moreCursor(), false), section.changesWithRead())).toList();
        String next = Objects.equals(previous, page.nextCursor()) ? null : remember(round, page.nextCursor(), true);
        return new ExplorePage(sections, next, page.refreshReadsAnew());
    }

    private static String remember(Round round, String upstream, boolean feed) {
        if (upstream == null || upstream.isBlank()) return null;
        String key = UUID.randomUUID().toString();
        round.cursors.put(key, new Cursor(upstream, feed));
        if (round.cursors.size() > MAX_CURSORS) round.cursors.pollFirstEntry();
        return key;
    }

    private static MusicException expired() {
        return invalid("Explore cursor is expired or belongs to another session");
    }

    private static MusicException invalid(String message) {
        return new MusicException(MusicErrorCode.INVALID_ARGUMENT, message);
    }

    private record Scope(String provider, String ownerKey, IdentityKind identity, String bindingId, String sessionId) {
    }

    private record Cursor(String upstream, boolean feed) {
    }

    private static final class Round {
        final long read;
        final long startedAt;
        final LinkedHashMap<String, Cursor> cursors = new LinkedHashMap<>(16, 0.75f, true);

        Round(long read, long startedAt) {
            this.read = read;
            this.startedAt = startedAt;
        }
    }
}
