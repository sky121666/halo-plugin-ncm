package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.GenerationLabels;
import cn.sky.music.core.model.ClientConfigExtension;
import cn.sky.music.core.model.UserLibraryData;
import cn.sky.music.core.model.UserLibraryManifest;
import cn.sky.music.core.model.UserLibraryNotes;
import cn.sky.music.core.model.UserLibraryPlaylist;
import cn.sky.music.core.model.UserLibraryScratchpad;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * {@link UserMaintenanceSweep} 的分页边界、失败重试、最终覆盖与读量回归。
 */
class UserMaintenanceSweepTest {

    private static final Instant NOW = Instant.now().minusSeconds(86400);

    private FakeExtensionClient fake;

    @BeforeEach
    void setUp() {
        fake = new FakeExtensionClient();
    }

    @Test
    void incrementalPagesEventuallyCleanOrphansAndKeepActiveOwners() {
        int active = 4;
        int orphan = 5;
        for (int i = 0; i < active; i++) {
            String owner = "alive" + i + "#" + NOW;
            createUser("alive" + i, NOW);
            seedIndexedLibrary(owner, 2);
        }
        for (int i = 0; i < orphan; i++) {
            seedIndexedLibrary("gone" + i + "#" + NOW, 2);
        }

        var sweep = sweep(2, 3, 4);
        fake.resetStats();
        for (int round = 0; round < 40 && anyOrphanRemains(orphan); round++) {
            sweep.run().block();
        }

        assertThat(anyOrphanRemains(orphan)).isFalse();
        for (int i = 0; i < active; i++) {
            assertLibraryExists("alive" + i + "#" + NOW, true);
        }
        // 不再整表 listAll；每轮只读有限页。
        assertThat(fake.stats().listAllCalls()).isZero();
        assertThat(fake.stats().listAllRows()).isZero();
        assertThat(fake.stats().pagedRows()).isPositive();
    }

    @Test
    void oneShardPageNeverDeletesReferencedOrFreshShards() {
        String owner = "alice#" + NOW;
        createUser("alice", NOW);
        String hash = UserLibraryData.ownerHash(owner);
        var head = UserLibraryManifest.create(owner, hash);
        head.getSpec().setRevision(1);
        var a = playlist(owner, hash, "a", "Current", NOW.minusSeconds(7200));
        head.getSpec().setShardRefs(new LinkedHashMap<>(Map.of("pl:a", a.getMetadata().getName())));
        fake.client().create(head).block();
        fake.client().create(a).block();
        var stale = playlist(owner, hash, "b", "Abandoned", NOW.minusSeconds(7200));
        fake.client().create(stale).block();
        var inFlight = playlist(owner, hash, "c", "Writing", Instant.now());
        fake.client().create(inFlight).block();

        var sweep = sweep(10, 10, 1);
        boolean removed = false;
        for (int round = 0; round < 12; round++) {
            sweep.run().block();
            assertThat(fake.existsRaw(UserLibraryPlaylist.class, a.getMetadata().getName())).isTrue();
            assertThat(fake.existsRaw(UserLibraryPlaylist.class, inFlight.getMetadata().getName())).isTrue();
            if (!fake.existsRaw(UserLibraryPlaylist.class, stale.getMetadata().getName())) {
                removed = true;
            }
        }
        assertThat(removed).as("老旧未引用分片最终应被回收").isTrue();
        assertThat(fake.existsRaw(UserLibraryPlaylist.class, inFlight.getMetadata().getName()))
            .as("不足一小时的在途分片必须保留").isTrue();
    }

