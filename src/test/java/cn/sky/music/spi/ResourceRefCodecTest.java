package cn.sky.music.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ResourceRefCodecTest {

    @Test
    void roundTripsFixedUpstreamAndOpaqueSpecialChars() {
        ResourceRef ref = new ResourceRef(
            "kugou",
            null,
            ResourceKind.TRACK,
            "AbC/123%2F+def:中文🎵_hash"
        );
        String encoded = ResourceRefCodec.encode(ref);
        assertThat(encoded).matches("^[A-Za-z0-9_-]+$");
        assertThat(ResourceRefCodec.decode(encoded)).isEqualTo(ref);
    }

    @Test
    void cloudTrackUsesItsOwnResourceKindCode() {
        ResourceRef cloud = new ResourceRef("test-source", null, ResourceKind.CLOUD_TRACK, "same-id");
        ResourceRef catalog = new ResourceRef(cloud.provider(), cloud.serverId(), ResourceKind.TRACK, cloud.itemId());
        String encoded = ResourceRefCodec.encode(cloud);
        assertThat(encoded).isNotEqualTo(ResourceRefCodec.encode(catalog));
        assertThat(Base64.getUrlDecoder().decode(encoded)[1]).isEqualTo((byte) 8);
        assertThat(ResourceRefCodec.decode(encoded)).isEqualTo(cloud);
    }

    @Test
    void roundTripsNasServerIdAndDistinguishesKinds() {
        String serverId = UUID.randomUUID().toString();
        ResourceRef track = new ResourceRef("subsonic", serverId, ResourceKind.TRACK, "same-id/42");
        ResourceRef cover = new ResourceRef("subsonic", serverId, ResourceKind.COVER, "same-id/42");
        ResourceRef album = new ResourceRef("subsonic", serverId, ResourceKind.ALBUM, "same-id/42");

        String eTrack = ResourceRefCodec.encode(track);
        String eCover = ResourceRefCodec.encode(cover);
        String eAlbum = ResourceRefCodec.encode(album);

        assertThat(eTrack).isNotEqualTo(eCover).isNotEqualTo(eAlbum);
        assertThat(ResourceRefCodec.decode(eTrack)).isEqualTo(track);
        assertThat(ResourceRefCodec.decode(eCover)).isEqualTo(cover);
        assertThat(ResourceRefCodec.decode(eAlbum)).isEqualTo(album);
    }

    @Test
    void enforcesExactMax512BytesAnd683Chars() {
        // header(6) + provider("qq"=2) + serverId(0) = 8 bytes -> max itemId = 504 ASCII bytes
        String maxItem = "a".repeat(504);
        ResourceRef maxRef = new ResourceRef("qq", null, ResourceKind.TRACK, maxItem);
        String encoded = ResourceRefCodec.encode(maxRef);
        assertThat(encoded.length()).isEqualTo(ResourceRefCodec.MAX_ENCODED_CHARS);
        assertThat(ResourceRefCodec.decode(encoded)).isEqualTo(maxRef);

        ResourceRef overRef = new ResourceRef("qq", null, ResourceKind.TRACK, "a".repeat(505));
        assertThatThrownBy(() -> ResourceRefCodec.encode(overRef))
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.INVALID_REF);

        assertThatThrownBy(() -> ResourceRefCodec.decode(encoded + "A"))
            .isInstanceOf(MusicException.class);
    }

    @Test
    void rejectsEmptyServerIdAndEmptyItemId() {
        assertThatThrownBy(() -> new ResourceRef("subsonic", "", ResourceKind.TRACK, "1"))
            .isInstanceOf(MusicException.class);
        assertThatThrownBy(() -> new ResourceRef("netease", null, ResourceKind.TRACK, ""))
            .isInstanceOf(MusicException.class);
    }

    @Test
    void rejectsPaddingNonCanonicalBitsTrailingBytesAndInvalidUtf8() {
        ResourceRef ref = new ResourceRef("qq", null, ResourceKind.TRACK, "x");
        String canonical = ResourceRefCodec.encode(ref);
        assertThatThrownBy(() -> ResourceRefCodec.decode(canonical + "="))
            .isInstanceOf(MusicException.class);

        // 9 bytes -> 12 chars (mod 4 == 0); pick 10 bytes -> 14 chars (4 trailing pad bits)
        ResourceRef tenBytes = new ResourceRef("qq", null, ResourceKind.TRACK, "xy");
        String enc10 = ResourceRefCodec.encode(tenBytes);
        assertThat(enc10.length() % 4).isEqualTo(2);
        char last = enc10.charAt(enc10.length() - 1);
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        char flipped = alphabet.charAt(alphabet.indexOf(last) ^ 0x01); // flip lowest unused padding bit
        String nonCanonical = enc10.substring(0, enc10.length() - 1) + flipped;
        assertThatThrownBy(() -> ResourceRefCodec.decode(nonCanonical))
            .isInstanceOf(MusicException.class);

        // Trailing garbage byte
        byte[] raw = Base64.getUrlDecoder().decode(canonical);
        byte[] withGarbage = new byte[raw.length + 1];
        System.arraycopy(raw, 0, withGarbage, 0, raw.length);
        withGarbage[raw.length] = 0x7F;
        String encGarbage = Base64.getUrlEncoder().withoutPadding().encodeToString(withGarbage);
        assertThatThrownBy(() -> ResourceRefCodec.decode(encGarbage))
            .isInstanceOf(MusicException.class);

        // Invalid UTF-8 in itemId (0xFF 0xFE)
        byte[] badUtf8 = new byte[] { 0x01, 0x01, 0x02, 'q', 'q', 0x00, 0x00, 0x02, (byte) 0xFF, (byte) 0xFE };
        String encBadUtf8 = Base64.getUrlEncoder().withoutPadding().encodeToString(badUtf8);
        assertThatThrownBy(() -> ResourceRefCodec.decode(encBadUtf8))
            .isInstanceOf(MusicException.class);
    }

    @Test
    void countsMultiByteUtf8Correctly() {
        // Each CJK char is 3 UTF-8 bytes; 168 * 3 = 504 bytes -> fits exactly
        String exactCjk = "歌".repeat(168);
        assertThat(exactCjk.getBytes(StandardCharsets.UTF_8).length).isEqualTo(504);
        ResourceRef ok = new ResourceRef("qq", null, ResourceKind.TRACK, exactCjk);
        assertThat(ResourceRefCodec.decode(ResourceRefCodec.encode(ok))).isEqualTo(ok);

        ResourceRef tooLong = new ResourceRef("qq", null, ResourceKind.TRACK, "歌".repeat(169));
        assertThatThrownBy(() -> ResourceRefCodec.encode(tooLong))
            .isInstanceOf(MusicException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"card", "v1", "r", "song", "playlist", "album", "artist",
        "search", "library", "explore", "meta", "assets", "", "A", "1abc", "net_ease"})
    void rejectsReservedAndInvalidProviderIds(String badId) {
        assertThatThrownBy(() -> new ResourceRef(badId, null, ResourceKind.TRACK, "1"))
            .isInstanceOf(MusicException.class);
    }
}
