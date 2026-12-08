package cn.sky.music.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.dao.OptimisticLockingFailureException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/**
 * 带真实 JSON 深拷贝、{@code metadata.version} 乐观锁 CAS 及可选 Halo 软删除（{@code deletionTimestamp}）
 * 语义的内存 {@link ReactiveExtensionClient} 测试替身。
 */
public class FakeExtensionClient {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private final Map<String, String> store = new ConcurrentHashMap<>();
    private final Map<String, Long> versions = new ConcurrentHashMap<>();
    private final AtomicBoolean softDeleteMode = new AtomicBoolean(false);
    private final AtomicBoolean failNextSecretDelete = new AtomicBoolean(false);
    private final ReactiveExtensionClient proxy;

    public FakeExtensionClient() {
        this.proxy = (ReactiveExtensionClient) Proxy.newProxyInstance(
            ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] { ReactiveExtensionClient.class },
            (p, method, args) -> switch (method.getName()) {
                case "fetch" -> {
                    @SuppressWarnings("unchecked")
                    Class<? extends Extension> type = (Class<? extends Extension>) args[0];
                    String name = (String) args[1];
                    yield Mono.fromSupplier(() -> readCopy(type, name)).flatMap(Mono::justOrEmpty);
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
                    yield Flux.fromIterable(listAllInternal(type));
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

    private static String keyOf(Class<?> type, String name) {
        return type.getName() + ":" + name;
    }
}
