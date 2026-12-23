package com.dianzhong.creatid.jei;

import com.dianzhong.creatid.CreatId;
import com.dianzhong.creatid.JeiOverridesNetwork;
import com.dianzhong.creatid.JeiRecipeMerge;
import com.dianzhong.creatid.MekanismCompat;
import com.dianzhong.creatid.RecipeIndex;
import com.dianzhong.creatid.RecipeScanner;
import mezz.jei.api.gui.IRecipeLayoutDrawable;
import mezz.jei.api.gui.ingredient.IRecipeSlotView;
import mezz.jei.api.ingredients.ITypedIngredient;
import mezz.jei.api.recipe.IFocusGroup;
import mezz.jei.api.recipe.IRecipeManager;
import mezz.jei.api.recipe.RecipeIngredientRole;
import mezz.jei.api.recipe.category.IRecipeCategory;
import mezz.jei.api.runtime.IJeiRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.fluids.FluidStack;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 客户端 JEI 配方对比与补全引擎。
 * <p>
 * 分帧批量遍历 JEI 已注册的配方分类（跳过星渊仪自身分类与纯原版工作台合成），
 * 将每个配方的 JEI {@code INPUT}/{@code OUTPUT} 槽位（忽略 {@code CATALYST}/{@code RENDER_ONLY}）
 * 与 {@link RecipeScanner} 扫描结果逐一对比并做安全合并（缺项补全、同项取最大值、永不缩小数量）：
 * <ul>
 *   <li>单人 / 局域网主机：直接写入内存 {@link RecipeIndex}（触发版本号递增）、落盘差异报告与 {@code config/creat_id/jei_overrides.tsv}；</li>
 *   <li>多人独立服务器：基于客户端收到的 {@code RecipeManager} 扫描基线与 JEI 对比得出差异补丁，
 *       本地保存并自动将补丁回传给服务端（服务端校验 OP 权限后合并并持久化）。</li>
 * </ul>
 */
public final class JeiReconciler {
    private static final int BATCH_PER_TICK = 300;

    private static volatile IJeiRuntime activeRuntime;
    private static IJeiRuntime lastFinishedRuntime;
    private static long lastFinishedBuildRevision = -1L;
    private static Object lastFinishedLevel;

    private static ReconcileSession activeSession;

    private JeiReconciler() {
    }

    private record Entry(IRecipeCategory<Object> category, Object recipe, String recipeId) {
    }

    private static final class ReconcileSession {
        final IJeiRuntime runtime;
        final boolean singleplayer;
        final long buildRevision;
        final Object clientLevel;
        final Map<String, RecipeScanner.Snapshot> baseline;
        final Map<String, Set<String>> compressorCatalysts;
        final List<Entry> queue;
        final IFocusGroup emptyFocus;
        final long startedAtMs;
        final Map<String, JeiRecipeMerge.JeiPatch> patches = new LinkedHashMap<>();
        final List<JeiRecipeMerge.DiffRecord> diffs = new ArrayList<>();
        int cursor;
        int checked;

        ReconcileSession(
                IJeiRuntime runtime,
                boolean singleplayer,
                long buildRevision,
                Object clientLevel,
                Map<String, RecipeScanner.Snapshot> baseline,
                Map<String, Set<String>> compressorCatalysts,
                List<Entry> queue
        ) {
            this.runtime = runtime;
            this.singleplayer = singleplayer;
            this.buildRevision = buildRevision;
            this.clientLevel = clientLevel;
            this.baseline = baseline;
            this.compressorCatalysts = compressorCatalysts;
            this.queue = queue;
            this.emptyFocus = runtime.getJeiHelpers().getFocusFactory().getEmptyFocusGroup();
            this.startedAtMs = System.currentTimeMillis();
        }
    }

    public static void onRuntimeAvailable(IJeiRuntime runtime) {
        activeRuntime = runtime;
        activeSession = null;
        lastFinishedRuntime = null;
        lastFinishedBuildRevision = -1L;
        lastFinishedLevel = null;
    }

    public static void onRuntimeUnavailable() {
        activeRuntime = null;
        activeSession = null;
        lastFinishedRuntime = null;
        lastFinishedBuildRevision = -1L;
        lastFinishedLevel = null;
    }