    @Test
    void failedShardDeleteKeepsManifestAndRetriesOnNextSweep() {
        String owner = "gone#" + NOW;
        seedIndexedLibrary(owner, 0);
        String hash = UserLibraryData.ownerHash(owner);
        String playlistName = UserLibraryPlaylist.extensionName(hash, "favorites");
        fake.failDeletes(UserLibraryPlaylist.class, playlistName, 1);

        var sweep = sweep(10, 10, 10);
        sweep.run().block();

        // 分片删除失败时清单与配置必须保留，作为下一轮的重试入口。
        assertThat(fake.existsRaw(UserLibraryManifest.class,
            UserLibraryManifest.extensionName(hash))).isTrue();
        assertThat(fake.existsRaw(ClientConfigExtension.class,
            ClientConfigExtension.userConfigName("folia", hash))).isTrue();
        assertThat(fake.existsRaw(UserLibraryPlaylist.class, playlistName)).isTrue();

        sweep.run().block();
        sweep.run().block();

        assertLibraryExists(owner, false);
    }

    @Test
    void sweepReadsBoundedPagesInsteadOfFullTables() {
        int owners = 120;
        for (int i = 0; i < owners; i++) {
            String owner = "user" + i + "#" + NOW;
            createUser("user" + i, NOW);
            seedIndexedLibrary(owner, 40);
        }

        var sweep = sweep(
            UserMaintenanceSweep.DEFAULT_CONFIG_PAGE_SIZE,
            UserMaintenanceSweep.DEFAULT_MANIFEST_PAGE_SIZE,
            UserMaintenanceSweep.DEFAULT_SHARD_PAGE_SIZE);
        fake.resetStats();
        sweep.run().block();

        var stats = fake.stats();
        assertThat(stats.listAllCalls()).as("维护任务不再整表 listAll").isZero();
        assertThat(stats.listAllRows()).isZero();
        assertThat(stats.pagedRows())
            .as("每轮最多读取一页配置 + 一页清单")
            .isLessThanOrEqualTo(UserMaintenanceSweep.DEFAULT_CONFIG_PAGE_SIZE
                + UserMaintenanceSweep.DEFAULT_MANIFEST_PAGE_SIZE);
        assertThat(stats.pagedNameRows())
            .as("每轮每类分片名最多一页")
            .isLessThanOrEqualTo(3L * UserMaintenanceSweep.DEFAULT_SHARD_PAGE_SIZE);
        assertThat(fake.fullRowsRead(UserLibraryPlaylist.class))
            .as("已引用分片不需要读取正文")
            .isZero();
        assertThat(fake.fullRowsRead(UserLibraryScratchpad.class)).isZero();
        assertThat(fake.fullRowsRead(UserLibraryNotes.class)).isZero();
        assertThat(fake.fullRowsRead(UserLibraryManifest.class))
            .as("只读取一页清单 + 分片页解析所需 owner 头")
            .isLessThanOrEqualTo((long) owners + UserMaintenanceSweep.DEFAULT_MANIFEST_PAGE_SIZE);
        // 旧实现每轮读 5 张表共 600 份对象（含 120 份歌单正文）；新实现只读 100 份配置 +
        // 120 份清单，其余分片只读名称，明显低于 3 张表各 120 份的 360 份。
        assertThat(fake.fullRowsRead(ClientConfigExtension.class)
            + fake.fullRowsRead(UserLibraryManifest.class)
            + fake.fullRowsRead(UserLibraryPlaylist.class))
            .isLessThan(owners * 3L);
        // 无人写入时下一轮仍只读下一页，不产生删除。
        assertThat(sweep.run().block()).isZero();
    }

    @Test
    void revisitsFailedShardUntilDeleteSucceeds() {
        String owner = "gone#" + NOW;
        seedIndexedLibrary(owner, 0);
        String hash = UserLibraryData.ownerHash(owner);
        fake.failDeletes(UserLibraryPlaylist.class,
            UserLibraryPlaylist.extensionName(hash, "favorites"), 3);

        var sweep = sweep(10, 10, 10);
        for (int round = 0; round < 3; round++) {
            sweep.run().block();
            assertThat(fake.existsRaw(UserLibraryManifest.class,
                UserLibraryManifest.extensionName(hash))).as("失败重试期间清单必须保留").isTrue();
        }
        for (int round = 0; round < 6 && libraryExists(owner); round++) {
            sweep.run().block();
        }
        assertLibraryExists(owner, false);
    }

