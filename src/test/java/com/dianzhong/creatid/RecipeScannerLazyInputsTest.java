package com.dianzhong.creatid;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.NonNullList;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeInput;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class RecipeScannerLazyInputsTest {

    @BeforeAll
    static void bootMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** 模拟 Re-Avaritia ShapelessTableCraftingRecipe（公开 inputs 字段 + Lombok getInputs() + getIngredients()）。 */
    public static class FakeShapelessTableRecipe implements Recipe<RecipeInput> {
        public final NonNullList<Ingredient> inputs;
        public final ItemStack result;

        FakeShapelessTableRecipe(NonNullList<Ingredient> inputs, ItemStack result) {
            this.inputs = inputs;
            this.result = result;
        }

        public NonNullList<Ingredient> getInputs() {
            return this.inputs;
        }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            return this.inputs;
        }

        @Override
        public boolean matches(RecipeInput inv, Level level) {
            return false;
        }

        @Override
        public ItemStack assemble(RecipeInput inv, HolderLookup.Provider registries) {
            return result.copy();
        }

        @Override
        public boolean canCraftInDimensions(int width, int height) {
            return true;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider registries) {
            return result;
        }

        @Override
        public RecipeSerializer<?> getSerializer() {
            return null;
        }

        @Override
        public RecipeType<?> getType() {
            return null;
        }
    }

    /**
     * 模拟 Re-Avaritia InfinityCatalystCraftRecipe：
     * 构造时传空列表给父类 inputs，真实原料存在 originalInputs，首次调用 getIngredients() 才惰性填充父类 inputs。
     */
    public static final class FakeInfinityCatalystRecipe extends FakeShapelessTableRecipe {
        private final NonNullList<Ingredient> originalInputs;
        private boolean loaded;

        FakeInfinityCatalystRecipe(NonNullList<Ingredient> originalInputs, ItemStack result) {
            super(NonNullList.create(), result);
            this.originalInputs = originalInputs;
        }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            if (!loaded) {
                super.getIngredients().clear();
                super.getIngredients().addAll(originalInputs);
                loaded = true;
            }
            return super.getIngredients();
        }
    }

    /** 模拟同时暴露 getInputs() 与 inputs() 且各自返回新拷贝列表的配方。 */
    public static final class DefensiveCopyAliasRecipe implements Recipe<RecipeInput> {
        private final List<Ingredient> backing;
        private final ItemStack result;

        DefensiveCopyAliasRecipe(List<Ingredient> backing, ItemStack result) {
            this.backing = backing;
            this.result = result;
        }

        public List<Ingredient> getInputs() {
            return new ArrayList<>(backing);
        }

        public List<Ingredient> inputs() {
            return new ArrayList<>(backing);
        }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            return NonNullList.of(Ingredient.EMPTY, backing.toArray(Ingredient[]::new));
        }

        @Override
        public boolean matches(RecipeInput inv, Level level) {
            return false;
        }

        @Override
        public ItemStack assemble(RecipeInput inv, HolderLookup.Provider registries) {
            return result.copy();
        }

        @Override
        public boolean canCraftInDimensions(int width, int height) {
            return true;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider registries) {
            return result;
        }

        @Override
        public RecipeSerializer<?> getSerializer() {
            return null;
        }

        @Override
        public RecipeType<?> getType() {
            return null;
        }
    }

    @Test
    void doesNotDoubleLazyInfinityCatalystInputsOnColdOrWarmScan() {
        NonNullList<Ingredient> orig = NonNullList.of(
                Ingredient.EMPTY,
                Ingredient.of(Items.DIAMOND),
                Ingredient.of(Items.NETHERITE_INGOT),
                Ingredient.of(Items.NETHER_STAR),
                Ingredient.of(Items.DRAGON_EGG));
        FakeInfinityCatalystRecipe recipe = new FakeInfinityCatalystRecipe(orig, new ItemStack(Items.BEACON, 1));
        RecipeHolder<?> holder = new RecipeHolder<>(
                ResourceLocation.fromNamespaceAndPath("avaritia", "infinity_catalyst_eternal"), recipe);

        List<String> expected = List.of(
                "minecraft:diamond#1",
                "minecraft:netherite_ingot#1",
                "minecraft:nether_star#1",
                "minecraft:dragon_egg#1");

        // 首次冷扫描：getInputs() 先返回空列表，不应毒化 seenReturnObjects，getIngredients() 惰性填充后应仅采集 1 份
        RecipeScanner.Snapshot cold = RecipeScanner.scan(holder);
        assertEquals(expected, cold.slots());
        assertEquals(List.of("minecraft:beaconx1"), cold.outputs());

        // 二次热扫描：父类 inputs 已填充，同样只能采集 1 份
        RecipeScanner.Snapshot warm = RecipeScanner.scan(holder);
        assertEquals(expected, warm.slots());
    }

    @Test
    void doesNotDoubleDefensiveCopyAliasInputMethods() {
        DefensiveCopyAliasRecipe recipe = new DefensiveCopyAliasRecipe(
                List.of(Ingredient.of(Items.GOLD_INGOT), Ingredient.of(Items.EMERALD)),
                new ItemStack(Items.NETHER_STAR, 1));
        RecipeHolder<?> holder = new RecipeHolder<>(
                ResourceLocation.fromNamespaceAndPath("test", "alias_inputs"), recipe);

        RecipeScanner.Snapshot snap = RecipeScanner.scan(holder);
        assertEquals(List.of("minecraft:gold_ingot#1", "minecraft:emerald#1"), snap.slots());
    }
}
