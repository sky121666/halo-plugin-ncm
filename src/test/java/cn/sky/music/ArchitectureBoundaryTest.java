package cn.sky.music;

import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.sky.music.app.MusicPlugin;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 架构依赖方向硬约束（纯 JDK 21 字节码常量池扫描，零第三方测试依赖）：
 * <ul>
 *   <li>{@code spi} 零依赖内部实现包；</li>
 *   <li>{@code core} 禁止依赖 {@code provider} / {@code app} / {@code legacy}；</li>
 *   <li>{@code provider.<x>} 仅依赖 {@code spi}，禁止依赖 {@code core}/{@code app}/{@code legacy} 且禁止互相依赖；</li>
 *   <li>{@code legacy} 严禁被 {@code spi}/{@code core}/{@code provider} 反向引用。</li>
 * </ul>
 */
class ArchitectureBoundaryTest {

    private static final Pattern INTERNAL_DESC_PATTERN = Pattern.compile("L(cn/sky/music/[A-Za-z0-9_/$]+);");

    private static Map<String, Set<String>> classDeps;

    @BeforeAll
    static void scanProductionBytecode() throws Exception {
        Path classesRoot = Path.of(MusicPlugin.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path baseDir = classesRoot.resolve("cn/sky/music");
        Map<String, Set<String>> deps = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(baseDir)) {
            List<Path> classFiles = walk
                .filter(Files::isRegularFile)
                .filter(p -> p.getFileName().toString().endsWith(".class"))
                .sorted()
                .toList();
            for (Path classFile : classFiles) {
                String rel = classesRoot.relativize(classFile).toString();
                String className = rel.substring(0, rel.length() - ".class".length()).replace('/', '.');
                deps.put(className, extractInternalDependencies(classFile, className));
            }
        }
        classDeps = Map.copyOf(deps);
    }

    @Test
    void scannerDiscoversAllProductionLayersAndRealEdges() {
        assertTrue(classDeps.size() >= 80, "Expected >= 80 production classes, found " + classDeps.size());
        boolean hasAppToCore = classDeps.entrySet().stream()
            .filter(e -> inPackage(e.getKey(), "cn.sky.music.app"))
            .anyMatch(e -> e.getValue().stream().anyMatch(dep -> inPackage(dep, "cn.sky.music.core")));
        boolean hasProviderToSpi = classDeps.entrySet().stream()
            .filter(e -> inPackage(e.getKey(), "cn.sky.music.provider"))
            .anyMatch(e -> e.getValue().stream().anyMatch(dep -> inPackage(dep, "cn.sky.music.spi")));
        assertTrue(hasAppToCore, "Expected scanner to detect app -> core dependency");
        assertTrue(hasProviderToSpi, "Expected scanner to detect provider -> spi dependency");
    }

    @Test
    void spiHasNoInternalDependencies() {
        assertNoDependencies(
            "cn.sky.music.spi",
            List.of("cn.sky.music.core", "cn.sky.music.provider", "cn.sky.music.app", "cn.sky.music.legacy")
        );
    }

    @Test
    void coreDependsOnlyOnSpi() {
        assertNoDependencies(
            "cn.sky.music.core",
            List.of("cn.sky.music.provider", "cn.sky.music.app", "cn.sky.music.legacy")
        );
    }

    @Test
    void providersDependOnlyOnSpi() {
        assertNoDependencies(
            "cn.sky.music.provider",
            List.of("cn.sky.music.core", "cn.sky.music.app", "cn.sky.music.legacy")
        );
    }

    @Test
    void providersDoNotDependOnEachOther() {
        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : classDeps.entrySet()) {
            String srcSlice = providerSlice(entry.getKey());
            if (srcSlice == null) continue;
            for (String dep : entry.getValue()) {
                String dstSlice = providerSlice(dep);
                if (dstSlice != null && !dstSlice.equals(srcSlice)) {
                    violations.add(entry.getKey() + " -> " + dep);
                }
            }
        }
        assertTrue(violations.isEmpty(), "Cross-provider dependencies forbidden:\n" + String.join("\n", violations));
    }

    @Test
    void legacyIsNeverReferencedByCoreOrProviders() {
        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : classDeps.entrySet()) {
            String cls = entry.getKey();
            if (!inPackage(cls, "cn.sky.music.spi")
                && !inPackage(cls, "cn.sky.music.core")
                && !inPackage(cls, "cn.sky.music.provider")) {
                continue;
            }
            for (String dep : entry.getValue()) {
                if (inPackage(dep, "cn.sky.music.legacy")) {
                    violations.add(cls + " -> " + dep);
                }
            }
        }
        assertTrue(violations.isEmpty(), "Legacy references forbidden:\n" + String.join("\n", violations));
    }

    private static void assertNoDependencies(String sourcePkg, List<String> forbiddenPkgs) {
        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : classDeps.entrySet()) {
            if (!inPackage(entry.getKey(), sourcePkg)) continue;
            for (String dep : entry.getValue()) {
                for (String forbidden : forbiddenPkgs) {
                    if (inPackage(dep, forbidden)) {
                        violations.add(entry.getKey() + " -> " + dep);
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), "Forbidden dependencies from " + sourcePkg + ":\n" + String.join("\n", violations));
    }

    private static boolean inPackage(String className, String pkg) {
        return className.startsWith(pkg + ".");
    }

    private static String providerSlice(String className) {
        String prefix = "cn.sky.music.provider.";
        if (!className.startsWith(prefix)) return null;
        String rest = className.substring(prefix.length());
        int dot = rest.indexOf('.');
        return dot > 0 ? rest.substring(0, dot) : null;
    }

    private static Set<String> extractInternalDependencies(Path classFile, String selfClass) throws IOException {
        Map<Integer, String> utf8 = new HashMap<>();
        List<Integer> classNameIndices = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(classFile)))) {
            int magic = in.readInt();
            if (magic != 0xCAFEBABE) {
                throw new IOException("Invalid class file: " + classFile);
            }
            in.readUnsignedShort(); // minor
            in.readUnsignedShort(); // major
            int cpCount = in.readUnsignedShort();
            for (int i = 1; i < cpCount; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8.put(i, in.readUTF());
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                    case 5, 6 -> {
                        in.skipNBytes(8);
                        i++; // Long & Double occupy two constant pool slots
                    }
                    case 7 -> classNameIndices.add(in.readUnsignedShort());
                    case 8, 16, 19, 20 -> in.skipNBytes(2);
                    case 15 -> in.skipNBytes(3);
                    default -> throw new IOException("Unsupported constant pool tag " + tag + " in " + classFile);
                }
            }
        }
        Set<String> deps = new HashSet<>();
        for (int idx : classNameIndices) {
            String raw = utf8.get(idx);
            if (raw != null && raw.startsWith("cn/sky/music/")) {
                String fqcn = raw.replace('/', '.');
                if (!fqcn.equals(selfClass)) deps.add(fqcn);
            }
        }
        for (String val : utf8.values()) {
            if (!val.contains("cn/sky/music/")) continue;
            Matcher m = INTERNAL_DESC_PATTERN.matcher(val);
            while (m.find()) {
                String fqcn = m.group(1).replace('/', '.');
                if (!fqcn.equals(selfClass)) deps.add(fqcn);
            }
        }
        return deps;
    }
}