    @Test
    void recreatedSameNameUserKeepsNewGenerationAndRemovesOld() {
        Instant newer = NOW.plusSeconds(3600);
        createUser("bob", newer);
        seedIndexedLibrary("bob#" + NOW, 0);
        seedIndexedLibrary("bob#" + newer, 0);

        var sweep = sweep(2, 2, 2);
        for (int round = 0; round < 30 && libraryExists("bob#" + NOW); round++) {
            sweep.run().block();
        }
        assertLibraryExists("bob#" + NOW, false);
        assertLibraryExists("bob#" + newer, true);
    }

    @Test
    void oldStagedShardWithoutManifestIsReclaimedButFreshUploadKept() {
        String owner = "carol#" + NOW;
        createUser("carol", NOW);
        String hash = UserLibraryData.ownerHash(owner);
        var stale = UserLibraryPlaylist.create(owner, hash, "stale");
        stale.getMetadata().setName(LibraryShardStore.PREFIX + "stale");
        stale.getMetadata().setCreationTimestamp(Instant.now().minusSeconds(7200));
        fake.client().create(stale).block();
        var fresh = UserLibraryPlaylist.create(owner, hash, "fresh");
        fresh.getMetadata().setName(LibraryShardStore.PREFIX + "fresh");
        fresh.getMetadata().setCreationTimestamp(Instant.now());
        fake.client().create(fresh).block();

        var sweep = sweep(10, 10, 10);
        sweep.run().block();

        assertThat(fake.existsRaw(UserLibraryPlaylist.class, LibraryShardStore.PREFIX + "stale")).isFalse();
        assertThat(fake.existsRaw(UserLibraryPlaylist.class, LibraryShardStore.PREFIX + "fresh")).isTrue();
        assertThat(fake.existsRaw(UserLibraryManifest.class,
            UserLibraryManifest.extensionName(hash))).as("在途首写不应被补登记").isFalse();
    }

    @Test
    void orphanShardWithoutOwnerHashLabelIsStillRemoved() {
        String owner = "gone#" + NOW;
        String hash = UserLibraryData.ownerHash(owner);
        var shard = UserLibraryPlaylist.create(owner, hash, "favorites");
        shard.getMetadata().getLabels().remove(GenerationLabels.LABEL_OWNER_HASH);
        fake.client().create(shard).block();

        var sweep = sweep(10, 10, 10);
        sweep.run().block();

        assertThat(fake.existsRaw(UserLibraryPlaylist.class, shard.getMetadata().getName())).isFalse();
    }

    @Test
    void configOnlyOrphanIsRemoved() {
        String owner = "gone#" + NOW;
        String hash = UserLibraryData.ownerHash(owner);
        fake.client().create(ClientConfigExtension.create(
            ClientConfigExtension.userConfigName("folia", hash), "folia", owner)).block();

        var sweep = sweep(10, 10, 10);
        sweep.run().block();

        assertThat(fake.existsRaw(ClientConfigExtension.class,
            ClientConfigExtension.userConfigName("folia", hash))).isFalse();
    }

    @Test
    void massOrphanDeletionIsBudgetedPerSweep() {
        int owners = 120;
        for (int i = 0; i < owners; i++) {
            seedIndexedLibrary("bulk" + i + "#" + NOW, 0);
        }
        var sweep = sweep(100, 100, 200);

        int first = sweep.run().block();
        assertThat(first).as("单轮删除量受预算约束").isLessThanOrEqualTo(500);
        assertThat(first).as("不应在一轮内删完 600 个对象").isLessThan(owners * 5);

        for (int round = 0; round < 30 && anyOrphanRemains(owners, "bulk"); round++) {
            sweep.run().block();
        }
        assertThat(anyOrphanRemains(owners, "bulk")).isFalse();
    }

