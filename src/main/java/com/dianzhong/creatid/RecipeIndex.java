package com.dianzhong.creatid;

import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 配方索引：进游戏自动建立一次，之后所有查询都走内存，不再重复遍历。
 * <p>
 * 供本模组命令使用，也可以被其他模组直接调用：
 * <pre>
 *   boolean real = RecipeIndex.produces("mekanism:alloy_infused");
 *   List&lt;String&gt; who = RecipeIndex.producersOf("minecraft:diamond");
 * </pre>
 */
public final class RecipeIndex {
    private static volatile boolean ready;
    private static final AtomicLong REVISION = new AtomicLong(0L);
    private static final AtomicLong BUILD_REVISION = new AtomicLong(0L);
    private static volatile int jeiPatchedCount;
    private static List<RecipeScanner.Snapshot> all = List.of();
    /** 产物 id → 产出它的配方 id 列表 */
    private static Map<String, List<String>> byOutput = Map.of();
    /** 输入 id → 使用它的配方 id 列表 */
    private static Map<String, List<String>> byInput = Map.of();
    /** 配方 id → 快照 */
    private static Map<String, RecipeScanner.Snapshot> byId = Map.of();

    private RecipeIndex() {
    }

    /** 首次调用时建立索引；服务端启动事件里也会主动调用。 */
    public static synchronized void ensure(MinecraftServer server) {
        if (ready || server == null) {
            return;
        }
        build(server);
    }

    public static synchronized void build(MinecraftServer server) {
        long started = System.currentTimeMillis();
        List<RecipeScanner.Snapshot> snapshots = RecipeScanner.scanAll(server.getRecipeManager());
        var machines = MmcrIndex.rebuild(server);
        var multiblocks = MultiblockRecipeIndex.rebuild(server);
        snapshots.removeIf(recipe -> MmcrIndex.containsRecipe(recipe.id())
                || MultiblockRecipeIndex.containsRecipe(recipe.id()));
        snapshots.addAll(machines);
        snapshots.addAll(multiblocks);
        snapshots.sort(java.util.Comparator.comparing(RecipeScanner.Snapshot::id));

        // 服务端/单人启动时自动加载已持久化的 JEI 补全覆盖表（支持独立多人服务器）
        Map<String, JeiRecipeMerge.JeiPatch> savedOverrides =
                JeiRecipeMerge.loadOverrides(JeiRecipeMerge.OVERRIDE_FILE);
        int patchedFromFile = 0;
        if (!savedOverrides.isEmpty()) {
            for (int i = 0; i < snapshots.size(); i++) {
                RecipeScanner.Snapshot snap = snapshots.get(i);
                JeiRecipeMerge.JeiPatch patch = savedOverrides.get(snap.id());
                if (patch == null) {
                    continue;
                }
                RecipeScanner.Snapshot merged =
                        JeiRecipeMerge.mergeSnapshot(snap, patch.slots(), patch.outputs());
                if (merged != snap) {
                    snapshots.set(i, merged);
                    patchedFromFile++;
                }
            }
        }
        jeiPatchedCount = patchedFromFile;
        publish(snapshots);
        BUILD_REVISION.incrementAndGet();

        CreatId.LOGGER.info("recipe index ready: {} recipes, {} outputs, {} inputs, {} JEI overrides ({} ms)",
                all.size(), byOutput.size(), byInput.size(), patchedFromFile,
                System.currentTimeMillis() - started);
    }

    private static void publish(List<RecipeScanner.Snapshot> snapshots) {
        Map<String, List<String>> outputs = new HashMap<>();
        Map<String, List<String>> inputs = new HashMap<>();
        Map<String, RecipeScanner.Snapshot> ids = new HashMap<>();

        for (RecipeScanner.Snapshot snapshot : snapshots) {
            ids.put(snapshot.id(), snapshot);
            for (String entry : snapshot.outputs()) {
                String id = stripCount(entry);
                outputs.computeIfAbsent(id, k -> new ArrayList<>()).add(snapshot.id());
            }
            for (String entry : snapshot.inputs()) {
                inputs.computeIfAbsent(entry, k -> new ArrayList<>()).add(snapshot.id());
            }
        }

        all = List.copyOf(snapshots);
        byOutput = Collections.unmodifiableMap(outputs);
        byInput = Collections.unmodifiableMap(inputs);
        byId = Collections.unmodifiableMap(ids);
        ready = true;
        REVISION.incrementAndGet();
    }

