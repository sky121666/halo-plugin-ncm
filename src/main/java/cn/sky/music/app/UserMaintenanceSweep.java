package cn.sky.music.app;

import cn.sky.music.core.GenerationLabels;
import cn.sky.music.core.model.ClientConfigExtension;
import cn.sky.music.core.model.UserLibraryData;
import cn.sky.music.core.model.UserLibraryManifest;
import cn.sky.music.core.model.UserLibraryNotes;
import cn.sky.music.core.model.UserLibraryPlaylist;
import cn.sky.music.core.model.UserLibraryScratchpad;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Queries;

/**
 * One name-ordered page per type per run. Cursors are only progress hints, never evidence
 * that a user's library is complete. Deleting a row cannot shift the next page past a key.
 */
final class UserMaintenanceSweep {
    private static final Logger log = LoggerFactory.getLogger(UserMaintenanceSweep.class);
    static final int DEFAULT_CONFIG_PAGE_SIZE = 100;
    static final int DEFAULT_MANIFEST_PAGE_SIZE = 100;
    static final int DEFAULT_SHARD_PAGE_SIZE = 200;
    private static final String NAME = "metadata.name";
    private static final int DOCUMENT_BATCH = 16;
    private static final int DELETE_BUDGET = 500;
    private static final int TYPE_SHARE = DELETE_BUDGET / 5;
    private static final int HASH_LENGTH = UserLibraryData.ownerHash("probe").length();
    private static final Pattern HASH_PATTERN = Pattern.compile("[0-9a-f]{" + HASH_LENGTH + "}");
    private final Map<Class<?>, String> after = new ConcurrentHashMap<>();
    private final ReactiveExtensionClient client;
    private final LibraryShardStore store;
    private final int configPageSize;
    private final int manifestPageSize;
    private final int shardPageSize;

    UserMaintenanceSweep(ReactiveExtensionClient client) {
        this(client, DEFAULT_CONFIG_PAGE_SIZE, DEFAULT_MANIFEST_PAGE_SIZE, DEFAULT_SHARD_PAGE_SIZE);
    }

    UserMaintenanceSweep(ReactiveExtensionClient client, int configPageSize, int manifestPageSize,
        int shardPageSize) {
        this.client = client;
        this.store = new LibraryShardStore(client);
        this.configPageSize = configPageSize;
        this.manifestPageSize = manifestPageSize;
        this.shardPageSize = shardPageSize;
    }

    Mono<Integer> run() {
        return Mono.defer(() -> new Round().sweep());
    }

    private final class Round {
        private final Instant now = Instant.now();
        private final Map<String, Mono<Boolean>> orphan = new HashMap<>();
        private final Set<String> referenced = new HashSet<>();
        private final Set<String> checkedHeads = new HashSet<>();
        private int remaining = DELETE_BUDGET;
        private final Map<String, UserLibraryManifest> gone = new LinkedHashMap<>();
        private final List<ClientConfigExtension> configs = new ArrayList<>();
        private final Set<String> incomplete = new HashSet<>();

        Mono<Integer> sweep() {
            return Flux.concat(
                page(ClientConfigExtension.class, configPageSize, this::inspect),
                page(UserLibraryManifest.class, manifestPageSize, this::inspect),
                shards(UserLibraryPlaylist.class, 2), shards(UserLibraryScratchpad.class, 1),
                shards(UserLibraryNotes.class, 0),
                Flux.defer(() -> Flux.fromIterable(gone.values()).concatMap(this::removeEmptyManifest)),
                Flux.defer(() -> Flux.fromIterable(configs)
                    .filter(c -> !incomplete.contains(c.getSpec().getOwnerKey()))
                    .concatMap(this::remove))
            ).reduce(0, Integer::sum);
        }

