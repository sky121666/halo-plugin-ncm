package cn.sky.music.app;

import cn.sky.music.core.GenerationLabels;
import cn.sky.music.core.model.UserLibraryData;
import cn.sky.music.core.model.UserLibraryManifest;
import cn.sky.music.core.model.UserLibraryNotes;
import cn.sky.music.core.model.UserLibraryPlaylist;
import cn.sky.music.core.model.UserLibraryScratchpad;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * Each shard is immutable. Only the manifest CAS publishes a new revision, its quota usage
 * and the shard pointer together. Readers never discover a staged write by listing it.
 */
final class LibraryShardStore {
    static final String PREFIX = "music-v1-lib-doc-";
    private final ReactiveExtensionClient client;

    LibraryShardStore(ReactiveExtensionClient client) {
        this.client = client;
    }

    static MusicException conflict() {
        return new MusicException(MusicErrorCode.CONFLICT, "Revision conflict");
    }

    static ListOptions ownedBy(String owner) {
        return ListOptions.builder().labelSelector()
            .eq(GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME)
            .eq(GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1)
            .eq(GenerationLabels.LABEL_OWNER_HASH, UserLibraryData.ownerHash(owner))
            .end().build();
    }

    private static boolean active(Extension ext) {
        var md = ext.getMetadata();
        return md != null && md.getDeletionTimestamp() == null && GenerationLabels.isOwnedV1(md.getLabels());
    }

    private <T extends Extension> Mono<T> fetch(Class<T> type, String name, String owner, Function<T, String> key) {
        return client.fetch(type, name).filter(LibraryShardStore::active).map(ext -> {
            if (!owner.equals(key.apply(ext))) {
                throw new MusicException(MusicErrorCode.FORBIDDEN, "Library resource ownership mismatch");
            }
            return ext;
        });
    }

    Mono<UserLibraryManifest> raw(String owner) {
        String hash = UserLibraryData.ownerHash(owner);
        return fetch(UserLibraryManifest.class, UserLibraryManifest.extensionName(hash), owner,
            m -> m.getSpec().getOwnerKey()).map(head -> {
                var spec = head.getSpec();
                // A v1.0.3 clear already invalidated all previous documents. Its marker did
                // not yet contain a generation. Keep that boundary when the user resumes.
                if (spec.isCleared() && spec.getGeneration() == 0) {
                    spec.setGeneration(1);
                    spec.setRevisionFloor(Math.max(spec.getRevisionFloor(), spec.getRevision()));
                }
                return head;
            }).switchIfEmpty(Mono.fromSupplier(() -> UserLibraryManifest.create(owner, hash)));
    }

    Mono<UserLibraryManifest> readable(String owner) {
        return raw(owner).map(head -> {
            if (head.getSpec().isClearing()) throw conflict();
            return head;
        });
    }

    Mono<UserLibraryManifest> read(String owner) {
        return readable(owner).flatMap(manifest -> {
            var spec = manifest.getSpec();
            return spec.getShardRefs() == null ? indexLegacyDocuments(manifest) : Mono.just(manifest);
        });
    }

    private Mono<UserLibraryManifest> indexLegacyDocuments(UserLibraryManifest manifest) {
        var spec = manifest.getSpec();
        String owner = spec.getOwnerKey();
        if (spec.getPlaylists() == null) spec.setPlaylists(new ArrayList<>());
        if (spec.getShardBytes() == null) spec.setShardBytes(new LinkedHashMap<>());
        spec.setShardRefs(new LinkedHashMap<>());
        if (spec.isCleared()) return Mono.just(manifest);
        spec.getShardBytes().clear();
        spec.setScratchpadRevision(0);
        spec.setNotesRevisions(UserLibraryData.emptyNotesRevisions());
        // Legacy locations are deterministic. Adopt surviving pre-index writes only,
        // never staging files from failed concurrent commits.
        return owned(owner).filter(e -> !e.getMetadata().getName().startsWith(PREFIX))
            .doOnNext(ext -> indexLegacy(spec, ext))
            .then(Mono.fromSupplier(() -> {
                // A legacy delete may have removed the document before updating its header.
                // A revision-zero header can also represent a legitimate empty playlist.
                spec.getPlaylists().removeIf(h -> h == null || h.getRevision() > 0
                    && !spec.getShardRefs().containsKey("pl:" + h.getId()));
                if (!spec.getShardRefs().isEmpty()) UserLibraryService.computeAndApplyUsedBytes(spec);
                return manifest;
            }));
    }

