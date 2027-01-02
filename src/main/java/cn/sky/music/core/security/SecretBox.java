package cn.sky.music.core.security;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import run.halo.app.plugin.PluginsRootGetter;

/**
 * {@code SecretBox v2} 应用层认证加密（AES-256-GCM + HKDF-SHA256 + 长度前缀 AAD + 密钥环轮换）。
 * <p>
 * 密文格式：{@code enc:v2:<keyId>:<base64(12B iv | ciphertext | 16B GCM tag)>}。
 * <p>
 * 密钥来源优先级（多副本部署须配置共享密钥源）：
 * <ol>
 *   <li>环境变量 {@code MUSIC_SECRET_KEYRING}（格式 {@code k2:<b64>,k1:<b64>}，首个为主写密钥，其余只读解密）</li>
 *   <li>环境变量 {@code MUSIC_SECRET_KEY}（单键 {@code k1}，至少 32 字节 UTF-8 或 {@code base64:} 前缀）</li>
 *   <li>密钥文件 {@code MUSIC_SECRET_FILE}，默认 {@code {pluginsRoot}/plugin-ncm/secret-v1.key}（不存在时生成 32 字节随机高熵密钥）</li>
 *   <li>以上均不可用时进入 <b>fail-closed</b> 状态，拒绝写入任何持久凭据</li>
 * </ol>
 */
@Component
public class SecretBox {

    private static final Logger log = LoggerFactory.getLogger(SecretBox.class);