        private Mono<Integer> inspect(List<? extends Extension> docs) {
            Map<String, List<Extension>> owners = new LinkedHashMap<>();
            for (var doc : docs) {
                if (!active(doc)) continue;
                String owner = ownerKeyOf(doc);
                if (owner == null || owner.isBlank()) continue;
                var labels = doc.getMetadata().getLabels();
                if (doc instanceof ClientConfigExtension config) {
                    if (!"config-user".equals(labels.get(GenerationLabels.LABEL_PURPOSE))) continue;
                    String clientId = config.getSpec().getClient();
                    if (clientId == null || clientId.isBlank()
                        || !ClientConfigExtension.userConfigName(clientId, UserLibraryData.ownerHash(owner))
                            .equals(doc.getMetadata().getName())) continue;
                } else {
                    String hash = labels.get(GenerationLabels.LABEL_OWNER_HASH);
                    String name = doc.getMetadata().getName();
                    String expected = UserLibraryData.ownerHash(owner);
                    if (hash != null && !expected.equals(hash)) continue;
                    String legacyHash = ownerHashFromName(doc.getClass(), name);
                    if (legacyHash != null && !expected.equals(legacyHash)) continue;
                    if (doc instanceof UserLibraryManifest && !name.equals(UserLibraryManifest.extensionName(expected))) continue;
                }
                owners.computeIfAbsent(owner, unused -> new ArrayList<>()).add(doc);
            }
            return Flux.fromIterable(owners.entrySet())
                .concatMap(entry -> orphan.computeIfAbsent(entry.getKey(), key -> isOrphan(key).cache())
                    .flatMap(missing -> process(entry.getKey(), entry.getValue(), missing)))
                .reduce(0, Integer::sum);
        }

        private Mono<Integer> process(String owner, List<Extension> docs, boolean missing) {
            if (docs.getFirst() instanceof UserLibraryManifest head) {
                checkedHeads.add(UserLibraryData.ownerHash(owner));
                if (missing) gone.put(owner, head);
                else if (head.getSpec().getShardRefs() != null) {
                    referenced.addAll(head.getSpec().getShardRefs().values());
                }
                return Mono.just(0);
            }
            if (docs.getFirst() instanceof ClientConfigExtension) {
                if (missing) docs.forEach(d -> configs.add((ClientConfigExtension) d));
                return Mono.just(0);
            }
            if (missing) return Flux.fromIterable(docs).concatMap(this::remove).reduce(0, Integer::sum);

            if (remaining == 0) return Mono.just(0);
            var candidates = new ArrayList<>(docs.subList(0, Math.min(remaining, docs.size())));
            // The store reports successful deletes only. Reserve the worst case so failed
            // attempts cannot exceed the round budget or consume another type's share.
            remaining -= candidates.size();
            // A missing head in this page says nothing about its existence. The store re-reads
            // the current index before any deletion. Legacy rows also need that index to tell
            // an interrupted first write from an already superseded document.
            if (candidates.stream().anyMatch(d -> !d.getMetadata().getName().startsWith(LibraryShardStore.PREFIX))) {
                return store.raw(owner).flatMap(head -> {
                    candidates.add(head);
                    return store.sweepUnreferenced(owner, candidates, now);
                }).onErrorReturn(0);
            }
            return store.sweepUnreferenced(owner, candidates, now);
        }

        // Older names carry the owner hash. Look up an off-page head once to skip its
        // referenced documents. This hint can only skip work, never authorize deletion.
        private Mono<Boolean> needsBody(Class<?> type, String name) {
            if (referenced.contains(name)) return Mono.just(false);
            String hash = ownerHashFromName(type, name);
            if (hash == null || !checkedHeads.add(hash)) return Mono.just(true);
            return client.fetch(UserLibraryManifest.class, UserLibraryManifest.extensionName(hash))
                .filter(UserMaintenanceSweep::active)
                .flatMap(head -> inspect(List.of(head)))
                .then(Mono.fromSupplier(() -> !referenced.contains(name)))
                .onErrorReturn(true);
        }