    public static void clientTick() {
        IJeiRuntime runtime = activeRuntime;
        if (runtime == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            activeSession = null;
            return;
        }
        boolean singleplayer = mc.getSingleplayerServer() != null;
        if (singleplayer && !RecipeIndex.isReady()) {
            return;
        }
        long buildRev = singleplayer ? RecipeIndex.buildRevision() : 0L;

        if (activeSession == null) {
            boolean alreadyDone = runtime == lastFinishedRuntime
                    && (singleplayer ? buildRev == lastFinishedBuildRevision : mc.level == lastFinishedLevel);
            if (alreadyDone) {
                return;
            }
            activeSession = startSession(runtime, mc, singleplayer, buildRev);
            if (activeSession == null) {
                markFinished(runtime, singleplayer, buildRev, mc.level);
                return;
            }
        } else if (activeSession.runtime != runtime
                || (singleplayer && activeSession.buildRevision != buildRev)
                || (!singleplayer && activeSession.clientLevel != mc.level)) {
            activeSession = null;
            return;
        }

        stepSession(activeSession, mc);
    }

    @SuppressWarnings("unchecked")
    private static ReconcileSession startSession(
            IJeiRuntime runtime,
            Minecraft mc,
            boolean singleplayer,
            long buildRev
    ) {
        try {
            Map<String, RecipeScanner.Snapshot> baseline = new HashMap<>();
            List<RecipeScanner.Snapshot> snaps = singleplayer
                    ? RecipeIndex.all()
                    : RecipeScanner.scanAll(mc.level.getRecipeManager());
            for (RecipeScanner.Snapshot snap : snaps) {
                baseline.put(snap.id(), snap);
            }
            if (baseline.isEmpty()) {
                return null;
            }

            // 预收集压缩机（如量子压缩机）的不消耗催化剂，防止个别模组把催化剂误注册为 INPUT 槽
            Map<String, Set<String>> compressorCatalysts = new HashMap<>();
            for (RecipeHolder<?> holder : mc.level.getRecipeManager().getRecipes()) {
                Object val = holder.value();
                String cls = val.getClass().getName();
                if (cls.equals("com.blakebr0.extendedcrafting.crafting.recipe.CompressorRecipe")
                        || cls.equals("committee.nova.mods.avaritia.common.crafting.recipe.CompressorRecipe")) {
                    Set<String> catIds = extractCatalystItemIds(val);
                    if (!catIds.isEmpty()) {
                        compressorCatalysts.put(holder.id().toString(), catIds);
                    }
                }
            }

            IRecipeManager jeiRecipes = runtime.getRecipeManager();
            List<Entry> queue = new ArrayList<>();
            Set<String> queuedKeys = new HashSet<>();
            jeiRecipes.createRecipeCategoryLookup()
                    .includeHidden()
                    .get()
                    .forEach(rawCat -> {
                        IRecipeCategory<Object> category = (IRecipeCategory<Object>) rawCat;
                        ResourceLocation uid = category.getRecipeType().getUid();
                        if (shouldSkipCategory(uid)) {
                            return;
                        }
                        try {
                            jeiRecipes.createRecipeLookup(category.getRecipeType())
                                    .includeHidden()
                                    .get()
                                    .forEach(recipe -> {
                                        ResourceLocation rl = resolveRecipeId(category, recipe);
                                        if (rl == null) {
                                            return;
                                        }
                                        String id = rl.toString();
                                        RecipeScanner.Snapshot snap = baseline.get(id);
                                        if (snap == null || shouldSkipSnapshot(snap)) {
                                            return;
                                        }
                                        if (queuedKeys.add(uid + "|" + id)) {
                                            queue.add(new Entry(category, recipe, id));
                                        }
                                    });
                        } catch (Throwable t) {
                            CreatId.LOGGER.debug("Skipping JEI category {} during reconciliation: {}", uid, t.getMessage());
                        }
                    });

            if (queue.isEmpty()) {
                return null;
            }
            return new ReconcileSession(runtime, singleplayer, buildRev, mc.level, baseline, compressorCatalysts, queue);
        } catch (Throwable t) {
            CreatId.LOGGER.warn("Failed to initialize JEI recipe reconciliation", t);
            return null;
        }
    }

