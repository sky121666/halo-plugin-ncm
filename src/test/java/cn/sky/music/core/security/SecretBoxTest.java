package cn.sky.music.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SecretBoxTest {

    private static byte[] randomKey() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return b;
    }

    @Test
    void encryptsDecryptsAndRejectsFieldOrObjectAadSwap() {
        SecretBox box = SecretBox.fromMasterKeys("k1", Map.of("k1", randomKey()));
        var aadCookie = new SecretBox.Aad("sec-1", "cookie", "netease", "cred", "alice#t1");
        String ct = box.encrypt("MUSIC_U=secret123", aadCookie);

        assertThat(ct).startsWith("enc:v2:k1:");
        assertThat(SecretBox.extractKeyId(ct)).isEqualTo("k1");
        assertThat(box.decrypt(ct, aadCookie)).isEqualTo("MUSIC_U=secret123");

        // 同 Secret 内字段互换必须失败
        var aadRefresh = new SecretBox.Aad("sec-1", "refreshToken", "netease", "cred", "alice#t1");
        assertThatThrownBy(() -> box.decrypt(ct, aadRefresh)).isInstanceOf(MusicException.class);

        // 跨用户 scope 移植必须失败
        var aadBob = new SecretBox.Aad("sec-1", "cookie", "netease", "cred", "bob#t2");
        assertThatThrownBy(() -> box.decrypt(ct, aadBob)).isInstanceOf(MusicException.class);

        // 跨 Secret 名移植必须失败
        var aadOtherSec = new SecretBox.Aad("sec-2", "cookie", "netease", "cred", "alice#t1");
        assertThatThrownBy(() -> box.decrypt(ct, aadOtherSec)).isInstanceOf(MusicException.class);
    }

    @Test
    void supportsZeroDowntimeKeyringRotationAndRetire() {
        byte[] k1 = randomKey();
        byte[] k2 = randomKey();
        var aad = new SecretBox.Aad("sec-a", "token", "qq", "cred", "alice#t1");

        SecretBox step1 = SecretBox.fromMasterKeys("k1", Map.of("k1", k1));
        String oldCt = step1.encrypt("tok-xyz", aad);

        Map<String, byte[]> dual = new LinkedHashMap<>();
        dual.put("k2", k2);
        dual.put("k1", k1);
        SecretBox step2 = SecretBox.fromMasterKeys("k2", dual);
        assertThat(step2.needsReseal(oldCt)).isTrue();
        assertThat(step2.decrypt(oldCt, aad)).isEqualTo("tok-xyz");

        String resealed = step2.encrypt(step2.decrypt(oldCt, aad), aad);
        assertThat(SecretBox.extractKeyId(resealed)).isEqualTo("k2");
        assertThat(step2.needsReseal(resealed)).isFalse();

        // 退钥后旧密文不可解密，重封密文正常解密
        SecretBox step5 = SecretBox.fromMasterKeys("k2", Map.of("k2", k2));
        assertThat(step5.decrypt(resealed, aad)).isEqualTo("tok-xyz");
        assertThatThrownBy(() -> step5.decrypt(oldCt, aad))
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.SECRET_KEY_UNAVAILABLE);
    }

    @Test
    void failClosedWhenNoPersistentKeyConfigured() {
        SecretBox box = SecretBox.unavailable();
        var aad = new SecretBox.Aad("s", "f", "qq", "cred", "u#1");
        assertThat(box.isPersistentAvailable()).isFalse();
        assertThatThrownBy(() -> box.encrypt("x", aad))
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.SECRET_KEY_UNAVAILABLE);
    }

    @Test
    void rejectsShortMasterKeys() {
        assertThatThrownBy(() -> SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[16])))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