        private <E extends Extension> Mono<Integer> shards(Class<E> type, int laterTypes) {
            // Limit the page itself. Advancing over an unprocessed suffix can starve the
            // same keys forever when earlier deletes consistently fail.
            return scan(type, opts -> {
                int reserve = laterTypes * TYPE_SHARE + Math.min(TYPE_SHARE, configs.size())
                    + Math.min(TYPE_SHARE, gone.size());
                int size = Math.min(shardPageSize, Math.max(TYPE_SHARE, remaining - reserve));
                return client.listNamesBy(type, opts, request(size))
                    .map(result -> ScanPage.from(result, Function.identity()));
            }, names -> Flux.fromIterable(names)
                    .filterWhen(name -> needsBody(type, name))
                    // Finish the metadata pass before any asynchronous writes touch round state.
                    .collectList()
                    .flatMap(unknown -> Flux.fromIterable(unknown)
                        .buffer(DOCUMENT_BATCH)
                        .concatMap(batch -> bodies(type, batch).flatMap(this::inspect), 1)
                        .reduce(0, Integer::sum)));
        }

        private <E extends Extension> Mono<List<E>> bodies(Class<E> type, List<String> batch) {
            return client.listBy(type, ListOptions.builder(ownedOptions(null))
                    .andQuery(Queries.in(NAME, new ArrayList<Object>(batch))).build(), request(batch.size()))
                .map(ListResult::getItems)
                // Isolate unreadable rows within this batch. Retry them after cursor wrap.
                .onErrorResume(error -> readableRows(type, batch));
        }

        private Mono<Integer> removeEmptyManifest(UserLibraryManifest head) {
            if (remaining <= Math.min(TYPE_SHARE, configs.size())
                || incomplete.contains(head.getSpec().getOwnerKey())) return Mono.just(0);
            var options = LibraryShardStore.ownedBy(head.getSpec().getOwnerKey());
            return Flux.concat(
                client.listNamesBy(UserLibraryPlaylist.class, options, request(1)),
                client.listNamesBy(UserLibraryScratchpad.class, options, request(1)),
                client.listNamesBy(UserLibraryNotes.class, options, request(1))
            ).any(page -> !page.getItems().isEmpty())
                .onErrorReturn(true)
                .flatMap(remains -> {
                    if (!remains) return remove(head);
                    incomplete.add(head.getSpec().getOwnerKey());
                    return Mono.just(0);
                });
        }

        private Mono<Integer> remove(Extension row) {
            if (remaining == 0) return Mono.just(0);
            remaining--;
            return Mono.defer(() -> client.delete(row)).thenReturn(1)
                .doOnError(error -> incomplete.add(ownerKeyOf(row))).onErrorReturn(0);
        }
    }

    private Mono<Boolean> isOrphan(String owner) {
        int sep = owner.lastIndexOf('#');
        if (sep <= 0) return Mono.empty();
        Instant created;
        try {
            created = Instant.parse(owner.substring(sep + 1));
        } catch (DateTimeParseException malformed) {
            return Mono.empty();
        }
        String username = owner.substring(0, sep);
        return client.fetch(User.class, username)
            .singleOptional()
            .flatMap(record -> {
                if (record.isEmpty()) return Mono.just(true);
                var md = record.get().getMetadata();
                if (md == null || !username.equals(md.getName())) return Mono.empty();
                if (md.getDeletionTimestamp() != null) return Mono.just(true);
                if (md.getCreationTimestamp() == null) return Mono.empty();
                return Mono.just(!created.equals(md.getCreationTimestamp()));
            })
            .onErrorResume(error -> Mono.empty());
    }

    // Keep the cursor separate from the decoded rows. Even an unreadable page must
    // advance to the next set of names and be retried after wraparound.
    private record ScanPage<T>(List<T> items, String next) {
        static <T> ScanPage<T> from(ListResult<T> result, Function<T, String> name) {
            var items = result.getItems();
            return new ScanPage<>(items, result.hasNext() && !items.isEmpty() ? name.apply(items.getLast()) : null);
        }
    }

