package cn.sky.music.provider.kugou;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.InflaterInputStream;

/** Decodes the standard KuGou lyric download payload (KuGouMusicApi v1.6.0 util/util.js). */
final class KugouLyricDecoder {

    private static final int MAX_LYRIC_BYTES = 2 * 1024 * 1024;
    private static final int MAX_ENCODED_LENGTH = 4 * ((MAX_LYRIC_BYTES + 2) / 3);
    private static final int[] KRC_XOR_KEY = {64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206, 210, 110, 105};
    private static final Pattern KRC_LINE = Pattern.compile("(?m)^\\[\\d+,\\d+\\]");
    private static final Pattern LRC_LINE = Pattern.compile("(?m)^\\[\\d+:\\d+(?:[.:]\\d+)?\\]");
    private static final Pattern LEADING_TAGS = Pattern.compile("(?m)^(?:\\[[^\\]\\r\\n]*\\])+");
    private static final Pattern KRC_WORD = Pattern.compile("<\\d+,\\d+,\\d+>");

    private KugouLyricDecoder() {
    }

    static LyricTrack decode(String encoded, boolean requestedKrc) {
        if (encoded.isBlank()) return null;
        if (encoded.length() > MAX_ENCODED_LENGTH) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou lyric payload exceeds its size limit");
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            boolean compressed = bytes.length >= 4 && bytes[0] == 'k' && bytes[1] == 'r' && bytes[2] == 'c' && bytes[3] == '1';
            if (compressed) bytes = inflateKrc(bytes);
            if (bytes.length > MAX_LYRIC_BYTES) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou lyric payload exceeds its size limit");
            }

            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (text.startsWith("\ufeff")) text = text.substring(1);
            boolean krc = KRC_LINE.matcher(text).find();

            String plain = LEADING_TAGS.matcher(text).replaceAll("");
            if (krc) plain = KRC_WORD.matcher(plain).replaceAll("");
            String fallback = plain.lines().filter(line -> !line.isBlank()).collect(Collectors.joining("\n")).trim();
            if (fallback.isEmpty()) return null;
            if (!krc && (compressed || (requestedKrc && !LRC_LINE.matcher(text).find()))) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou timed lyric format");
            }
            return new LyricTrack("orig", "main", krc ? "krc" : "lrc", "1", "ms", text, fallback);
        } catch (IOException | IllegalArgumentException malformed) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou lyric encoding", malformed);
        }
    }

    private static byte[] inflateKrc(byte[] bytes) throws IOException {
        for (int i = 4; i < bytes.length; i++) {
            bytes[i] ^= (byte) KRC_XOR_KEY[(i - 4) % KRC_XOR_KEY.length];
        }
        try (var stream = new InflaterInputStream(new ByteArrayInputStream(bytes, 4, bytes.length - 4))) {
            return stream.readNBytes(MAX_LYRIC_BYTES + 1);
        }
    }
}
