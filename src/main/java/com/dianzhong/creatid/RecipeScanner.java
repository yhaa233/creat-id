package com.dianzhong.creatid;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.level.ItemLike;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.crafting.FluidIngredient;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 只读配方扫描器。
 * <p>
 * 每条配方输出两部分：
 * <ul>
 *   <li>{@code inputs}：摊平的输入 id（便于阅读与索引）</li>
 *   <li>{@code slots}：按槽位分组的输入，槽内用 {@code |} 分隔可选代表，数量用 {@code #} 表示</li>
 * </ul>
 * 槽位信息是校验与展示准确的关键：
 * <ul>
 *   <li>标签槽保留“任选其一”的语义；</li>
 *   <li>优先读取带真实数量的输入接口/字段（如 {@code SizedIngredient}、{@code IngredientStack}、
 *       {@code CountedIngredient}、{@code OverloadProcessingIngredient}、{@code IngredientWithSize}、
 *       {@code MachineRecipe$ItemInput} 等），避免退回 {@code getIngredients()} 时将全部数量丢失为 {@code #1}。</li>
 * </ul>
 */
public final class RecipeScanner {
    private RecipeScanner() {
    }

    public record Snapshot(String id, String type, List<String> inputs, List<String> outputs,
                           List<String> slots) {
        public String toTsv() {
            return id + "\t" + type + "\t" + String.join(",", inputs) + "\t"
                    + String.join(",", outputs) + "\t" + String.join(";", slots);
        }
    }

    public static List<Snapshot> scanAll(RecipeManager manager) {
        List<Snapshot> out = new ArrayList<>();
        for (RecipeHolder<?> holder : manager.getRecipes()) {
            if (isMekanismRotary(holder.value())) {
                out.addAll(scanMekanismRotary(holder));
            } else {
                out.add(scan(holder));
            }
        }
        out.sort(Comparator.comparing(Snapshot::id));
        return out;
    }

    private static boolean isMekanismRotary(Object recipe) {
        if (recipe == null) {
            return false;
        }
        for (Class<?> c = recipe.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            if (c.getName().equals("mekanism.api.recipes.RotaryRecipe")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Mekanism 回旋式气液转换机：单条 RotaryRecipe 同时包含两个相反方向，拆分为两条独立配方：
     * <ul>
     *   <li>{@code <id>/fluid_to_chemical}（type={@code mekanism:rotary_fluid_to_chemical}）：流体 → 化学品</li>
     *   <li>{@code <id>/chemical_to_fluid}（type={@code mekanism:rotary_chemical_to_fluid}）：化学品 → 流体</li>
     * </ul>
     */
    private static List<Snapshot> scanMekanismRotary(RecipeHolder<?> holder) {
        List<Snapshot> results = new ArrayList<>(2);
        String baseId = String.valueOf(holder.id());
        Object recipe = holder.value();
        try {
            Object hasF2C = recipe.getClass().getMethod("hasFluidToChemical").invoke(recipe);
            if (Boolean.TRUE.equals(hasF2C)) {
                List<String> inSlots = new ArrayList<>();
                collectSlots(recipe.getClass().getMethod("getFluidInput").invoke(recipe), inSlots);
                purifySlots(inSlots, true, false);
                List<String> outList = new ArrayList<>();
                collectOutputsDeep(recipe.getClass().getMethod("getChemicalOutputDefinition").invoke(recipe), outList, 0);
                List<String> mergedOut = mergeRotaryOutputs(outList);
                if (!inSlots.isEmpty() && !mergedOut.isEmpty()) {
                    results.add(new Snapshot(
                            baseId + "/fluid_to_chemical",
                            "mekanism:rotary_fluid_to_chemical",
                            flattenSlots(inSlots),
                            mergedOut,
                            inSlots));
                }
            }
        } catch (Throwable t) {
            CreatId.LOGGER.debug("Rotary fluid->chemical scan skipped for {}: {}", baseId, t.getMessage());
        }
        try {
            Object hasC2F = recipe.getClass().getMethod("hasChemicalToFluid").invoke(recipe);
            if (Boolean.TRUE.equals(hasC2F)) {
                List<String> inSlots = new ArrayList<>();
                collectSlots(recipe.getClass().getMethod("getChemicalInput").invoke(recipe), inSlots);
                purifySlots(inSlots, false, true);
                List<String> outList = new ArrayList<>();
                collectOutputsDeep(recipe.getClass().getMethod("getFluidOutputDefinition").invoke(recipe), outList, 0);
                List<String> mergedOut = mergeRotaryOutputs(outList);
                if (!inSlots.isEmpty() && !mergedOut.isEmpty()) {
                    results.add(new Snapshot(
                            baseId + "/chemical_to_fluid",
                            "mekanism:rotary_chemical_to_fluid",
                            flattenSlots(inSlots),
                            mergedOut,
                            inSlots));
                }
            }
        } catch (Throwable t) {
            CreatId.LOGGER.debug("Rotary chemical->fluid scan skipped for {}: {}", baseId, t.getMessage());
        }
        if (results.isEmpty()) {
            results.add(scan(holder));
        }
        return results;
    }

    private static void purifySlots(List<String> slots, boolean allowFluid, boolean allowChemical) {
        for (int si = 0; si < slots.size(); si++) {
            String slot = slots.get(si);
            int at = slot.lastIndexOf('#');
            String idsPart = at > 0 ? slot.substring(0, at) : slot;
            String amountPart = at > 0 ? slot.substring(at) : "#1";
            List<String> keep = new ArrayList<>();
            for (String rawId : idsPart.split("\\|")) {
                String entry = rawId.trim();
                var rl = ResourceLocation.tryParse(entry);
                if (rl == null || entry.equals("minecraft:empty") || entry.equals("minecraft:air")) {
                    continue;
                }
                boolean ok = (allowFluid && BuiltInRegistries.FLUID.containsKey(rl))
                        || (allowChemical && MekanismCompat.isRegisteredChemical(rl));
                if (ok) {
                    keep.add(entry);
                }
            }
            if (keep.isEmpty()) {
                slots.remove(si);
                si--;
            } else {
                slots.set(si, String.join("|", keep) + amountPart);
            }
        }
    }

    private static List<String> mergeRotaryOutputs(List<String> raw) {
        java.util.LinkedHashMap<String, Long> merged = new java.util.LinkedHashMap<>();
        mergeMethodOutputs(merged, raw);
        List<String> out = new ArrayList<>(merged.size());
        for (var e : merged.entrySet()) {
            out.add(e.getKey() + "x" + e.getValue());
        }
        return out;
    }

    private static List<String> flattenSlots(List<String> slots) {
        LinkedHashSet<String> flatSet = new LinkedHashSet<>();
        for (String slot : slots) {
            int hash = slot.lastIndexOf('#');
            String options = hash > 0 ? slot.substring(0, hash) : slot;
            for (String option : options.split("\\|")) {
                String trimmed = option.trim();
                if (!trimmed.isEmpty()) {
                    flatSet.add(trimmed);
                }
            }
        }
        return new ArrayList<>(flatSet);
    }

    public static Snapshot scan(RecipeHolder<?> holder) {
        String id = String.valueOf(holder.id());
        net.minecraft.world.item.crafting.Recipe<?> rawRecipe = holder.value();
        String type;
        try {
            var serializer = BuiltInRegistries.RECIPE_SERIALIZER.getKey(rawRecipe.getSerializer());
            type = serializer == null ? "unknown" : serializer.toString();
        } catch (Throwable t) {
            type = "unknown";
        }

        // 解包代理包装配方（如 NeoECO 大型综合工作台 display / UselessMod SyntheticRecipe convertedRecipe）
        Object recipe = unwrapDelegateRecipe(rawRecipe);

        List<String> slots;
        try {
            slots = slots(recipe);
        } catch (Throwable t) {
            slots = new ArrayList<>();
        }

        if (slots.isEmpty()) {
            collectFallbackFields(recipe, slots);
        }

        List<String> outputs = outputs(recipe);
        if (outputs.size() == 1 && outputs.get(0).startsWith("UNKNOWN")) {
            List<String> fromFields = new ArrayList<>();
            for (Field field : hierarchyFields(recipe.getClass())) {
                String fieldName = field.getName().toLowerCase(Locale.ROOT);
                if (!fieldName.contains("output") && !fieldName.contains("result")) {
                    continue;
                }
                try {
                    collectOutputsDeep(field.get(recipe), fromFields, 0);
                } catch (Throwable ignored) {
                    // 跳过
                }
            }
            if (!fromFields.isEmpty()) {
                outputs = new ArrayList<>(new LinkedHashSet<>(fromFields));
            }
        }

        // 工业先锋专用适配：仅当流体槽为空时从 codec 补齐标签流体（避免破坏/去重多格重复物品输入）
        String className = recipe.getClass().getName();
        if (className.startsWith("com.buuz135.industrial.recipe.") && !hasAnyFluidSlot(slots)) {
            try {
                Field field = recipe.getClass().getField("inputFluid");
                Object value = field.get(recipe);
                if (value != null) {
                    List<String> found = new ArrayList<>();
                    collectSlots(value, found);
                    if (found.isEmpty() && recipe instanceof net.minecraft.world.item.crafting.Recipe<?> asRecipe) {
                        try {
                            @SuppressWarnings("rawtypes")
                            com.mojang.serialization.Codec rawCodec =
                                    asRecipe.getSerializer().codec().codec();
                            @SuppressWarnings("unchecked")
                            var encoded = rawCodec.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, asRecipe);
                            if (encoded.result().isPresent()
                                    && encoded.result().get() instanceof net.minecraft.nbt.CompoundTag tag) {
                                List<String> fromCodec = new ArrayList<>();
                                collectFluidTags(tag, fromCodec);
                                found.addAll(fromCodec);
                            }
                        } catch (Throwable t) {
                            CreatId.LOGGER.warn("codec fluid read failed for {}", id, t);
                        }
                    }
                    for (String slot : found) {
                        if (!slots.contains(slot)) {
                            slots.add(slot);
                        }
                    }
                }
            } catch (Throwable ignored) {
                // 这个配方没有 inputFluid 字段
            }
        }

        // 机械动力序列装配：材料和加工步骤分散在 sequence 里的子配方中，逐层展开并剔除过渡物品
        if (recipe.getClass().getSimpleName().contains("SequencedAssembly")) {
            collectSequencedAssembly(recipe, slots);
        }

        // 流体字段补齐：跳过已由专用适配器处理完的模组，以及已有流体时跳过 borrowedFluidInput 避免重复
        if (!className.startsWith("aztech.modern_industrialization")
                && !className.equals("com.moakiee.ae2lt.machine.crystalcatalyzer.recipe.CrystalCatalyzerRecipe")
                && !className.equals("com.jdte.common.recipes.InfusionRecipe")) {
            boolean alreadyHasFluid = hasAnyFluidSlot(slots);
            for (Field field : hierarchyFields(recipe.getClass())) {
                String fieldType = field.getType().getName().toLowerCase(Locale.ROOT);
                String fieldName = field.getName().toLowerCase(Locale.ROOT);
                if (fieldName.contains("output") || fieldName.contains("result")
                        || fieldName.contains("display")) {
                    continue;
                }
                if (alreadyHasFluid && fieldName.equals("borrowedfluidinput")) {
                    continue;
                }
                boolean extraInput = fieldType.contains("fluid") || fieldName.contains("fluid");
                if (!extraInput) {
                    continue;
                }
                try {
                    Object value = field.get(recipe);
                    if (value == null) {
                        continue;
                    }
                    List<String> fluidSlots = new ArrayList<>();
                    collectSlots(value, fluidSlots);
                    if (fluidSlots.isEmpty()) {
                        collectFluidValue(value, fluidSlots);
                    }
                    for (String fluidSlot : fluidSlots) {
                        if (!slots.contains(fluidSlot)) {
                            slots.add(fluidSlot);
                        }
                    }
                } catch (Throwable ignored) {
                    // 跳过这个字段
                }
            }
        }

        // 机械动力与奥瑞科技专用流体字段补齐
        collectCreate(recipe, slots);
        collectOritech(recipe, slots);

        // 净化：只保留真实注册过的物品 / 流体 / 化学品 id，去掉标签解析失败留下的假 id
        for (int si = 0; si < slots.size(); si++) {
            String slot = slots.get(si);
            int at = slot.lastIndexOf('#');
            String idsPart = at > 0 ? slot.substring(0, at) : slot;
            String amountPart = at > 0 ? slot.substring(at) : "#1";
            List<String> keep = new ArrayList<>();
            for (String rawId : idsPart.split("\\|")) {
                String entry = rawId.trim();
                var rl = ResourceLocation.tryParse(entry);
                if (rl == null || entry.equals("minecraft:empty") || entry.equals("minecraft:air")) {
                    continue;
                }
                if (BuiltInRegistries.ITEM.containsKey(rl)
                        || BuiltInRegistries.FLUID.containsKey(rl)
                        || MekanismCompat.isRegisteredChemical(rl)) {
                    keep.add(entry);
                }
            }
            if (keep.isEmpty()) {
                slots.remove(si);
                si--;
            } else {
                slots.set(si, String.join("|", keep) + amountPart);
            }
        }

        slots.removeIf(RecipeScanner::isCatalystSlot);

        // 根据最终 slots 构建摊平 inputs 列表，保证两者完全一致
        LinkedHashSet<String> flatSet = new LinkedHashSet<>();
        for (String slot : slots) {
            int hash = slot.lastIndexOf('#');
            String options = hash > 0 ? slot.substring(0, hash) : slot;
            for (String option : options.split("\\|")) {
                String trimmed = option.trim();
                if (!trimmed.isEmpty()) {
                    flatSet.add(trimmed);
                }
            }
        }
        List<String> inputs = new ArrayList<>(flatSet);
        if (inputs.isEmpty()) {
            try {
                inputs.addAll(flatInputs(recipe));
            } catch (Throwable ignored) {
                // 读不到就算了
            }
        }
        return new Snapshot(id, type, inputs, outputs, slots);
    }

    /** 解包外层代理配方（例如 NeoECO 大型工作台 / UselessMod 合成适配包装）。 */
    private static Object unwrapDelegateRecipe(Object recipe) {
        if (recipe == null) {
            return null;
        }
        String cn = recipe.getClass().getName();
        if (cn.equals("cn.dancingsnow.neoecoae.recipe.LargeIntegratedWorkingStationRecipe")) {
            Object inner = readField(recipe, "display");
            if (inner != null) {
                return inner;
            }
        }
        if (cn.startsWith("com.sorrowmist.useless.content.recipe.adapters.") && cn.endsWith("SyntheticRecipe")) {
            Object inner = readField(recipe, "convertedRecipe");
            if (inner != null) {
                return inner;
            }
        }
        return recipe;
    }

    private static void collectFallbackFields(Object recipe, List<String> out) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Field field : hierarchyFields(recipe.getClass())) {
            String fieldName = field.getName().toLowerCase(Locale.ROOT);
            if (fieldName.contains("output") || fieldName.contains("result")
                    || fieldName.contains("display") || fieldName.contains("cached")) {
                continue;
            }
            try {
                Object value = field.get(recipe);
                if (value == null || seen.contains(value)) {
                    continue;
                }
                int before = out.size();
                collectSlots(value, out);
                if (out.size() > before) {
                    seen.add(value);
                }
            } catch (Throwable ignored) {
                // 跳过
            }
        }
    }

    private static void collectSequencedAssembly(Object recipe, List<String> slots) {
        Set<String> transitional = new java.util.HashSet<>();
        for (Field field : hierarchyFields(recipe.getClass())) {
            String fname = field.getName().toLowerCase(Locale.ROOT);
            if (!fname.contains("transition")) {
                continue;
            }
            try {
                Object value = field.get(recipe);
                if (value instanceof Iterable<?> list) {
                    for (Object element : list) {
                        String elementId = itemIdOf(element);
                        if (elementId != null) {
                            transitional.add(elementId);
                        }
                    }
                } else {
                    String valueId = itemIdOf(value);
                    if (valueId != null) {
                        transitional.add(valueId);
                    }
                }
            } catch (Throwable ignored) {
                // 跳过
            }
        }
        for (Field field : hierarchyFields(recipe.getClass())) {
            if (!field.getName().toLowerCase(Locale.ROOT).contains("sequence")) {
                continue;
            }
            try {
                Object value = field.get(recipe);
                if (!(value instanceof Iterable<?> steps)) {
                    continue;
                }
                for (Object step : steps) {
                    Object inner = step;
                    for (String accessor : new String[]{"getRecipe", "recipe", "getInnerRecipe"}) {
                        try {
                            Object candidate = step.getClass().getMethod(accessor).invoke(step);
                            if (candidate != null) {
                                inner = candidate;
                                break;
                            }
                        } catch (Throwable ignored) {
                            // 换下一个名字
                        }
                    }
                    List<String> stepSlots = new ArrayList<>();
                    for (String accessor : new String[]{"getIngredients", "getFluidIngredients"}) {
                        try {
                            Object ingredients = inner.getClass().getMethod(accessor).invoke(inner);
                            if (ingredients != null) {
                                collectSlots(ingredients, stepSlots);
                            }
                        } catch (Throwable ignored) {
                            // 该配方没有这个方法
                        }
                    }
                    for (String slot : stepSlots) {
                        if (isOnlyTransitional(slot, transitional)) {
                            continue;
                        }
                        if (!slots.contains(slot)) {
                            slots.add(slot);
                        }
                    }
                }
            } catch (Throwable ignored) {
                // 读不到就跳过
            }
        }
        // 剔除过渡物品
        for (int si = 0; si < slots.size(); si++) {
            String slot = slots.get(si);
            int at = slot.lastIndexOf('#');
            String idsPart = at > 0 ? slot.substring(0, at) : slot;
            String amountPart = at > 0 ? slot.substring(at) : "#1";
            List<String> keep = new ArrayList<>();
            int total = 0;
            for (String rawId : idsPart.split("\\|")) {
                total++;
                String trimmed = rawId.trim();
                boolean isTransitional = transitional.contains(trimmed)
                        || trimmed.contains("incomplete_")
                        || trimmed.contains("unprocessed_");
                if (!isTransitional) {
                    keep.add(trimmed);
                }
            }
            if (keep.isEmpty()) {
                slots.remove(si);
                si--;
            } else if (keep.size() != total) {
                slots.set(si, String.join("|", keep) + amountPart);
            }
        }
    }

    // ------------------------------------------------------------------
    // 输入：摊平版（兜底）
    // ------------------------------------------------------------------

    /** 从配方 NBT 里找流体条目：含 "fluid" 字符串 + "amount" 数字的复合标签。 */
    private static void collectFluidTags(net.minecraft.nbt.Tag tag, List<String> out) {
        if (tag instanceof net.minecraft.nbt.CompoundTag compound) {
            String fluid = compound.contains("fluid") ? compound.getString("fluid")
                    : (compound.contains("Fluid") ? compound.getString("Fluid") : null);
            if (fluid != null && !fluid.isEmpty() && compound.contains("amount")) {
                out.add(fluid + "#" + compound.getInt("amount"));
            }
            for (String key : compound.getAllKeys()) {
                collectFluidTags(compound.get(key), out);
            }
        } else if (tag instanceof net.minecraft.nbt.ListTag list) {
            for (int i = 0; i < list.size(); i++) {
                collectFluidTags(list.get(i), out);
            }
        }
    }

    private static List<Field> hierarchyFields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> current = type; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.trySetAccessible();
                    fields.add(field);
                } catch (Throwable ignored) {
                    // 读不到的字段跳过
                }
            }
        }
        return fields;
    }

    private static Object readField(Object target, String fieldName) {
        if (target == null) {
            return null;
        }
        for (Field field : hierarchyFields(target.getClass())) {
            if (field.getName().equals(fieldName)) {
                try {
                    return field.get(target);
                } catch (Throwable ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static String itemIdOf(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof ItemStack stack) {
            return stack.isEmpty() ? null : String.valueOf(BuiltInRegistries.ITEM.getKey(stack.getItem()));
        }
        try {
            Object id = value.getClass().getMethod("getId").invoke(value);
            if (id != null) {
                return String.valueOf(id);
            }
        } catch (Throwable ignored) {
            // 换下一种
        }
        try {
            Object unwrapped = value.getClass().getMethod("getItem").invoke(value);
            if (unwrapped != null && unwrapped != value) {
                return itemIdOf(unwrapped);
            }
        } catch (Throwable ignored) {
            // 无法识别
        }
        return null;
    }

    private static boolean isOnlyTransitional(String slot, Set<String> transitional) {
        if (transitional.isEmpty()) {
            return false;
        }
        int at = slot.lastIndexOf('#');
        String ids = at > 0 ? slot.substring(0, at) : slot;
        for (String id : ids.split("\\|")) {
            if (!transitional.contains(id.trim())) {
                return false;
            }
        }
        return true;
    }

    /** 机械动力专用补齐（fluidIngredients 与序列装配）。 */
    private static void collectCreate(Object recipe, List<String> slots) {
        if (!recipe.getClass().getName().startsWith("com.simibubi.create")) {
            return;
        }
        for (Field field : hierarchyFields(recipe.getClass())) {
            String name = field.getName().toLowerCase(Locale.ROOT);
            boolean isFluidInput = name.equals("fluidingredients") || name.equals("inputfluid")
                    || name.equals("fluidinput");
            if (!isFluidInput) {
                continue;
            }
            try {
                Object value = field.get(recipe);
                if (value == null) {
                    continue;
                }
                List<String> fluidSlots = new ArrayList<>();
                collectFluidValue(value, fluidSlots);
                for (String slot : fluidSlots) {
                    if (!slots.contains(slot)) {
                        slots.add(slot);
                    }
                }
            } catch (Throwable ignored) {
                // 跳过
            }
        }
    }

    /** 流体列表 / 单个流体 / 流体标签。 */
    private static void collectFluidValue(Object value, List<String> out) {
        if (value == null) {
            return;
        }
        if (value instanceof Optional<?> opt) {
            opt.ifPresent(v -> collectFluidValue(v, out));
            return;
        }
        if (value instanceof FluidStack stack) {
            if (!stack.isEmpty()) {
                out.add(BuiltInRegistries.FLUID.getKey(stack.getFluid()) + "#" + stack.getAmount());
            }
            return;
        }
        if (value instanceof Fluid fluid) {
            if (fluid != Fluids.EMPTY) {
                out.add(BuiltInRegistries.FLUID.getKey(fluid) + "#1000");
            }
            return;
        }
        if (value instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                collectFluidValue(element, out);
            }
            return;
        }
        if (value instanceof FluidIngredient fi) {
            FluidStack[] array = fi.getStacks();
            if (array.length > 0) {
                LinkedHashSet<String> ids = new LinkedHashSet<>();
                long amount = 1;
                for (FluidStack stack : array) {
                    if (!stack.isEmpty()) {
                        ids.add(String.valueOf(BuiltInRegistries.FLUID.getKey(stack.getFluid())));
                        amount = Math.max(amount, stack.getAmount());
                    }
                }
                if (!ids.isEmpty()) {
                    out.add(String.join("|", ids) + "#" + amount);
                }
            }
            return;
        }
        // SizedFluidIngredient / IngredientStack$Fluid / LongSizedFluidIngredient / QMFFluidIngredient
        for (String accessor : new String[]{"ingredient", "getIngredient", "fluid", "getFluid"}) {
            try {
                Object inner = value.getClass().getMethod(accessor).invoke(value);
                if (inner != null && inner != value) {
                    long count = readPositiveCount(value, -1L);
                    List<String> nested = new ArrayList<>();
                    collectFluidValue(inner, nested);
                    for (String slot : nested) {
                        int at = slot.lastIndexOf('#');
                        String ids = at > 0 ? slot.substring(0, at) : slot;
                        long finalAmt = count > 0L ? count
                                : (at > 0 ? parseLongOr(slot.substring(at + 1), 1L) : 1L);
                        out.add(ids + "#" + finalAmt);
                    }
                    return;
                }
            } catch (Throwable ignored) {
                // 换下一个方法名
            }
        }
        try {
            Object stacks = value.getClass().getMethod("getStacks").invoke(value);
            if (stacks instanceof FluidStack[] array && array.length > 0) {
                LinkedHashSet<String> ids = new LinkedHashSet<>();
                long amount = 1;
                for (FluidStack stack : array) {
                    if (!stack.isEmpty()) {
                        ids.add(String.valueOf(BuiltInRegistries.FLUID.getKey(stack.getFluid())));
                        amount = Math.max(amount, stack.getAmount());
                    }
                }
                if (!ids.isEmpty()) {
                    out.add(String.join("|", ids) + "#" + amount);
                }
            }
        } catch (Throwable ignored) {
            // 不是流体原料
        }
    }

    /** 奥瑞科技专用流体解包（rearth.oritech.util.FluidIngredient）。 */
    private static void collectOritech(Object recipe, List<String> slots) {
        if (!recipe.getClass().getName().startsWith("rearth.oritech")) {
            return;
        }
        for (Field field : hierarchyFields(recipe.getClass())) {
            if (!field.getName().equalsIgnoreCase("fluidInput")) {
                continue;
            }
            try {
                Object value = field.get(recipe);
                if (value == null) {
                    continue;
                }
                long amount = 1;
                Object rawAmount = value.getClass().getMethod("amount").invoke(value);
                if (rawAmount instanceof Number number) {
                    amount = Math.max(1, number.longValue());
                }
                Object content = value.getClass().getMethod("fluidContent").invoke(value);
                if (!(content instanceof com.mojang.datafixers.util.Either<?, ?> either)) {
                    continue;
                }
                LinkedHashSet<String> ids = new LinkedHashSet<>();
                Object right = either.right().orElse(null);
                if (right instanceof ResourceLocation rl) {
                    ids.add(rl.toString());
                }
                Object left = either.left().orElse(null);
                if (left instanceof TagKey<?> tagKey) {
                    @SuppressWarnings("unchecked")
                    TagKey<Fluid> fluidTag = (TagKey<Fluid>) tagKey;
                    BuiltInRegistries.FLUID.getTag(fluidTag)
                            .ifPresent(holders -> holders.forEach(holder -> ids.add(String.valueOf(
                                    BuiltInRegistries.FLUID.getKey(holder.value())))));
                }
                ids.removeIf(id -> {
                    var rl = ResourceLocation.tryParse(id);
                    return rl == null || !BuiltInRegistries.FLUID.containsKey(rl);
                });
                if (!ids.isEmpty()) {
                    String fluidSlot = String.join("|", ids) + "#" + amount;
                    if (!slots.contains(fluidSlot)) {
                        slots.add(fluidSlot);
                    }
                }
            } catch (Throwable ignored) {
                // 跳过
            }
        }
    }

    private static List<String> flatInputs(Object recipe) {
        List<String> raw = new ArrayList<>();
        if (recipe instanceof CraftingRecipe crafting) {
            for (Ingredient ingredient : crafting.getIngredients()) {
                if (ingredient.isEmpty()) {
                    continue;
                }
                var items = ingredient.getItems();
                if (items.length > 0) {
                    raw.add(idOf(items[0]));
                }
            }
            return raw;
        }
        for (Method method : recipe.getClass().getMethods()) {
            String name = method.getName();
            if (!name.equals("getIngredients") && !name.equals("getCatalyst") && !name.equals("catalyst")
                    && !name.matches("(?i)[a-z]*input[a-z]*")) {
                continue;
            }
            if (method.getParameterCount() != 0) {
                continue;
            }
            try {
                collectFlat(method.invoke(recipe), raw);
            } catch (Throwable ignored) {
                // 该重载不可用
            }
        }
        return raw;
    }

    private static void collectFlat(Object value, List<String> out) {
        if (value == null) {
            return;
        }
        if (value instanceof ItemStack stack) {
            if (!stack.isEmpty()) {
                out.add(idOf(stack));
            }
            return;
        }
        if (value instanceof FluidIngredient fluidIngredient) {
            FluidStack[] fluids = fluidIngredient.getStacks();
            if (fluids.length > 0) {
                for (FluidStack fluid : fluids) {
                    if (!fluid.isEmpty()) {
                        out.add(String.valueOf(BuiltInRegistries.FLUID.getKey(fluid.getFluid())));
                        return;
                    }
                }
            }
            return;
        }
        if (value instanceof FluidStack fluidStack) {
            if (!fluidStack.isEmpty()) {
                out.add(String.valueOf(BuiltInRegistries.FLUID.getKey(fluidStack.getFluid())));
            }
            return;
        }
        if (value instanceof Ingredient ingredient) {
            var items = ingredient.getItems();
            if (items.length > 0) {
                out.add(idOf(items[0]));
            }
            return;
        }
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                collectFlat(item, out);
            }
            return;
        }
        try {
            Object reps = value.getClass().getMethod("getRepresentations").invoke(value);
            if (reps instanceof Iterable<?> iterableReps) {
                for (Object rep : iterableReps) {
                    collectFlat(rep, out);
                }
                return;
            }
        } catch (Throwable ignored) {
            // 不是配料包装
        }
        String id = nonItemId(value);
        if (id != null) {
            out.add(id);
        }
    }

    // ------------------------------------------------------------------
    // 输入：按槽分组版（系统性优先读取带真实数量的输入）
    // ------------------------------------------------------------------

    public static boolean isCatalystSlot(String slot) {
        return JeiRecipeMerge.isCatalystSlot(slot);
    }

    private static List<String> slots(Object recipe) {
        List<String> out = new ArrayList<>();
        if (recipe instanceof CraftingRecipe crafting) {
            for (Ingredient ingredient : crafting.getIngredients()) {
                if (ingredient.isEmpty()) {
                    continue;
                }
                collectSlots(ingredient, out);
            }
            return out;
        }

        // ---- 少量特殊结构配方专用适配 ----
        if (collectSmithing(recipe, out)) {
            return out;
        }
        if (collectExtremeSmithing(recipe, out)) {
            return out;
        }
        if (collectDraconicFusion(recipe, out)) {
            return out;
        }
        if (collectExtendedCombination(recipe, out)) {
            return out;
        }
        if (collectCompressor(recipe, out)) {
            return out;
        }
        if (collectProductiveBeesCentrifugeInput(recipe, out)) {
            return out;
        }
        if (collectModernIndustrializationInputs(recipe, out)) {
            return out;
        }
        if (collectMysticalInfusion(recipe, out)) {
            return out;
        }
        if (collectMysticalAwakening(recipe, out)) {
            return out;
        }
        if (collectAe2ltCrystalCatalyzer(recipe, out)) {
            return out;
        }
        if (collectCognitionMetamorpher(recipe, out)) {
            return out;
        }
        if (collectJdteInfusion(recipe, out)) {
            return out;
        }
        if (collectActuallyEmpowerer(recipe, out)) {
            return out;
        }

        // ---- 第一阶段：优先调用带真实数量/类型的输入方法（如 itemInputs / inputs / inputA / fluidInput / chemicalInput）----
        // 绝不能先调用 getIngredients() 把所有数量丢失成 #1 后再跳过真正带数量的输入列表！
        List<Method> richMethods = new ArrayList<>();
        for (Method method : recipe.getClass().getMethods()) {
            if (method.getParameterCount() != 0) {
                continue;
            }
            if (!isRichInputMethod(method)) {
                continue;
            }
            richMethods.add(method);
        }
        richMethods.sort(Comparator.comparing(Method::getName));
        Set<Object> seenReturnObjects = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> populatedProps = new java.util.HashSet<>();
        boolean foundPrimaryItemMethod = false;
        for (Method method : richMethods) {
            String prop = canonicalInputProperty(method.getName());
            if (populatedProps.contains(prop)) {
                continue;
            }
            try {
                Object value = method.invoke(recipe);
                if (value == null || seenReturnObjects.contains(value)) {
                    continue;
                }
                int before = out.size();
                collectSlots(value, out);
                // 仅当该方法实际产出槽位时才记入 seenReturnObjects：
                // 避免像 Avaritia InfinityCatalystCraftRecipe / EternalSingularityCraftRecipe 那样，
                // 父类 getInputs() 在 getIngredients() 惰性初始化前返回空列表并提前占坑，导致第三阶段
                // getIngredients() 填充完同一个列表实例后被误判为“已扫描”而跳过，最终退回全字段兜底把
                // originalInputs 与 inputs 重复扫两遍使全部材料数量翻倍。
                if (out.size() > before) {
                    seenReturnObjects.add(value);
                    populatedProps.add(prop);
                    String low = method.getName().toLowerCase(Locale.ROOT);
                    boolean isCatalystOnly = low.equals("getcatalyst") || low.equals("catalyst");
                    if (!isCatalystOnly && hasAnyItemSlot(out.subList(before, out.size()))) {
                        foundPrimaryItemMethod = true;
                    }
                }
            } catch (Throwable ignored) {
                // 该方法不可用
            }
        }

        // ---- 第二阶段：若尚未采集到非催化剂的主物品输入，扫描带数量的非输出字段 ----
        if (!foundPrimaryItemMethod) {
            int beforeFields = out.size();
            collectRichCountedFields(recipe, out, seenReturnObjects);
            if (hasAnyItemSlot(out.subList(beforeFields, out.size()))) {
                foundPrimaryItemMethod = true;
            }
        }

        // ---- 第三阶段：仅在前面未拿到主物品输入时，才回退到原版 getIngredients() ----
        if (!foundPrimaryItemMethod) {
            try {
                Method getIngredients = recipe.getClass().getMethod("getIngredients");
                if (getIngredients.getParameterCount() == 0) {
                    Object raw = getIngredients.invoke(recipe);
                    if (raw != null && !seenReturnObjects.contains(raw)) {
                        int before = out.size();
                        collectSlots(raw, out);
                        if (out.size() > before) {
                            seenReturnObjects.add(raw);
                        }
                    }
                }
            } catch (Throwable ignored) {
                // 没有 getIngredients
            }
        }

        return out;
    }

    private static String canonicalInputProperty(String methodName) {
        String low = methodName.toLowerCase(Locale.ROOT);
        if (low.startsWith("get") && low.length() > 3) {
            return low.substring(3);
        }
        return low;
    }

    private static boolean isRichInputMethod(Method method) {
        Class<?> ret = method.getReturnType();
        if (ret == void.class || ret.isPrimitive() || Number.class.isAssignableFrom(ret)
                || ret == Boolean.class || ret == String.class || ret == ResourceLocation.class
                || ret.isEnum() || net.minecraft.network.chat.Component.class.isAssignableFrom(ret)) {
            return false;
        }
        String name = method.getName();
        String low = name.toLowerCase(Locale.ROOT);
        // 排除列表与聚合视图方法（防止与分项 getter 重复计数）
        if (low.equals("getingredients") || low.equals("getvalidinputs") || low.equals("getinputslist")
                || low.equals("getinputdisplay") || low.equals("getdisplayinput")
                || low.equals("getinputitems") || low.equals("getinputfluids")
                || low.equals("fluidinputalternatives") || low.equals("getremainingitems")
                || low.contains("output") || low.contains("result")
                || low.startsWith("is") || low.startsWith("has") || low.startsWith("can")
                || low.startsWith("test") || low.startsWith("match") || low.startsWith("decrement")
                || low.endsWith("count") || low.endsWith("amount") || low.endsWith("mode")
                || low.endsWith("cost") || low.endsWith("chance") || low.endsWith("time")
                || low.endsWith("energy") || low.endsWith("tier") || low.endsWith("display")) {
            return false;
        }
        if (low.contains("input")) {
            return true;
        }
        return low.equals("getingredient") || low.equals("getingredient1") || low.equals("getingredient2")
                || low.equals("ingredient") || low.equals("ingredients")
                || low.equals("getfluid") || low.equals("fluid")
                || low.equals("getfluidingredients")
                || low.equals("getcatalyst") || low.equals("catalyst")
                || low.equals("getreagent") || low.equals("reagent")
                || low.equals("firstreagent") || low.equals("secondreagent")
                || low.equals("getpedestalitems") || low.equals("pedestalitems")
                || low.equals("getbase") || low.equals("base")
                || low.equals("getmold") || low.equals("mold")
                || low.equals("getessences") || low.equals("essences")
                || low.equals("getadditives") || low.equals("additives")
                || low.equals("getmodifiers") || low.equals("modifiers");
    }

    private static void collectRichCountedFields(Object recipe, List<String> out, Set<Object> seen) {
        List<String> extra = new ArrayList<>();
        for (Field field : hierarchyFields(recipe.getClass())) {
            String fname = field.getName().toLowerCase(Locale.ROOT);
            if (fname.contains("output") || fname.contains("result") || fname.contains("display")
                    || fname.contains("cached") || fname.contains("dummy") || fname.contains("slag")
                    || fname.contains("transition") || fname.equals("ingredients")) {
                continue;
            }
            String ftype = field.getGenericType().getTypeName().toLowerCase(Locale.ROOT);
            boolean looksCountedOrInput = ftype.contains("sized") || ftype.contains("withsize")
                    || ftype.contains("withcount") || ftype.contains("counted")
                    || ftype.contains("ingredientstack") || ftype.contains("iteminput")
                    || ftype.contains("genericstack") || ftype.contains("tuple")
                    || fname.equals("input0") || fname.equals("input1") || fname.equals("input")
                    || fname.equals("inputs") || fname.equals("additives")
                    || fname.equals("ingredient") || fname.equals("item") || fname.equals("items")
                    || fname.equals("primary") || fname.equals("secondary")
                    || fname.equals("template") || fname.equals("addition")
                    || fname.equals("material") || fname.equals("materials")
                    || fname.equals("base") || fname.equals("top") || fname.equals("left") || fname.equals("right");
            if (!looksCountedOrInput) {
                continue;
            }
            try {
                Object val = field.get(recipe);
                if (val == null || seen.contains(val)) {
                    continue;
                }
                int before = extra.size();
                collectSlots(val, extra);
                if (extra.size() > before) {
                    seen.add(val);
                }
            } catch (Throwable ignored) {
                // 跳过
            }
        }
        // 注意：不能用 !out.contains(slot) 去重！多个基座/槽位可以放同种材料（如 4× 精华 + 4× 锭），
        // 已通过 seen(IdentityHashMap) 防止同一个字段对象被重复扫描。
        out.addAll(extra);
    }

    private static boolean hasAnyItemSlot(List<String> slots) {
        for (String slot : slots) {
            int at = slot.lastIndexOf('#');
            String ids = at > 0 ? slot.substring(0, at) : slot;
            for (String raw : ids.split("\\|")) {
                ResourceLocation rl = ResourceLocation.tryParse(raw.trim());
                if (rl != null && BuiltInRegistries.ITEM.containsKey(rl)
                        && BuiltInRegistries.ITEM.get(rl) != Items.AIR) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasAnyFluidSlot(List<String> slots) {
        for (String slot : slots) {
            int at = slot.lastIndexOf('#');
            String ids = at > 0 ? slot.substring(0, at) : slot;
            for (String raw : ids.split("\\|")) {
                ResourceLocation rl = ResourceLocation.tryParse(raw.trim());
                if (rl != null && BuiltInRegistries.FLUID.containsKey(rl)
                        && BuiltInRegistries.FLUID.get(rl) != Fluids.EMPTY) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 原版及衍生锻造台配方（SmithingTransformRecipe / SmithingTrimRecipe）：采集 template + base + addition。 */
    private static boolean collectSmithing(Object recipe, List<String> out) {
        if (!(recipe instanceof net.minecraft.world.item.crafting.SmithingRecipe)) {
            return false;
        }
        int before = out.size();
        for (String fieldName : new String[]{"template", "base", "addition"}) {
            Object val = readField(recipe, fieldName);
            if (val != null) {
                collectSlots(val, out);
            }
        }
        return out.size() > before;
    }

    /** Re-Avaritia 终极锻造台（ExtremeSmithingRecipe）：由 getIngredients() 完整返回 1 模板 + 1 基底 + 3 附加槽。 */
    private static boolean collectExtremeSmithing(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("committee.nova.mods.avaritia.common.crafting.recipe.ExtremeSmithingRecipe")) {
            return false;
        }
        try {
            Object raw = recipe.getClass().getMethod("getIngredients").invoke(recipe);
            if (raw != null) {
                int before = out.size();
                collectSlots(raw, out);
                return out.size() > before;
            }
        } catch (Throwable ignored) {
            // 回退通用扫描
        }
        return false;
    }

    /** 现代工业化（MachineRecipe）：直接读带真实数量的 itemInputs + fluidInputs，避免 getIngredients() 丢失数量。 */
    private static boolean collectModernIndustrializationInputs(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("aztech.modern_industrialization.machines.recipe.MachineRecipe")) {
            return false;
        }
        int before = out.size();
        Object itemInputs = readField(recipe, "itemInputs");
        if (itemInputs instanceof Iterable<?> list) {
            for (Object element : list) {
                if (element == null) {
                    continue;
                }
                collectSlots(element, out);
            }
        }
        Object fluidInputs = readField(recipe, "fluidInputs");
        if (fluidInputs instanceof Iterable<?> list) {
            for (Object element : list) {
                if (element == null) {
                    continue;
                }
                long amount = readPositiveCount(element, 1L);
                LinkedHashSet<String> ids = new LinkedHashSet<>();
                try {
                    Object fluids = element.getClass().getMethod("getInputFluids").invoke(element);
                    if (fluids instanceof Iterable<?> fluidList) {
                        for (Object fluid : fluidList) {
                            if (fluid instanceof Fluid f && f != Fluids.EMPTY) {
                                ids.add(String.valueOf(BuiltInRegistries.FLUID.getKey(f)));
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // 退回 fluid()
                }
                if (ids.isEmpty()) {
                    List<String> nested = new ArrayList<>();
                    collectFluidValue(element, nested);
                    for (String s : nested) {
                        int at = s.lastIndexOf('#');
                        String part = at > 0 ? s.substring(0, at) : s;
                        for (String id : part.split("\\|")) {
                            ids.add(id.trim());
                        }
                    }
                }
                if (!ids.isEmpty()) {
                    out.add(String.join("|", ids) + "#" + amount);
                }
            }
        }
        return out.size() > before;
    }

    /** 现代工业化（MachineRecipe）：读取全部 itemOutputs + fluidOutputs（含多产物与流体产物）。 */
    private static boolean collectModernIndustrializationOutputs(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("aztech.modern_industrialization.machines.recipe.MachineRecipe")) {
            return false;
        }
        int before = out.size();
        Object itemOutputs = readField(recipe, "itemOutputs");
        if (itemOutputs instanceof Iterable<?> list) {
            for (Object element : list) {
                if (element == null) {
                    continue;
                }
                try {
                    Object stackObj = element.getClass().getMethod("getStack").invoke(element);
                    if (stackObj instanceof ItemStack stack && !stack.isEmpty()) {
                        long amt = readPositiveCount(element, stack.getCount());
                        out.add(idOf(stack) + "x" + amt);
                    }
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
        }
        Object fluidOutputs = readField(recipe, "fluidOutputs");
        if (fluidOutputs instanceof Iterable<?> list) {
            for (Object element : list) {
                if (element == null) {
                    continue;
                }
                try {
                    Object fluidObj = element.getClass().getMethod("fluid").invoke(element);
                    long amt = readPositiveCount(element, 1L);
                    if (fluidObj instanceof Fluid f && f != Fluids.EMPTY && amt > 0L) {
                        out.add(BuiltInRegistries.FLUID.getKey(f) + "x" + amt);
                    }
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
        }
        return out.size() > before;
    }

    /** 神秘农业注魔祭坛（InfusionRecipe）：中心祭坛 getAltarIngredient() + 全部 8 个基座 getIngredients()（保留所有重复槽）。 */
    private static boolean collectMysticalInfusion(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("com.blakebr0.mysticalagriculture.crafting.recipe.InfusionRecipe")) {
            return false;
        }
        int before = out.size();
        try {
            Object altar = recipe.getClass().getMethod("getAltarIngredient").invoke(recipe);
            collectSlots(altar, out);
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            Object pedestals = recipe.getClass().getMethod("getIngredients").invoke(recipe);
            collectSlots(pedestals, out);
        } catch (Throwable ignored) {
            // 忽略
        }
        return out.size() > before;
    }

    /** 神秘农业觉醒祭坛（AwakeningRecipe）：中心祭坛 + 基座材料 + 4 种元素精华。 */
    private static boolean collectMysticalAwakening(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("com.blakebr0.mysticalagriculture.crafting.recipe.AwakeningRecipe")) {
            return false;
        }
        int before = out.size();
        try {
            Object altar = recipe.getClass().getMethod("getAltarIngredient").invoke(recipe);
            collectSlots(altar, out);
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            Object inputs = readField(recipe, "inputs");
            if (inputs != null) {
                collectSlots(inputs, out);
            } else {
                collectSlots(recipe.getClass().getMethod("getIngredients").invoke(recipe), out);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            Object essences = recipe.getClass().getMethod("getEssences").invoke(recipe);
            collectSlots(essences, out);
        } catch (Throwable ignored) {
            // 忽略
        }
        return out.size() > before;
    }

    /** AE2 闪电科技 · 晶体催化器（CrystalCatalyzerRecipe）：catalyst × catalystCount + fluidInput。 */
    private static boolean collectAe2ltCrystalCatalyzer(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("com.moakiee.ae2lt.machine.crystalcatalyzer.recipe.CrystalCatalyzerRecipe")) {
            return false;
        }
        int before = out.size();
        try {
            Object rawCat = recipe.getClass().getMethod("catalyst").invoke(recipe);
            long count = 1L;
            try {
                Object rawCount = recipe.getClass().getMethod("catalystCount").invoke(recipe);
                if (rawCount instanceof Number n && n.longValue() > 0L) {
                    count = n.longValue();
                }
            } catch (Throwable ignored) {
                // 默认 1
            }
            List<String> catSlots = new ArrayList<>();
            collectSlots(rawCat, catSlots);
            for (String s : catSlots) {
                out.add(scaleSlotCount(s, count));
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            Object fluid = recipe.getClass().getMethod("fluidInput").invoke(recipe);
            collectSlots(fluid, out);
        } catch (Throwable ignored) {
            // 忽略
        }
        return out.size() > before;
    }

    /** Cognition 分子变形机（MolecularMetamorpherRecipe）：从 Tuple<Ingredient, Integer> 读取真实数量。 */
    private static boolean collectCognitionMetamorpher(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("com.cyanogen.cognition.recipe.MolecularMetamorpherRecipe")) {
            return false;
        }
        Object list = readField(recipe, "ingredients");
        if (list instanceof Iterable<?> iterable) {
            int before = out.size();
            collectSlots(iterable, out);
            return out.size() > before;
        }
        return false;
    }

    /** JDTE 注魔机（InfusionRecipe）：input × inputCount + fluidInput。 */
    private static boolean collectJdteInfusion(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("com.jdte.common.recipes.InfusionRecipe")) {
            return false;
        }
        int before = out.size();
        try {
            Object ing = recipe.getClass().getMethod("getIngredient").invoke(recipe);
            Object rawCount = recipe.getClass().getMethod("getInputCount").invoke(recipe);
            long count = rawCount instanceof Number n && n.longValue() > 0L ? n.longValue() : 1L;
            List<String> nested = new ArrayList<>();
            collectSlots(ing, nested);
            for (String s : nested) {
                out.add(scaleSlotCount(s, count));
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            Object fluid = recipe.getClass().getMethod("getFluidInput").invoke(recipe);
            collectSlots(fluid, out);
        } catch (Throwable ignored) {
            // 忽略
        }
        return out.size() > before;
    }

    /** 实用拓展充能台（EmpowererRecipe）：底座 input + 4 个支架 modifiers。 */
    private static boolean collectActuallyEmpowerer(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("de.ellpeck.actuallyadditions.mod.crafting.EmpowererRecipe")) {
            return false;
        }
        int before = out.size();
        try {
            collectSlots(recipe.getClass().getMethod("getInput").invoke(recipe), out);
        } catch (Throwable ignored) {
            // 忽略
        }
        Object modifiers = readField(recipe, "modifiers");
        if (modifiers != null) {
            collectSlots(modifiers, out);
        }
        return out.size() > before;
    }

    /** UFO 通用多方块配方（UniversalMultiblockRecipe）：按 long 数量字段还原真实产出量。 */
    private static boolean collectUfoUniversalMultiblockOutputs(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("com.raishxn.ufo.recipe.UniversalMultiblockRecipe")) {
            return false;
        }
        int before = out.size();
        try {
            Object itemObj = recipe.getClass().getMethod("getItemOutput").invoke(recipe);
            if (itemObj instanceof ItemStack stack && !stack.isEmpty()) {
                long amt = stack.getCount();
                try {
                    Object rawAmt = recipe.getClass().getMethod("getItemOutputAmount").invoke(recipe);
                    if (rawAmt instanceof Number n && n.longValue() > 0L) {
                        amt = n.longValue();
                    }
                } catch (Throwable ignored) {
                    // 使用 stack count
                }
                out.add(idOf(stack) + "x" + amt);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            Object fluidObj = recipe.getClass().getMethod("getFluidOutput").invoke(recipe);
            if (fluidObj instanceof FluidStack fs && !fs.isEmpty()) {
                long amt = fs.getAmount();
                try {
                    Object rawAmt = recipe.getClass().getMethod("getFluidOutputAmount").invoke(recipe);
                    if (rawAmt instanceof Number n && n.longValue() > 0L) {
                        amt = n.longValue();
                    }
                } catch (Throwable ignored) {
                    // 使用 fs amount
                }
                out.add(BuiltInRegistries.FLUID.getKey(fs.getFluid()) + "x" + amt);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        return out.size() > before;
    }

    /** 龙之研究聚合核心（FusionRecipe）：中心 catalyst + 周围全部 fusionIngredients。 */
    private static boolean collectDraconicFusion(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().startsWith("com.brandon3055.draconicevolution.")) {
            return false;
        }
        boolean foundAny = false;
        try {
            Method catalystMethod = recipe.getClass().getMethod("getCatalyst");
            Object catalyst = catalystMethod.invoke(recipe);
            if (catalyst != null) {
                int before = out.size();
                collectSlots(catalyst, out);
                if (out.size() > before) {
                    foundAny = true;
                }
            }
        } catch (Throwable ignored) {
            return false;
        }
        try {
            Method fusionMethod = recipe.getClass().getMethod("fusionIngredients");
            Object list = fusionMethod.invoke(recipe);
            if (list instanceof Iterable<?> iterable) {
                for (Object fusionIng : iterable) {
                    if (fusionIng == null) {
                        continue;
                    }
                    try {
                        Object ing = fusionIng.getClass().getMethod("get").invoke(fusionIng);
                        if (ing != null) {
                            int before = out.size();
                            collectSlots(ing, out);
                            if (out.size() > before) {
                                foundAny = true;
                            }
                        }
                    } catch (Throwable ignored) {
                        collectSlots(fusionIng, out);
                    }
                }
                return foundAny;
            }
        } catch (Throwable ignored) {
            // 退回 getIngredients
        }
        try {
            Method ingMethod = recipe.getClass().getMethod("getIngredients");
            Object list = ingMethod.invoke(recipe);
            if (list != null) {
                int before = out.size();
                collectSlots(list, out);
                if (out.size() > before) {
                    foundAny = true;
                }
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        return foundAny;
    }

    /** 终极合成 · 合成核心（CombinationRecipe）：中心 getInput() + 周围 getIngredients()。 */
    private static boolean collectExtendedCombination(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("com.blakebr0.extendedcrafting.crafting.recipe.CombinationRecipe")) {
            return false;
        }
        int before = out.size();
        try {
            Object center = recipe.getClass().getMethod("getInput").invoke(recipe);
            if (center != null) {
                collectSlots(center, out);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            Object pedestals = recipe.getClass().getMethod("getIngredients").invoke(recipe);
            if (pedestals != null) {
                collectSlots(pedestals, out);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        return out.size() > before;
    }

    /** 无尽贪婪中子态素压缩机 & 终极合成量子压缩机：读取真实大数量（getInputCount / getCount）。 */
    private static boolean collectCompressor(Object recipe, List<String> out) {
        String name = recipe.getClass().getName();
        if (name.equals("committee.nova.mods.avaritia.common.crafting.recipe.CompressorRecipe")
                || name.endsWith(".CompressorRecipe") && hasNoArgMethod(recipe.getClass(), "getInputCount")) {
            try {
                Object input = recipe.getClass().getMethod("getInput").invoke(recipe);
                Object rawCount = recipe.getClass().getMethod("getInputCount").invoke(recipe);
                long count = rawCount instanceof Number n ? Math.max(1L, n.longValue()) : 1L;
                if (input != null) {
                    List<String> nested = new ArrayList<>();
                    collectSlots(input, nested);
                    for (String slot : nested) {
                        out.add(scaleSlotCount(slot, count));
                    }
                    return !nested.isEmpty();
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        if (name.equals("com.blakebr0.extendedcrafting.crafting.recipe.CompressorRecipe")) {
            try {
                Object rawIngredients = recipe.getClass().getMethod("getIngredients").invoke(recipe);
                Method getCount = recipe.getClass().getMethod("getCount", int.class);
                if (rawIngredients instanceof List<?> list && !list.isEmpty()) {
                    int before = out.size();
                    for (int i = 0; i < list.size(); i++) {
                        Object ing = list.get(i);
                        Object rawCount = getCount.invoke(recipe, i);
                        long count = rawCount instanceof Number n ? Math.max(1L, n.longValue()) : 1L;
                        List<String> nested = new ArrayList<>();
                        collectSlots(ing, nested);
                        for (String slot : nested) {
                            out.add(scaleSlotCount(slot, count));
                        }
                    }
                    return out.size() > before;
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    private static boolean hasNoArgMethod(Class<?> cls, String name) {
        try {
            cls.getMethod(name);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String scaleSlotCount(String slot, long count) {
        int at = slot.lastIndexOf('#');
        String ids = at > 0 ? slot.substring(0, at) : slot;
        return ids + "#" + Math.max(1L, count);
    }

    /** 丰产蜜蜂离心机（CentrifugeRecipe）：读取 ingredient 字段作为输入。 */
    private static boolean collectProductiveBeesCentrifugeInput(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("cy.jdkdigital.productivebees.common.recipe.CentrifugeRecipe")) {
            return false;
        }
        try {
            Object ing = recipe.getClass().getField("ingredient").get(recipe);
            if (ing != null) {
                int before = out.size();
                collectSlots(ing, out);
                return out.size() > before;
            }
        } catch (Throwable ignored) {
            // 退回通用扫描
        }
        return false;
    }

    /** 丰产蜜蜂离心机（CentrifugeRecipe）：读取 Map<ItemStack, ChancedOutput> 物品输出与 FluidStack 流体输出。 */
    private static boolean collectProductiveBeesCentrifugeOutputs(Object recipe, List<String> out) {
        if (!recipe.getClass().getName().equals("cy.jdkdigital.productivebees.common.recipe.CentrifugeRecipe")) {
            return false;
        }
        int before = out.size();
        try {
            Object rawOutputs = recipe.getClass().getMethod("getRecipeOutputs").invoke(recipe);
            if (rawOutputs instanceof java.util.Map<?, ?> map) {
                for (var entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof ItemStack stack) || stack.isEmpty()) {
                        continue;
                    }
                    int count = Math.max(1, stack.getCount());
                    Object chanced = entry.getValue();
                    if (chanced != null) {
                        for (String mName : new String[]{"max", "getMax"}) {
                            try {
                                Object rawMax = chanced.getClass().getMethod(mName).invoke(chanced);
                                if (rawMax instanceof Number n && n.intValue() > 0) {
                                    count = n.intValue();
                                    break;
                                }
                            } catch (Throwable ignored) {
                                // 尝试下一个方法名
                            }
                        }
                    }
                    out.add(idOf(stack) + "x" + count);
                }
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            Object rawFluid = recipe.getClass().getMethod("getFluidOutputs").invoke(recipe);
            if (rawFluid != null) {
                String fid = nonItemId(rawFluid);
                long amount = nonItemAmount(rawFluid);
                if (fid != null && amount > 0 && !fid.equals("minecraft:empty")) {
                    out.add(fid + "x" + amount);
                }
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        return out.size() > before;
    }

    private static void collectSlots(Object value, List<String> out) {
        collectSlots(value, out, 0);
    }

    private static void collectSlots(Object value, List<String> out, int depth) {
        if (value == null || depth > 5) {
            return;
        }
        if (value instanceof Optional<?> opt) {
            opt.ifPresent(v -> collectSlots(v, out, depth + 1));
            return;
        }
        if (value instanceof com.mojang.datafixers.util.Either<?, ?> either) {
            either.left().ifPresent(v -> collectSlots(v, out, depth + 1));
            either.right().ifPresent(v -> collectSlots(v, out, depth + 1));
            return;
        }
        if (value instanceof net.minecraft.util.Tuple<?, ?> tuple) {
            if (tuple.getB() instanceof Number n) {
                List<String> nested = new ArrayList<>();
                collectSlots(tuple.getA(), nested, depth + 1);
                long mult = Math.max(1L, n.longValue());
                for (String s : nested) {
                    out.add(scaleSlotCount(s, mult));
                }
                return;
            }
            collectSlots(tuple.getA(), out, depth + 1);
            collectSlots(tuple.getB(), out, depth + 1);
            return;
        }
        if (value instanceof com.mojang.datafixers.util.Pair<?, ?> pair) {
            if (pair.getSecond() instanceof Number n) {
                List<String> nested = new ArrayList<>();
                collectSlots(pair.getFirst(), nested, depth + 1);
                long mult = Math.max(1L, n.longValue());
                for (String s : nested) {
                    out.add(scaleSlotCount(s, mult));
                }
                return;
            }
            collectSlots(pair.getFirst(), out, depth + 1);
            collectSlots(pair.getSecond(), out, depth + 1);
            return;
        }
        if (value instanceof ItemStack stack) {
            if (!stack.isEmpty()) {
                out.add(idOf(stack) + "#" + Math.max(1, stack.getCount()));
            }
            return;
        }
        if (value instanceof FluidStack fluidStack) {
            if (!fluidStack.isEmpty()) {
                out.add(BuiltInRegistries.FLUID.getKey(fluidStack.getFluid()) + "#" + Math.max(1, fluidStack.getAmount()));
            }
            return;
        }
        if (value instanceof FluidIngredient fluidIngredient) {
            collectFluidValue(fluidIngredient, out);
            return;
        }
        if (value instanceof Ingredient ingredient) {
            var items = ingredient.getItems();
            if (items.length > 0) {
                LinkedHashSet<String> ids = new LinkedHashSet<>();
                long count = 1L;
                // 兼容自定义 ICustomIngredient（例如 Cucumber IngredientWithCount）
                try {
                    Object custom = ingredient.getCustomIngredient();
                    if (custom != null) {
                        count = Math.max(count, readPositiveCount(custom, 1L));
                    }
                } catch (Throwable ignored) {
                    // 普通原版 Ingredient
                }
                for (ItemStack item : items) {
                    if (!item.isEmpty()) {
                        ids.add(idOf(item));
                        count = Math.max(count, item.getCount());
                    }
                }
                if (!ids.isEmpty()) {
                    out.add(String.join("|", ids) + "#" + count);
                }
            }
            return;
        }
        if (value instanceof TagKey<?> tagKey) {
            collectTagKey(tagKey, 1L, out);
            return;
        }
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                collectSlots(item, out, depth + 1);
            }
            return;
        }
        if (value instanceof Object[] array) {
            for (Object item : array) {
                collectSlots(item, out, depth + 1);
            }
            return;
        }
        // AE2 GenericStack（无编译依赖反射解包：what().getId() + amount()）
        if (value.getClass().getName().equals("appeng.api.stacks.GenericStack")) {
            String gs = readGenericStack(value, "#");
            if (gs != null) {
                out.add(gs);
            }
            return;
        }
        // PneumaticCraft ThermoPlantRecipe$Inputs 复合输入包装
        if (value.getClass().getName().endsWith("ThermoPlantRecipe$Inputs")) {
            try {
                collectSlots(value.getClass().getMethod("inputItem").invoke(value), out, depth + 1);
            } catch (Throwable ignored) {
                // 忽略
            }
            try {
                collectSlots(value.getClass().getMethod("inputFluid").invoke(value), out, depth + 1);
            } catch (Throwable ignored) {
                // 忽略
            }
            return;
        }
        // UFO QMFChemicalIngredient / ChemicalRequirement（chemicalId() + amount()）
        if (hasNoArgMethod(value.getClass(), "chemicalId")) {
            try {
                Object rl = value.getClass().getMethod("chemicalId").invoke(value);
                long amt = readPositiveCount(value, 1L);
                if (rl instanceof ResourceLocation res) {
                    out.add(res + "#" + amt);
                    return;
                }
            } catch (Throwable ignored) {
                // 继续尝试其他模式
            }
        }
        // ZeroCore ItemStackRecipeIngredient / FluidStackRecipeIngredient（ExtremeReactors2）
        if (hasNoArgMethod(value.getClass(), "getMatchingElements")) {
            try {
                Object elems = value.getClass().getMethod("getMatchingElements").invoke(value);
                if (elems instanceof Iterable<?> list) {
                    LinkedHashSet<String> ids = new LinkedHashSet<>();
                    long amount = 1L;
                    for (Object el : list) {
                        if (el instanceof ItemStack st && !st.isEmpty()) {
                            ids.add(idOf(st));
                            amount = Math.max(amount, st.getCount());
                        } else if (el instanceof FluidStack fs && !fs.isEmpty()) {
                            ids.add(String.valueOf(BuiltInRegistries.FLUID.getKey(fs.getFluid())));
                            amount = Math.max(amount, fs.getAmount());
                        }
                    }
                    if (!ids.isEmpty()) {
                        out.add(String.join("|", ids) + "#" + amount);
                        return;
                    }
                }
            } catch (Throwable ignored) {
                // 继续
            }
        }
        // 通用带数量包装（SizedIngredient / SizedFluidIngredient / IngredientStack / IngredientWithSize /
        // OverloadProcessingIngredient / LightningSimulationIngredient / CountedIngredient / ItemInput / InputSlot 等）
        for (String accessor : new String[]{
                "ingredient", "getIngredient", "getBaseIngredient", "getInput", "input",
                "stack", "getStack", "item", "getItem", "fluid", "getFluid", "get"
        }) {
            try {
                Method m = value.getClass().getMethod(accessor);
                if (m.getParameterCount() != 0) {
                    continue;
                }
                Object inner = m.invoke(value);
                if (inner != null && inner != value) {
                    long count = readPositiveCount(value, -1L);
                    boolean fluidWrapper = inner instanceof FluidIngredient
                            || inner instanceof FluidStack
                            || inner instanceof Fluid
                            || value.getClass().getName().toLowerCase(Locale.ROOT).contains("fluid");
                    List<String> nested = new ArrayList<>();
                    collectSlots(inner, nested, depth + 1);
                    if (!nested.isEmpty()) {
                        for (String slot : nested) {
                            int at = slot.lastIndexOf('#');
                            String ids = at > 0 ? slot.substring(0, at) : slot;
                            long base = at > 0 ? parseLongOr(slot.substring(at + 1), 1L) : 1L;
                            long finalAmt;
                            if (count > 0L) {
                                finalAmt = fluidWrapper ? count : saturatingMul(base, count);
                            } else {
                                finalAmt = base;
                            }
                            out.add(ids + "#" + Math.max(1L, finalAmt));
                        }
                        return;
                    }
                }
            } catch (Throwable ignored) {
                // 换下一个方法名
            }
        }
        // Mekanism 配料包装：一个包装 = 一个槽，代表们是可选值
        try {
            Object reps = value.getClass().getMethod("getRepresentations").invoke(value);
            if (reps instanceof Iterable<?> iterableReps) {
                LinkedHashSet<String> ids = new LinkedHashSet<>();
                long amount = 1;
                for (Object rep : iterableReps) {
                    if (rep instanceof ItemStack stack && !stack.isEmpty()) {
                        ids.add(idOf(stack));
                        amount = Math.max(amount, stack.getCount());
                    } else {
                        String id = nonItemId(rep);
                        if (id != null) {
                            ids.add(id);
                            amount = Math.max(amount, nonItemAmount(rep));
                        }
                    }
                }
                if (!ids.isEmpty()) {
                    out.add(String.join("|", ids) + "#" + amount);
                }
                return;
            }
        } catch (Throwable ignored) {
            // 不是配料包装
        }
        // 直接方块 / 物品 / 流体引用（如 CrystalFixerRecipe 的 Block input）
        if (value instanceof ItemLike itemLike) {
            var item = itemLike.asItem();
            if (item != null && item != Items.AIR) {
                out.add(BuiltInRegistries.ITEM.getKey(item) + "#1");
            }
            return;
        }
        if (value instanceof Fluid fluid) {
            if (fluid != Fluids.EMPTY) {
                out.add(BuiltInRegistries.FLUID.getKey(fluid) + "#1000");
            }
            return;
        }
        String id = nonItemId(value);
        if (id != null) {
            out.add(id + "#" + nonItemAmount(value));
        }
    }

    @SuppressWarnings("unchecked")
    private static void collectTagKey(TagKey<?> tagKey, long amount, List<String> out) {
        ResourceLocation reg = tagKey.registry().location();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        if (reg.equals(BuiltInRegistries.ITEM.key().location())) {
            TagKey<net.minecraft.world.item.Item> itemTag = (TagKey<net.minecraft.world.item.Item>) tagKey;
            BuiltInRegistries.ITEM.getTag(itemTag).ifPresent(holders ->
                    holders.forEach(h -> ids.add(String.valueOf(BuiltInRegistries.ITEM.getKey(h.value())))));
        } else if (reg.equals(BuiltInRegistries.FLUID.key().location())) {
            TagKey<Fluid> fluidTag = (TagKey<Fluid>) tagKey;
            BuiltInRegistries.FLUID.getTag(fluidTag).ifPresent(holders ->
                    holders.forEach(h -> ids.add(String.valueOf(BuiltInRegistries.FLUID.getKey(h.value())))));
        }
        if (!ids.isEmpty()) {
            out.add(String.join("|", ids) + "#" + Math.max(1L, amount));
        }
    }

    private static String readGenericStack(Object genericStack, String sep) {
        try {
            Object what = genericStack.getClass().getMethod("what").invoke(genericStack);
            Object rawAmt = genericStack.getClass().getMethod("amount").invoke(genericStack);
            if (what == null || !(rawAmt instanceof Number n) || n.longValue() <= 0L) {
                return null;
            }
            Object idObj = what.getClass().getMethod("getId").invoke(what);
            if (idObj != null) {
                return idObj + sep + n.longValue();
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        return null;
    }

    private static long readPositiveCount(Object target, long fallback) {
        for (String name : new String[]{"count", "getCount", "amount", "getAmount", "size", "getSize", "quantity", "getQuantity"}) {
            try {
                Method m = target.getClass().getMethod(name);
                if (m.getParameterCount() != 0) {
                    continue;
                }
                Object raw = m.invoke(target);
                if (raw instanceof Number n && n.longValue() > 0L) {
                    return n.longValue();
                }
            } catch (Throwable ignored) {
                // 尝试下一个名字
            }
        }
        for (String fieldName : new String[]{"count", "amount", "size", "quantity"}) {
            Object raw = readField(target, fieldName);
            if (raw instanceof Number n && n.longValue() > 0L) {
                return n.longValue();
            }
        }
        return fallback;
    }

    // ------------------------------------------------------------------
    // 输出（支持多产物、流体/化学品、Optional/Either/GenericStack/TagOutput）
    // ------------------------------------------------------------------

    private static List<String> outputs(Object recipe) {
        List<String> out = new ArrayList<>();
        if (collectProductiveBeesCentrifugeOutputs(recipe, out)) {
            return new ArrayList<>(new LinkedHashSet<>(out));
        }
        if (collectModernIndustrializationOutputs(recipe, out)) {
            return new ArrayList<>(new LinkedHashSet<>(out));
        }
        if (collectUfoUniversalMultiblockOutputs(recipe, out)) {
            return new ArrayList<>(new LinkedHashSet<>(out));
        }

        // 先搜集所有专用/多产物输出方法（兼容 record 风格 itemResults / fluidResult / itemOutput / outputA 等）
        // 关键：同一配方往往有多个等价别名方法（如 EnderIO 的 output() 与 getResultStacks()），
        // 跨方法合并时对同一产物 ID 取最大值而不是叠加，彻底杜绝“原产 2 个却被合并成 2+1=3 个”的重复累计！
        List<Method> outputMethods = new ArrayList<>();
        Method fallbackResultItem = null;
        for (Method method : recipe.getClass().getMethods()) {
            String name = method.getName();
            if (name.equals("getResultItem") && method.getParameterCount() == 1) {
                fallbackResultItem = method;
                continue;
            }
            if (!isOutputMethod(method)) {
                continue;
            }
            outputMethods.add(method);
        }
        outputMethods.sort(Comparator.comparing(Method::getName));
        java.util.LinkedHashMap<String, Long> mergedById = new java.util.LinkedHashMap<>();
        for (Method method : outputMethods) {
            try {
                Object result = method.getParameterCount() == 0
                        ? method.invoke(recipe)
                        : method.invoke(recipe, new Object[]{null});
                List<String> methodOut = new ArrayList<>();
                collectOutputsDeep(result, methodOut, 0);
                mergeMethodOutputs(mergedById, methodOut);
            } catch (Throwable ignored) {
                // 该重载不可用
            }
        }
        // 仅在专用输出方法未拿到产出时再回退到原版 getResultItem(null)
        if (mergedById.isEmpty() && fallbackResultItem != null) {
            try {
                Object result = fallbackResultItem.invoke(recipe, new Object[]{null});
                List<String> methodOut = new ArrayList<>();
                collectOutputsDeep(result, methodOut, 0);
                mergeMethodOutputs(mergedById, methodOut);
            } catch (Throwable ignored) {
                // 某些配方不接受 null registryAccess
            }
        }
        // 补齐工业先锋等直接公开 outputFluid 字段（无 getter）的流体产出
        if (recipe.getClass().getName().startsWith("com.buuz135.industrial.recipe.")) {
            Object outFluid = readField(recipe, "outputFluid");
            if (outFluid != null) {
                List<String> methodOut = new ArrayList<>();
                collectOutputsDeep(outFluid, methodOut, 0);
                mergeMethodOutputs(mergedById, methodOut);
            }
        }

        for (var entry : mergedById.entrySet()) {
            out.add(entry.getKey() + "x" + entry.getValue());
        }
        if (out.isEmpty()) {
            out.add("UNKNOWN");
        }
        return out;
    }

    /**
     * 单方法内部同 ID 累加（保留单个多槽列表的真实总产），跨不同别名输出方法对同 ID 取最大（避免重复叠加）。
     */
    private static void mergeMethodOutputs(java.util.Map<String, Long> merged, List<String> methodOut) {
        if (methodOut.isEmpty()) {
            return;
        }
        java.util.LinkedHashMap<String, Long> local = new java.util.LinkedHashMap<>();
        for (String token : methodOut) {
            int sep = lastOutputCountSep(token);
            String id = sep > 0 ? token.substring(0, sep) : token;
            long amt = sep > 0 ? parseLongOr(token.substring(sep + 1), 1L) : 1L;
            if (id.isEmpty() || "UNKNOWN".equalsIgnoreCase(id)) {
                continue;
            }
            local.merge(id, amt, RecipeScanner::saturatingAdd);
        }
        for (var e : local.entrySet()) {
            merged.merge(e.getKey(), e.getValue(), Math::max);
        }
    }

    private static int lastOutputCountSep(String token) {
        int idx = token.lastIndexOf('x');
        if (idx <= 0 || idx + 1 >= token.length()) {
            return -1;
        }
        for (int i = idx + 1; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        return idx;
    }

    private static long saturatingAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0L) {
            return Long.MAX_VALUE;
        }
        return r;
    }

    private static boolean isOutputMethod(Method method) {
        if (method.getParameterCount() > 1) {
            return false;
        }
        Class<?> ret = method.getReturnType();
        if (ret == void.class || ret.isPrimitive() || Number.class.isAssignableFrom(ret)
                || ret == Boolean.class || ret == String.class || ret.isEnum()) {
            return false;
        }
        String name = method.getName();
        String low = name.toLowerCase(Locale.ROOT);
        if (method.getParameterCount() == 1) {
            return low.equals("getresultstacks");
        }
        if (low.startsWith("has") || low.startsWith("is") || low.startsWith("can")
                || low.startsWith("enforce") || low.startsWith("roll") || low.startsWith("generate")
                || low.startsWith("getscaled") || low.startsWith("getfinalized")
                || low.endsWith("amount") || low.endsWith("chance") || low.endsWith("count")
                || low.endsWith("mode") || low.endsWith("modea") || low.endsWith("modeb")
                || low.endsWith("display") || low.equals("outputspec") || low.equals("getresult")) {
            // 特例：ZeroCore FluidStackRecipeResult 用 getResult() 返回产出
            if (low.equals("getresult")
                    && ret.getName().contains("RecipeResult")) {
                return true;
            }
            return false;
        }
        return low.contains("output") || low.contains("result");
    }

    private static final String[] OUTPUT_ACCESSORS = {
            "getStack", "stack", "getItemStack", "resolve", "toStack", "getItem", "item",
            "getFluid", "fluid", "getChancedStack", "getResult", "result", "getValue", "value",
            "getOutput", "output", "left", "right", "getFirst", "getSecond"
    };

    /** 递归拆解各类模组产出包装（支持 Optional / Either / GenericStack / TagOutput / ChanceOutput / ThermoPlant）。 */
    private static void collectOutputsDeep(Object value, List<String> out, int depth) {
        if (value == null || depth > 4) {
            return;
        }
        if (value instanceof Optional<?> opt) {
            opt.ifPresent(v -> collectOutputsDeep(v, out, depth + 1));
            return;
        }
        if (value instanceof com.mojang.datafixers.util.Either<?, ?> either) {
            either.left().ifPresent(v -> collectOutputsDeep(v, out, depth + 1));
            either.right().ifPresent(v -> collectOutputsDeep(v, out, depth + 1));
            return;
        }
        if (value instanceof ItemStack stack) {
            if (!stack.isEmpty()) {
                out.add(idOf(stack) + "x" + Math.max(1, stack.getCount()));
            }
            return;
        }
        if (value instanceof FluidStack fluidStack) {
            if (!fluidStack.isEmpty()) {
                out.add(BuiltInRegistries.FLUID.getKey(fluidStack.getFluid()) + "x" + Math.max(1, fluidStack.getAmount()));
            }
            return;
        }
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                collectOutputsDeep(item, out, depth + 1);
            }
            return;
        }
        if (value instanceof Object[] array) {
            for (Object item : array) {
                collectOutputsDeep(item, out, depth + 1);
            }
            return;
        }
        String clsName = value.getClass().getName();
        if (clsName.equals("appeng.api.stacks.GenericStack")) {
            String gs = readGenericStack(value, "x");
            if (gs != null) {
                out.add(gs);
            }
            return;
        }
        if (clsName.endsWith("ThermoPlantRecipe$Outputs")) {
            try {
                collectOutputsDeep(value.getClass().getMethod("outputItem").invoke(value), out, depth + 1);
            } catch (Throwable ignored) {
                // 忽略
            }
            try {
                collectOutputsDeep(value.getClass().getMethod("outputFluid").invoke(value), out, depth + 1);
            } catch (Throwable ignored) {
                // 忽略
            }
            return;
        }
        if (clsName.equals("blusunrize.immersiveengineering.api.crafting.TagOutput")
                || clsName.equals("blusunrize.immersiveengineering.api.crafting.TagOutputList")) {
            try {
                Object resolved = value.getClass().getMethod("get").invoke(value);
                collectOutputsDeep(resolved, out, depth + 1);
            } catch (Throwable ignored) {
                // 忽略
            }
            return;
        }
        // 先处理 Mekanism 化学品等叶子栈
        String mekId = MekanismCompat.chemicalId(value);
        if (mekId != null && !mekId.equals("minecraft:empty")) {
            out.add(mekId + "x" + Math.max(1L, MekanismCompat.chemicalAmount(value)));
            return;
        }
        // 优先通过 getter 解包各类输出包装（如 EnderIO OutputStack.getItem()、Create ProcessingOutput.getStack()、
        // ImmersiveEngineering StackWithChance.stack()），避免把含 "Stack" 字样的包装类提前正则误读成 x1！
        for (String accessor : OUTPUT_ACCESSORS) {
            try {
                Method m = value.getClass().getMethod(accessor);
                if (m.getParameterCount() != 0) {
                    continue;
                }
                Object inner = m.invoke(value);
                if (inner != null && inner != value) {
                    int before = out.size();
                    collectOutputsDeep(inner, out, depth + 1);
                    if (out.size() > before) {
                        return;
                    }
                }
            } catch (Throwable ignored) {
                // try next accessor
            }
        }
        // 兜底：若无法通过任何 getter 解包，再尝试 nonItemId
        String id = nonItemId(value);
        if (id != null && !id.equals("minecraft:empty") && !id.equals("minecraft:air")) {
            out.add(id + "x" + nonItemAmount(value));
        }
    }

    // ------------------------------------------------------------------
    // 通用工具
    // ------------------------------------------------------------------

    private static String idOf(ItemStack stack) {
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return key == null ? "unknown" : key.toString();
    }

    private static String nonItemId(Object value) {
        String mekId = MekanismCompat.chemicalId(value);
        if (mekId != null) {
            return mekId;
        }
        String cls = value.getClass().getSimpleName();
        try {
            if (cls.contains("FluidStack")) {
                Object fluid = value.getClass().getMethod("getFluid").invoke(value);
                if (fluid instanceof Fluid f) {
                    var key = BuiltInRegistries.FLUID.getKey(f);
                    return key == null ? null : key.toString();
                }
            }
            if (cls.contains("ChemicalStack")) {
                try {
                    Object holder = value.getClass().getMethod("getChemicalHolder").invoke(value);
                    Object optKey = holder.getClass().getMethod("unwrapKey").invoke(holder);
                    if (optKey instanceof Optional<?> opt && opt.isPresent()) {
                        Object key = opt.get();
                        Object loc = key.getClass().getMethod("location").invoke(key);
                        if (loc != null) {
                            return String.valueOf(loc);
                        }
                    }
                } catch (Throwable ignoredHolder) {
                    // fall through
                }
                Object chemical = value.getClass().getMethod("getChemical").invoke(value);
                if (chemical != null) {
                    for (String name : new String[]{"getRegistryName", "getId", "getName"}) {
                        try {
                            Object id = chemical.getClass().getMethod(name).invoke(chemical);
                            if (id != null) {
                                String text = String.valueOf(id);
                                var matcher2 = java.util.regex.Pattern
                                        .compile("([a-z0-9_.-]+:[a-z0-9_/.-]+)")
                                        .matcher(text);
                                if (matcher2.find()) {
                                    return matcher2.group(1);
                                }
                                int slash = text.lastIndexOf('/');
                                return slash >= 0 ? text.substring(slash + 1) : text;
                            }
                        } catch (Throwable ignored) {
                            // 换下一个方法名
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // 结构不认识
        }
        // 只对像栈/注册名对象做正则兜底，避免把普通 Recipe 包装对象的 toString 误抓成 id
        if (cls.contains("Stack") || cls.contains("Fluid") || cls.contains("Chemical") || cls.contains("Gas")) {
            var matcher = java.util.regex.Pattern
                    .compile("([a-z0-9_.-]+:[a-z0-9_/.-]+)")
                    .matcher(String.valueOf(value));
            return matcher.find() ? matcher.group(1) : null;
        }
        return null;
    }

    private static long nonItemAmount(Object value) {
        long mekAmount = MekanismCompat.chemicalAmount(value);
        if (mekAmount > 0) {
            return mekAmount;
        }
        return readPositiveCount(value, 1L);
    }

    private static long parseLongOr(String s, long fallback) {
        try {
            long v = Long.parseLong(s.trim());
            return v > 0L ? v : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long saturatingMul(long a, long b) {
        if (a <= 0L || b <= 0L) {
            return 1L;
        }
        if (a > Long.MAX_VALUE / b) {
            return Long.MAX_VALUE;
        }
        return a * b;
    }
}