    private <E extends Extension> Mono<List<E>> readableRows(Class<E> type, List<String> names) {
        return Flux.fromIterable(names)
            .concatMap(name -> client.fetch(type, name).onErrorResume(failure -> Mono.empty()))
            .collectList();
    }

    private <E extends Extension> Mono<Integer> page(Class<E> type, int size,
        Function<List<E>, Mono<Integer>> inspect) {
        return scan(type, opts -> client.listBy(type, opts, request(size))
            .map(result -> ScanPage.from(result, row -> row.getMetadata().getName()))
            .onErrorResume(error -> client.listNamesBy(type, opts, request(size))
                .map(result -> ScanPage.from(result, Function.identity()))
                .flatMap(names -> readableRows(type, names.items())
                    .map(rows -> new ScanPage<>(rows, names.next())))), inspect);
    }

    private <T> Mono<Integer> scan(Class<?> type, Function<ListOptions, Mono<ScanPage<T>>> load,
        Function<List<T>, Mono<Integer>> inspect) {
        return Mono.defer(() -> {
            var options = ownedOptions(type == ClientConfigExtension.class ? "config-user" : null);
            var cursor = after.get(type);
            if (cursor != null) {
                options = ListOptions.builder(options).andQuery(Queries.greaterThan(NAME, cursor)).build();
            }
            return load.apply(options).flatMap(page -> inspect.apply(page.items()).doOnSuccess(n -> {
                if (page.next() == null) after.remove(type);
                else after.put(type, page.next());
            }));
        }).onErrorResume(error -> {
            log.warn("[music-v1] Cannot scan {} ({})", type.getSimpleName(), error.getClass().getSimpleName());
            return Mono.just(0);
        });
    }

    private static PageRequestImpl request(int size) {
        return PageRequestImpl.of(1, size, Sort.by(NAME).ascending());
    }

    private static ListOptions ownedOptions(String purpose) {
        var labels = ListOptions.builder().labelSelector()
            .eq(GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME)
            .eq(GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1);
        if (purpose != null) {
            labels.eq(GenerationLabels.LABEL_PURPOSE, purpose);
        }
        return labels.end().build();
    }

    private static boolean active(Extension ext) {
        var md = ext.getMetadata();
        return md != null && md.getDeletionTimestamp() == null
            && GenerationLabels.isOwnedV1(md.getLabels());
    }

    static String ownerHashFromName(Class<?> type, String name) {
        String prefix = null;
        if (type == UserLibraryPlaylist.class) {
            prefix = "music-v1-lib-pl-";
        } else if (type == UserLibraryNotes.class) {
            prefix = "music-v1-lib-notes-";
        } else if (type == UserLibraryScratchpad.class) {
            prefix = "music-v1-lib-pad-";
        }
        if (prefix == null || name == null || !name.startsWith(prefix)) {
            return null;
        }
        int end = prefix.length() + HASH_LENGTH;
        if (name.length() < end) {
            return null;
        }
        String hash = name.substring(prefix.length(), end);
        if (!HASH_PATTERN.matcher(hash).matches()) {
            return null;
        }
        return name.length() == end || name.charAt(end) == '-' ? hash : null;
    }

    private static String ownerKeyOf(Extension ext) {
        if (ext instanceof ClientConfigExtension config) {
            return config.getSpec() == null ? null : config.getSpec().getOwnerKey();
        }
        if (ext instanceof UserLibraryManifest manifest) {
            return manifest.getSpec() == null ? null : manifest.getSpec().getOwnerKey();
        }
        if (ext instanceof UserLibraryPlaylist playlist) {
            return playlist.getSpec() == null ? null : playlist.getSpec().getOwnerKey();
        }
        if (ext instanceof UserLibraryScratchpad scratchpad) {
            return scratchpad.getSpec() == null ? null : scratchpad.getSpec().getOwnerKey();
        }
        if (ext instanceof UserLibraryNotes notes) {
            return notes.getSpec() == null ? null : notes.getSpec().getOwnerKey();
        }
        return null;
    }
}