    public static final String PREFIX = "enc:v2:";
    public static final int IV_BYTES = 12;
    public static final int TAG_BITS = 128;
    private static final int TAG_BYTES = TAG_BITS / 8;
    public static final int MIN_MASTER_KEY_BYTES = 32;
    private static final Pattern KEY_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,32}$");
    private static final byte[] HKDF_SALT = "cn.sky.music.secretbox.v2.salt".getBytes(StandardCharsets.UTF_8);
    private static final Base64.Encoder B64_ENCODER = Base64.getEncoder();
    private static final Base64.Decoder B64_DECODER = Base64.getDecoder();
    private static final ThreadLocal<SecureRandom> THREAD_RANDOM = ThreadLocal.withInitial(SecureRandom::new);
    private static final ThreadLocal<Cipher> AES_GCM_CIPHER = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance("AES/GCM/NoPadding");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES/GCM/NoPadding unavailable", e);
        }
    });

    private final String primaryKeyId;
    private final Map<String, SecretKey> keyring;
    private final boolean persistent;

    /**
     * 长度前缀 AAD 上下文：纳入 {@code fieldName} 防止同一 Secret 内字段互换，
     * 纳入 {@code secretName/provider/purpose/scope} 防止密文跨对象/跨用户移植。
     */
    public record Aad(
        String secretName,
        String fieldName,
        String provider,
        String purpose,
        String scope
    ) {
        public Aad {
            requireNonEmpty(secretName, "secretName");
            requireNonEmpty(fieldName, "fieldName");
            requireNonEmpty(provider, "provider");
            requireNonEmpty(purpose, "purpose");
            requireNonEmpty(scope, "scope");
        }

        public byte[] encode() {
            byte[] b0 = secretName.getBytes(StandardCharsets.UTF_8);
            byte[] b1 = fieldName.getBytes(StandardCharsets.UTF_8);
            byte[] b2 = provider.getBytes(StandardCharsets.UTF_8);
            byte[] b3 = purpose.getBytes(StandardCharsets.UTF_8);
            byte[] b4 = scope.getBytes(StandardCharsets.UTF_8);
            checkFieldLen(b0);
            checkFieldLen(b1);
            checkFieldLen(b2);
            checkFieldLen(b3);
            checkFieldLen(b4);
            byte[] out = new byte[10 + b0.length + b1.length + b2.length + b3.length + b4.length];
            int pos = 0;
            pos = writeField(out, pos, b0);
            pos = writeField(out, pos, b1);
            pos = writeField(out, pos, b2);
            pos = writeField(out, pos, b3);
            writeField(out, pos, b4);
            return out;
        }

        private static void checkFieldLen(byte[] bytes) {
            if (bytes.length > 0xFFFF) {
                throw new IllegalArgumentException("AAD field exceeds 65535 UTF-8 bytes");
            }
        }

        private static int writeField(byte[] out, int pos, byte[] bytes) {
            out[pos++] = (byte) ((bytes.length >>> 8) & 0xFF);
            out[pos++] = (byte) (bytes.length & 0xFF);
            System.arraycopy(bytes, 0, out, pos, bytes.length);
            return pos + bytes.length;
        }

        private static void requireNonEmpty(String v, String name) {
            if (v == null || v.isEmpty()) {
                throw new IllegalArgumentException("AAD " + name + " must not be empty");
            }
        }
    }

    @Autowired
    public SecretBox(PluginsRootGetter pluginsRootGetter) {
        this(loadFromEnvironment(pluginsRootGetter));
    }

    private record LoadedKeys(String primaryKeyId, Map<String, SecretKey> keyring, boolean persistent) {
    }

    private SecretBox(LoadedKeys loaded) {
        this.primaryKeyId = loaded.primaryKeyId();
        this.keyring = Collections.unmodifiableMap(new LinkedHashMap<>(loaded.keyring()));
        this.persistent = loaded.persistent();
    }

    /** 构造用于测试或显式密钥环的持久化 {@link SecretBox}。 */
    public static SecretBox fromMasterKeys(String primaryKeyId, Map<String, byte[]> masterKeys) {
        validateKeyId(primaryKeyId);
        if (masterKeys == null || !masterKeys.containsKey(primaryKeyId)) {
            throw new IllegalArgumentException("primaryKeyId must be present in masterKeys");
        }
        Map<String, SecretKey> derived = new LinkedHashMap<>();
        for (var entry : masterKeys.entrySet()) {
            validateKeyId(entry.getKey());
            byte[] raw = entry.getValue();
            if (raw == null || raw.length < MIN_MASTER_KEY_BYTES) {
                throw new IllegalArgumentException("Master key '" + entry.getKey()
                    + "' must be at least " + MIN_MASTER_KEY_BYTES + " bytes");
            }
            derived.put(entry.getKey(), deriveAes256Key(raw, entry.getKey()));
        }
        return new SecretBox(new LoadedKeys(primaryKeyId, derived, true));
    }

    /** 构造 fail-closed 实例（无可用持久密钥源）。 */
    public static SecretBox unavailable() {
        return new SecretBox(new LoadedKeys(null, Map.of(), false));
    }

    public boolean isPersistentAvailable() {
        return persistent && primaryKeyId != null && keyring.containsKey(primaryKeyId);
    }

    public String primaryKeyId() {
        ensureWritable();
        return primaryKeyId;
    }

    /**
     * 使用 HKDF-SHA256 从当前主写密钥派生独立用途的 32 字节子密钥（如媒体票据与风控令牌 HMAC），
     * 保证多副本共享密钥源时票据可跨节点校验；fail-closed 时返回 {@code null}。
     */
    public byte[] deriveSubKeyOrNull(String purpose) {
        if (!isPersistentAvailable() || purpose == null || purpose.isBlank()) {
            return null;
        }
        SecretKey primary = keyring.get(primaryKeyId);
        return deriveAes256Key(primary.getEncoded(), "subkey|" + purpose).getEncoded();
    }

    public String encrypt(String plaintext, Aad aad) {
        Objects.requireNonNull(plaintext, "plaintext must not be null");
        Objects.requireNonNull(aad, "aad must not be null");
        ensureWritable();
        SecretKey key = keyring.get(primaryKeyId);
        byte[] plainBytes = plaintext.getBytes(StandardCharsets.UTF_8);
        byte[] combined = new byte[IV_BYTES + plainBytes.length + TAG_BYTES];
        byte[] iv = new byte[IV_BYTES];
        THREAD_RANDOM.get().nextBytes(iv);
        System.arraycopy(iv, 0, combined, 0, IV_BYTES);
        try {
            Cipher cipher = AES_GCM_CIPHER.get();
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad.encode());
            int written = cipher.doFinal(plainBytes, 0, plainBytes.length, combined, IV_BYTES);
            if (written != plainBytes.length + TAG_BYTES) {
                combined = Arrays.copyOf(combined, IV_BYTES + written);
            }
            return PREFIX + primaryKeyId + ":" + B64_ENCODER.encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE, "Failed to encrypt secret", e);
        }
    }

    public String decrypt(String ciphertext, Aad aad) {
        Objects.requireNonNull(aad, "aad must not be null");
        ParsedCiphertext parsed = parseCiphertext(ciphertext);
        SecretKey key = keyring.get(parsed.keyId());
        if (key == null) {
            throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE,
                "Unknown decryption keyId: " + parsed.keyId());
        }
        byte[] combined = parsed.combined();
        try {
            Cipher cipher = AES_GCM_CIPHER.get();
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, combined, 0, IV_BYTES));
            cipher.updateAAD(aad.encode());
            byte[] pt = cipher.doFinal(combined, IV_BYTES, combined.length - IV_BYTES);
            return new String(pt, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE,
                "Failed to decrypt secret (key mismatch or AAD violation)", e);
        }
    }

    /** 提取密文使用的 {@code keyId}（不解密），用于轮换期清点与在途写入拦截。 */
    public static String extractKeyId(String ciphertext) {
        return parseCiphertext(ciphertext).keyId();
    }

    private record ParsedCiphertext(String keyId, byte[] combined) {
    }

    private static ParsedCiphertext parseCiphertext(String ciphertext) {
        if (ciphertext == null || !ciphertext.startsWith(PREFIX)) {
            throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE, "Invalid ciphertext prefix");
        }
        int sep = ciphertext.indexOf(':', PREFIX.length());
        if (sep <= PREFIX.length() || sep == ciphertext.length() - 1) {
            throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE, "Malformed ciphertext header");
        }
        String keyId = ciphertext.substring(PREFIX.length(), sep);
        validateKeyId(keyId);
        final byte[] combined;
        try {
            combined = B64_DECODER.decode(ciphertext.substring(sep + 1));
        } catch (IllegalArgumentException e) {
            throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE, "Malformed base64 ciphertext", e);
        }
        if (combined.length < IV_BYTES + TAG_BYTES) {
            throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE, "Truncated ciphertext");
        }
        return new ParsedCiphertext(keyId, combined);
    }

    private void ensureWritable() {
        if (!isPersistentAvailable()) {
            throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE,
                "No persistent encryption key configured; refusing to persist secrets (fail-closed)");
        }
    }

    private static void validateKeyId(String keyId) {
        if (keyId == null || !KEY_ID_PATTERN.matcher(keyId).matches()) {
            throw new IllegalArgumentException("Invalid keyId: " + keyId);
        }
    }

    /** RFC 5869 HKDF-SHA256 派生 256-bit AES 密钥。 */
    static SecretKey deriveAes256Key(byte[] ikm, String keyId) {
        try {
            // HKDF-Extract(salt, IKM)
            Mac extract = Mac.getInstance("HmacSHA256");
            extract.init(new SecretKeySpec(HKDF_SALT, "HmacSHA256"));
            byte[] prk = extract.doFinal(ikm);

            // HKDF-Expand(PRK, info, 32) -> single iteration T(1) = HMAC(PRK, info || 0x01)
            byte[] info = ("halo-music-secretbox-v2|" + keyId).getBytes(StandardCharsets.UTF_8);
            Mac expand = Mac.getInstance("HmacSHA256");
            expand.init(new SecretKeySpec(prk, "HmacSHA256"));
            expand.update(info);
            expand.update((byte) 0x01);
            byte[] okm = expand.doFinal();
            return new SecretKeySpec(okm, "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HKDF-SHA256 unavailable", e);
        }
    }

    private static LoadedKeys loadFromEnvironment(PluginsRootGetter rootGetter) {
        String ringEnv = System.getenv("MUSIC_SECRET_KEYRING");
        if (ringEnv != null && !ringEnv.isBlank()) {
            try {
                Map<String, SecretKey> map = new LinkedHashMap<>();
                String primary = null;
                for (String entry : ringEnv.split(",")) {
                    String trimmed = entry.trim();
                    if (trimmed.isEmpty()) continue;
                    int idx = trimmed.indexOf(':');
                    if (idx <= 0) throw new IllegalArgumentException("Invalid keyring entry");
                    String id = trimmed.substring(0, idx).trim();
                    byte[] raw = Base64.getDecoder().decode(trimmed.substring(idx + 1).trim());
                    validateKeyId(id);
                    if (raw.length < MIN_MASTER_KEY_BYTES) {
                        throw new IllegalArgumentException("Key " + id + " shorter than 32 bytes");
                    }
                    if (primary == null) primary = id;
                    map.put(id, deriveAes256Key(raw, id));
                }
                if (primary != null) {
                    return new LoadedKeys(primary, map, true);
                }
            } catch (RuntimeException e) {
                log.error("[music-v1] MUSIC_SECRET_KEYRING 配置无效，进入 fail-closed 状态: {}", e.getMessage());
                return new LoadedKeys(null, Map.of(), false);
            }
        }

        String singleEnv = System.getenv("MUSIC_SECRET_KEY");
        if (singleEnv != null && !singleEnv.isBlank()) {
            byte[] raw = decodeKeyMaterial(singleEnv.trim());
            if (raw.length < MIN_MASTER_KEY_BYTES) {
                log.error("[music-v1] MUSIC_SECRET_KEY 长度不足 32 字节，进入 fail-closed 状态");
                return new LoadedKeys(null, Map.of(), false);
            }
            return new LoadedKeys("k1", Map.of("k1", deriveAes256Key(raw, "k1")), true);
        }

        try {
            String fileEnv = System.getenv("MUSIC_SECRET_FILE");
            Path path = (fileEnv != null && !fileEnv.isBlank())
                ? Path.of(fileEnv.trim())
                : rootGetter.get().resolve("plugin-ncm").resolve("secret-v1.key");
            if (Files.exists(path)) {
                String content = Files.readString(path, StandardCharsets.UTF_8).trim();
                byte[] raw = decodeKeyMaterial(content);
                if (raw.length < MIN_MASTER_KEY_BYTES) {
                    log.error("[music-v1] 密钥文件 {} 长度不足 32 字节，进入 fail-closed 状态", path);
                    return new LoadedKeys(null, Map.of(), false);
                }
                return new LoadedKeys("file-v1", Map.of("file-v1", deriveAes256Key(raw, "file-v1")), true);
            }
            Files.createDirectories(path.getParent());
            byte[] generated = new byte[32];
            THREAD_RANDOM.get().nextBytes(generated);
            String encoded = "base64:" + Base64.getEncoder().encodeToString(generated) + "\n";
            Path tmp = null;
            try {
                try {
                    var perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
                    tmp = Files.createTempFile(path.getParent(), ".secret-v1-", ".tmp", perms);
                } catch (UnsupportedOperationException ex) {
                    tmp = Files.createTempFile(path.getParent(), ".secret-v1-", ".tmp");
                }
                Files.writeString(tmp, encoded, StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                try {
                    Files.createLink(path, tmp);
                } catch (UnsupportedOperationException | SecurityException ex) {
                    Files.move(tmp, path);
                }
                return new LoadedKeys("file-v1", Map.of("file-v1", deriveAes256Key(generated, "file-v1")), true);
            } catch (java.nio.file.FileAlreadyExistsException race) {
                // 另一副本已原子发布完整密钥文件：回读同一份密钥，保持多副本一致
                String content = Files.readString(path, StandardCharsets.UTF_8).trim();
                byte[] raw = decodeKeyMaterial(content);
                if (raw.length < MIN_MASTER_KEY_BYTES) {
                    log.error("[music-v1] 竞争回读密钥文件 {} 长度不足 32 字节，进入 fail-closed 状态", path);
                    return new LoadedKeys(null, Map.of(), false);
                }
                return new LoadedKeys("file-v1", Map.of("file-v1", deriveAes256Key(raw, "file-v1")), true);
            } finally {
                if (tmp != null) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException ignored) {
                        // best-effort cleanup
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            log.error("[music-v1] 无法读取或初始化持久密钥文件，进入 fail-closed 状态: {}", e.getMessage());
            return new LoadedKeys(null, Map.of(), false);
        }
    }

    private static byte[] decodeKeyMaterial(String raw) {
        if (raw.startsWith("base64:")) {
            return Base64.getDecoder().decode(raw.substring("base64:".length()).trim());
        }
        return raw.getBytes(StandardCharsets.UTF_8);
    }
}
