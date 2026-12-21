# creat-id

[![License: MITNC-1.0](https://img.shields.io/badge/License-MITNC--1.0-red.svg)](LICENSE)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-green.svg)](#)
[![NeoForge](https://img.shields.io/badge/NeoForge-21.1.x-orange.svg)](#)

一个**只读**的配方索引库模组（LIB 类）。启动时扫描服务端全部配方，建立「配方 id / 产物 / 输入 / 槽位」索引，
并通过反射 API 供其它模组调用。**AE2-轮椅** 的配方校验依赖它。

- AE2-轮椅：https://github.com/yhaa233/ae2-lunyi
- MC百科：https://www.mcmod.cn/class/33135.html

---

## 特性

- **只读**：不添加方块和物品，不修改任何配方
- **自动重建**：服务端启动时扫描一次，数据包重载后自动重建
- **多维索引**：按配方 id、产物、输入、槽位（含流体 mB 数量）建立映射
- **跨模组兼容**：反射解包各模组的自定义输入/流体包装，不引入编译期依赖
- **可导出**：把索引写成 TSV，便于排查「为什么某个样板校验不通过」

## 安装

1. Minecraft **1.21.1** + **NeoForge 21.1.x**
2. 把 `creat_id-*.jar` 放入 `mods`
3. 单独安装不会增加游戏内容；配合 AE2-轮椅 时作为其配方校验的数据源

## 兼容的模组

已针对下列模组的「非标准配方结构」写过解包适配：

| 模组 | 适配内容 |
|---|---|
| 机械动力 (Create) | `ingredients` / `fluidIngredients` / `sequences`，流体按 mB 记录，剔除序列装配过渡物品 |
| 工业先锋 (Industrial Foregoing) | `input` / `inputFluid` / `output` / `outputFluid`，流体 via 配方 codec |
| 现代工业化 (Modern Industrialization) | `MachineRecipe.fluidInputs`，使用其 `getInputFluids()` |
| 奥瑞科技 (Oritech) | 自定义 `FluidIngredient` record（`fluidContent` Either + `amount`） |
| 实际附加 (Actually Additions) | 充能台 `base` + `modifiers` |
| 末影接口 (Ender IO) | 灵魂绑定器 `entityType()` |
| 龙之研究 (Draconic Evolution) | 融合配方 `getCatalyst()` |
| 神秘农业 (Mystical Agriculture) | 注魔水晶视为不消耗催化剂 |

其余模组走通用反射：字段扫描遍历继承链、解包 `SizedIngredient` / `SizedFluidIngredient`、
支持无 `get` 前缀的方法名（如 `inputItems` / `inputFluid`）。

## 命令

```
/recipes count                 显示索引里的配方总数
/recipes find <物品>           查某个物品由哪些配方产出
/recipes inputs <物品>         查某个物品的配方需要哪些材料
/recipes dump [命名空间]       导出为 logs/recipes-<命名空间>-<时间>.tsv
```

TSV 列为：`id  type  inputs  outputs  slots`，其中 `slots` 是**按槽位**记录的材料，
`a|b#n` 表示该槽可以是 `a` 或 `b`，数量 `n`（流体单位为 mB）。

## 作为 API 使用

本模组通过反射暴露简化接口（其它模组无需编译期依赖）：

```java
CreatIdCompat.produces(itemId)        // 是否有配方产出该物品
CreatIdCompat.producersOf(itemId)     // 产出该物品的配方 id 列表
CreatIdCompat.inputsOf(recipeId)      // 配方的扁平输入 id 列表
CreatIdCompat.slotsOf(recipeId)       // 配方的槽位列表（含流体 mB）
CreatIdCompat.outputsOf(recipeId)     // 配方的产物 id 列表
CreatIdCompat.outputAmountsOf(recipeId) // 配方的产物数量
```

未安装本模组时，调用方应自行降级（AE2-轮椅 会自动退回“不校验”）。

## 从源码构建

```bash
./gradlew build
```

## 许可证

[MITNC-1.0](LICENSE)
