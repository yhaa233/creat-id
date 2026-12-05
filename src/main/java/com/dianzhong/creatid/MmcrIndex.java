package com.dianzhong.creatid;

import java.util.*;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.crafting.FluidIngredient;

/** MMCR keeps script recipes in its effective registry, outside vanilla's RecipeManager. */
public final class MmcrIndex {
    private record Slot(List<String> keys, long quantity, boolean retained) {}
    private record Machine(String id, List<Slot> inputs, Map<String, Long> yields, boolean usable) {}
    private static volatile Map<String, List<Machine>> producers = Map.of();
    private static volatile Set<String> ids = Set.of();
    private static volatile long generation;
    private MmcrIndex() {}

    public static long generation() { return generation; }
    public static boolean containsRecipe(String id) { return ids.contains(id); }
    public static boolean hasOutput(String key) { return producers.containsKey(key); }

    public static Map<String, Long> match(Map<String, Long> inputs, Map<String, Long> outputs) {
        if (outputs.isEmpty()) return null;
        for (Machine recipe : producers.getOrDefault(outputs.keySet().iterator().next(), List.of())) {
            if (!recipe.usable || !outputs.entrySet().stream().allMatch(e ->
                    e.getValue() > 0 && e.getValue() <= recipe.yields.getOrDefault(e.getKey(), 0L))) continue;
            Map<String,Long> retained = new LinkedHashMap<>();
            if (allocate(recipe.inputs, 0, new HashMap<>(inputs), retained)) return retained;
        }
        return null;
    }

    // Spend each encoded unit at most once, including when two tags overlap.
    private static boolean allocate(List<Slot> slots, int i, Map<String, Long> left, Map<String, Long> retained) {
        if (i == slots.size()) return true;
        Slot slot = slots.get(i);
        for (String key : slot.keys) {
            long have = left.getOrDefault(key, 0L);
            if (have < slot.quantity) continue;
            left.put(key, have - slot.quantity);
            if (allocate(slots, i + 1, left, retained)) {
                if (slot.retained) retained.merge(key, slot.quantity, Math::addExact);
                return true;
            }
            left.put(key, have);
        }
        return false;
    }

    static List<RecipeScanner.Snapshot> rebuild(MinecraftServer server) {
        Map<String, List<Machine>> next = new HashMap<>();
        Set<String> registered = new HashSet<>();
        List<RecipeScanner.Snapshot> snapshots = new ArrayList<>();
        if (net.neoforged.fml.ModList.get().isLoaded("mmcr")) {
            try {
                Class<?> registry = Class.forName("cn.howxu.mmcr.api.recipe.RecipeRegistry");
                for (Object recipe : (List<?>) registry.getMethod("recipes").invoke(null)) {
                    String id = call(recipe, "id").toString();
                    registered.add(id);
                    try {
                        Machine machine = read(server, recipe, id);
                        for (String key : machine.yields.keySet()) next.computeIfAbsent(key, k -> new ArrayList<>()).add(machine);
                        snapshots.add(snapshot(machine));
                    } catch (ReflectiveOperationException | RuntimeException ex) {
                        CreatId.LOGGER.warn("Cannot index MMCR recipe {}", id, ex);
                    }
                }
            } catch (ReflectiveOperationException | LinkageError ex) {
                CreatId.LOGGER.warn("Cannot read the installed MMCR recipe registry", ex);
            }
        }
        producers = Map.copyOf(next);
        ids = Set.copyOf(registered);
        generation++;
        return snapshots;
    }

