// AGPL-3.0 · Deterministic cross-platform 4D-Octree PNG8 quantization & JPEG downscaling for folia-major assets

import { spawnSync } from 'node:child_process';
import { existsSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { join } from 'node:path';
import { deflateSync } from 'node:zlib';

const PNG_SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
const OCTREE_DEPTH = 5;
const JPEG_MAX_DIM = 640;
const JPEG_QUALITY = '0.80';

const CRC_TABLE = (() => {
    const table = new Uint32Array(256);
    for (let n = 0; n < 256; n += 1) {
        let c = n;
        for (let k = 0; k < 8; k += 1) {
            c = (c & 1) !== 0 ? (0xedb88320 ^ (c >>> 1)) >>> 0 : c >>> 1;
        }
        table[n] = c;
    }
    return table;
})();

function crc32(buf) {
    let c = 0xffffffff;
    for (let i = 0; i < buf.length; i += 1) {
        c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
    }
    return (c ^ 0xffffffff) >>> 0;
}

function pngChunk(type, data) {
    const lenBuf = Buffer.allocUnsafe(4);
    lenBuf.writeUInt32BE(data.length, 0);
    const typeAndData = Buffer.concat([Buffer.from(type, 'ascii'), data]);
    const crcBuf = Buffer.allocUnsafe(4);
    crcBuf.writeUInt32BE(crc32(typeAndData), 0);
    return Buffer.concat([lenBuf, typeAndData, crcBuf]);
}

function createOctreeNode(isLeaf = false) {
    return {
        children: isLeaf ? null : new Array(16).fill(null),
        sr: 0,
        sg: 0,
        sb: 0,
        sa: 0,
        cnt: 0,
        isLeaf,
        idx: 0,
    };
}

function childIndexAt(r, g, b, a, level) {
    const shift = 7 - level;
    return (((r >> shift) & 1) << 3)
        | (((g >> shift) & 1) << 2)
        | (((b >> shift) & 1) << 1)
        | ((a >> shift) & 1);
}

function buildOctreePalette(rgba, maxColors) {
    const freqMap = new Map();
    let hasTransparent = false;

    for (let i = 0; i < rgba.length; i += 4) {
        const a = rgba[i + 3];
        if (a === 0) {
            hasTransparent = true;
            continue;
        }
        const key = (((rgba[i] << 24) | (rgba[i + 1] << 16) | (rgba[i + 2] << 8) | a) >>> 0);
        freqMap.set(key, (freqMap.get(key) ?? 0) + 1);
    }

    if (freqMap.size === 0) {
        return { root: null, palette: [[0, 0, 0, 0]], hasTransparent: true };
    }

    const limit = hasTransparent ? maxColors - 1 : maxColors;
    const root = createOctreeNode(false);
    const reducible = Array.from({ length: OCTREE_DEPTH }, () => []);
    let leaves = 0;

    for (const [key, cnt] of freqMap.entries()) {
        const r = (key >>> 24) & 0xff;
        const g = (key >>> 16) & 0xff;
        const b = (key >>> 8) & 0xff;
        const a = key & 0xff;
        let node = root;
        for (let lvl = 0; lvl < OCTREE_DEPTH; lvl += 1) {
            const cid = childIndexAt(r, g, b, a, lvl);
            let next = node.children[cid];
            if (!next) {
                const isLeaf = lvl === OCTREE_DEPTH - 1;
                next = createOctreeNode(isLeaf);
                node.children[cid] = next;
                if (isLeaf) {
                    leaves += 1;
                } else {
                    reducible[lvl].push(next);
                }
            }
            node = next;
        }
        node.sr += r * cnt;
        node.sg += g * cnt;
        node.sb += b * cnt;
        node.sa += a * cnt;
        node.cnt += cnt;
    }

    for (let lvl = OCTREE_DEPTH - 2; lvl >= 0 && leaves > limit; lvl -= 1) {
        const candidates = [];
        for (const node of reducible[lvl]) {
            const activeChildren = node.children.filter(Boolean);
            if (activeChildren.length === 1) {
                const only = activeChildren[0];
                node.sr = only.sr;
                node.sg = only.sg;
                node.sb = only.sb;
                node.sa = only.sa;
                node.cnt = only.cnt;
                node.children = null;
                node.isLeaf = true;
            } else if (activeChildren.length > 1) {
                let totalCnt = 0;
                for (const child of activeChildren) {
                    totalCnt += child.cnt;
                }
                candidates.push({ totalCnt, node, activeChildren });
            }
        }
        candidates.sort((left, right) => left.totalCnt - right.totalCnt);
        for (const { node, activeChildren } of candidates) {
            if (leaves <= limit) break;
            for (const child of activeChildren) {
                node.sr += child.sr;
                node.sg += child.sg;
                node.sb += child.sb;
                node.sa += child.sa;
                node.cnt += child.cnt;
            }
            node.children = null;
            node.isLeaf = true;
            leaves -= activeChildren.length - 1;
        }
    }

    const palette = hasTransparent ? [[0, 0, 0, 0]] : [];
    const collect = node => {
        if (node.isLeaf) {
            node.idx = palette.length;
            palette.push([
                Math.round(node.sr / node.cnt),
                Math.round(node.sg / node.cnt),
                Math.round(node.sb / node.cnt),
                Math.round(node.sa / node.cnt),
            ]);
            return;
        }
        for (const child of node.children) {
            if (child) collect(child);
        }
    };
    collect(root);

    return { root, palette, hasTransparent };
}

function encodePng8(width, height, rgba) {
    const { root, palette, hasTransparent } = buildOctreePalette(rgba, 256);
    const palLen = palette.length;
    const scanlines = Buffer.allocUnsafe(height * (1 + width));
    const lookupCache = new Map();
    let srcOffset = 0;
    let dstOffset = 0;

    for (let y = 0; y < height; y += 1) {
        scanlines[dstOffset++] = 0;
        for (let x = 0; x < width; x += 1) {
            const r = rgba[srcOffset];
            const g = rgba[srcOffset + 1];
            const b = rgba[srcOffset + 2];
            const a = rgba[srcOffset + 3];
            srcOffset += 4;

            if (a === 0 && hasTransparent) {
                scanlines[dstOffset++] = 0;
                continue;
            }
            const key = (((r << 24) | (g << 16) | (b << 8) | a) >>> 0);
            let matched = lookupCache.get(key);
            if (matched === undefined) {
                let node = root;
                for (let lvl = 0; lvl < OCTREE_DEPTH && node && !node.isLeaf; lvl += 1) {
                    node = node.children[childIndexAt(r, g, b, a, lvl)];
                }
                matched = node ? node.idx : 0;
                lookupCache.set(key, matched);
            }
            scanlines[dstOffset++] = matched;
        }
    }

    const ihdr = Buffer.allocUnsafe(13);
    ihdr.writeUInt32BE(width, 0);
    ihdr.writeUInt32BE(height, 4);
    ihdr[8] = 8; // bit depth
    ihdr[9] = 3; // indexed color
    ihdr[10] = 0; // compression
    ihdr[11] = 0; // filter
    ihdr[12] = 0; // interlace

    const plte = Buffer.allocUnsafe(palLen * 3);
    const trnsAlpha = new Uint8Array(palLen);
    let lastAlphaIdx = -1;
    for (let i = 0; i < palLen; i += 1) {
        const [r, g, b, a] = palette[i];
        plte[i * 3] = r;
        plte[i * 3 + 1] = g;
        plte[i * 3 + 2] = b;
        trnsAlpha[i] = a;
        if (a < 255) {
            lastAlphaIdx = i;
        }
    }

    const chunks = [
        PNG_SIGNATURE,
        pngChunk('IHDR', ihdr),
        pngChunk('PLTE', plte),
    ];
    if (lastAlphaIdx >= 0) {
        chunks.push(pngChunk('tRNS', Buffer.from(trnsAlpha.subarray(0, lastAlphaIdx + 1))));
    }
    chunks.push(pngChunk('IDAT', deflateSync(scanlines, { level: 9 })));
    chunks.push(pngChunk('IEND', Buffer.alloc(0)));
    return Buffer.concat(chunks);
}

function collectTargetAssets(projectDir) {
    const pngFiles = [];
    const pngDirs = [
        join(projectDir, 'src/components/visualizer/cappella/avatar'),
        join(projectDir, 'src/components/visualizer/cappella/emo'),
    ];
    for (const dir of pngDirs) {
        if (!existsSync(dir)) continue;
        for (const name of readdirSync(dir).sort()) {
            if (name.endsWith('.png')) {
                pngFiles.push(join(dir, name));
            }
        }
    }
    const miaoPath = join(projectDir, 'build/miao.png');
    if (existsSync(miaoPath)) {
        pngFiles.push(miaoPath);
    }

    const jpegFiles = [
        join(projectDir, 'assets/placeholder_cover.jpg'),
        join(projectDir, 'assets/placeholder_cover-2.jpg'),
    ].filter(file => existsSync(file));

    return { pngFiles, jpegFiles };
}

const RESIZE_JPEG_JAVA = `import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

public class ResizeJpeg {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            throw new IllegalArgumentException("Usage: ResizeJpeg <maxDim> <quality> <file...>");
        }
        int maxDim = Integer.parseInt(args[0]);
        float quality = Float.parseFloat(args[1]);
        for (int i = 2; i < args.length; i++) {
            process(new File(args[i]), maxDim, quality);
        }
    }

    private static void process(File src, int maxDim, float quality) throws Exception {
        BufferedImage input = ImageIO.read(src);
        if (input == null) {
            throw new IllegalStateException("Failed to decode JPEG: " + src);
        }
        int w = input.getWidth();
        int h = input.getHeight();
        int tw = w;
        int th = h;
        if (Math.max(w, h) > maxDim) {
            double scale = (double) maxDim / (double) Math.max(w, h);
            tw = Math.max(1, (int) Math.round(w * scale));
            th = Math.max(1, (int) Math.round(h * scale));
        }

        BufferedImage output = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = output.createGraphics();
        try {
            g2.setColor(Color.BLACK);
            g2.fillRect(0, 0, tw, th);
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.drawImage(input, 0, 0, tw, th, null);
        } finally {
            g2.dispose();
        }

        File parent = src.toPath().toAbsolutePath().getParent().toFile();
        File tmp = File.createTempFile("folia-rejpeg-", ".jpg", parent);
        try {
            Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpg");
            if (!writers.hasNext()) {
                throw new IllegalStateException("No JPEG ImageWriter available");
            }
            ImageWriter writer = writers.next();
            try (ImageOutputStream ios = ImageIO.createImageOutputStream(tmp)) {
                ImageWriteParam param = writer.getDefaultWriteParam();
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
                writer.setOutput(ios);
                writer.write(null, new IIOImage(output, null, null), param);
            } finally {
                writer.dispose();
            }

            BufferedImage verify = ImageIO.read(tmp);
            if (verify == null || verify.getWidth() != tw || verify.getHeight() != th) {
                throw new IllegalStateException("Verified JPEG mismatch for " + src);
            }
            if (tmp.length() < src.length()) {
                Files.move(tmp.toPath(), src.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp.toPath());
        }
    }
}
`;

export function optimizeFoliaAssets(projectDir, workDir) {
    const require = createRequire(join(projectDir, 'package.json'));
    const { PNG } = require('pngjs');
    const { pngFiles, jpegFiles } = collectTargetAssets(projectDir);

    let beforeBytes = 0;
    let afterBytes = 0;
    let pngCount = 0;
    let jpegCount = 0;

    for (const file of pngFiles) {
        const origBuf = readFileSync(file);
        beforeBytes += origBuf.length;
        const origPng = PNG.sync.read(origBuf);
        const outBuf = encodePng8(origPng.width, origPng.height, origPng.data);
        const decoded = PNG.sync.read(outBuf);
        if (decoded.width !== origPng.width || decoded.height !== origPng.height) {
            throw new Error(`PNG8 round-trip dimension mismatch for ${file}`);
        }
        if (outBuf.length < origBuf.length) {
            writeFileSync(file, outBuf);
            afterBytes += outBuf.length;
            pngCount += 1;
        } else {
            afterBytes += origBuf.length;
        }
    }

    if (jpegFiles.length > 0) {
        const jpegBefore = new Map(jpegFiles.map(file => [file, statSync(file).size]));
        for (const size of jpegBefore.values()) {
            beforeBytes += size;
        }

        const javaFile = join(workDir, 'ResizeJpeg.java');
        writeFileSync(javaFile, RESIZE_JPEG_JAVA);
        const result = spawnSync('java', [javaFile, String(JPEG_MAX_DIM), JPEG_QUALITY, ...jpegFiles], {
            cwd: workDir,
            stdio: 'pipe',
            encoding: 'utf8',
        });

        if (result.error?.code === 'ENOENT') {
            console.warn('[folia] Java runtime not found; skipping JPEG resize and keeping original placeholder covers.');
            for (const size of jpegBefore.values()) {
                afterBytes += size;
            }
        } else if (result.error) {
            throw result.error;
        } else if (result.status !== 0) {
            const detail = (result.stderr || result.stdout || '').trim();
            throw new Error(`ResizeJpeg exited with ${result.status}${detail ? `: ${detail}` : ''}`);
        } else {
            for (const file of jpegFiles) {
                const newSize = statSync(file).size;
                afterBytes += newSize;
                if (newSize < jpegBefore.get(file)) {
                    jpegCount += 1;
                }
            }
        }
    }

    const savedPct = beforeBytes > 0
        ? (((beforeBytes - afterBytes) / beforeBytes) * 100).toFixed(1)
        : '0.0';
    console.log(
        `[folia] Optimized ${pngCount} PNG + ${jpegCount} JPEG assets: `
        + `${(beforeBytes / 1024).toFixed(0)} KB -> ${(afterBytes / 1024).toFixed(0)} KB (-${savedPct}%)`,
    );

    return { pngCount, jpegCount, beforeBytes, afterBytes };
}
