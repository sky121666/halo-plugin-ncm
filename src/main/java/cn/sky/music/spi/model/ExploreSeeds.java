package cn.sky.music.spi.model;

import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import java.util.List;
import java.util.Objects;

/** Limits the optional Explore input to public catalog references of the active fixed upstream. */
public final class ExploreSeeds {

    public static final int LIMIT = 3;

    private ExploreSeeds() {
    }

    public static List<ResourceRef> catalogRefs(String provider, List<ResourceRef> seeds) {
        if (provider == null || seeds == null || seeds.isEmpty()) {
            return List.of();
        }
        return seeds.stream().filter(Objects::nonNull)
            .filter(ref -> provider.equals(ref.provider()) && ref.serverId() == null && ref.kind() == ResourceKind.TRACK)
            .distinct().limit(LIMIT).toList();
    }
}
