package cn.sky.music.provider.netease;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class NeteaseReadRecoveryTest {
    @Test
    void onlyOptedInReadsUseRecoveryEvenThoughLoginAndLikesAlsoUsePost() {
        var normal = new ArrayList<String>();
        var reads = new ArrayList<Operation>();
        var http = new SafeHttpClient() {
            @Override
            public Mono<Response> execute(Request request) {
                normal.add(URI.create(request.url()).getPath());
                return Mono.error(new IllegalStateException("fixture close"));
            }

            @Override
            public Mono<Response> executeRead(Request request, Operation operation) {
                reads.add(operation);
                return Mono.error(new IllegalStateException("fixture close"));
            }
        };
        var user = CallerContext.user("owner", "binding", null, null, null,
            Map.of("cookie", "MUSIC_U=test-only"), Map.of());
        var provider = new NeteaseProvider(http, Instant::now);
        assertThatThrownBy(() -> provider.getChorusRanges(user, "123").block()).hasMessage("fixture close");
        assertThatThrownBy(() -> provider.getLyrics(user, "123").block()).hasMessage("fixture close");
        assertThatThrownBy(() -> provider.setTrackLiked(user, "123", true).block()).hasMessage("fixture close");
        assertThatThrownBy(() -> provider.startAuth("qr", null, null, Map.of(), Map.of()).block()).hasMessage("fixture close");
        assertThatThrownBy(() -> provider.charts(CallerContext.guest(Map.of())).block()).hasMessage("fixture close");
        assertThat(reads).containsExactly(Operation.LYRIC_CHORUS, Operation.LYRICS);
        assertThat(normal).containsExactly("/weapi/radio/like", "/eapi/login/qrcode/unikey", "/weapi/register/anonimous");
    }
}