    private static Machine read(MinecraftServer server, Object recipe, String id) throws ReflectiveOperationException {
        List<Slot> slots = new ArrayList<>();
        Map<String, Long> outputs = new LinkedHashMap<>();
        boolean usable = true;
        for (Object req : (List<?>) call(recipe, "runtimeRequirements")) {
            if (!call(req, "io").toString().equals("INPUT")) continue;
            String type = req.getClass().getSimpleName();
            if (type.equals("EnergyRequirement")) continue;
            List<String> keys = new ArrayList<>();
            long amount;
            switch (type) {
                case "ItemRequirement" -> {
                    if (!Boolean.TRUE.equals(call(call(req, "components"), "isEmpty"))) usable = false;
                    for (ItemStack s : ((Ingredient) call(req, "ingredient")).getItems()) keys.add(item(s));
                    amount = number(req, "count");
                }
                case "FluidRequirement" -> {
                    for (FluidStack s : ((FluidIngredient) call(req, "ingredient")).getStacks()) keys.add(fluid(s));
                    amount = number(req, "amount");
                }
                case "LoadedChemicalRequirement" -> {
                    Object ingredient = call(req, "ingredient");
                    var resource = (ResourceLocation) call(ingredient, "id");
                    if (call(ingredient, "kind").toString().equals("TAG")) {
                        ResourceKey<Registry<Object>> chem = ResourceKey.createRegistryKey(ResourceLocation.parse("mekanism:chemical"));
                        server.registryAccess().registry(chem).flatMap(reg -> reg.getTag(TagKey.create(chem, resource)))
                                .ifPresent(tag -> tag.forEach(h -> keys.add("chemical/" + h.unwrapKey().orElseThrow().location())));
                    } else keys.add("chemical/" + resource);
                    amount = number(req, "amount");
                }
                default -> { usable = false; continue; }
            }
            float chance = ((Number) call(req, "consumeChance")).floatValue();
            if (keys.isEmpty() || amount <= 0 || (chance != 0 && chance != 1)) usable = false;
            slots.add(new Slot(keys.stream().distinct().toList(), amount, chance == 0));
        }
        for (Object out : (List<?>) call(recipe, "runtimeMachineOutputs")) {
            String key;
            long count;
            switch (out.getClass().getSimpleName()) {
                case "ItemOutput" -> {
                    ItemStack stack = (ItemStack) call(out, "resolvedStack");
                    key = item(stack); count = stack.getCount();
                    if (!stack.getComponentsPatch().isEmpty()) usable = false;
                }
                case "FluidOutput" -> {
                    FluidStack stack = (FluidStack) call(out, "stack");
                    key = fluid(stack); count = stack.getAmount();
                    if (!stack.getComponentsPatch().isEmpty()) usable = false;
                }
                case "LoadedChemicalOutput" -> { key = "chemical/" + call(out, "id"); count = number(out, "amount"); }
                default -> { usable = false; continue; }
            }
            if (((Number) call(out, "chance")).doubleValue() != 1 || count <= 0) usable = false;
            outputs.merge(key, count, Math::addExact);
        }
        slots.sort(Comparator.comparingInt(slot -> slot.keys.size()));
        return new Machine(id, slots, outputs, usable && !slots.isEmpty());
    }

    private static RecipeScanner.Snapshot snapshot(Machine m) {
        Set<String> inputs = new LinkedHashSet<>();
        List<String> slots = new ArrayList<>();
        for (Slot slot : m.inputs) {
            var options = slot.keys.stream().map(MmcrIndex::idPart).toList();
            inputs.addAll(options);
            slots.add(String.join("|", options) + "#" + slot.quantity);
        }
        var outputs = m.yields.entrySet().stream().map(e -> idPart(e.getKey()) + "x" + e.getValue()).toList();
        return new RecipeScanner.Snapshot(m.id, "mmcr:machine", List.copyOf(inputs), outputs, slots);
    }

    private static String idPart(String key) { return key.substring(key.indexOf('/') + 1); }
    private static String item(ItemStack s) { return "item/" + BuiltInRegistries.ITEM.getKey(s.getItem()); }
    private static String fluid(FluidStack s) { return "fluid/" + BuiltInRegistries.FLUID.getKey(s.getFluid()); }
    private static Object call(Object target, String method) throws ReflectiveOperationException {
        return target.getClass().getMethod(method).invoke(target);
    }
    private static long number(Object target, String method) throws ReflectiveOperationException {
        return ((Number) call(target, method)).longValue();
    }
}