    /**
     * 将 JEI 对比得到的补丁安全合并到当前索引（永不缩小数量，只补全遗漏原料/产物与取最大数量）。
     *
     * @param patches 配方 ID → JEI 合并补丁
     * @param source  来源标签（用于日志）
     * @param persist 是否同步持久化到 {@code config/creat_id/jei_overrides.tsv}
     * @return 实际发生变化的配方数量
     */
    public static synchronized int applyJeiPatches(
            Map<String, JeiRecipeMerge.JeiPatch> patches,
            String source,
            boolean persist
    ) {
        if (patches == null || patches.isEmpty()) {
            return 0;
        }
        int changed = 0;
        if (ready && !all.isEmpty()) {
            List<RecipeScanner.Snapshot> updated = new ArrayList<>(all);
            for (int i = 0; i < updated.size(); i++) {
                RecipeScanner.Snapshot snap = updated.get(i);
                JeiRecipeMerge.JeiPatch patch = patches.get(snap.id());
                if (patch == null) {
                    continue;
                }
                RecipeScanner.Snapshot merged =
                        JeiRecipeMerge.mergeSnapshot(snap, patch.slots(), patch.outputs());
                if (merged != snap) {
                    updated.set(i, merged);
                    changed++;
                }
            }
            if (changed > 0) {
                jeiPatchedCount += changed;
                publish(updated);
                CreatId.LOGGER.info("Applied {} JEI recipe patches from {} (revision={})",
                        changed, source, REVISION.get());
            }
        }
        if (persist) {
            Map<String, JeiRecipeMerge.JeiPatch> combined =
                    new LinkedHashMap<>(JeiRecipeMerge.loadOverrides(JeiRecipeMerge.OVERRIDE_FILE));
            for (var entry : patches.entrySet()) {
                JeiRecipeMerge.JeiPatch incoming = entry.getValue();
                JeiRecipeMerge.JeiPatch prev = combined.get(entry.getKey());
                if (prev == null) {
                    combined.put(entry.getKey(), incoming);
                } else {
                    List<String> slots = JeiRecipeMerge.mergeSlots(prev.slots(), incoming.slots());
                    List<String> outs = JeiRecipeMerge.mergeOutputs(prev.outputs(), incoming.outputs());
                    combined.put(entry.getKey(), new JeiRecipeMerge.JeiPatch(entry.getKey(), slots, outs));
                }
            }
            JeiRecipeMerge.saveOverrides(JeiRecipeMerge.OVERRIDE_FILE, combined);
        }
        return changed;
    }

    /** 重新读取 {@code config/creat_id/jei_overrides.tsv} 并合并进当前索引。 */
    public static synchronized int reloadJeiOverrides() {
        Map<String, JeiRecipeMerge.JeiPatch> saved =
                JeiRecipeMerge.loadOverrides(JeiRecipeMerge.OVERRIDE_FILE);
        return applyJeiPatches(saved, "file-reload", false);
    }

    /** 索引总版本号（每次 build 或 JEI 补全应用时递增，供外部模组如星渊仪感知更新）。 */
    public static long revision() {
        return REVISION.get();
    }

    /** 全量扫描版本号（仅在 build 重建时递增，用于触发 JEI 重新对比）。 */
    public static long buildRevision() {
        return BUILD_REVISION.get();
    }

    public static int jeiPatchedCount() {
        return jeiPatchedCount;
    }

    public static boolean isReady() {
        return ready;
    }

    public static List<RecipeScanner.Snapshot> all() {
        return all;
    }

    /** 某个物品/流体/化学品是否有真实配方产出它。 */
    private static int queried;