    private static void stepSession(ReconcileSession session, Minecraft mc) {
        IRecipeManager jeiRecipes = session.runtime.getRecipeManager();
        int end = Math.min(session.queue.size(), session.cursor + BATCH_PER_TICK);
        for (; session.cursor < end; session.cursor++) {
            Entry entry = session.queue.get(session.cursor);
            reconcileOne(session, jeiRecipes, entry);
        }
        if (session.cursor < session.queue.size()) {
            return;
        }

        // 全部扫描完毕
        long elapsed = System.currentTimeMillis() - session.startedAtMs;
        int diffCount = session.patches.size();
        CreatId.LOGGER.info("JEI reconciliation finished in {} ms: checked {} recipes, {} mismatches patched",
                elapsed, session.checked, diffCount);

        if (diffCount > 0) {
            String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now());
            Path diffFile = Path.of("logs", "recipes-jei-diff-" + stamp + ".tsv");
            JeiRecipeMerge.writeDiffReport(diffFile, session.diffs);
            CreatId.LOGGER.info("JEI recipe diff report written -> {}", diffFile.toAbsolutePath());

            if (session.singleplayer) {
                RecipeIndex.applyJeiPatches(session.patches, "client-jei", true);
            } else {
                // 多人远程客户端：先在本地保存一份供手动部署，再对 OP 客户端自动同步给独立服务端
                Map<String, JeiRecipeMerge.JeiPatch> mergedFile = new LinkedHashMap<>(
                        JeiRecipeMerge.loadOverrides(JeiRecipeMerge.OVERRIDE_FILE));
                mergedFile.putAll(session.patches);
                JeiRecipeMerge.saveOverrides(JeiRecipeMerge.OVERRIDE_FILE, mergedFile);
                if (mc.player != null && mc.player.hasPermissions(2)) {
                    JeiOverridesNetwork.sendToServer(session.patches);
                }
            }
        }

