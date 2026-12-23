package com.dianzhong.creatid;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JeiRecipeMergeTest {

    @Test
    void supplementsMissingSmithingSlotsWithoutDuplicatingExistingBase() {
        List<String> scan = List.of("minecraft:diamond_sword#1");
        List<String> jei = List.of(
                "minecraft:netherite_upgrade_smithing_template#1",
                "minecraft:diamond_sword#1",
                "minecraft:netherite_ingot#1");

        List<String> merged = JeiRecipeMerge.mergeSlots(scan, jei);
        assertEquals(List.of(
                "minecraft:diamond_sword#1",
                "minecraft:netherite_upgrade_smithing_template#1",
                "minecraft:netherite_ingot#1"), merged);
    }

    @Test
    void supplementsMissingHighCountPrimaryInputInMatterFabricator() {
        List<String> scan = List.of("molecularmanipulator:star_fluid#8000", "molecularmanipulator:catalyst_block#1");
        List<String> jei = List.of(
                "molecularmanipulator:star_matter#1024",
                "molecularmanipulator:star_fluid#8000");

        List<String> merged = JeiRecipeMerge.mergeSlots(scan, jei);
        assertEquals(List.of(
                "molecularmanipulator:star_fluid#8000",
                "molecularmanipulator:catalyst_block#1",
                "molecularmanipulator:star_matter#1024"), merged);
    }

    @Test
    void neverShrinksQuantumCompressorHighCountWhenJeiDisplaysOne() {
        List<String> scan = List.of("minecraft:coal#10000");
        List<String> jei = List.of("minecraft:coal#1");

        List<String> merged = JeiRecipeMerge.mergeSlots(scan, jei);
        assertEquals(List.of("minecraft:coal#10000"), merged);
    }

    @Test
    void handlesAggregatedVsSplitSlotsAndUpgradesUnderestimatedCounts() {
        // 扫描器为聚合 4 个，JEI 拆成 4 个 1，不重复叠加
        assertEquals(
                List.of("minecraft:iron_ingot#4"),
                JeiRecipeMerge.mergeSlots(
                        List.of("minecraft:iron_ingot#4"),
                        List.of("minecraft:iron_ingot#1", "minecraft:iron_ingot#1",
                                "minecraft:iron_ingot#1", "minecraft:iron_ingot#1")));

        // 扫描器丢失数量变成 1，JEI 为 4 个 1 -> 升级到 4
        assertEquals(
                List.of("minecraft:iron_ingot#4"),
                JeiRecipeMerge.mergeSlots(
                        List.of("minecraft:iron_ingot#1"),
                        List.of("minecraft:iron_ingot#1", "minecraft:iron_ingot#1",
                                "minecraft:iron_ingot#1", "minecraft:iron_ingot#1")));

        // 扫描器为 1，JEI 为 1024 -> 升级到 1024
        assertEquals(
                List.of("minecraft:gold_ingot#1024"),
                JeiRecipeMerge.mergeSlots(
                        List.of("minecraft:gold_ingot#1"),
                        List.of("minecraft:gold_ingot#1024")));
    }

    @Test
    void mergesOutputsWithoutShrinkingAndReplacesUnknown() {
        assertEquals(
                List.of("minecraft:diamondx2"),
                JeiRecipeMerge.mergeOutputs(List.of("UNKNOWN"), List.of("minecraft:diamondx2")));

        assertEquals(
                List.of("minecraft:iron_ingotx64", "minecraft:slagx1"),
                JeiRecipeMerge.mergeOutputs(
                        List.of("minecraft:iron_ingotx64"),
                        List.of("minecraft:iron_ingotx1", "minecraft:slagx1")));
    }

    @Test
    void snapshotUnchangedReturnsSameInstanceAndTsvGzipRoundTrips() throws Exception {
        RecipeScanner.Snapshot compressor = new RecipeScanner.Snapshot(
                "extendedcrafting:coal_singularity",
                "extendedcrafting:compressor",
                List.of("minecraft:coal"),
                List.of("extendedcrafting:singularityx1"),
                List.of("minecraft:coal#10000"));
        assertSame(compressor, JeiRecipeMerge.mergeSnapshot(
                compressor, List.of("minecraft:coal#1"), List.of("extendedcrafting:singularityx1")));

        Map<String, JeiRecipeMerge.JeiPatch> patches = Map.of(
                "minecraft:netherite_sword_smithing",
                new JeiRecipeMerge.JeiPatch(
                        "minecraft:netherite_sword_smithing",
                        List.of("minecraft:diamond_sword#1",
                                "minecraft:netherite_upgrade_smithing_template#1",
                                "minecraft:netherite_ingot#1"),
                        List.of("minecraft:netherite_swordx1")));
        byte[] gz = JeiRecipeMerge.compressOverrides(patches);
        Map<String, JeiRecipeMerge.JeiPatch> decoded = JeiRecipeMerge.decompressOverrides(gz);
        assertEquals(patches, decoded);
    }
}
