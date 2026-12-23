package com.dianzhong.creatid;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * JEI 对比与安全合并引擎（纯数据结构与文件序列化，无任何客户端或 JEI 类依赖，可安全运行于独立服务端）。
 * <p>
 * 合并原则：
 * <ul>
 *   <li><b>永不缩小数量</b>：保留 {@code creat-id} 扫描器读出的大数量（如量子压缩机 10000 煤炭不会被 JEI 图标的 1 覆盖）；</li>
 *   <li><b>自动补全遗漏原料与产物</b>：JEI 中有而扫描器漏掉的槽位自动补齐，扫描器低估的数量按 {@code max} 升级；</li>
 *   <li><b>兼容拆分/聚合槽位</b>：扫描器为 {@code item#4} 而 JEI 拆成 4 个 {@code item#1} 时不重复叠加。</li>
 * </ul>
 */
public final class JeiRecipeMerge {
    public static final Path OVERRIDE_FILE = Path.of("config", "creat_id", "jei_overrides.tsv");
    private static final int MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024;
    /** 只参与、不消耗的催化剂（神秘农业注魔水晶等）。 */
    private static final Set<String> CATALYSTS = Set.of(
            "mysticalagriculture:infusion_crystal",
            "mysticalagriculture:master_infusion_crystal",
            "mysticalagriculture:awakened_supremium_essence_crystal");

    public static boolean isCatalystSlot(String slot) {
        if (slot == null || slot.isBlank()) {
            return false;
        }
        int at = slot.lastIndexOf('#');
        String ids = at > 0 ? slot.substring(0, at) : slot;
        boolean any = false;
        for (String id : ids.split("\\|")) {
            String trimmed = id.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            any = true;
            if (!CATALYSTS.contains(trimmed)) {
                return false;
            }
        }
        return any;
    }

    private JeiRecipeMerge() {
    }

    public record JeiPatch(String id, List<String> slots, List<String> outputs) {
    }

    public record DiffRecord(
            String id,
            String type,
            List<String> scanSlots,
            List<String> jeiSlots,
            List<String> mergedSlots,
            List<String> scanOutputs,
            List<String> jeiOutputs,
            List<String> mergedOutputs
    ) {
        public String toTsv() {
            return id + "\t" + type + "\t"
                    + String.join(";", scanSlots) + "\t"
                    + String.join(";", jeiSlots) + "\t"
                    + String.join(";", mergedSlots) + "\t"
                    + String.join(",", scanOutputs) + "\t"
                    + String.join(",", jeiOutputs) + "\t"
                    + String.join(",", mergedOutputs);
        }
    }

    private static final class MutableSlot {
        final LinkedHashSet<String> ids;
        long total;
        long remaining;

        MutableSlot(LinkedHashSet<String> ids, long amount) {
            this.ids = ids;
            this.total = amount;
            this.remaining = amount;
        }

        boolean intersects(Set<String> other) {
            for (String id : ids) {
                if (other.contains(id)) {
                    return true;
                }
            }
            return false;
        }

        String format() {
            return String.join("|", ids) + "#" + total;
        }
    }

    /**
     * 安全合并输入槽：
     * 保留 {@code scanSlots} 全部已有槽位与数量，再用 {@code jeiInputSlots} 补全缺失槽位并按最大值升级不足数量。
     */
    public static List<String> mergeSlots(List<String> scanSlots, List<String> jeiInputSlots) {
        List<MutableSlot> slots = new ArrayList<>();
        if (scanSlots != null) {
            for (String raw : scanSlots) {
                MutableSlot parsed = parseSlot(raw);
                if (parsed != null && !isCatalystSlot(raw)) {
                    slots.add(parsed);
                }
            }
        }
        if (jeiInputSlots != null) {
            for (String rawJei : jeiInputSlots) {
                if (rawJei == null || rawJei.isBlank() || isCatalystSlot(rawJei)) {
                    continue;
                }
                MutableSlot jei = parseSlot(rawJei);
                if (jei == null) {
                    continue;
                }
                long needLeft = jei.total;
                MutableSlot exactMatch = null;
                // 第一轮：优先从完全同 ID 集合的已有槽位扣减
                for (MutableSlot existing : slots) {
                    if (existing.ids.equals(jei.ids)) {
                        if (exactMatch == null) {
                            exactMatch = existing;
                        }
                        if (existing.remaining > 0L && needLeft > 0L) {
                            long take = Math.min(existing.remaining, needLeft);
                            existing.remaining -= take;
                            needLeft -= take;
                        }
                    }
                }
                // 第二轮：再从存在交集（标签/单物品互通）的已有槽位扣减
                if (needLeft > 0L) {
                    for (MutableSlot existing : slots) {
                        if (!existing.ids.equals(jei.ids) && existing.remaining > 0L && existing.intersects(jei.ids)) {
                            long take = Math.min(existing.remaining, needLeft);
                            existing.remaining -= take;
                            needLeft -= take;
                            if (needLeft <= 0L) {
                                break;
                            }
                        }
                    }
                }
                if (needLeft > 0L) {
                    if (exactMatch != null) {
                        exactMatch.total = saturatingAdd(exactMatch.total, needLeft);
                    } else {
                        MutableSlot added = new MutableSlot(jei.ids, needLeft);
                        added.remaining = 0L;
                        slots.add(added);
                    }
                }
            }
        }
        List<String> out = new ArrayList<>(slots.size());
        for (MutableSlot slot : slots) {
            out.add(slot.format());
        }
        return out;
    }

    /**
     * 安全合并输出列表：
     * 若扫描结果为 UNKNOWN 则直接使用 JEI 输出；否则保留已有产物并按最大值升级数量、补全漏掉的副产物。
     */
    public static List<String> mergeOutputs(List<String> scanOutputs, List<String> jeiOutputs) {
        boolean scanUnknown = scanOutputs == null || scanOutputs.isEmpty()
                || (scanOutputs.size() == 1 && scanOutputs.get(0).startsWith("UNKNOWN"));
        if (scanUnknown) {
            return jeiOutputs == null || jeiOutputs.isEmpty()
                    ? (scanOutputs == null ? List.of("UNKNOWN") : List.copyOf(scanOutputs))
                    : List.copyOf(jeiOutputs);
        }
        LinkedHashMap<String, Long> merged = new LinkedHashMap<>();
        for (String entry : scanOutputs) {
            parseOutputInto(entry, merged, false);
        }
        if (jeiOutputs != null) {
            LinkedHashMap<String, Long> jeiMap = new LinkedHashMap<>();
            for (String entry : jeiOutputs) {
                parseOutputInto(entry, jeiMap, true);
            }
            for (var e : jeiMap.entrySet()) {
                merged.merge(e.getKey(), e.getValue(), Math::max);
            }
        }
        List<String> out = new ArrayList<>(merged.size());
        for (var e : merged.entrySet()) {
            out.add(e.getKey() + "x" + e.getValue());
        }
        return out;
    }

    /** 用 JEI 提取到的槽位与输出合并现有快照；若完全一致则返回原快照引用。 */
    public static RecipeScanner.Snapshot mergeSnapshot(
            RecipeScanner.Snapshot scan,
            List<String> jeiInputSlots,
            List<String> jeiOutputs
    ) {
        if (scan == null) {
            return null;
        }
        List<String> mergedSlots = mergeSlots(scan.slots(), jeiInputSlots);
        List<String> mergedOutputs = mergeOutputs(scan.outputs(), jeiOutputs);
        if (mergedSlots.equals(scan.slots()) && mergedOutputs.equals(scan.outputs())) {
            return scan;
        }
        LinkedHashSet<String> flatSet = new LinkedHashSet<>();
        for (String slot : mergedSlots) {
            int hash = slot.lastIndexOf('#');
            String options = hash > 0 ? slot.substring(0, hash) : slot;
            for (String option : options.split("\\|")) {
                String trimmed = option.trim();
                if (!trimmed.isEmpty()) {
                    flatSet.add(trimmed);
                }
            }
        }
        List<String> mergedInputs = flatSet.isEmpty() ? scan.inputs() : new ArrayList<>(flatSet);
        return new RecipeScanner.Snapshot(scan.id(), scan.type(), mergedInputs, mergedOutputs, mergedSlots);
    }

    // ------------------------------------------------------------------
    // 持久化与网络序列化（TSV + GZIP）
    // ------------------------------------------------------------------

    public static String serializeOverrides(Map<String, JeiPatch> patches) {
        StringBuilder sb = new StringBuilder("id\tslots\toutputs\n");
        TreeMap<String, JeiPatch> sorted = new TreeMap<>(patches);
        for (JeiPatch patch : sorted.values()) {
            if (patch == null || patch.id() == null || patch.id().isBlank()) {
                continue;
            }
            sb.append(sanitizeCell(patch.id())).append('\t')
                    .append(sanitizeCell(String.join(";", patch.slots()))).append('\t')
                    .append(sanitizeCell(String.join(",", patch.outputs()))).append('\n');
        }
        return sb.toString();
    }

    public static Map<String, JeiPatch> parseOverrides(String tsv) {
        Map<String, JeiPatch> out = new LinkedHashMap<>();
        if (tsv == null || tsv.isBlank()) {
            return out;
        }
        String[] lines = tsv.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || (i == 0 && line.startsWith("id\t"))) {
                continue;
            }
            String[] cols = line.split("\t", -1);
            if (cols.length < 3) {
                continue;
            }
            String id = cols[0].trim();
            if (id.isEmpty()) {
                continue;
            }
            List<String> slots = splitNonEmpty(cols[1], ";");
            List<String> outputs = splitNonEmpty(cols[2], ",");
            if (slots.isEmpty() && outputs.isEmpty()) {
                continue;
            }
            out.put(id, new JeiPatch(id, slots, outputs));
        }
        return out;
    }

    public static Map<String, JeiPatch> loadOverrides(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return Map.of();
        }
        try {
            return parseOverrides(Files.readString(path, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            CreatId.LOGGER.warn("Failed to load JEI recipe overrides from {}", path, t);
            return Map.of();
        }
    }

    public static void saveOverrides(Path path, Map<String, JeiPatch> patches) {
        if (path == null || patches == null || patches.isEmpty()) {
            return;
        }
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, serializeOverrides(patches), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            CreatId.LOGGER.warn("Failed to save JEI recipe overrides to {}", path, t);
        }
    }

    public static void writeDiffReport(Path path, List<DiffRecord> diffs) {
        if (path == null || diffs == null) {
            return;
        }
        StringBuilder sb = new StringBuilder(
                "id\ttype\tscan_slots\tjei_slots\tmerged_slots\tscan_outputs\tjei_outputs\tmerged_outputs\n");
        for (DiffRecord diff : diffs) {
            sb.append(diff.toTsv()).append('\n');
        }
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            CreatId.LOGGER.warn("Failed to write JEI diff report to {}", path, t);
        }
    }

    public static byte[] compressOverrides(Map<String, JeiPatch> patches) throws IOException {
        byte[] raw = serializeOverrides(patches).getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(raw.length, 65536));
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            gzip.write(raw);
        }
        return baos.toByteArray();
    }

    public static Map<String, JeiPatch> decompressOverrides(byte[] gzipBytes) throws IOException {
        if (gzipBytes == null || gzipBytes.length == 0) {
            return Map.of();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzipBytes))) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > MAX_DECOMPRESSED_BYTES) {
                    throw new IOException("Decompressed JEI overrides exceed limit (" + MAX_DECOMPRESSED_BYTES + " bytes)");
                }
                out.write(buf, 0, n);
            }
        }
        return parseOverrides(out.toString(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // 内部解析工具
    // ------------------------------------------------------------------

    private static MutableSlot parseSlot(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int at = raw.lastIndexOf('#');
        String idsPart = at > 0 ? raw.substring(0, at) : raw;
        long amount = at > 0 ? parsePositiveLong(raw.substring(at + 1), 1L) : 1L;
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (String piece : idsPart.split("\\|")) {
            String trimmed = piece.trim();
            if (!trimmed.isEmpty()) {
                ids.add(trimmed);
            }
        }
        return ids.isEmpty() ? null : new MutableSlot(ids, amount);
    }

    private static void parseOutputInto(String entry, Map<String, Long> target, boolean sumDuplicates) {
        if (entry == null || entry.isBlank()) {
            return;
        }
        int sep = lastOutputCountSep(entry);
        String id = (sep > 0 ? entry.substring(0, sep) : entry).trim();
        if (id.isEmpty() || "UNKNOWN".equalsIgnoreCase(id)) {
            return;
        }
        long amt = sep > 0 ? parsePositiveLong(entry.substring(sep + 1), 1L) : 1L;
        if (sumDuplicates) {
            target.merge(id, amt, JeiRecipeMerge::saturatingAdd);
        } else {
            target.merge(id, amt, Math::max);
        }
    }

    private static int lastOutputCountSep(String entry) {
        int idx = entry.lastIndexOf('x');
        if (idx <= 0 || idx + 1 >= entry.length()) {
            return -1;
        }
        for (int i = idx + 1; i < entry.length(); i++) {
            char c = entry.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        return idx;
    }

    private static long parsePositiveLong(String s, long fallback) {
        try {
            long v = Long.parseLong(s.trim());
            return v > 0L ? v : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long saturatingAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0L) {
            return Long.MAX_VALUE;
        }
        return r;
    }

    private static List<String> splitNonEmpty(String text, String delimRegex) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : text.split(delimRegex)) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static String sanitizeCell(String value) {
        return value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
    }
}