        markFinished(session.runtime, session.singleplayer, session.buildRevision, session.clientLevel);
        activeSession = null;
    }

    private static void reconcileOne(ReconcileSession session, IRecipeManager jeiRecipes, Entry entry) {
        try {
            Optional<IRecipeLayoutDrawable<Object>> drawableOpt =
                    jeiRecipes.createRecipeLayoutDrawable(entry.category(), entry.recipe(), session.emptyFocus);
            if (drawableOpt.isEmpty()) {
                return;
            }
            IRecipeLayoutDrawable<Object> drawable = drawableOpt.get();
            List<IRecipeSlotView> slotViews = drawable.getRecipeSlotsView().getSlotViews();
            if (slotViews == null || slotViews.isEmpty()) {
                return;
            }

            Set<String> ignoredCatalysts = session.compressorCatalysts.getOrDefault(entry.recipeId(), Set.of());
            List<String> jeiInputs = new ArrayList<>();
            List<String> jeiOutputs = new ArrayList<>();

            for (IRecipeSlotView slotView : slotViews) {
                RecipeIngredientRole role = slotView.getRole();
                if (role == RecipeIngredientRole.INPUT) {
                    String slot = extractInputSlot(slotView, ignoredCatalysts);
                    if (slot != null) {
                        jeiInputs.add(slot);
                    }
                } else if (role == RecipeIngredientRole.OUTPUT) {
                    extractOutputSlot(slotView, jeiOutputs);
                }
                // CATALYST / RENDER_ONLY 故意跳过（催化剂不消耗）
            }

            if (jeiInputs.isEmpty() && jeiOutputs.isEmpty()) {
                return;
            }
            session.checked++;

            RecipeScanner.Snapshot current = session.baseline.get(entry.recipeId());
            if (current == null) {
                return;
            }
            // 若已有前面分类产生的补丁，在此基础上叠加合并
            JeiRecipeMerge.JeiPatch prevPatch = session.patches.get(entry.recipeId());
            RecipeScanner.Snapshot base = prevPatch != null
                    ? JeiRecipeMerge.mergeSnapshot(current, prevPatch.slots(), prevPatch.outputs())
                    : current;

            RecipeScanner.Snapshot merged = JeiRecipeMerge.mergeSnapshot(base, jeiInputs, jeiOutputs);
            if (merged != base) {
                // 仅持久化纯 JEI 侧观测到的槽位/产物（而非把旧扫描结果固化进 overrides），
                // 应用补丁时仍通过 JeiRecipeMerge.mergeSnapshot(freshScan, patch) 安全合并，
                // 这样后续修复扫描器 Bug 后不会被历史 overrides 里的异常数据锁定。
                List<String> patchSlots = prevPatch != null
                        ? JeiRecipeMerge.mergeSlots(prevPatch.slots(), jeiInputs)
                        : List.copyOf(jeiInputs);
                List<String> patchOutputs = prevPatch != null
                        ? JeiRecipeMerge.mergeOutputs(prevPatch.outputs(), jeiOutputs)
                        : List.copyOf(jeiOutputs);
                session.patches.put(entry.recipeId(),
                        new JeiRecipeMerge.JeiPatch(entry.recipeId(), patchSlots, patchOutputs));
                session.diffs.add(new JeiRecipeMerge.DiffRecord(
                        entry.recipeId(),
                        current.type(),
                        current.slots(),
                        jeiInputs,
                        merged.slots(),
                        current.outputs(),
                        jeiOutputs,
                        merged.outputs()));
            }
        } catch (Throwable t) {
            CreatId.LOGGER.debug("Skipping JEI recipe {} due to layout error: {}", entry.recipeId(), t.getMessage());
        }
    }

    private static boolean shouldSkipCategory(ResourceLocation uid) {
        if (uid == null) {
            return true;
        }
        String ns = uid.getNamespace();
        if (ns.equals("ae2_lunyi")) {
            return true;
        }
        String full = uid.toString();
        return full.equals("jei:information")
                || full.equals("jei:fuel")
                || full.equals("jei:compostable")
                || full.equals("minecraft:fuel")
                || full.equals("minecraft:compostable");
    }

    private static boolean shouldSkipSnapshot(RecipeScanner.Snapshot snap) {
        // 标准工作台有序/无序合成由 CraftingRecipe#getIngredients() 直接读取，已 100% 精确；
        // Mekanism 回旋式气液转换机已拆分为精确的双向独立配方，跳过可节省大量时间
        String t = snap.type();
        return t.equals("minecraft:crafting_shaped")
                || t.equals("minecraft:crafting_shapeless")
                || t.equals("mekanism:rotary_fluid_to_chemical")
                || t.equals("mekanism:rotary_chemical_to_fluid");
    }

    private static ResourceLocation resolveRecipeId(IRecipeCategory<Object> category, Object recipe) {
        try {
            ResourceLocation rl = category.getRegistryName(recipe);
            if (rl != null) {
                return rl;
            }
        } catch (Throwable ignored) {
            // 回退到 RecipeHolder / 反射
        }
        if (recipe instanceof RecipeHolder<?> holder) {
            return holder.id();
        }
        for (String name : new String[]{"id", "getId", "getRecipeId"}) {
            try {
                Method m = recipe.getClass().getMethod(name);
                if (m.getParameterCount() == 0) {
                    Object res = m.invoke(recipe);
                    if (res instanceof ResourceLocation rl) {
                        return rl;
                    }
                }
            } catch (Throwable ignored) {
                // try next
            }
        }
        return null;
    }

    private static String extractInputSlot(IRecipeSlotView slotView, Set<String> ignoredCatalysts) {
        List<ITypedIngredient<?>> ingredients = slotView.getAllIngredientsList();
        if (ingredients == null || ingredients.isEmpty()) {
            return null;
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        long maxAmt = 1L;
        for (ITypedIngredient<?> typed : ingredients) {
            if (typed == null) {
                continue;
            }
            ExtractedIngredient ex = extractIngredient(typed.getIngredient());
            if (ex == null || !isRegisteredId(ex.id())) {
                continue;
            }
            if (ignoredCatalysts.contains(ex.id())) {
                continue;
            }
            ids.add(ex.id());
            maxAmt = Math.max(maxAmt, ex.amount());
        }
        if (ids.isEmpty()) {
            return null;
        }
        String slot = String.join("|", ids) + "#" + maxAmt;
        return RecipeScanner.isCatalystSlot(slot) ? null : slot;
    }

    private static void extractOutputSlot(IRecipeSlotView slotView, List<String> out) {
        List<ITypedIngredient<?>> ingredients = slotView.getAllIngredientsList();
        if (ingredients == null || ingredients.isEmpty()) {
            return;
        }
        // 一个输出槽通常代表单个产物（含多候选时取首个有效注册产物，避免把同一槽的不同候选都算成多产物）
        for (ITypedIngredient<?> typed : ingredients) {
            if (typed == null) {
                continue;
            }
            ExtractedIngredient ex = extractIngredient(typed.getIngredient());
            if (ex != null && isRegisteredId(ex.id())) {
                out.add(ex.id() + "x" + ex.amount());
                return;
            }
        }
    }

    private record ExtractedIngredient(String id, long amount) {
    }

    private static ExtractedIngredient extractIngredient(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof ItemStack stack) {
            if (stack.isEmpty()) {
                return null;
            }
            ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
            return key == null ? null : new ExtractedIngredient(key.toString(), Math.max(1L, stack.getCount()));
        }
        if (raw instanceof FluidStack fs) {
            if (fs.isEmpty()) {
                return null;
            }
            ResourceLocation key = BuiltInRegistries.FLUID.getKey(fs.getFluid());
            return key == null ? null : new ExtractedIngredient(key.toString(), Math.max(1L, fs.getAmount()));
        }
        // Architectury FluidStack（奥瑞科技等）
        if (raw.getClass().getName().equals("dev.architectury.fluid.FluidStack")) {
            try {
                Object fluid = raw.getClass().getMethod("getFluid").invoke(raw);
                Object amtObj = raw.getClass().getMethod("getAmount").invoke(raw);
                if (fluid instanceof Fluid f && f != Fluids.EMPTY) {
                    ResourceLocation key = BuiltInRegistries.FLUID.getKey(f);
                    long amt = amtObj instanceof Number n ? Math.max(1L, n.longValue()) : 1L;
                    return key == null ? null : new ExtractedIngredient(key.toString(), amt);
                }
            } catch (Throwable ignored) {
                return null;
            }
        }
        // Mekanism ChemicalStack
        String chemId = MekanismCompat.chemicalId(raw);
        if (chemId != null) {
            long amt = Math.max(1L, MekanismCompat.chemicalAmount(raw));
            return new ExtractedIngredient(chemId, amt);
        }
        return null;
    }

    private static boolean isRegisteredId(String id) {
        if (id == null || id.isEmpty() || id.equals("minecraft:empty") || id.equals("minecraft:air")) {
            return false;
        }
        ResourceLocation rl = ResourceLocation.tryParse(id);
        if (rl == null) {
            return false;
        }
        return BuiltInRegistries.ITEM.containsKey(rl)
                || BuiltInRegistries.FLUID.containsKey(rl)
                || MekanismCompat.isRegisteredChemical(rl);
    }

    private static Set<String> extractCatalystItemIds(Object recipe) {
        try {
            Object cat = recipe.getClass().getMethod("getCatalyst").invoke(recipe);
            if (cat instanceof ItemStack stack && !stack.isEmpty()) {
                ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
                return key == null ? Set.of() : Set.of(key.toString());
            }
            if (cat instanceof net.minecraft.world.item.crafting.Ingredient ing) {
                Set<String> ids = new HashSet<>();
                for (ItemStack stack : ing.getItems()) {
                    if (!stack.isEmpty()) {
                        ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
                        if (key != null) {
                            ids.add(key.toString());
                        }
                    }
                }
                return ids;
            }
        } catch (Throwable ignored) {
            // 没有 getCatalyst
        }
        return Collections.emptySet();
    }

    private static void markFinished(IJeiRuntime runtime, boolean singleplayer, long buildRev, Object level) {
        lastFinishedRuntime = runtime;
        if (singleplayer) {
            lastFinishedBuildRevision = buildRev;
        } else {
            lastFinishedLevel = level;
        }
    }
}