    @Test
    void clearedLibraryStillReclaimsOldStagingWithoutResurrection() {
        String owner = "carol#" + NOW;
        createUser("carol", NOW);
        String hash = UserLibraryData.ownerHash(owner);
        var head = UserLibraryManifest.create(owner, hash);
        head.getSpec().setRevision(7);
        head.getSpec().setCleared(true);
        fake.client().create(head).block();
        var stale = UserLibraryPlaylist.create(owner, hash, "stale");
        stale.getMetadata().setName(LibraryShardStore.PREFIX + "stale");
        stale.getMetadata().setCreationTimestamp(Instant.now().minusSeconds(7200));
        fake.client().create(stale).block();

        var sweep = sweep(10, 10, 10);
        sweep.run().block();

        assertThat(fake.existsRaw(UserLibraryPlaylist.class, LibraryShardStore.PREFIX + "stale")).isFalse();
        var marker = fake.client().fetch(UserLibraryManifest.class,
            UserLibraryManifest.extensionName(hash)).block();
        assertThat(marker).isNotNull();
        assertThat(marker.getSpec().isCleared()).isTrue();
        assertThat(marker.getSpec().getShardRefs()).isNull();
    }

    @Test
    void ownerHashParserRejectsMalformedBoundaries() {
        String hash = UserLibraryData.ownerHash("alice#" + NOW);
        assertThat(UserMaintenanceSweep.ownerHashFromName(UserLibraryPlaylist.class,
            UserLibraryPlaylist.extensionName(hash, "favorites"))).isEqualTo(hash);
        assertThat(UserMaintenanceSweep.ownerHashFromName(UserLibraryNotes.class,
            UserLibraryNotes.extensionName(hash, 3))).isEqualTo(hash);
        assertThat(UserMaintenanceSweep.ownerHashFromName(UserLibraryScratchpad.class,
            UserLibraryScratchpad.extensionName(hash))).isEqualTo(hash);
        assertThat(UserMaintenanceSweep.ownerHashFromName(UserLibraryPlaylist.class,
            "music-v1-lib-pl-" + hash)).isEqualTo(hash);
        assertThat(UserMaintenanceSweep.ownerHashFromName(UserLibraryPlaylist.class,
            "music-v1-lib-doc-" + hash)).isNull();
        assertThat(UserMaintenanceSweep.ownerHashFromName(UserLibraryPlaylist.class,
            "music-v1-lib-pl-" + hash.toUpperCase() + "-x")).isNull();
        assertThat(UserMaintenanceSweep.ownerHashFromName(UserLibraryPlaylist.class,
            "music-v1-lib-pl-short-x")).isNull();
    }

    @Test
    void uuidShardsInScannedManifestsRequireNoBodyReads() {
        createUser("reader", NOW);
        String owner = "reader#" + NOW;
        var head = UserLibraryManifest.create(owner, UserLibraryData.ownerHash(owner));
        head.getSpec().setShardRefs(new LinkedHashMap<>());
        for (int i = 0; i < 60; i++) {
            var doc = playlist(owner, UserLibraryData.ownerHash(owner), "song" + i, "Saved", NOW);
            LibraryShardStore.pointTo(head.getSpec(), "pl:song" + i, doc);
            fake.client().create(doc).block();
        }
        fake.client().create(head).block();
        var sweep = sweep(2, 2, 20);
        for (int i = 0; i < 3; i++) {
            fake.resetStats();
            assertThat(sweep.run().block()).isZero();
            assertThat(fake.stats().pagedNameRows()).isEqualTo(20);
            assertThat(fake.fullRowsRead(UserLibraryPlaylist.class)).isZero();
            assertThat(fake.fullRowsRead(UserLibraryManifest.class)).isOne();
        }
    }

