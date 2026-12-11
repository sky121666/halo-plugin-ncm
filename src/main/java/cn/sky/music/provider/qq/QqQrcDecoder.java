/*
 * Java QRC decoder based on the protocol and substitution tables in qrc-decoder 1.0.2
 * https://github.com/apoint123/qrc-decoder
 *
 * MIT License
 *
 * Copyright (c) [2025] [apoint123]
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package cn.sky.music.provider.qq;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.zip.InflaterInputStream;

final class QqQrcDecoder {

    private static final int BLOCK_BYTES = 8;
    private static final int MAX_ENCRYPTED_BYTES = 128 * 1024;
    private static final int MAX_PLAINTEXT_BYTES = 512 * 1024;
    private static final int KEY_HALF_MASK = 0x0FFFFFFF;

    private static final int[] INITIAL = {
        58, 50, 42, 34, 26, 18, 10, 2, 60, 52, 44, 36, 28, 20, 12, 4,
        62, 54, 46, 38, 30, 22, 14, 6, 64, 56, 48, 40, 32, 24, 16, 8,
        57, 49, 41, 33, 25, 17, 9, 1, 59, 51, 43, 35, 27, 19, 11, 3,
        61, 53, 45, 37, 29, 21, 13, 5, 63, 55, 47, 39, 31, 23, 15, 7
    };
    private static final int[] FINAL = {
        40, 8, 48, 16, 56, 24, 64, 32, 39, 7, 47, 15, 55, 23, 63, 31,
        38, 6, 46, 14, 54, 22, 62, 30, 37, 5, 45, 13, 53, 21, 61, 29,
        36, 4, 44, 12, 52, 20, 60, 28, 35, 3, 43, 11, 51, 19, 59, 27,
        34, 2, 42, 10, 50, 18, 58, 26, 33, 1, 41, 9, 49, 17, 57, 25
    };
    private static final int[] EXPANSION = {
        32, 1, 2, 3, 4, 5, 4, 5, 6, 7, 8, 9, 8, 9, 10, 11, 12, 13,
        12, 13, 14, 15, 16, 17, 16, 17, 18, 19, 20, 21, 20, 21, 22, 23, 24, 25,
        24, 25, 26, 27, 28, 29, 28, 29, 30, 31, 32, 1
    };
    private static final int[] ROUND_PERMUTATION = {
        16, 7, 20, 21, 29, 12, 28, 17, 1, 15, 23, 26, 5, 18, 31, 10,
        2, 8, 24, 14, 32, 27, 3, 9, 19, 13, 30, 6, 22, 11, 4, 25
    };
    private static final int[][] S_BOXES = {
        {
            14, 4, 13, 1, 2, 15, 11, 8, 3, 10, 6, 12, 5, 9, 0, 7,
            0, 15, 7, 4, 14, 2, 13, 1, 10, 6, 12, 11, 9, 5, 3, 8,
            4, 1, 14, 8, 13, 6, 2, 11, 15, 12, 9, 7, 3, 10, 5, 0,
            15, 12, 8, 2, 4, 9, 1, 7, 5, 11, 3, 14, 10, 0, 6, 13
        },
        {
            15, 1, 8, 14, 6, 11, 3, 4, 9, 7, 2, 13, 12, 0, 5, 10,
            3, 13, 4, 7, 15, 2, 8, 15, 12, 0, 1, 10, 6, 9, 11, 5,
            0, 14, 7, 11, 10, 4, 13, 1, 5, 8, 12, 6, 9, 3, 2, 15,
            13, 8, 10, 1, 3, 15, 4, 2, 11, 6, 7, 12, 0, 5, 14, 9
        },
        {
            10, 0, 9, 14, 6, 3, 15, 5, 1, 13, 12, 7, 11, 4, 2, 8,
            13, 7, 0, 9, 3, 4, 6, 10, 2, 8, 5, 14, 12, 11, 15, 1,
            13, 6, 4, 9, 8, 15, 3, 0, 11, 1, 2, 12, 5, 10, 14, 7,
            1, 10, 13, 0, 6, 9, 8, 7, 4, 15, 14, 3, 11, 5, 2, 12
        },
        {
            7, 13, 14, 3, 0, 6, 9, 10, 1, 2, 8, 5, 11, 12, 4, 15,
            13, 8, 11, 5, 6, 15, 0, 3, 4, 7, 2, 12, 1, 10, 14, 9,
            10, 6, 9, 0, 12, 11, 7, 13, 15, 1, 3, 14, 5, 2, 8, 4,
            3, 15, 0, 6, 10, 10, 13, 8, 9, 4, 5, 11, 12, 7, 2, 14
        },
        {
            2, 12, 4, 1, 7, 10, 11, 6, 8, 5, 3, 15, 13, 0, 14, 9,
            14, 11, 2, 12, 4, 7, 13, 1, 5, 0, 15, 10, 3, 9, 8, 6,
            4, 2, 1, 11, 10, 13, 7, 8, 15, 9, 12, 5, 6, 3, 0, 14,
            11, 8, 12, 7, 1, 14, 2, 13, 6, 15, 0, 9, 10, 4, 5, 3
        },
        {
            12, 1, 10, 15, 9, 2, 6, 8, 0, 13, 3, 4, 14, 7, 5, 11,
            10, 15, 4, 2, 7, 12, 9, 5, 6, 1, 13, 14, 0, 11, 3, 8,
            9, 14, 15, 5, 2, 8, 12, 3, 7, 0, 4, 10, 1, 13, 11, 6,
            4, 3, 2, 12, 9, 5, 15, 10, 11, 14, 1, 7, 6, 0, 8, 13
        },
        {
            4, 11, 2, 14, 15, 0, 8, 13, 3, 12, 9, 7, 5, 10, 6, 1,
            13, 0, 11, 7, 4, 9, 1, 10, 14, 3, 5, 12, 2, 15, 8, 6,
            1, 4, 11, 13, 12, 3, 7, 14, 10, 15, 6, 8, 0, 5, 9, 2,
            6, 11, 13, 8, 1, 4, 10, 7, 9, 5, 0, 15, 14, 2, 3, 12
        },
        {
            13, 2, 8, 4, 6, 15, 11, 1, 10, 9, 3, 14, 5, 0, 12, 7,
            1, 15, 13, 8, 10, 3, 7, 4, 12, 5, 6, 11, 0, 14, 9, 2,
            7, 11, 4, 1, 9, 12, 14, 2, 0, 6, 10, 13, 15, 3, 5, 8,
            2, 1, 14, 7, 4, 10, 8, 13, 15, 12, 9, 0, 3, 5, 6, 11
        }
    };

    private static final int[] KEY_PERMUTATION = {
        57, 49, 41, 33, 25, 17, 9, 1, 58, 50, 42, 34, 26, 18, 10, 2,
        59, 51, 43, 35, 27, 19, 11, 3, 60, 52, 44, 36,
        63, 55, 47, 39, 31, 23, 15, 7, 62, 54, 46, 38, 30, 22, 14, 6,
        61, 53, 45, 37, 29, 21, 13, 5, 28, 20, 12, 4
    };
    private static final int[] KEY_SELECTION = {
        14, 17, 11, 24, 1, 5, 3, 28, 15, 6, 21, 10, 23, 19, 12, 4,
        26, 8, 16, 7, 27, 20, 13, 2, 41, 52, 31, 37, 47, 55, 30, 40,
        51, 45, 33, 48, 44, 49, 39, 56, 34, 53, 46, 42, 50, 36, 29, 32
    };
    private static final int[] KEY_ROTATIONS = {1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1};
    private static final long[][] DECRYPT_ROUNDS = decryptRounds();

    private QqQrcDecoder() {
    }

    static String decode(String hex) {
        if (hex.isEmpty() || hex.length() % (BLOCK_BYTES * 2) != 0 || hex.length() > MAX_ENCRYPTED_BYTES * 2) {
            return null;
        }
        try {
            byte[] data = HexFormat.of().parseHex(hex);
            ByteBuffer blocks = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            for (int offset = 0; offset < data.length; offset += BLOCK_BYTES) {
                long state = permute(readWords(blocks, offset), Long.SIZE, INITIAL);
                for (long[] keys : DECRYPT_ROUNDS) {
                    state = applyRounds(state, keys);
                }
                long decoded = permute(state, Long.SIZE, FINAL);
                blocks.putInt(offset, (int) (decoded >>> 32));
                blocks.putInt(offset + Integer.BYTES, (int) decoded);
            }
            try (var stream = new InflaterInputStream(new ByteArrayInputStream(data))) {
                byte[] text = stream.readNBytes(MAX_PLAINTEXT_BYTES + 1);
                if (text.length > MAX_PLAINTEXT_BYTES) return null;
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(text)).toString();
            }
        } catch (IOException | IllegalArgumentException ignored) {
            return null;
        }
    }

    private static long[][] decryptRounds() {
        // Public wire-format constants. Each block goes through D(K3), E(K2), then D(K1).
        ByteBuffer key = ByteBuffer.wrap(new byte[]{
            33, 64, 35, 41, 40, 42, 36, 37, 49, 50, 51, 90,
            88, 67, 33, 64, 33, 64, 35, 41, 40, 78, 72, 76
        }).order(ByteOrder.LITTLE_ENDIAN);
        return new long[][]{
            roundKeys(readWords(key, 16), true),
            roundKeys(readWords(key, 8), false),
            roundKeys(readWords(key, 0), true)
        };
    }

    private static long[] roundKeys(long key, boolean reverse) {
        long permuted = permute(key, Long.SIZE, KEY_PERMUTATION);
        int c = (int) (permuted >>> 28);
        int d = (int) permuted & KEY_HALF_MASK;
        long[] keys = new long[KEY_ROTATIONS.length];
        for (int round = 0; round < keys.length; round++) {
            c = rotateKeyHalf(c, KEY_ROTATIONS[round]);
            d = rotateKeyHalf(d, KEY_ROTATIONS[round]);
            // QQ's second key selection reads D one bit to the right of standard DES.
            long joined = ((long) c << 28) | ((d << 1) & KEY_HALF_MASK);
            keys[reverse ? keys.length - round - 1 : round] = permute(joined, 56, KEY_SELECTION);
        }
        return keys;
    }

    private static int rotateKeyHalf(int value, int shift) {
        return ((value << shift) | (value >>> (28 - shift))) & KEY_HALF_MASK;
    }

    private static long applyRounds(long state, long[] keys) {
        int left = (int) (state >>> 32);
        int right = (int) state;
        for (long key : keys) {
            int next = left ^ roundFunction(right, key);
            left = right;
            right = next;
        }
        return joinWords(right, left);
    }

    private static int roundFunction(int right, long key) {
        long expanded = permute(right, Integer.SIZE, EXPANSION) ^ key;
        int substituted = 0;
        for (int box = 0; box < S_BOXES.length; box++) {
            int bits = (int) (expanded >>> (42 - box * 6)) & 63;
            int index = (bits & 32) | ((bits & 1) << 4) | ((bits >>> 1) & 15);
            substituted = (substituted << 4) | S_BOXES[box][index];
        }
        return (int) permute(substituted, Integer.SIZE, ROUND_PERMUTATION);
    }

    private static long permute(long value, int width, int[] positions) {
        long result = 0;
        for (int position : positions) {
            result = (result << 1) | ((value >>> (width - position)) & 1L);
        }
        return result;
    }

    private static long readWords(ByteBuffer data, int offset) {
        return joinWords(data.getInt(offset), data.getInt(offset + Integer.BYTES));
    }

    private static long joinWords(int high, int low) {
        return ((long) high << 32) | Integer.toUnsignedLong(low);
    }
}
