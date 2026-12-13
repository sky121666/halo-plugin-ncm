package cn.sky.music.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.dao.OptimisticLockingFailureException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import run.halo.app.extension.index.query.Queries;

/**
 * 带真实 JSON 深拷贝、{@code metadata.version} 乐观锁 CAS 及可选 Halo 软删除（{@code deletionTimestamp}）
 * 语义的内存 {@link ReactiveExtensionClient} 测试替身。
 *
 * <p>分页模拟仅支持维护任务使用的名称升序、标签等值、名称下界和名称集合查询。
 */
public class FakeExtensionClient {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private final Map<String, String> store = new ConcurrentHashMap<>();
    private final Map<String, Long> versions = new ConcurrentHashMap<>();
    private final AtomicBoolean softDeleteMode = new AtomicBoolean(false);
    private final AtomicBoolean failNextSecretDelete = new AtomicBoolean(false);
    private final Map<String, AtomicInteger> deleteFailures = new ConcurrentHashMap<>();
    private final ReactiveExtensionClient proxy;

    private final AtomicInteger listAllCalls = new AtomicInteger();
    private final AtomicLong listAllRows = new AtomicLong();
    private final AtomicLong pagedRows = new AtomicLong();
    private final AtomicLong pagedNameRows = new AtomicLong();
    private final Map<String, AtomicLong> fullRowsByType = new ConcurrentHashMap<>();