    @Test
    void batchesUnknownShardBodiesAndRechecksOwnersOutsideTheManifestPage() {
        var retained = new ArrayList<String>();
        var expired = new ArrayList<String>();
        for (int i = 0; i < 4; i++) {
            createUser("owner" + i, NOW);
            String owner = "owner" + i + "#" + NOW;
            String hash = UserLibraryData.ownerHash(owner);
            var head = UserLibraryManifest.create(owner, hash);
            head.getSpec().setShardRefs(new LinkedHashMap<>());
            for (int j = 0; j < 30; j++) {
                var doc = playlist(owner, hash, "list" + j, "Saved", j % 3 == 1 ? Instant.now() : NOW);
                // Interleave owners in name order. Each page includes off-page owners,
                // committed pointers, in-flight uploads and stale staging rows.
                String name = LibraryShardStore.PREFIX + String.format("%04d", j * 4 + i);
                doc.getMetadata().setName(name);
                if (j % 3 == 0) head.getSpec().getShardRefs().put("pl:list" + j, name);
                (j % 3 == 2 ? expired : retained).add(name);
                fake.client().create(doc).block();
            }
            fake.client().create(head).block();
        }
        var sweep = sweep(2, 2, 40);
        for (int round = 0; round < 3; round++) {
            fake.resetStats();
            sweep.run().block();
            assertThat(fake.stats().pagedNameRows()).isEqualTo(40);
            assertThat(fake.stats().pagedRows()).isBetween(30L, 42L);
            assertThat(fake.fullRowsRead(UserLibraryManifest.class)).isLessThanOrEqualTo(14);
            assertThat(fake.stats().listAllCalls()).isZero();
        }
        retained.forEach(name -> assertThat(fake.existsRaw(UserLibraryPlaylist.class, name)).isTrue());
        expired.forEach(name -> assertThat(fake.existsRaw(UserLibraryPlaylist.class, name)).isFalse());
    }

    @Test
    void orphanLargerThanOnePageKeepsItsManifestUntilTheLastShardIsGone() {
        String owner = "former#" + NOW;
        String hash = UserLibraryData.ownerHash(owner);
        var head = UserLibraryManifest.create(owner, hash);
        head.getSpec().setShardRefs(new LinkedHashMap<>());
        for (int i = 0; i < 5; i++) {
            var doc = playlist(owner, hash, "list" + i, "Old", NOW);
            LibraryShardStore.pointTo(head.getSpec(), "pl:list" + i, doc);
            fake.client().create(doc).block();
        }
        fake.client().create(head).block();
        var sweep = sweep(2, 2, 2);
        for (int i = 0; i < 2; i++) {
            assertThat(sweep.run().block()).isEqualTo(2);
            assertThat(fake.existsRaw(UserLibraryManifest.class, head.getMetadata().getName())).isTrue();
        }
        assertThat(sweep.run().block()).isEqualTo(2);
        assertThat(fake.existsRaw(UserLibraryManifest.class, head.getMetadata().getName())).isFalse();
        assertThat(fake.stats().listAllCalls()).isZero();
    }

    @Test
    void inconsistentOwnerOrMissingGenerationCannotAuthorizeRemoval() {
        var mismatched = playlist("removed#" + NOW, UserLibraryData.ownerHash("other#" + NOW),
            "mismatch", "Keep", NOW);
        var malformed = playlist("removed#bad", UserLibraryData.ownerHash("removed#bad"), "bad", "Keep", NOW);
        fake.client().create(mismatched).block();
        fake.client().create(malformed).block();
        assertThat(sweep(10, 10, 10).run().block()).isZero();
        assertThat(fake.existsRaw(UserLibraryPlaylist.class, mismatched.getMetadata().getName())).isTrue();
        assertThat(fake.existsRaw(UserLibraryPlaylist.class, malformed.getMetadata().getName())).isTrue();
    }

    @Test
    void inconsistentConfigNameCannotAuthorizeRemoval() {
        createUser("live", NOW);
        String name = ClientConfigExtension.userConfigName("folia", UserLibraryData.ownerHash("live#" + NOW));
        fake.client().create(ClientConfigExtension.create(name, "folia", "gone#" + NOW)).block();
        assertThat(sweep(1, 1, 1).run().block()).isZero();
        assertThat(fake.existsRaw(ClientConfigExtension.class, name)).isTrue();
    }