    private static void indexLegacy(UserLibraryManifest.Spec index, Extension ext) {
        String key;
        Object content;
        if (ext instanceof UserLibraryPlaylist p) {
            var data = p.getSpec();
            if (data.getId() == null) return;
            key = "pl:" + data.getId();
            content = data;
            var header = index.getPlaylists().stream().filter(h -> data.getId().equals(h.getId()))
                .findFirst().orElseGet(() -> {
                    var h = new UserLibraryManifest.PlaylistHeader();
                    h.setId(data.getId());
                    h.setFavorite("favorites".equals(data.getId()));
                    h.setRank(data.getRank());
                    h.setCreatedAt(data.getUpdatedAt());
                    index.getPlaylists().add(h);
                    return h;
                });
            if (header.getRevision() < data.getRevision() || header.getUpdatedAt() == 0) {
                header.setName(data.getName());
                header.setUpdatedAt(data.getUpdatedAt());
                header.setOrigin(data.getOrigin());
            }
            header.setRevision(data.getRevision());
            header.setTrackCount(data.getEntries() == null ? 0 : data.getEntries().size());
        } else if (ext instanceof UserLibraryScratchpad p) {
            key = "scratchpad";
            content = p.getSpec();
            index.setScratchpadRevision(p.getSpec().getRevision());
        } else if (ext instanceof UserLibraryNotes n) {
            String shard = Integer.toString(n.getSpec().getShard());
            key = "notes:" + shard;
            content = n.getSpec();
            index.getNotesRevisions().put(shard, n.getSpec().getRevision());
        } else {
            return;
        }
        index.getShardRefs().put(key, ext.getMetadata().getName());
        index.getShardBytes().put(key, UserLibraryService.measureJsonBytes(content));
    }

    Flux<Extension> owned(String owner) {
        var opts = ownedBy(owner);
        return Flux.<Extension>concat(
            client.listAll(UserLibraryPlaylist.class, opts, Sort.unsorted())
                .filter(e -> e.getSpec() != null && owner.equals(e.getSpec().getOwnerKey())),
            client.listAll(UserLibraryScratchpad.class, opts, Sort.unsorted())
                .filter(e -> e.getSpec() != null && owner.equals(e.getSpec().getOwnerKey())),
            client.listAll(UserLibraryNotes.class, opts, Sort.unsorted())
                .filter(e -> e.getSpec() != null && owner.equals(e.getSpec().getOwnerKey()))
        ).filter(LibraryShardStore::active);
    }

    Mono<UserLibraryPlaylist> playlist(UserLibraryManifest.Spec spec, String id) {
        return document(spec, "pl:" + id, UserLibraryPlaylist.class, e -> e.getSpec().getOwnerKey())
            .map(p -> {
                if (!id.equals(p.getSpec().getId())) throw conflict();
                return p;
            });
    }

    Mono<UserLibraryScratchpad> scratchpad(UserLibraryManifest.Spec spec) {
        return document(spec, "scratchpad", UserLibraryScratchpad.class, e -> e.getSpec().getOwnerKey());
    }

    Mono<UserLibraryNotes> notes(UserLibraryManifest.Spec spec, int shard) {
        return document(spec, "notes:" + shard, UserLibraryNotes.class, e -> e.getSpec().getOwnerKey())
            .map(n -> {
                if (n.getSpec().getShard() != shard) throw conflict();
                return n;
            });
    }

    private <T extends Extension> Mono<T> document(UserLibraryManifest.Spec spec, String key, Class<T> type,
        Function<T, String> owner) {
        if (spec.isCleared()) return Mono.empty();
        if (spec.getShardRefs() == null) {
            // A single legacy read is a point lookup, even before the first indexed write.
            String hash = UserLibraryData.ownerHash(spec.getOwnerKey());
            String oldName = key.startsWith("pl:") ? UserLibraryPlaylist.extensionName(hash, key.substring(3))
                : key.startsWith("notes:") ? UserLibraryNotes.extensionName(hash, Integer.parseInt(key.substring(6)))
                : UserLibraryScratchpad.extensionName(hash);
            return fetch(type, oldName, spec.getOwnerKey(), owner);
        }
        String name = spec.getShardRefs().get(key);
        if (name == null) return Mono.empty();
        // A reader racing retirement must re-read the index instead of observing an empty playlist.
        return fetch(type, name, spec.getOwnerKey(), owner).switchIfEmpty(Mono.error(conflict()));
    }

    static void pointTo(UserLibraryManifest.Spec spec, String key, Extension fresh) {
        fresh.getMetadata().setName(PREFIX + UUID.randomUUID());
        spec.getShardRefs().put(key, fresh.getMetadata().getName());
    }

    Mono<UserLibraryManifest> commit(UserLibraryManifest head) {
        // Never rebase an already quota-checked change onto a newer manifest.
        var version = head.getMetadata().getVersion();
        return Mono.defer(() -> version == null ? client.create(head) : client.update(head))
            .retryWhen(Retry.max(3).filter(UserLibraryService::isConcurrencyConflict)
                .doBeforeRetryAsync(signal -> raw(head.getSpec().getOwnerKey()).flatMap(current ->
                    Objects.equals(current.getMetadata().getVersion(), version)
                        ? Mono.empty() : Mono.error(conflict())))
                .onRetryExhaustedThrow((spec, signal) -> conflict()));
    }

