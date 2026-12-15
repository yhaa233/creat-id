package com.dianzhong.creatid;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.crafting.FluidIngredient;

/**
 * 整合包多方块机器合成 / 发电配方索引（无编译期硬依赖，全部通过反射读取实时配置与注册表）。
 * <p>
 * 覆盖：
 * <ul>
 *   <li>Mekanism 裂变反应堆（水冷与全部化学冷却剂）、聚变反应堆（产出 AppliedFlux FE 电量与可选蒸汽）、
 *       工业涡轮、热力锅炉、超临界移相器（SPS）</li>
 *   <li>Extreme Reactors / Bigger Reactors 极限反应堆（燃料 → 废料 + FE 电量 / 蒸汽）</li>
 *   <li>Multiblocked2（MBD2）全部多方块机器配方（物品 / 流体 / 化学品 / FE 能量）</li>
 * </ul>
 */
public final class MultiblockRecipeIndex {
    public static final String FE_KEY = "appflux:fe";

    private static volatile Set<String> indexedIds = Set.of();

    private MultiblockRecipeIndex() {}

    public static boolean containsRecipe(String id) {
        return indexedIds.contains(id);
    }

    static List<RecipeScanner.Snapshot> rebuild(MinecraftServer server) {
        List<RecipeScanner.Snapshot> out = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();

        collectMekanismMultiblocks(out);
        collectExtremeReactors(out);
        collectMbd2(server, out);
        collectMmReborn(server, out);

        for (RecipeScanner.Snapshot snap : out) {
            ids.add(snap.id());
        }
        indexedIds = Set.copyOf(ids);
        if (!out.isEmpty()) {
            CreatId.LOGGER.info("multiblock recipe index ready: {} entries", out.size());
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Mekanism 多方块：裂变反应堆 / 聚变反应堆 / 热力锅炉 / 工业涡轮 / SPS
    // ------------------------------------------------------------------

    private static void collectMekanismMultiblocks(List<RecipeScanner.Snapshot> out) {
        if (!ModList.get().isLoaded("mekanism")) {
            return;
        }
        double joulesPerFe = readMekDouble("mekanism.common.config.MekanismConfig", "general", "forgeConversionRate", 2.5);
        if (joulesPerFe <= 0.0) {
            joulesPerFe = 2.5;
        }
        double steamEff = readHeatUtil("getSteamEnergyEfficiency", 0.2);
        double waterEnthalpy = readHeatUtil("getWaterThermalEnthalpy", 1000.0);

        // 1. SPS（超临界移相器）
        long spsRatio = readMekLong("mekanism.common.config.MekanismConfig", "general", "spsInputPerAntimatter", 1000L);
        if (spsRatio > 0) {
            add(out, "mekanism:multiblock/sps_antimatter", "mekanism:sps",
                    List.of("mekanism:polonium#" + spsRatio),
                    List.of("mekanism:antimatterx1"));
        }

        // 2. 热力锅炉：将全部注册的热冷却剂（如过热钠）通过水冷却并产出蒸汽
        collectMekanismCoolantRecipes(out, steamEff, waterEnthalpy);

        if (!ModList.get().isLoaded("mekanismgenerators")) {
            return;
        }

        // 3. 裂变反应堆（水冷 + 全部冷却剂数据映射）
        long fissionEnergy = readMekLong("mekanism.generators.common.config.MekanismGeneratorsConfig",
                "generators", "energyPerFissionFuel", 1_000_000L);
        long steamPerFissionFuel = Math.max(1L, Math.round(fissionEnergy * steamEff / Math.max(1.0, waterEnthalpy)));
        add(out, "mekanismgenerators:multiblock/fission_water", "mekanismgenerators:fission",
                List.of("mekanism:fissile_fuel#1", "minecraft:water#" + steamPerFissionFuel),
                List.of("mekanism:nuclear_wastex1", "mekanism:steamx" + steamPerFissionFuel));
        collectMekanismFissionCoolants(out, fissionEnergy);

        // 4. 聚变反应堆（直接产出 FE 电量，同时支持水冷蒸汽 + FE）
        long fusionEnergy = readMekLong("mekanism.generators.common.config.MekanismGeneratorsConfig",
                "generators", "energyPerFusionFuel", 10_000_000L);
        double thermocoupleEff = readMekDouble("mekanism.generators.common.config.MekanismGeneratorsConfig",
                "generators", "fusionThermocoupleEfficiency", 0.05);
        long passiveFePerMb = Math.max(1L, Math.round((fusionEnergy * thermocoupleEff) / joulesPerFe));
        long maxFePerMb = Math.max(passiveFePerMb, Math.round(fusionEnergy / joulesPerFe));
        // 聚变燃料（D-T 燃料）→ FE 电量
        add(out, "mekanismgenerators:multiblock/fusion_dt_fe", "mekanismgenerators:fusion",
                List.of("mekanismgenerators:fusion_fuel#1"),
                List.of(FE_KEY + "x" + maxFePerMb));
        // 氘 + 氚 → FE 电量（1 mB 氘 + 1 mB 氚 = 2 mB D-T 燃料）
        add(out, "mekanismgenerators:multiblock/fusion_deuterium_tritium_fe", "mekanismgenerators:fusion",
                List.of("mekanismgenerators:deuterium#1", "mekanismgenerators:tritium#1"),
                List.of(FE_KEY + "x" + safeMul(maxFePerMb, 2L)));

        // 水冷聚变（产出蒸汽 + FE）
        double waterRatio = readMekDouble("mekanism.generators.common.config.MekanismGeneratorsConfig",
                "generators", "fusionWaterHeatingRatio", 0.3);
        long steamPerFusionMb = Math.max(1L, Math.round(fusionEnergy * waterRatio * steamEff / Math.max(1.0, waterEnthalpy)));
        add(out, "mekanismgenerators:multiblock/fusion_dt_water", "mekanismgenerators:fusion",
                List.of("mekanismgenerators:fusion_fuel#1", "minecraft:water#" + steamPerFusionMb),
                List.of("mekanism:steamx" + steamPerFusionMb, FE_KEY + "x" + passiveFePerMb));
        add(out, "mekanismgenerators:multiblock/fusion_deuterium_tritium_water", "mekanismgenerators:fusion",
                List.of("mekanismgenerators:deuterium#1", "mekanismgenerators:tritium#1",
                        "minecraft:water#" + safeMul(steamPerFusionMb, 2L)),
                List.of("mekanism:steamx" + safeMul(steamPerFusionMb, 2L),
                        FE_KEY + "x" + safeMul(passiveFePerMb, 2L)));

        // 5. 工业涡轮：蒸汽 → FE 电量 + 冷凝水
        long maxEnergyPerSteam = readMekLong("mekanism.common.config.MekanismConfig",
                "general", "maxEnergyPerSteam", 10L);
        long turbineFePerMb = Math.max(1L, Math.round(maxEnergyPerSteam / joulesPerFe));
        add(out, "mekanismgenerators:multiblock/turbine_steam", "mekanismgenerators:turbine",
                List.of("mekanism:steam#1"),
                List.of(FE_KEY + "x" + turbineFePerMb, "minecraft:waterx1"));
    }

    private static void collectMekanismFissionCoolants(List<RecipeScanner.Snapshot> out, long fissionEnergy) {
        try {
            Class<?> api = Class.forName("mekanism.api.MekanismAPI");
            Object chemReg = api.getField("CHEMICAL_REGISTRY").get(null);
            Class<?> dmTypes = Class.forName("mekanism.api.datamaps.IMekanismDataMapTypes");
            Object instance = dmTypes.getField("INSTANCE").get(null);
            Object dataMapType = dmTypes.getMethod("cooledChemicalCoolant").invoke(instance);
            @SuppressWarnings("unchecked")
            Map<ResourceKey<?>, Object> entries = (Map<ResourceKey<?>, Object>) chemReg.getClass()
                    .getMethod("getDataMap", Class.forName("net.neoforged.neoforge.registries.datamaps.DataMapType"))
                    .invoke(chemReg, dataMapType);
            if (entries == null) {
                return;
            }
            for (var entry : entries.entrySet()) {
                String cooledId = entry.getKey().location().toString();
                Object cooled = entry.getValue();
                double enthalpy = ((Number) cooled.getClass().getMethod("thermalEnthalpy").invoke(cooled)).doubleValue();
                if (enthalpy <= 0.0) {
                    continue;
                }
                long coolantAmt = Math.max(1L, Math.round(fissionEnergy / enthalpy));
                Object otherHolder = cooled.getClass().getMethod("otherVariant").invoke(cooled);
                String heatedId = holderId(otherHolder);
                if (heatedId == null) {
                    continue;
                }
                String safeName = cooledId.replace(':', '_');
                add(out, "mekanismgenerators:multiblock/fission_" + safeName, "mekanismgenerators:fission",
                        List.of("mekanism:fissile_fuel#1", cooledId + "#" + coolantAmt),
                        List.of("mekanism:nuclear_wastex1", heatedId + "x" + coolantAmt));
            }
        } catch (Throwable t) {
            CreatId.LOGGER.debug("Skipping Mekanism chemical fission coolant scan: {}", t.getMessage());
        }
    }

    private static void collectMekanismCoolantRecipes(List<RecipeScanner.Snapshot> out,
                                                      double steamEff, double waterEnthalpy) {
        try {
            Class<?> api = Class.forName("mekanism.api.MekanismAPI");
            Object chemReg = api.getField("CHEMICAL_REGISTRY").get(null);
            Class<?> dmTypes = Class.forName("mekanism.api.datamaps.IMekanismDataMapTypes");
            Object instance = dmTypes.getField("INSTANCE").get(null);
            Object dataMapType = dmTypes.getMethod("heatedChemicalCoolant").invoke(instance);
            @SuppressWarnings("unchecked")
            Map<ResourceKey<?>, Object> entries = (Map<ResourceKey<?>, Object>) chemReg.getClass()
                    .getMethod("getDataMap", Class.forName("net.neoforged.neoforge.registries.datamaps.DataMapType"))
                    .invoke(chemReg, dataMapType);
            if (entries == null) {
                return;
            }
            for (var entry : entries.entrySet()) {
                String heatedId = entry.getKey().location().toString();
                Object heated = entry.getValue();
                double enthalpy = ((Number) heated.getClass().getMethod("thermalEnthalpy").invoke(heated)).doubleValue();
                if (enthalpy <= 0.0) {
                    continue;
                }
                Object otherHolder = heated.getClass().getMethod("otherVariant").invoke(heated);
                String cooledId = holderId(otherHolder);
                if (cooledId == null) {
                    continue;
                }
                // 取每 1000 mB 热冷却剂对应的产蒸汽量，保证整数比例清晰
                long heatedAmt = 1000L;
                long steamAmt = Math.max(1L, Math.round((heatedAmt * enthalpy * steamEff) / Math.max(1.0, waterEnthalpy)));
                String safeName = heatedId.replace(':', '_');
                add(out, "mekanism:multiblock/boiler_" + safeName, "mekanism:boiler",
                        List.of(heatedId + "#" + heatedAmt, "minecraft:water#" + steamAmt),
                        List.of(cooledId + "x" + heatedAmt, "mekanism:steamx" + steamAmt));
            }
        } catch (Throwable t) {
            CreatId.LOGGER.debug("Skipping Mekanism boiler coolant scan: {}", t.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Extreme Reactors / Bigger Reactors（极限反应堆）
    // ------------------------------------------------------------------

    private static void collectExtremeReactors(List<RecipeScanner.Snapshot> out) {
        boolean hasExtreme = ModList.get().isLoaded("bigreactors") || ModList.get().isLoaded("extremereactors");
        boolean hasBigger = ModList.get().isLoaded("biggerreactors");
        if (!hasExtreme && !hasBigger) {
            return;
        }
        String ns = hasExtreme ? "bigreactors" : "biggerreactors";

        // 常见极限反应堆固体燃料 → 对应废料 + FE 电量（仅在对应物品真实注册时录入）
        String[][] fuelToWaste = {
                {ns + ":yellorium_ingot", ns + ":cyanite_ingot", "50000000"},
                {ns + ":blutonium_ingot", ns + ":cyanite_ingot", "80000000"},
                {ns + ":magentite_ingot", ns + ":cyanite_ingot", "120000000"},
                {ns + ":verderium_ingot", ns + ":rossinite_ingot", "200000000"},
                {"alltheores:uranium_ingot", ns + ":cyanite_ingot", "50000000"},
                {"mekanism:ingot_uranium", ns + ":cyanite_ingot", "50000000"}
        };
        for (String[] pair : fuelToWaste) {
            if (itemExists(pair[0]) && itemExists(pair[1])) {
                String safe = pair[0].replace(':', '_');
                add(out, ns + ":multiblock/reactor_" + safe, ns + ":reactor",
                        List.of(pair[0] + "#1"),
                        List.of(pair[1] + "x1", FE_KEY + "x" + pair[2]));
                if (fluidExists(ns + ":steam")) {
                    add(out, ns + ":multiblock/reactor_active_" + safe, ns + ":reactor",
                            List.of(pair[0] + "#1", "minecraft:water#20000"),
                            List.of(pair[1] + "x1", ns + ":steamx20000"));
                }
            }
        }
        // 极限反应堆蒸汽涡轮
        if (fluidExists(ns + ":steam")) {
            add(out, ns + ":multiblock/turbine_steam", ns + ":turbine",
                    List.of(ns + ":steam#1"),
                    List.of(FE_KEY + "x200", "minecraft:waterx1"));
        }
        // 极限反应堆液态燃料/反应物（通过 ReactantMappingsRegistry 反射补充）
        collectExtremeReactorsRegistry(out, ns);
    }

    private static void collectExtremeReactorsRegistry(List<RecipeScanner.Snapshot> out, String ns) {
        try {
            Class<?> reactions = Class.forName("it.zerono.mods.extremereactors.api.reactor.Reactions");
            Method values = reactions.getMethod("getReactions");
            Object result = values.invoke(null);
            if (!(result instanceof Iterable<?> list)) {
                return;
            }
            int idx = 0;
            for (Object reaction : list) {
                Object source = invokeNoArg(reaction, "getSource");
                Object product = invokeNoArg(reaction, "getProduct");
                String srcName = source == null ? null : String.valueOf(invokeNoArg(source, "getName"));
                String dstName = product == null ? null : String.valueOf(invokeNoArg(product, "getName"));
                if (srcName == null || dstName == null) {
                    continue;
                }
                String srcItem = ns + ":" + srcName + "_ingot";
                String dstItem = ns + ":" + dstName + "_ingot";
                if (itemExists(srcItem) && itemExists(dstItem)) {
                    add(out, ns + ":multiblock/reaction_" + idx++, ns + ":reactor",
                            List.of(srcItem + "#1"),
                            List.of(dstItem + "x1", FE_KEY + "x100000000"));
                }
            }
        } catch (Throwable ignored) {
            // 不同版本包名不同时由上方注册表探测兜底
        }
    }

    // ------------------------------------------------------------------
    // Multiblocked2 (MBD2) 多方块机器配方
    // ------------------------------------------------------------------

    private static void collectMbd2(MinecraftServer server, List<RecipeScanner.Snapshot> out) {
        if (server == null || !ModList.get().isLoaded("mbd2")) {
            return;
        }
        for (RecipeHolder<?> holder : server.getRecipeManager().getRecipes()) {
            Object recipe = holder.value();
            if (!recipe.getClass().getName().equals("com.lowdragmc.mbd2.api.recipe.MBDRecipe")) {
                continue;
            }
            try {
                Field inputsField = recipe.getClass().getField("inputs");
                Field outputsField = recipe.getClass().getField("outputs");
                @SuppressWarnings("unchecked")
                Map<Object, List<Object>> inMap = (Map<Object, List<Object>>) inputsField.get(recipe);
                @SuppressWarnings("unchecked")
                Map<Object, List<Object>> outMap = (Map<Object, List<Object>>) outputsField.get(recipe);

                List<String> slots = new ArrayList<>();
                List<String> outputs = new ArrayList<>();
                extractMbd2Map(inMap, slots, false);
                extractMbd2Map(outMap, outputs, true);
                if (!slots.isEmpty() && !outputs.isEmpty()) {
                    add(out, holder.id().toString(), "mbd2:multiblock", slots, outputs);
                }
            } catch (Throwable t) {
                CreatId.LOGGER.debug("Skipping MBD2 recipe {}: {}", holder.id(), t.getMessage());
            }
        }
    }

    private static void extractMbd2Map(Map<Object, List<Object>> map, List<String> dest, boolean isOutput) {
        if (map == null || map.isEmpty()) {
            return;
        }
        String sep = isOutput ? "x" : "#";
        for (var entry : map.entrySet()) {
            String capName = String.valueOf(entry.getKey()).toLowerCase(java.util.Locale.ROOT);
            List<Object> contents = entry.getValue();
            if (contents == null) {
                continue;
            }
            for (Object contentObj : contents) {
                if (contentObj == null) {
                    continue;
                }
                Object payload = invokeNoArg(contentObj, "getContent");
                if (payload == null) {
                    continue;
                }
                if (capName.contains("forge_energy") || capName.contains("energy") || payload instanceof Number) {
                    if (isOutput && payload instanceof Number n && n.longValue() > 0) {
                        dest.add(FE_KEY + "x" + n.longValue());
                    }
                    continue;
                }
                if (payload instanceof ItemStack stack && !stack.isEmpty()) {
                    ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
                    if (key != null) {
                        dest.add(key + sep + Math.max(1, stack.getCount()));
                    }
                    continue;
                }
                if (payload instanceof Ingredient ing) {
                    ItemStack[] items = ing.getItems();
                    if (items.length > 0) {
                        if (isOutput) {
                            ResourceLocation key = BuiltInRegistries.ITEM.getKey(items[0].getItem());
                            if (key != null) {
                                dest.add(key + "x" + Math.max(1, items[0].getCount()));
                            }
                        } else {
                            LinkedHashSet<String> ids = new LinkedHashSet<>();
                            for (ItemStack s : items) {
                                ResourceLocation key = BuiltInRegistries.ITEM.getKey(s.getItem());
                                if (key != null) {
                                    ids.add(key.toString());
                                }
                            }
                            if (!ids.isEmpty()) {
                                dest.add(String.join("|", ids) + "#1");
                            }
                        }
                    }
                    continue;
                }
                if (payload instanceof FluidStack fs && !fs.isEmpty()) {
                    ResourceLocation key = BuiltInRegistries.FLUID.getKey(fs.getFluid());
                    if (key != null) {
                        dest.add(key + sep + Math.max(1, fs.getAmount()));
                    }
                    continue;
                }
                if (payload instanceof FluidIngredient fi) {
                    FluidStack[] stacks = fi.getStacks();
                    if (stacks.length > 0) {
                        LinkedHashSet<String> ids = new LinkedHashSet<>();
                        long amount = 1;
                        for (FluidStack s : stacks) {
                            if (!s.isEmpty()) {
                                ResourceLocation key = BuiltInRegistries.FLUID.getKey(s.getFluid());
                                if (key != null) {
                                    ids.add(key.toString());
                                    amount = Math.max(amount, s.getAmount());
                                }
                            }
                        }
                        if (!ids.isEmpty()) {
                            dest.add(String.join("|", ids) + sep + amount);
                        }
                    }
                    continue;
                }
                // SizedIngredient / SizedFluidIngredient / ChemicalStack 包装
                String chemId = MekanismCompat.chemicalId(payload);
                if (chemId != null) {
                    long amt = Math.max(1L, MekanismCompat.chemicalAmount(payload));
                    dest.add(chemId + sep + amt);
                    continue;
                }
                Object innerIng = invokeNoArg(payload, "ingredient");
                if (innerIng == null) {
                    innerIng = invokeNoArg(payload, "getIngredient");
                }
                if (innerIng != null && innerIng != payload) {
                    long count = readLongAccessor(payload, "count", "amount");
                    List<String> nested = new ArrayList<>();
                    extractMbd2Map(Map.of("nested", List.of(new DummyContent(innerIng))), nested, isOutput);
                    for (String item : nested) {
                        int at = item.lastIndexOf(sep);
                        String idPart = at > 0 ? item.substring(0, at) : item;
                        dest.add(idPart + sep + Math.max(1L, count));
                    }
                }
            }
        }
    }

    private record DummyContent(Object content) {
        @SuppressWarnings("unused")
        public Object getContent() {
            return this.content;
        }
    }

    // ------------------------------------------------------------------
    // Modular Machinery Reborn (mmreborn) 多方块机器配方
    // ------------------------------------------------------------------

    private static void collectMmReborn(MinecraftServer server, List<RecipeScanner.Snapshot> out) {
        if (server == null || !ModList.get().isLoaded("modular_machinery_reborn")) {
            return;
        }
        for (RecipeHolder<?> holder : server.getRecipeManager().getRecipes()) {
            Object recipe = holder.value();
            if (!recipe.getClass().getName().equals("es.degrassi.mmreborn.common.crafting.MachineRecipe")) {
                continue;
            }
            try {
                Object rawReqs = invokeNoArg(recipe, "getRequirements");
                if (!(rawReqs instanceof Iterable<?> reqList)) {
                    continue;
                }
                Object rawTicks = invokeNoArg(recipe, "getRecipeTotalTickTime");
                long ticks = rawTicks instanceof Number n && n.longValue() > 0L ? n.longValue() : 1L;
                Object machineId = invokeNoArg(recipe, "getOwningMachineIdentifier");
                String type = machineId != null ? "mmreborn:" + machineId.toString().replace(':', '_') : "mmreborn:machine";

                List<String> slots = new ArrayList<>();
                List<String> outputs = new ArrayList<>();
                for (Object wrapper : reqList) {
                    if (wrapper == null) {
                        continue;
                    }
                    Object req = invokeNoArg(wrapper, "requirement");
                    if (req == null) {
                        req = wrapper;
                    }
                    Object modeObj = invokeNoArg(req, "getMode");
                    if (modeObj == null) {
                        continue;
                    }
                    String mode = modeObj.toString().toUpperCase(java.util.Locale.ROOT);
                    boolean isInput = mode.equals("INPUT");
                    boolean isOutput = mode.equals("OUTPUT");
                    if (!isInput && !isOutput) {
                        continue;
                    }
                    String reqCls = req.getClass().getSimpleName();
                    boolean perTick = reqCls.endsWith("PerTick");
                    String sep = isOutput ? "x" : "#";
                    List<String> dest = isOutput ? outputs : slots;

                    Object ing = invokeNoArg(req, "getIngredient");
                    if (ing != null) {
                        Object inner = invokeNoArg(ing, "ingredient");
                        long amt = readLongAccessor(ing, "count", "amount");
                        if (perTick) {
                            amt = safeMul(amt, ticks);
                        }
                        if (inner instanceof Ingredient itemIng) {
                            ItemStack[] items = itemIng.getItems();
                            if (items.length > 0) {
                                if (isOutput) {
                                    ResourceLocation key = BuiltInRegistries.ITEM.getKey(items[0].getItem());
                                    if (key != null) {
                                        dest.add(key + "x" + Math.max(1L, amt));
                                    }
                                } else {
                                    LinkedHashSet<String> ids = new LinkedHashSet<>();
                                    for (ItemStack s : items) {
                                        if (!s.isEmpty()) {
                                            ResourceLocation key = BuiltInRegistries.ITEM.getKey(s.getItem());
                                            if (key != null) {
                                                ids.add(key.toString());
                                            }
                                        }
                                    }
                                    if (!ids.isEmpty()) {
                                        dest.add(String.join("|", ids) + "#" + Math.max(1L, amt));
                                    }
                                }
                            }
                        } else if (inner instanceof FluidIngredient fluidIng) {
                            FluidStack[] stacks = fluidIng.getStacks();
                            if (stacks.length > 0) {
                                LinkedHashSet<String> ids = new LinkedHashSet<>();
                                for (FluidStack fs : stacks) {
                                    if (!fs.isEmpty()) {
                                        ResourceLocation key = BuiltInRegistries.FLUID.getKey(fs.getFluid());
                                        if (key != null) {
                                            ids.add(key.toString());
                                        }
                                    }
                                }
                                if (!ids.isEmpty()) {
                                    if (isOutput) {
                                        dest.add(ids.iterator().next() + "x" + Math.max(1L, amt));
                                    } else {
                                        dest.add(String.join("|", ids) + sep + Math.max(1L, amt));
                                    }
                                }
                            }
                        }
                    } else if (isOutput && reqCls.toLowerCase(java.util.Locale.ROOT).contains("energy")) {
                        long fe = readLongAccessor(req, "requirement", "getAmount", "amount");
                        if (fe > 0L) {
                            if (perTick) {
                                fe = safeMul(fe, ticks);
                            }
                            outputs.add(FE_KEY + "x" + fe);
                        }
                    }
                }
                if (!slots.isEmpty() && !outputs.isEmpty()) {
                    add(out, holder.id().toString(), type, slots, outputs);
                }
            } catch (Throwable t) {
                CreatId.LOGGER.debug("Skipping MMReborn recipe {}: {}", holder.id(), t.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static void add(List<RecipeScanner.Snapshot> out, String id, String type,
                            List<String> slots, List<String> outputs) {
        LinkedHashSet<String> flatInputs = new LinkedHashSet<>();
        for (String slot : slots) {
            int hash = slot.lastIndexOf('#');
            String ids = hash > 0 ? slot.substring(0, hash) : slot;
            for (String opt : ids.split("\\|")) {
                flatInputs.add(opt.trim());
            }
        }
        out.add(new RecipeScanner.Snapshot(id, type, List.copyOf(flatInputs), List.copyOf(outputs), List.copyOf(slots)));
    }

    private static boolean itemExists(String id) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        return rl != null && BuiltInRegistries.ITEM.containsKey(rl);
    }

    private static boolean fluidExists(String id) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        return rl != null && BuiltInRegistries.FLUID.containsKey(rl);
    }

    private static long readMekLong(String className, String staticField, String configField, long fallback) {
        try {
            Object cfg = Class.forName(className).getField(staticField).get(null);
            Object val = cfg.getClass().getField(configField).get(cfg);
            Object raw = invokeNoArg(val, "getOrDefault");
            if (raw == null) {
                raw = invokeNoArg(val, "get");
            }
            if (raw instanceof Number n) {
                return n.longValue();
            }
        } catch (Throwable ignored) {
            // use fallback
        }
        return fallback;
    }

    private static double readMekDouble(String className, String staticField, String configField, double fallback) {
        try {
            Object cfg = Class.forName(className).getField(staticField).get(null);
            Object val = cfg.getClass().getField(configField).get(cfg);
            Object raw = invokeNoArg(val, "getOrDefault");
            if (raw == null) {
                raw = invokeNoArg(val, "get");
            }
            if (raw instanceof Number n) {
                return n.doubleValue();
            }
        } catch (Throwable ignored) {
            // use fallback
        }
        return fallback;
    }

    private static double readHeatUtil(String methodName, double fallback) {
        try {
            Object raw = Class.forName("mekanism.common.util.HeatUtils").getMethod(methodName).invoke(null);
            if (raw instanceof Number n) {
                return n.doubleValue();
            }
        } catch (Throwable ignored) {
            // use fallback
        }
        return fallback;
    }

    private static String holderId(Object holderObj) {
        if (holderObj instanceof Holder<?> holder) {
            Optional<? extends ResourceKey<?>> key = holder.unwrapKey();
            if (key.isPresent()) {
                return key.get().location().toString();
            }
        }
        return null;
    }

    private static long readLongAccessor(Object target, String... names) {
        for (String name : names) {
            Object raw = invokeNoArg(target, name);
            if (raw instanceof Number n) {
                return n.longValue();
            }
        }
        return 1L;
    }

    private static Object invokeNoArg(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            Method m = target.getClass().getMethod(name);
            if (m.getParameterCount() != 0) {
                return null;
            }
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long safeMul(long a, long b) {
        try {
            return Math.multiplyExact(a, b);
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }
}