    public FakeExtensionClient() {
        this.proxy = (ReactiveExtensionClient) Proxy.newProxyInstance(
            ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] { ReactiveExtensionClient.class },
            (p, method, args) -> switch (method.getName()) {
                case "fetch" -> {
                    @SuppressWarnings("unchecked")
                    Class<? extends Extension> type = (Class<? extends Extension>) args[0];
                    String name = (String) args[1];
                    yield Mono.fromSupplier(() -> readCopy(type, name))
                        .doOnNext(ext -> countFull(ext.getClass()))
                        .flatMap(Mono::justOrEmpty);
                }
                case "create" -> {
                    Extension ext = (Extension) args[0];
                    yield Mono.fromSupplier(() -> createInternal(ext));
                }
                case "update" -> {
                    Extension ext = (Extension) args[0];
                    yield Mono.fromSupplier(() -> updateInternal(ext));
                }
                case "delete" -> {
                    Extension ext = (Extension) args[0];
                    yield Mono.fromSupplier(() -> deleteInternal(ext));
                }
                case "listAll" -> {
                    @SuppressWarnings("unchecked")
                    Class<? extends Extension> type = (Class<? extends Extension>) args[0];
                    var list = listAllInternal(type);
                    listAllCalls.incrementAndGet();
                    listAllRows.addAndGet(list.size());
                    list.forEach(ext -> countFull(type));
                    yield Flux.fromIterable(list);
                }
                case "listBy" -> {
                    @SuppressWarnings("unchecked")
                    Class<? extends Extension> type = (Class<? extends Extension>) args[0];
                    yield Mono.fromSupplier(() -> listPage(type, (ListOptions) args[1], (PageRequest) args[2]))
                        .doOnNext(result -> {
                            pagedRows.addAndGet(result.getItems().size());
                            result.getItems().forEach(ext -> countFull(ext.getClass()));
                        });
                }
                case "listNamesBy" -> {
                    @SuppressWarnings("unchecked")
                    Class<? extends Extension> type = (Class<? extends Extension>) args[0];
                    yield Mono.fromSupplier(() -> listNamesPage(type, (ListOptions) args[1], (PageRequest) args[2]))
                        .doOnNext(result -> pagedNameRows.addAndGet(result.getItems().size()));
                }
                default -> throw new UnsupportedOperationException("Unexpected call: " + method.getName());
            });
    }

    public ReactiveExtensionClient client() {
        return proxy;
    }

    public void setSoftDeleteMode(boolean enabled) {
        softDeleteMode.set(enabled);
    }

    public void setFailSecretDelete(boolean fail) {
        failNextSecretDelete.set(fail);
    }

    /** 让接下来 {@code times} 次删除指定对象失败，用于验证维护任务保留清单并重试。 */
    public void failDeletes(Class<? extends Extension> type, String name, int times) {
        deleteFailures.put(keyOf(type, name), new AtomicInteger(times));
    }

    public void resetStats() {
        listAllCalls.set(0);
        listAllRows.set(0);
        pagedRows.set(0);
        pagedNameRows.set(0);
        fullRowsByType.clear();
    }

    public Stats stats() {
        return new Stats(listAllCalls.get(), listAllRows.get(), pagedRows.get(),
            pagedNameRows.get());
    }

    /** 按类型统计的完整对象读取量（listAll、listBy、fetch）。 */
    public long fullRowsRead(Class<? extends Extension> type) {
        AtomicLong count = fullRowsByType.get(type.getSimpleName());
        return count == null ? 0L : count.get();
    }

    public record Stats(int listAllCalls, long listAllRows, long pagedRows,
        long pagedNameRows) {
    }

    private void countFull(Class<?> type) {
        fullRowsByType.computeIfAbsent(type.getSimpleName(), ignored -> new AtomicLong()).incrementAndGet();
    }

    /** 模拟 Halo finalizer 完成后真正从存储移除已被标记 {@code deletionTimestamp} 的 Secret。 */
    public void finalizeSoftDeleted(Class<? extends Extension> type, String name) {
        String key = keyOf(type, name);
        store.remove(key);
        versions.remove(key);
    }

    public boolean existsRaw(Class<? extends Extension> type, String name) {
        return store.containsKey(keyOf(type, name));
    }

    private static <T> T fromJson(String json, Class<T> type) {
        try {
            return MAPPER.readValue(json, type);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private synchronized <E extends Extension> E readCopy(Class<E> type, String name) {
        String json = store.get(keyOf(type, name));
        if (json == null) return null;
        return fromJson(json, type);
    }

    private synchronized <E extends Extension> E createInternal(E ext) {
        String key = keyOf(ext.getClass(), ext.getMetadata().getName());
        if (store.containsKey(key)) {
            throw new OptimisticLockingFailureException("Already exists: " + key);
        }
        ext.getMetadata().setVersion(1L);
        if (ext.getMetadata().getCreationTimestamp() == null) {
            ext.getMetadata().setCreationTimestamp(Instant.now());
        }
        versions.put(key, 1L);
        store.put(key, toJson(ext));
        @SuppressWarnings("unchecked")
        Class<E> cls = (Class<E>) ext.getClass();
        return fromJson(store.get(key), cls);
    }

    private synchronized <E extends Extension> E updateInternal(E ext) {
        String key = keyOf(ext.getClass(), ext.getMetadata().getName());
        Long current = versions.get(key);
        if (current == null || !Objects.equals(current, ext.getMetadata().getVersion())) {
            throw new OptimisticLockingFailureException("CAS mismatch for " + key
                + ": expected " + current + ", got " + ext.getMetadata().getVersion());
        }
        long next = current + 1;
        ext.getMetadata().setVersion(next);
        versions.put(key, next);
        store.put(key, toJson(ext));
        @SuppressWarnings("unchecked")
        Class<E> cls = (Class<E>) ext.getClass();
        return fromJson(store.get(key), cls);
    }

    private synchronized <E extends Extension> E deleteInternal(E ext) {
        if (ext instanceof Secret && failNextSecretDelete.get()) {
            throw new RuntimeException("Simulated Secret deletion outage");
        }
        String key = keyOf(ext.getClass(), ext.getMetadata().getName());
        AtomicInteger failures = deleteFailures.get(key);
        if (failures != null && failures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new RuntimeException("Simulated deletion outage for " + key);
        }
        String existing = store.get(key);
        if (existing == null) return ext;
        if (softDeleteMode.get()) {
            @SuppressWarnings("unchecked")
            Class<E> cls = (Class<E>) ext.getClass();
            E copy = fromJson(existing, cls);
            copy.getMetadata().setDeletionTimestamp(Instant.now());
            long next = versions.getOrDefault(key, 1L) + 1;
            copy.getMetadata().setVersion(next);
            versions.put(key, next);
            store.put(key, toJson(copy));
            return copy;
        }
        store.remove(key);
        versions.remove(key);
        return ext;
    }

    private synchronized <E extends Extension> List<E> listAllInternal(Class<E> type) {
        String prefix = type.getName() + ":";
        List<E> list = new ArrayList<>();
        for (var e : store.entrySet()) {
            if (e.getKey().startsWith(prefix)) {
                list.add(fromJson(e.getValue(), type));
            }
        }
        return list;
    }

    private <E extends Extension> ListResult<E> listPage(Class<E> type, ListOptions options,
        PageRequest page) {
        if (page.getPageNumber() != 1 || page.getPageSize() < 1
            || !page.getSort().equals(org.springframework.data.domain.Sort.by("metadata.name"))) {
            throw new AssertionError("Expected a bounded first page in name order");
        }
        var rows = listAllInternal(type).stream().filter(row -> matches(row, options))
            .sorted(Comparator.comparing(row -> row.getMetadata().getName())).toList();
        int size = page.getPageSize();
        return new ListResult<>(1, size, rows.size(), rows.subList(0, Math.min(size, rows.size())));
    }

    private <E extends Extension> ListResult<String> listNamesPage(Class<E> type,
        ListOptions options, PageRequest page) {
        var result = listPage(type, options, page);
        return new ListResult<>(result.getPage(), result.getSize(), result.getTotal(),
            result.getItems().stream().map(ext -> ext.getMetadata().getName()).toList());
    }

    private static boolean matches(Extension row, ListOptions options) {
        var md = row.getMetadata();
        if (options.getLabelSelector() != null) {
            for (var condition : options.getLabelSelector().getConditions()) {
                if (md.getLabels() == null || md.getLabels().entrySet().stream()
                    .noneMatch(e -> Queries.labelEqual(e.getKey(), e.getValue()).equals(condition))) return false;
            }
        }
        if (options.getFieldSelector() == null) return true;
        var query = options.getFieldSelector().query();
        // Halo's query record implementations are package-private.
        var fields = MAPPER.valueToTree(query);
        if ("metadata.name".equals(fields.path("indexName").asText())) {
            if (fields.has("lowerBound") && !fields.path("inclusive").asBoolean()) {
                return md.getName().compareTo(fields.get("lowerBound").asText()) > 0;
            }
            if (fields.has("key")) return md.getName().equals(fields.get("key").asText());
            if (fields.has("keys")) {
                for (var key : fields.get("keys")) if (md.getName().equals(key.asText())) return true;
                return false;
            }
        }
        throw new AssertionError("Unsupported query: " + query);
    }

    private static String keyOf(Class<?> type, String name) {
        return type.getName() + ":" + name;
    }
}