    @Test
    void unreadableConfigPageDoesNotHideLaterOwnersAndIsRetriedAfterWrap() {
        var names = new ArrayList<String>();
        for (int i = 0; i < 3; i++) {
            String owner = "inactive" + i + "#" + NOW;
            String name = ClientConfigExtension.userConfigName("folia", UserLibraryData.ownerHash(owner));
            fake.client().create(ClientConfigExtension.create(name, "folia", owner)).block();
            names.add(name);
        }
        names.sort(String::compareTo);
        var broken = new AtomicBoolean(true);
        var client = intercept((method, args, result) -> {
            if (broken.get() && args[0] == ClientConfigExtension.class) {
                if (method.equals("listBy")) return Mono.error(new IllegalStateException());
                if (method.equals("fetch") && names.getFirst().equals(args[1])) {
                    return Mono.error(new IllegalStateException());
                }
            }
            return result;
        });
        var sweep = new UserMaintenanceSweep(client, 1, 1, 1);
        assertThat(sweep.run().block()).isZero();
        assertThat(sweep.run().block()).isOne();
        assertThat(sweep.run().block()).isOne();
        assertThat(fake.existsRaw(ClientConfigExtension.class, names.getFirst())).isTrue();
        broken.set(false);
        assertThat(sweep.run().block()).isOne();
    }

    @Test
    void unreadableBodyDoesNotBlockItsBatchOrLaterPagesAndIsRetriedAfterWrap() {
        String owner = "gone#" + NOW;
        for (int i = 0; i < 35; i++) {
            var row = playlist(owner, UserLibraryData.ownerHash(owner), "p" + i, "Old", NOW);
            row.getMetadata().setName(LibraryShardStore.PREFIX + (100 + i));
            fake.client().create(row).block();
        }
        var broken = new AtomicBoolean(true);
        String bad = LibraryShardStore.PREFIX + "100";
        var client = intercept((method, args, result) -> {
            if (broken.get() && args[0] == UserLibraryPlaylist.class) {
                if (method.equals("listBy")) {
                    return result.flatMap(page -> ((ListResult<?>) page).getItems()
                        .stream().anyMatch(item -> bad.equals(((UserLibraryPlaylist) item).getMetadata().getName()))
                            ? Mono.error(new IllegalStateException()) : Mono.just(page));
                }
                if (method.equals("fetch") && bad.equals(args[1])) return Mono.error(new IllegalStateException());
            }
            return result;
        });
        var sweep = new UserMaintenanceSweep(client, 1, 1, 32);
        assertThat(sweep.run().block()).isEqualTo(31);
        assertThat(sweep.run().block()).isEqualTo(3);
        assertThat(fake.existsRaw(UserLibraryPlaylist.class, bad)).isTrue();
        broken.set(false);
        assertThat(sweep.run().block()).isOne();
    }

    @Test
    void secondSweepAndPublicationBetweenNameAndBodyReadsKeepNewReference() {
        String owner = "live#" + NOW;
        createUser("live", NOW);
        String hash = UserLibraryData.ownerHash(owner);
        var head = UserLibraryManifest.create(owner, hash);
        head.getSpec().setShardRefs(new LinkedHashMap<>());
        var doc = playlist(owner, hash, "a", "Current", NOW);
        doc.getMetadata().setName(LibraryShardStore.PREFIX + "published");
        fake.client().create(doc).block();
        var saved = fake.client().create(head).block();
        var gate = Sinks.<Void>one();
        var first = new UserMaintenanceSweep(intercept((method, args, result) ->
            method.equals("listBy") && args[0] == UserLibraryPlaylist.class
                ? gate.asMono().then(result) : result), 1, 1, 1).run().toFuture();
        assertThat(first).isNotDone();
        saved.getSpec().getShardRefs().put("pl:a", doc.getMetadata().getName());
        fake.client().update(saved).block();
        assertThat(sweep(1, 1, 1).run().block()).isZero();
        gate.tryEmitEmpty();
        assertThat(first).isCompletedWithValue(0);
        assertThat(fake.existsRaw(UserLibraryPlaylist.class, doc.getMetadata().getName())).isTrue();
    }

