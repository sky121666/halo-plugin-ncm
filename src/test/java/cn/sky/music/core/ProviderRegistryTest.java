package cn.sky.music.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ProviderRegistryTest {

    private static MusicProvider stub(String id, int order) {
        var desc = new MusicProvider.ProviderDescriptor(
            id, id.toUpperCase(), new MusicProvider.Badge(id.substring(0, 1), "#111111"),
            order, MusicProvider.ProviderDescriptor.SURFACE_AUDIO,
            MusicProvider.AccessModel.PUBLIC_GUEST_AND_ACCOUNT,
            MusicProvider.ServerModel.FIXED_UPSTREAM,
            Set.of(MusicProvider.CapabilityFamily.CATALOG),
            List.of(), Set.of("lrc"), true, List.of());
        return () -> desc;
    }

    @Test
    void sortsByOrderThenIdAndLooksUpCleanly() {
        var reg = new ProviderRegistry(List.of(stub("qq", 20), stub("netease", 10), stub("kugou", 20)));
        assertThat(reg.all()).extracting(p -> p.descriptor().id())
            .containsExactly("netease", "kugou", "qq");
        assertThat(reg.require("netease").descriptor().displayName()).isEqualTo("NETEASE");
        assertThatThrownBy(() -> reg.require("missing"))
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.NOT_FOUND);
    }

    @Test
    void rejectsDuplicateProviderIdsAtStartup() {
        assertThatThrownBy(() -> new ProviderRegistry(List.of(stub("netease", 1), stub("netease", 2))))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Duplicate music provider id");
    }
}