    public static boolean produces(String key) {
        boolean found = byOutput.containsKey(key);
        if (queried++ < 12) {
            CreatId.LOGGER.info("RecipeIndex.produces({}) -> {} (known outputs: {})", key, found, byOutput.size());
        }
        return found;
    }

    /** 产出该物品的所有配方 id。 */
    public static List<String> producersOf(String key) {
        return byOutput.getOrDefault(key, List.of());
    }

    /** 使用该物品作为输入的所有配方 id。 */
    public static List<String> consumersOf(String key) {
        return byInput.getOrDefault(key, List.of());
    }

    /** 某条配方的输入槽（槽内 id 用 | 分隔，数量用 # 表示）。 */
    /** Output entries WITH counts (e.g. "mekanism:uranium_hexafluoridex2"). */
    public static List<String> outputAmountsOf(String recipeId) {
        RecipeScanner.Snapshot snapshot = byId.get(recipeId);
        return snapshot == null ? List.of() : snapshot.outputs();
    }
    /** 该配方是否来自多方块机器索引（MMCR / Mekanism / 极限反应堆 / MBD2）。 */
    public static boolean isMultiblock(String recipeId) {
        return MmcrIndex.containsRecipe(recipeId) || MultiblockRecipeIndex.containsRecipe(recipeId);
    }

    /**
     * 批量导出全部索引配方，供外部模组（如 JEI 展示）一次性读取，避免逐条反射开销。
     * 每条记录为 5 元数组：{@code [id, type, slotsJoinedBySemicolon, outputsJoinedByComma, "1"|"0"(是否多方块)]}。
     */
    public static List<String[]> exportAll() {
        List<RecipeScanner.Snapshot> snapshots = all;
        List<String[]> out = new ArrayList<>(snapshots.size());
        for (RecipeScanner.Snapshot snap : snapshots) {
            out.add(new String[]{
                    snap.id(),
                    snap.type(),
                    String.join(";", snap.slots()),
                    String.join(",", snap.outputs()),
                    isMultiblock(snap.id()) ? "1" : "0"
            });
        }
        return out;
    }

    /** Output ids (without counts) of one recipe. */
    public static List<String> outputsOf(String recipeId) {
        RecipeScanner.Snapshot snapshot = byId.get(recipeId);
        if (snapshot == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String entry : snapshot.outputs()) {
            out.add(stripCount(entry));
        }
        return out;
    }
    public static List<String> slotsOf(String recipeId) {
        RecipeScanner.Snapshot snapshot = byId.get(recipeId);
        return snapshot == null ? List.of() : snapshot.slots();
    }
    /** 某条配方声明的输入 id（去掉数量），供外部做输入比对。 */
    public static List<String> inputsOf(String recipeId) {
        RecipeScanner.Snapshot snapshot = byId.get(recipeId);
        if (snapshot == null) {
            return List.of();
        }
        // 输入列没有数量后缀，直接返回；不能用 lastIndexOf('x') 去切，否则会把 id 里的 x 切掉
        return new ArrayList<>(snapshot.inputs());
    }
    public static RecipeScanner.Snapshot get(String recipeId) {
        return byId.get(recipeId);
    }

    /** 汇总：每条配方 id → 输入/输出（输入按数量聚合）。 */
    public static Map<String, String> summary() {
        Map<String, String> out = new LinkedHashMap<>();
        for (RecipeScanner.Snapshot snapshot : all) {
            out.put(snapshot.id(), "in=" + snapshot.inputs() + " out=" + snapshot.outputs());
        }
        return out;
    }

    private static String stripCount(String entry) {
        int at = entry.lastIndexOf('x');
        if (at > 0 && at + 1 < entry.length()) {
            boolean digits = true;
            for (int i = at + 1; i < entry.length(); i++) {
                char c = entry.charAt(i);
                if (c < '0' || c > '9') {
                    digits = false;
                    break;
                }
            }
            if (digits) {
                return entry.substring(0, at);
            }
        }
        return entry;
    }
}
