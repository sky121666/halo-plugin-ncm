package cn.sky.music.provider.subsonic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class SubsonicProviderTest {

    @Test
    void preservesRepeatableParamsOmitsSelfUsernameAndProxiesMedia() {
        List<SafeHttpClient.Request> captured = new ArrayList<>();
        SafeHttpClient stubHttp = req -> {
            captured.add(req);
            if (req.url().contains("getPlaylists")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"subsonic-response\":{\"status\":\"ok\",\"playlists\":{\"playlist\":[]}}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("updatePlaylist")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"subsonic-response\":{\"status\":\"ok\"}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("getSong")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"subsonic-response\":{\"status\":\"ok\",\"song\":{\"id\":\"tr/1\",\"suffix\":\"flac\",\"contentType\":\"audio/flac\",\"bitRate\":900}}}".getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.just(new SafeHttpClient.Response(410, Map.of(), new byte[0]));
        };

        var provider = new SubsonicProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"));
        String srvId = UUID.randomUUID().toString();
        CallerContext ctx = CallerContext.user("alice#t1", "b1", srvId, "https://nas.example.com", "folder-2",
            Map.of("authType", "apiKey", "apiKey", "secret-key"), Map.of());

        // 1. getPlaylists 查询本人必须省略 username 参数
        provider.getUserPlaylists(ctx).block();
        assertThat(captured.get(0).url()).contains("apiKey=secret-key").doesNotContain("username=");

        // 2. updatePlaylist 必须保留重复 songIdToAdd 与顺序（formPost）
        provider.addTracksToPlaylist(ctx, "pl-1", List.of("song-A", "song-B", "song-C")).block();
        String formBody = new String(captured.get(1).body(), StandardCharsets.UTF_8);
        assertThat(captured.get(1).method()).isEqualTo("POST");
        assertThat(formBody).contains("playlistId=pl-1&songIdToAdd=song-A&songIdToAdd=song-B&songIdToAdd=song-C");

        // 3. resolvePlay 必须返回 SameOriginMediaRef（绝不暴露 apiKey）
        var play = provider.resolvePlay(ctx, "tr/1", "lossless").block();
        assertThat(play.delivery()).isInstanceOf(SameOriginMediaRef.class);
        SameOriginMediaRef proxy = (SameOriginMediaRef) play.delivery();
        assertThat(proxy.revocable()).isTrue();
        assertThat(proxy.mediaRef().serverId()).isEqualTo(srvId);
        assertThat(proxy.mediaRef().itemId()).isEqualTo("tr/1");

        // 4. Navidrome 410 Gone 映射为 MusicErrorCode.GONE
        assertThatThrownBy(() -> provider.getAlbum(ctx, "x").block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.GONE);
    }
}
