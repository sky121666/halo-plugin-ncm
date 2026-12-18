package cn.sky.music.core.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class MediaProxyValidatorTest {

    @Test
    void enforcesSingleRangeRfc9110AndRejectsMultiRangeOrZeroSuffix() {
        assertThat(MediaProxyValidator.validateClientRangeHeader(null)).isNull();
        assertThat(MediaProxyValidator.validateClientRangeHeader("bytes=0-1023")).isEqualTo("bytes=0-1023");
        assertThat(MediaProxyValidator.validateClientRangeHeader("Bytes=0-15")).isEqualTo("bytes=0-15");
        assertThat(MediaProxyValidator.validateClientRangeHeader("BYTES=512-")).isEqualTo("bytes=512-");
        assertThat(MediaProxyValidator.validateClientRangeHeader("bytes=512-")).isEqualTo("bytes=512-");
        assertThat(MediaProxyValidator.validateClientRangeHeader("bytes=-500")).isEqualTo("bytes=-500");
        assertThat(MediaProxyValidator.validateClientRangeHeader("ByTeS=-16")).isEqualTo("bytes=-16");

        for (String bad : new String[] {"bytes=0-10,20-30", "bytes=-0", "Bytes=-0", "bytes=100-50", "items=0-5"}) {
            assertThatThrownBy(() -> MediaProxyValidator.validateClientRangeHeader(bad))
                .isInstanceOf(MusicException.class)
                .extracting(e -> ((MusicException) e).errorCode())
                .isEqualTo(MusicErrorCode.RANGE_NOT_SATISFIABLE);
        }

        assertThatCode(() -> MediaProxyValidator.assertValidContentRange("bytes 0-99/100")).doesNotThrowAnyException();
        assertThatCode(() -> MediaProxyValidator.assertValidContentRange("Bytes 0-99/100")).doesNotThrowAnyException();
        assertThatCode(() -> MediaProxyValidator.assertValidContentRange("BYTES 0-99/*")).doesNotThrowAnyException();
        assertThatThrownBy(() -> MediaProxyValidator.assertValidContentRange("bytes 0-100/100"))
            .isInstanceOf(MusicException.class);
        assertThatThrownBy(() -> MediaProxyValidator.assertValidContentRange("bytes 50-10/100"))
            .isInstanceOf(MusicException.class);
    }

    @Test
    void rejectsSvgAndSpoofedRasterCoverImages() {
        byte[] svg = "<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> MediaProxyValidator.verifyRasterImage("image/svg+xml", svg))
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.UNSUPPORTED_FORMAT);
        // SVG 伪装成 image/png 必须被魔数嗅探拦截
        assertThatThrownBy(() -> MediaProxyValidator.verifyRasterImage("image/png", svg))
            .isInstanceOf(MusicException.class);

        byte[] png = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00};
        assertThat(MediaProxyValidator.verifyRasterImage("image/png; charset=binary", png)).isEqualTo("image/png");

        byte[] jpg = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};
        assertThat(MediaProxyValidator.verifyRasterImage("image/jpeg", jpg)).isEqualTo("image/jpeg");

        // 网易云 CDN 等旧代理上游把 JPEG 标成非标准的 image/jpg：按别名放行，回答仍是标准 MIME。
        assertThat(MediaProxyValidator.verifyRasterImage("image/jpg", jpg)).isEqualTo("image/jpeg");
        assertThat(MediaProxyValidator.verifyRasterImage("IMAGE/JPG; charset=binary", jpg)).isEqualTo("image/jpeg");
        // 别名只放行 JPEG 字节：伪装成 image/jpg 的 PNG / HTML / SVG 仍拒绝。
        assertThatThrownBy(() -> MediaProxyValidator.verifyRasterImage("image/jpg", png))
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.UNSUPPORTED_FORMAT);
        byte[] html = "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);
        for (byte[] spoof : new byte[][] {html, svg}) {
            assertThatThrownBy(() -> MediaProxyValidator.verifyRasterImage("image/jpg", spoof))
                .isInstanceOf(MusicException.class)
                .extracting(e -> ((MusicException) e).errorCode())
                .isEqualTo(MusicErrorCode.UNSUPPORTED_FORMAT);
        }

        // 拒绝伪装音频的 text/html
        assertThatThrownBy(() -> MediaProxyValidator.validateAudioContentType("text/html"))
            .isInstanceOf(MusicException.class);
    }
}