    @Test
    void persistentFailuresCannotStarveLaterNoteKeysOrConfigOnlyOwners() {
        for (int i = 0; i < 200; i++) {
            String owner = "gone" + i + "#" + NOW;
            String hash = UserLibraryData.ownerHash(owner);
            var playlist = UserLibraryPlaylist.create(owner, hash, "favorites");
            var pad = UserLibraryScratchpad.create(owner, hash);
            var notes = UserLibraryNotes.create(owner, hash, 0);
            notes.getMetadata().setName(LibraryShardStore.PREFIX + (1000 + i));
            fake.client().create(playlist).block();
            fake.client().create(pad).block();
            fake.client().create(notes).block();
            fake.failDeletes(UserLibraryPlaylist.class, playlist.getMetadata().getName(), 5);
            fake.failDeletes(UserLibraryScratchpad.class, pad.getMetadata().getName(), 5);
            if (i < 100) fake.failDeletes(UserLibraryNotes.class, notes.getMetadata().getName(), 5);
        }
        String owner = "config#" + NOW;
        String name = ClientConfigExtension.userConfigName("folia", UserLibraryData.ownerHash(owner));
        fake.client().create(ClientConfigExtension.create(name, "folia", owner)).block();
        var attempts = new AtomicInteger();
        var sweep = new UserMaintenanceSweep(intercept((method, args, result) ->
            method.equals("delete") ? result.doOnSubscribe(s -> attempts.incrementAndGet()) : result));
        int deleted = 0;
        for (int i = 0; i < 3; i++) {
            attempts.set(0);
            deleted += sweep.run().block();
            assertThat(attempts.get()).isLessThanOrEqualTo(500);
        }
        assertThat(deleted).isEqualTo(101);
        assertThat(fake.existsRaw(ClientConfigExtension.class, name)).isFalse();
    }

    @Test
    void failedUserLookupIsUnknownForTheWholeRoundAndDoesNotBlockOtherOwners() {
        String live = "live#" + NOW;
        String gone = "gone#" + NOW;
        createUser("live", NOW);
        seedIndexedLibrary(live, 40);
        seedIndexedLibrary(gone, 40);
        var reads = new AtomicInteger();
        var sweep = new UserMaintenanceSweep(intercept((method, args, result) -> {
            if (method.equals("fetch") && args[0] == User.class && args[1].equals("live")
                && reads.incrementAndGet() == 1) return Mono.error(new IllegalStateException());
            return result;
        }));
        assertThat(sweep.run().block()).isEqualTo(5);
        assertThat(reads.get()).isOne();
        assertLibraryExists(live, true);
        assertLibraryExists(gone, false);
        assertThat(sweep.run().block()).isZero();
        assertThat(reads.get()).isEqualTo(2);
        assertLibraryExists(live, true);
    }

    @FunctionalInterface
    private interface Interceptor {
        Mono<?> apply(String method, Object[] args, Mono<?> result);
    }