    <T extends Extension> Mono<Long> publish(UserLibraryManifest head, T fresh, T previous) {
        return client.create(fresh)
            .onErrorMap(UserLibraryService::isConcurrencyConflict, e -> conflict())
            .flatMap(saved -> commit(head)
                .onErrorResume(error -> {
                    // An I/O error can be an acknowledgement lost after a successful CAS.
                    // Never discard the just-published version in that case.
                    String name = saved.getMetadata().getName();
                    return raw(head.getSpec().getOwnerKey()).flatMap(current ->
                        current.getSpec().getShardRefs() != null && current.getSpec().getShardRefs().containsValue(name)
                            ? Mono.just(current) : retire(saved).then(Mono.error(error)));
                })
                .flatMap(committed -> retire(previous).thenReturn(committed.getSpec().getRevision())))
            .timeout(Duration.ofMinutes(2));
    }

    // Only the old writer could leave a final document outside its manifest. Detect an
    // interrupted first write even for clients that only poll status and see an empty library.
    private static boolean missingLegacyDocument(UserLibraryManifest.Spec spec, Extension row) {
        if (row.getMetadata().getName().startsWith(PREFIX)) return false;
        if (row instanceof UserLibraryPlaylist p && p.getSpec().getRevision() > 0) {
            var old = p.getSpec();
            return spec == null || spec.getPlaylists() == null || spec.getPlaylists().stream().noneMatch(h ->
                h != null && Objects.equals(h.getId(), old.getId()) && h.getRevision() >= old.getRevision());
        }
        if (row instanceof UserLibraryScratchpad p) {
            return p.getSpec().getRevision() > (spec == null ? 0 : spec.getScratchpadRevision());
        }
        if (row instanceof UserLibraryNotes n) {
            var versions = spec == null ? null : spec.getNotesRevisions();
            return n.getSpec().getRevision() > (versions == null ? 0 :
                versions.getOrDefault(Integer.toString(n.getSpec().getShard()), 0L));
        }
        return false;
    }

    // Reuse the maintenance scan. Never collect a currently referenced shard, an in-flight
    // upload or a legacy document that has not yet been indexed.
    Mono<Integer> sweepUnreferenced(String owner, List<Extension> rows, Instant now) {
        var scanned = rows.stream().filter(UserLibraryManifest.class::isInstance)
            .map(e -> ((UserLibraryManifest) e).getSpec()).findFirst().orElse(null);
        boolean legacy = scanned == null || scanned.getShardRefs() == null;
        if (legacy && (scanned == null || !scanned.isCleared() && !scanned.isClearing())
            && rows.stream().anyMatch(row -> missingLegacyDocument(scanned, row))) {
            return raw(owner).flatMap(head -> {
                var spec = head.getSpec();
                if (spec.isCleared() || spec.isClearing() || spec.getShardRefs() != null) return Mono.just(0);
                return indexLegacyDocuments(head).flatMap(indexed -> {
                    if (spec.getShardRefs().isEmpty()) return Mono.just(0);
                    spec.setRevision(spec.getRevision() + 1);
                    spec.setUpdatedAt(now.toEpochMilli());
                    UserLibraryService.computeAndApplyUsedBytes(spec);
                    return commit(indexed).thenReturn(0);
                });
            }).onErrorReturn(0);
        }
        var known = legacy ? new HashSet<String>() : new HashSet<>(scanned.getShardRefs().values());
        var cutoff = now.minus(Duration.ofHours(1));
        var candidates = rows.stream()
            .filter(e -> e instanceof UserLibraryPlaylist || e instanceof UserLibraryScratchpad
                || e instanceof UserLibraryNotes)
            .filter(e -> e.getMetadata().getCreationTimestamp() != null
                && e.getMetadata().getCreationTimestamp().isBefore(cutoff))
            .filter(e -> !legacy || e.getMetadata().getName().startsWith(PREFIX))
            .filter(e -> !known.contains(e.getMetadata().getName()))
            .toList();
        if (candidates.isEmpty()) return Mono.just(0);
        return raw(owner).flatMap(current -> {
            var index = current.getSpec();
            if (index.isClearing()) return Mono.just(0);
            var refs = index.getShardRefs();
            return Flux.fromIterable(candidates)
                .filter(e -> refs == null ? e.getMetadata().getName().startsWith(PREFIX)
                    : !refs.containsValue(e.getMetadata().getName()))
                .concatMap(e -> client.delete(e).thenReturn(1).onErrorReturn(0))
                .reduce(0, Integer::sum);
        }).onErrorReturn(0);
    }

    Mono<Void> retire(Extension ext) {
        return ext == null ? Mono.empty() : Mono.defer(() -> client.delete(ext)).then().onErrorResume(e -> Mono.empty());
    }
}
