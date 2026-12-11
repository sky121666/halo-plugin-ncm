package cn.sky.music.core;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.ResourceRef;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 音源注册表：按 {@link MusicProvider.ProviderDescriptor#order()} 排序，
 * 启动期严格拒绝非法格式、保留路由词与重复 {@code providerId}。
 */
@Component
public class ProviderRegistry {

    private final Map<String, MusicProvider> byId;
    private final List<MusicProvider> ordered;

    public ProviderRegistry(List<MusicProvider> providers) {
        List<MusicProvider> sorted = providers == null ? List.of()
            : providers.stream()
                .sorted(Comparator.comparingInt((MusicProvider p) -> p.descriptor().order())
                    .thenComparing(p -> p.descriptor().id()))
                .toList();

        Map<String, MusicProvider> map = new LinkedHashMap<>();
        for (MusicProvider provider : sorted) {
            String id = provider.descriptor().id();
            ResourceRef.validateProviderId(id);
            if (map.putIfAbsent(id, provider) != null) {
                throw new IllegalStateException("Duplicate music provider id registered: " + id);
            }
        }
        this.byId = Map.copyOf(map);
        this.ordered = List.copyOf(sorted);
    }

    public Optional<MusicProvider> find(String providerId) {
        if (providerId == null || providerId.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(byId.get(providerId));
    }

    public MusicProvider require(String providerId) {
        return find(providerId)
            .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Unknown provider: " + providerId));
    }

    public List<MusicProvider> all() {
        return ordered;
    }

    public Collection<MusicProvider.ProviderDescriptor> descriptors() {
        return ordered.stream().map(MusicProvider::descriptor).toList();
    }

    public List<String> operations(MusicProvider provider) {
        return Arrays.stream(Operation.values())
            .filter(operation -> operation.supportedBy(provider))
            .map(Operation::name)
            .sorted()
            .toList();
    }
}