    private ReactiveExtensionClient intercept(Interceptor interceptor) {
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) ->
                interceptor.apply(method.getName(), args, (Mono<?>) method.invoke(fake.client(), args)));
    }

    private UserMaintenanceSweep sweep(int configPage, int manifestPage, int shardPage) {
        return new UserMaintenanceSweep(fake.client(), configPage, manifestPage, shardPage);
    }

    private boolean anyOrphanRemains(int count) {
        return anyOrphanRemains(count, "gone");
    }

    private boolean anyOrphanRemains(int count, String prefix) {
        for (int i = 0; i < count; i++) {
            if (libraryExists(prefix + i + "#" + NOW)) {
                return true;
            }
        }
        return false;
    }

    private boolean libraryExists(String ownerKey) {
        String hash = UserLibraryData.ownerHash(ownerKey);
        return fake.existsRaw(ClientConfigExtension.class,
            ClientConfigExtension.userConfigName("folia", hash))
            || fake.existsRaw(UserLibraryManifest.class, UserLibraryManifest.extensionName(hash))
            || fake.existsRaw(UserLibraryPlaylist.class,
                UserLibraryPlaylist.extensionName(hash, "favorites"))
            || fake.existsRaw(UserLibraryScratchpad.class,
                UserLibraryScratchpad.extensionName(hash))
            || fake.existsRaw(UserLibraryNotes.class, UserLibraryNotes.extensionName(hash, 0));
    }

    private void assertLibraryExists(String ownerKey, boolean expected) {
        String hash = UserLibraryData.ownerHash(ownerKey);
        assertThat(fake.existsRaw(ClientConfigExtension.class,
            ClientConfigExtension.userConfigName("folia", hash))).isEqualTo(expected);
        assertThat(fake.existsRaw(UserLibraryManifest.class,
            UserLibraryManifest.extensionName(hash))).isEqualTo(expected);
        assertThat(fake.existsRaw(UserLibraryPlaylist.class,
            UserLibraryPlaylist.extensionName(hash, "favorites"))).isEqualTo(expected);
        assertThat(fake.existsRaw(UserLibraryScratchpad.class,
            UserLibraryScratchpad.extensionName(hash))).isEqualTo(expected);
        assertThat(fake.existsRaw(UserLibraryNotes.class,
            UserLibraryNotes.extensionName(hash, 0))).isEqualTo(expected);
    }

    private void seedIndexedLibrary(String ownerKey, int entries) {
        String hash = UserLibraryData.ownerHash(ownerKey);
        fake.client().create(ClientConfigExtension.create(
            ClientConfigExtension.userConfigName("folia", hash), "folia", ownerKey)).block();
        var playlist = playlist(ownerKey, hash, "favorites", "Favorites", NOW.minusSeconds(7200));
        playlist.getSpec().setEntries(new ArrayList<>());
        for (int i = 0; i < entries; i++) {
            var entry = new UserLibraryPlaylist.Entry();
            entry.setKey("track-" + i);
            playlist.getSpec().getEntries().add(entry);
        }
        var scratchpad = UserLibraryScratchpad.create(ownerKey, hash);
        var notes = UserLibraryNotes.create(ownerKey, hash, 0);
        var head = UserLibraryManifest.create(ownerKey, hash);
        head.getSpec().setRevision(1);
        var refs = new LinkedHashMap<String, String>();
        refs.put("pl:favorites", playlist.getMetadata().getName());
        refs.put("scratchpad", scratchpad.getMetadata().getName());
        refs.put("notes:0", notes.getMetadata().getName());
        head.getSpec().setShardRefs(refs);
        fake.client().create(head).block();
        fake.client().create(playlist).block();
        fake.client().create(scratchpad).block();
        fake.client().create(notes).block();
    }

    private UserLibraryPlaylist playlist(String ownerKey, String hash, String id, String name,
        Instant createdAt) {
        var playlist = UserLibraryPlaylist.create(ownerKey, hash, id);
        playlist.getSpec().setRevision(1);
        playlist.getSpec().setName(name);
        playlist.getMetadata().setCreationTimestamp(createdAt);
        return playlist;
    }

    private User createUser(String username, Instant createdAt) {
        User user = new User();
        Metadata metadata = new Metadata();
        metadata.setName(username);
        metadata.setCreationTimestamp(createdAt);
        metadata.setAnnotations(Map.of("rbac.authorization.halo.run/role-names",
            "[\"authenticated\"]"));
        user.setMetadata(metadata);
        User.UserSpec spec = new User.UserSpec();
        spec.setDisabled(false);
        user.setSpec(spec);
        return fake.client().create(user).block();
    }
}
