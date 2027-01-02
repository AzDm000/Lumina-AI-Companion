package com.lumina.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BedItem;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.SwordItem;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Capability-Frontier Valuation, Readiness Backpropagation & S2 Reflection Emitter.
 * Extracted from {@link AutonomyEngine} to isolate pure economic scoring from stateful multi-tick executors.
 */
final class FrontierValuationService {

    static final Item[] PICKAXE_TIERS = {
        Items.DIAMOND_PICKAXE, Items.IRON_PICKAXE, Items.STONE_PICKAXE, Items.WOODEN_PICKAXE
    };

    private FrontierValuationService() {}

    static List<AutonomyEngine.FrontierOption> evaluateFrontier(
        AutonomyEngine host,
        ServerLevel level,
        AgentPlayer bot,
        HomesteadManager hm,
        FishingSession fishingSession,
        SleepSession sleepSession,
        Map<String, Double> satiationMap,
        Map<String, Long> projectCooldownUntilMs
    ) {
        TechTreePlanner.ensureIndexed(level);
        Inventory inv = bot.getInventory();
        long now = System.currentTimeMillis();
        boolean inOverworld = HomeGravityField.primaryHomeDim().equals(level.dimension().location().toString());
        double wanderlust = bot.getController().getCompanion().getMoodWanderlust();

        List<AutonomyEngine.FrontierOption> candidates = new ArrayList<>();

        // 0. 2x2 Durability Merge Repair
        if (TechTreePlanner.hasRepairableDamagedPair(inv)) {
            addCandidate(candidates, satiationMap, projectCooldownUntilMs, now, "repair_damaged_gear",
                AutonomyEngine.ProjectKind.REPAIR_2X2, "合并修补磨损工具/鱼竿", null, 1, 0.72, 0.0, 0.2);
        }

        // 1. Highest-Tier Pickaxe Progression (Diamond -> Iron -> Stone -> Wood)
        int diamondsKnown = TechTreePlanner.countCarried(inv, Items.DIAMOND) + hm.getBelievedItemCount(Items.DIAMOND);
        int totalIronAvail = totalKnownIronEquivalent(hm, inv);
        int cobbleKnown = TechTreePlanner.countCarried(inv, Items.COBBLESTONE)
            + TechTreePlanner.countCarried(inv, Items.COBBLED_DEEPSLATE)
            + hm.getBelievedItemCount(Items.COBBLESTONE)
            + hm.getBelievedItemCount(Items.COBBLED_DEEPSLATE);

        double bestPickTier = bestToolTier(inv, PickaxeItem.class);
        if (diamondsKnown >= 3 && bestPickTier < 4.0) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_diamond_pickaxe", "用偶遇钻石锻造钻石镐",
                Items.DIAMOND_PICKAXE, 1, 0.91, "钻石充足，直接打造钻石镐");
        } else if (totalIronAvail >= 3 && bestPickTier < 3.0) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_iron_pickaxe", "锻造铁镐",
                Items.IRON_PICKAXE, 1, bestPickTier < 1.0 ? 0.94 : 0.87, "已有铁资源，直接锻造铁镐");
        } else if (bestPickTier < 2.0 && (cobbleKnown >= 3 || bestPickTier >= 1.0)) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_stone_pickaxe", "升级石镐",
                Items.STONE_PICKAXE, 1, bestPickTier < 1.0 ? 0.93 : 0.88, "直接合成石镐以开采铁矿与煤矿");
        } else if (bestPickTier < 1.0) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_wooden_pickaxe", "制作木镐开荒",
                Items.WOODEN_PICKAXE, 1, 0.92, "背包无镐子且无石/铁，先做木镐开荒");
        }

        // 2. Core Combat & Survival Kit
        boolean hasShield = HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof ShieldItem) >= 0
            || inv.offhand.get(0).getItem() instanceof ShieldItem;
        if (!hasShield) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_shield", "打造防身盾牌",
                Items.SHIELD, 1, 0.87, "缺少盾牌，1块铁锭+6木板即可大幅提升生存力");
        }

        boolean hasBucket = TechTreePlanner.countCarried(inv, Items.WATER_BUCKET) > 0
            || TechTreePlanner.countCarried(inv, Items.BUCKET) > 0;
        if (!hasBucket && totalIronAvail >= 3) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_bucket", "打造铁桶装水防摔/灭火",
                Items.BUCKET, 1, 0.78, "打造铁桶解锁落地水 MLG 与灭火能力");
        }

        double bestSwordTier = bestToolTier(inv, SwordItem.class);
        double bestAxeTier = bestToolTier(inv, AxeItem.class);
        double bestShovelTier = bestToolTier(inv, ShovelItem.class);
        if (diamondsKnown >= 2 && bestSwordTier < 4.0) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_diamond_sword", "用偶遇的钻石打造钻石剑",
                Items.DIAMOND_SWORD, 1, 0.90, "手头正好有偶遇的钻石，打造钻石剑！");
        } else if (bestSwordTier < 3.0) {
            Item swordTarget = totalIronAvail >= 2 ? Items.IRON_SWORD
                : (cobbleKnown >= 2 || bestPickTier >= 1.0) && bestSwordTier < 2.0 ? Items.STONE_SWORD
                : (bestSwordTier < 1.0 ? Items.WOODEN_SWORD : null);
            if (swordTarget != null) {
                scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now,
                    "craft_" + BuiltInRegistries.ITEM.getKey(swordTarget).getPath(),
                    "打造近战主剑", swordTarget, 1, swordTarget == Items.IRON_SWORD ? 0.82 : 0.74, "直接打造当前可合成最高阶近战主剑");
            }
        }
        if (diamondsKnown >= 3 && bestAxeTier < 4.0) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_diamond_axe", "用偶遇的钻石打造钻石斧",
                Items.DIAMOND_AXE, 1, 0.89, "偶遇钻石充足，升级破盾与伐木利器钻石斧");
        } else if (bestAxeTier < 3.0) {
            Item axeTarget = totalIronAvail >= 3 ? Items.IRON_AXE
                : (cobbleKnown >= 3 || bestPickTier >= 1.0) && bestAxeTier < 2.0 ? Items.STONE_AXE
                : (bestAxeTier < 1.0 ? Items.WOODEN_AXE : null);
            if (axeTarget != null) {
                double axeDesire = bestAxeTier < 1.0 ? 0.86 : (axeTarget == Items.IRON_AXE ? 0.80 : 0.75);
                scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now,
                    "craft_" + BuiltInRegistries.ITEM.getKey(axeTarget).getPath(),
                    "打造战斧/伐木斧", axeTarget, 1, axeDesire, "直接打造当前可合成最高阶斧头用于伐木与破盾");
            }
        }
        if (bestShovelTier < 1.0 && (totalIronAvail >= 1 || cobbleKnown >= 1)) {
            Item shovelTarget = totalIronAvail >= 1 ? Items.IRON_SHOVEL : Items.STONE_SHOVEL;
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now,
                "craft_" + BuiltInRegistries.ITEM.getKey(shovelTarget).getPath(),
                "打造挖掘锹", shovelTarget, 1, 0.66, "备一把锹加速平整土地与开采砂砾取燧石");
        }

        // 2b. Ranged Kit
        boolean hasRangedWeapon = HomesteadManager.findItemInInventory(inv,
            s -> s.getItem() instanceof BowItem || s.getItem() instanceof CrossbowItem) >= 0;
        int stringsKnown = TechTreePlanner.countCarried(inv, Items.STRING) + hm.getBelievedItemCount(Items.STRING);
        if (!hasRangedWeapon && (stringsKnown >= 3 || bestSwordTier >= 2.0)) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_bow", "合成远程长弓",
                Items.BOW, 1, stringsKnown >= 3 ? 0.82 : 0.62,
                stringsKnown >= 3 ? "蛛丝充足，合成一把远程弓" : "通过蜘蛛网/蜘蛛/钓鱼收集丝线合成长弓");
        }
        int carriedArrows = WeaponArsenal.countArrows(inv);
        if (hasRangedWeapon && carriedArrows < 16) {
            int targetArrows = Math.min(20, carriedArrows + 8);
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_arrows", "收集燧石与羽毛合成箭矢",
                Items.ARROW, targetArrows, carriedArrows < 4 ? 0.79 : 0.66,
                "通过砂砾取燧石、野鸡取羽毛或击杀骷髅补充远程箭矢");
        }

        // 3. Armor Progression
        evaluateArmorSlotDesire(level, bot, hm, candidates, satiationMap, projectCooldownUntilMs, now, EquipmentSlot.CHEST, Items.IRON_CHESTPLATE, Items.DIAMOND_CHESTPLATE, 8, diamondsKnown, 0.84);
        evaluateArmorSlotDesire(level, bot, hm, candidates, satiationMap, projectCooldownUntilMs, now, EquipmentSlot.LEGS, Items.IRON_LEGGINGS, Items.DIAMOND_LEGGINGS, 7, diamondsKnown, 0.81);
        evaluateArmorSlotDesire(level, bot, hm, candidates, satiationMap, projectCooldownUntilMs, now, EquipmentSlot.HEAD, Items.IRON_HELMET, Items.DIAMOND_HELMET, 5, diamondsKnown, 0.77);
        evaluateArmorSlotDesire(level, bot, hm, candidates, satiationMap, projectCooldownUntilMs, now, EquipmentSlot.FEET, Items.IRON_BOOTS, Items.DIAMOND_BOOTS, 4, diamondsKnown, 0.75);

        // 4. Smelt Raw Iron / Iron Ore
        int rawIronCarried = countSmeltableIronCarried(inv);
        if (rawIronCarried > 0) {
            int wantIngots = TechTreePlanner.countCarried(inv, Items.IRON_INGOT) + Math.min(8, rawIronCarried);
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "smelt_iron_ingots", "把铁矿/粗铁熔炼成铁锭",
                Items.IRON_INGOT, wantIngots, 0.83, "包里有铁矿/粗铁待冶炼成铁锭");
        }

        // 5. Lifestyle & Exploration Tools
        boolean hasRod = HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof FishingRodItem) >= 0;
        if (!hasRod && stringsKnown >= 2) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_fishing_rod", "用蛛丝做一根钓鱼竿",
                Items.FISHING_ROD, 1, 0.82, "凑够了蛛丝，做根鱼竿就能随时去水边钓鱼");
        }

        int torches = TechTreePlanner.countCarried(inv, Items.TORCH);
        int coalKnown = TechTreePlanner.countCarried(inv, Items.COAL) + TechTreePlanner.countCarried(inv, Items.CHARCOAL);
        if (torches < 8 && coalKnown >= 1) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_torches", "补充探洞与照明火把",
                Items.TORCH, torches + 8, 0.76, "补充火把以便进自然洞穴探矿照明与基地防刷怪");
        }

        boolean hasShears = HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof ShearsItem) >= 0;
        boolean hasBedAnywhere = hm.hasStation(HomesteadLayout.StationCapability.SLEEP)
            || HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof BedItem) >= 0;
        if (!hasBedAnywhere && !hasShears && totalIronAvail >= 2) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_shears", "打造剪刀剪羊毛做床",
                Items.SHEARS, 1, 0.74, "有铁锭先做把剪刀，遇到绵羊不用杀羊就能剪毛做床");
        }
        if (!hasBedAnywhere && (hm.hasHomestead() || hasShears || TechTreePlanner.countCarriedTag(inv, ItemTags.WOOL) >= 3 || stringsKnown >= 12)) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_bed", "制作一张温暖的床",
                Items.WHITE_BED, 1, hm.hasHomestead() ? 0.82 : 0.79, "收集羊毛与木板制作床，绑定基地重生点");
        }

        boolean hasBoat = HomesteadManager.findItemInInventory(inv, s -> s.getItem() instanceof BoatItem) >= 0;
        if (!hasBoat && TechTreePlanner.countCarriedTag(inv, ItemTags.PLANKS) >= 5) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_boat", "做一艘小木船备用",
                Items.OAK_BOAT, 1, 0.62, "木板充裕，备一艘船方便渡河与水上漫游");
        }

        if (TechTreePlanner.countCarried(inv, Items.FLINT_AND_STEEL) == 0
            && TechTreePlanner.countCarried(inv, Items.FLINT) >= 1 && totalIronAvail >= 1) {
            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now, "craft_flint_and_steel", "顺手做个打火石",
                Items.FLINT_AND_STEEL, 1, 0.64, "手头正好有燧石和铁锭，做个打火石备用");
        }

        // 6. Homestead Establishment, Facility Upgrade & L3 Storage Logistics
        double invFullness = CompanionDirector.computeInventoryFullnessPressure(bot);
        if (inOverworld && !hm.hasHomestead() && (bestPickTier >= 2.0 || invFullness >= 0.48)) {
            double uHome = 0.44 + invFullness * 0.28;
            addCandidate(candidates, satiationMap, projectCooldownUntilMs, now, "establish_homestead",
                AutonomyEngine.ProjectKind.ESTABLISH_HOMESTEAD, "选址搭建个人带门小木屋与储物箱", null, 1, uHome, 0.0, 0.4);
        } else if (inOverworld && hm.hasHomestead()) {
            int missingEnclosure = hm.countMissingEnclosureBlocks(level);
            boolean missingDoor = hm.getOwnedDoorPos() == null;
            boolean needStorageExp = hm.needsStorageExpansion();
            boolean hasUnplacedStation = hm.hasCarriedUnplacedStation(bot);
            boolean hasTopologyObstruction = hm.hasObservedTopologyCompromise(level, bot);
            boolean missingStorage = !hm.hasStation(HomesteadLayout.StationCapability.STORAGE);
            boolean missingCrafting = !hm.hasStation(HomesteadLayout.StationCapability.CRAFTING);
            boolean missingSmelting = !hm.hasStation(HomesteadLayout.StationCapability.SMELTING);
            double uUpgrade = HomesteadManager.computeHomesteadRestoreUrgency(
                missingStorage, missingCrafting, missingSmelting, missingDoor,
                needStorageExp, hasUnplacedStation, missingEnclosure, hasTopologyObstruction
            );
            if (uUpgrade > 0.0) {
                String title = hasTopologyObstruction
                    ? "清理庇护所内外的阻挡方块并恢复设施可达性"
                    : (missingEnclosure > 0
                        ? "补充建材并把庇护所/扩建附屋的墙体屋顶与门盖完"
                        : (needStorageExp ? "扩容仓库木桶/箱子并在空间不足时扩建庇护所"
                            : (missingCrafting || missingSmelting
                                ? "补齐并重新摆放基地缺失的工作台/熔炉等核心设施"
                                : "回基地添置与完善床/箱子/工作站设施")));
                addCandidate(candidates, satiationMap, projectCooldownUntilMs, now, "upgrade_homestead",
                    AutonomyEngine.ProjectKind.UPGRADE_HOMESTEAD, title, null, 1, uUpgrade, 0.0, 0.3);
            }
            if (hm.hasValuableSurplusWorthStoring(bot) && !needStorageExp) {
                double storeCommute = TechTreePlanner.estimateL3CommuteCost(bot, hm);
                double uStore = computeLiveStoreSurplusUtility(level, bot, hm, invFullness, bestPickTier, totalIronAvail, storeCommute, now);
                if (uStore >= 0.16) {
                    addCandidate(candidates, satiationMap, projectCooldownUntilMs, now, "store_surplus_l3",
                        AutonomyEngine.ProjectKind.STORE_SURPLUS_L3, "回基地把富余物资归拢进私人仓库", null, 1,
                        uStore, 0.0, Math.min(6.0, 0.2 + storeCommute * 0.25));
                }
            }
        }

        // 7. Scarcity-Driven & Readiness-Coupled Cave Expedition
        ExpeditionEconomics.BaselineKitDeficit kitDeficit = ExpeditionEconomics.computeBaselineKitDeficit(
            bot, hm, totalIronAvail, coalKnown, diamondsKnown
        );
        int effPickDur = estimateEffectivePickaxeDurability(level, bot);
        ExpeditionEconomics.ReadinessBreakdown caveReadiness = ExpeditionEconomics.evaluateBotReadiness(
            level, bot, ExpeditionEconomics.ReadinessProfile.CAVE_MINING, effPickDur
        );
        SubjectiveWorldView wvEval = bot.getController().getWorldView();
        boolean isSubNow = wvEval.isSubterranean(level, bot.blockPosition());
        double caveScalePrior = wvEval.getTopologyGraph().computeObservedCaveScalePrior(bot.blockPosition(), isSubNow, now);
        double effCaveDemand = computeEffectiveCaveMiningDemand(kitDeficit.caveMiningDemand(), caveScalePrior);
        if (inOverworld && bestPickTier >= 2.0 && effCaveDemand > 0.18) {
            double caveDesire = effCaveDemand * (0.25 + 0.75 * caveReadiness.compositeReadiness());
            if (caveDesire > 0.20) {
                addCandidate(candidates, satiationMap, projectCooldownUntilMs, now, "cave_mining_expedition",
                    AutonomyEngine.ProjectKind.CAVE_EXPEDITION,
                    caveScalePrior >= 0.35 ? "趁大型天然矿洞暴露矿脉顺势深入扫矿（煤/铁/钻石）" : "寻找自然洞穴插火把探矿（煤/铁/钻石）",
                    null, 1, caveDesire, 0.15 * wanderlust, 0.6);
            }
            double prepBoost = caveReadiness.prerequisiteBoost(kitDeficit.caveMiningDemand());
            if (prepBoost > 0.12) {
                switch (caveReadiness.bottleneck()) {
                    case WOOD_SUPPORT -> {
                        int desiredLogs = Math.max(6, (int) Math.ceil(kitDeficit.logDeficit()));
                        Item plankTarget = pickBiomePlankTarget(inv);
                        addCandidate(candidates, satiationMap, projectCooldownUntilMs, now, "prep_expedition_wood",
                            AutonomyEngine.ProjectKind.CRAFT_TARGET,
                            "下矿前先备足原木/木板（地下合成火把与备用镐支撑）", plankTarget, desiredLogs * 4,
                            Math.min(0.86, 0.42 + prepBoost), 0.0, 0.3);
                    }
                    case TORCH_LIGHT -> scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now,
                        "prep_expedition_torches", "下矿前先准备火把照明", Items.TORCH, 16,
                        Math.min(0.84, 0.40 + prepBoost), "下矿前先准备火把照明");
                    case FOOD -> {
                        FoodProvisioner.FoodReserveProfile fp = FoodProvisioner.analyzeInventory(level, bot);
                        boolean hasFurnaceCarriedOrNear = HomesteadManager.findItemInInventory(
                            inv, s -> s.is(Items.FURNACE) || s.is(Items.SMOKER)
                        ) >= 0 || host.findEmptyOrOwnedNearbyFurnace(level, bot, 20) != null;
                        if (fp.rawCookableCount() >= 2 && !hasFurnaceCarriedOrNear) {
                            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now,
                                "prep_expedition_furnace", "下矿前先做熔炉烤熟随身生食备足口粮", Items.FURNACE, 1,
                                Math.min(0.84, 0.44 + prepBoost), "包里有生食但缺熔炉，先做熔炉烤熟");
                        }
                    }
                    case WATER_BUCKET -> {
                        if (TechTreePlanner.countCarried(inv, Items.WATER_BUCKET) == 0
                            && TechTreePlanner.countCarried(inv, Items.BUCKET) == 0 && totalIronAvail >= 3) {
                            scoreCraftCandidate(level, bot, candidates, satiationMap, projectCooldownUntilMs, now,
                                "craft_bucket", "打造铁桶装水防摔/灭火", Items.BUCKET, 1,
                                Math.min(0.82, 0.44 + prepBoost), "下矿前备一只水桶防摔防岩浆");
                        }
                    }
                    case INVENTORY_SPACE -> {
                        if (hm.hasHomestead() && hm.hasValuableSurplusWorthStoring(bot) && !hm.needsStorageExpansion()
                            && candidates.stream().noneMatch(c -> "store_surplus_l3".equals(c.id()))) {
                            double storeCommute = TechTreePlanner.estimateL3CommuteCost(bot, hm);
                            double uStoreBase = computeLiveStoreSurplusUtility(
                                level, bot, hm, invFullness, bestPickTier, totalIronAvail, storeCommute, now
                            );
                            double uStorePrep = Math.min(0.84, uStoreBase + prepBoost * computeCommuteDiscountFactor(storeCommute));
                            if (uStorePrep >= 0.18) {
                                addCandidate(candidates, satiationMap, projectCooldownUntilMs, now, "store_surplus_l3",
                                    AutonomyEngine.ProjectKind.STORE_SURPLUS_L3, "下矿前先回基地腾空背包", null, 1,
                                    uStorePrep, 0.0, Math.min(6.0, 0.2 + storeCommute * 0.25));
                            }
                        }
                    }
                    default -> {}
                }
            }
        }

        // 8. Autotelic Leisure Fishing
        if (hasRod && !level.dimensionType().ultraWarm()) {
            if (fishingSession.getOrRefreshCachedSpot(level, bot, now) != null) {
                double foodBonus = bot.getFoodData().getFoodLevel() < 18 ? 0.14 : 0.0;
                addCandidate(candidates, satiationMap, projectCooldownUntilMs, now, "leisure_fishing",
                    AutonomyEngine.ProjectKind.LEISURE_FISHING, "去附近开阔露天水岸边抛竿钓鱼放松", Items.FISHING_ROD, 3,
                    0.22 + foodBonus, 0.42 * Math.max(0.7, wanderlust), 0.25);
            }
        }

        // 9. Nighttime Homestead Bed Sleep
        long dayNumber = level.getDayTime() / 24000L;
        long timeOfDay = level.getDayTime() % 24000L;
        boolean sleepWindow = inOverworld && (level.isThundering() || (timeOfDay >= 12600L && timeOfDay <= 23200L));
        if (sleepWindow && sleepSession.canAttemptSleepToday(dayNumber)
            && hm.getOwnedBedHeadPos() != null
            && bot.blockPosition().distSqr(hm.getOwnedBedHeadPos()) <= 72.0 * 72.0) {
            double commuteFriction = TechTreePlanner.estimateL3CommuteCost(bot, hm);
            double sleepScale = computeCommuteDiscountFactor(commuteFriction);
            addCandidate(candidates, satiationMap, projectCooldownUntilMs, now, "sleep_at_homestead",
                AutonomyEngine.ProjectKind.SLEEP_AT_HOMESTEAD, "天黑回小屋关门躺床上睡觉", null, 1,
                0.64 * sleepScale, 0.20 * sleepScale, 0.2);
        }

        candidates.sort(Comparator.comparingDouble(AutonomyEngine.FrontierOption::utility).reversed());
        return candidates.size() > 6 ? new ArrayList<>(candidates.subList(0, 6)) : candidates;
    }

    private static void evaluateArmorSlotDesire(
        ServerLevel level, AgentPlayer bot, HomesteadManager hm, List<AutonomyEngine.FrontierOption> out,
        Map<String, Double> satiationMap, Map<String, Long> projectCooldownUntilMs, long now,
        EquipmentSlot slot, Item ironItem, Item diamondItem, int ingotCost, int diamondsKnown, double baseVal
    ) {
        int curTier = TechTreePlanner.armorTierScore(bot.getItemBySlot(slot));
        if (diamondsKnown >= ingotCost && curTier < 5) {
            String id = BuiltInRegistries.ITEM.getKey(diamondItem).getPath();
            scoreCraftCandidate(level, bot, out, satiationMap, projectCooldownUntilMs, now, "craft_" + id, "用偶遇钻石打造 " + id,
                diamondItem, 1, baseVal + 0.08, "钻石充足，顺势升级钻石护甲");
        } else if (curTier < 4 && totalKnownIronEquivalent(hm, bot.getInventory()) >= Math.max(2, ingotCost - 2)) {
            String id = BuiltInRegistries.ITEM.getKey(ironItem).getPath();
            scoreCraftCandidate(level, bot, out, satiationMap, projectCooldownUntilMs, now, "craft_" + id, "锻造铁甲组件 " + id,
                ironItem, 1, baseVal, "补齐全身铁套防具缺口");
        }
    }

    private static void scoreCraftCandidate(
        ServerLevel level, AgentPlayer bot, List<AutonomyEngine.FrontierOption> out,
        Map<String, Double> satiationMap, Map<String, Long> projectCooldownUntilMs, long now,
        String id, String title, Item target, int count, double deltaCap, String rationale
    ) {
        Long cd = projectCooldownUntilMs.get(id);
        if (cd != null && now < cd) return;
        TechTreePlanner.PlanStep plan = TechTreePlanner.planForItem(level, bot, target, count, true);
        if (plan.kind() == TechTreePlanner.StepKind.ALREADY_HAVE || plan.kind() == TechTreePlanner.StepKind.UNREACHABLE) {
            return;
        }
        double sat = satiationMap.getOrDefault(id, 0.0);
        double score = (deltaCap * Math.exp(-sat)) / (1.0 + 0.22 * plan.estimatedDagCost());
        if (score >= 0.22) {
            out.add(new AutonomyEngine.FrontierOption(id, AutonomyEngine.ProjectKind.CRAFT_TARGET, title, target, count, score, rationale));
        }
    }

    private static void addCandidate(
        List<AutonomyEngine.FrontierOption> out,
        Map<String, Double> satiationMap, Map<String, Long> projectCooldownUntilMs, long now,
        String id, AutonomyEngine.ProjectKind kind, String title,
        @Nullable Item item, int count, double capTerm, double leisureTerm, double dagCost
    ) {
        Long cd = projectCooldownUntilMs.get(id);
        if (cd != null && now < cd) return;
        double sat = satiationMap.getOrDefault(id, 0.0);
        double score = (capTerm + leisureTerm * Math.exp(-sat)) / (1.0 + 0.25 * dagCost);
        if (score >= 0.22) {
            out.add(new AutonomyEngine.FrontierOption(id, kind, title, item, count, score, title));
        }
    }

    static void emitIdleReflectionToBrain(AgentPlayer bot, HomesteadManager hm, List<AutonomyEngine.FrontierOption> options) {
        ServerLevel level = bot.serverLevel();
        List<ServerPlayer> nearPlayers = level.getEntitiesOfClass(ServerPlayer.class,
            bot.getBoundingBox().inflate(24.0, 10.0, 24.0),
            p -> p.isAlive() && !(p instanceof AgentPlayer) && TacticalBlackboard.canPerceivePlayerSocialOrVisual(bot, p));

        JsonArray arr = new JsonArray();
        for (int i = 0; i < Math.min(5, options.size()); i++) {
            AutonomyEngine.FrontierOption o = options.get(i);
            JsonObject jo = new JsonObject();
            jo.addProperty("id", o.id());
            jo.addProperty("title", o.title());
            jo.addProperty("utility", Math.round(o.utility() * 100.0) / 100.0);
            jo.addProperty("rationale", o.rationale());
            arr.add(jo);
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("homestead", hm.describeStatus());
        payload.addProperty("hasNearbyPlayer", !nearPlayers.isEmpty());
        if (!nearPlayers.isEmpty()) {
            payload.addProperty("nearbyPlayerName", nearPlayers.get(0).getGameProfile().getName());
        }
        payload.add("frontier", arr);
        BridgeServer.emitIdleReflectionEvent(bot, payload);
    }

    static int countTotalPickaxeDurability(Inventory inv) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() instanceof PickaxeItem) {
                total += Math.max(1, st.getMaxDamage() - st.getDamageValue());
            }
        }
        return total;
    }

    static int estimateEffectivePickaxeDurability(ServerLevel level, AgentPlayer bot) {
        int carried = countTotalPickaxeDurability(bot.getInventory());
        TechTreePlanner.PlanStep backup = TechTreePlanner.planHighestImmediateTool(
            level, bot, PICKAXE_TIERS, 1.0, TechTreePlanner.StepKind.EXPLORE_CAVE_MINE
        );
        if (backup != null && backup.targetItem() != null) {
            int craftedMax = backup.targetItem().getDefaultInstance().getMaxDamage();
            carried += Math.max(59, craftedMax);
        }
        return carried;
    }

    static double computeEffectiveCaveMiningDemand(double baseKitDemand, double caveScalePrior) {
        double d = UtilityCurves.clamp01(baseKitDemand);
        double g = UtilityCurves.clamp01(caveScalePrior);
        return UtilityCurves.clamp01(d + (1.0 - d) * 0.55 * g);
    }

    static int computeCaveExpeditionIronTarget(double caveScalePrior) {
        return 8 + (int) Math.floor(12.0 * UtilityCurves.clamp01(caveScalePrior));
    }

    static double computeCommuteDiscountFactor(double commuteFriction) {
        return Math.exp(-Math.max(0.0, commuteFriction) / 6.0);
    }

    /**
     * Commute-Coupled & Local-Deficit-Aware L3 Storage Utility:
     * Prevents hiking 110m out of a deep mineral ravine to dump inventory when local iron-pick crafting,
     * raw-food cooking, or active cavern veins have unmet value and slots remain free, while still
     * guaranteeing a return trip once inventory is critically locked (<=1 empty slot) or near home!
     */
    static double computeStoreSurplusUtility(
        double invFullness,
        double commuteFriction,
        int emptySlots,
        double toolDeficit,
        double cookDeficit,
        boolean inActiveVein
    ) {
        double full = UtilityCurves.clamp01(invFullness);
        double bagLock = UtilityCurves.logistic(4.0 - Math.max(0, emptySlots), 1.0, 1.1);
        double commuteDiscount = computeCommuteDiscountFactor(commuteFriction);
        double wTrip = Math.max(bagLock * 0.85, commuteDiscount * (0.45 + 0.55 * full));
        double sLocal = (1.0 - 0.55 * UtilityCurves.clamp01(toolDeficit))
            * (1.0 - 0.45 * UtilityCurves.clamp01(cookDeficit))
            * (inActiveVein ? 0.65 : 1.0);
        double raw = (0.36 + 0.40 * full) * wTrip * sLocal;
        double criticalLockFloor = emptySlots <= 1 ? 0.48 : 0.0;
        return UtilityCurves.clamp01(Math.max(criticalLockFloor, raw));
    }

    private static double computeLiveStoreSurplusUtility(
        ServerLevel level, AgentPlayer bot, HomesteadManager hm,
        double invFullness, double bestPickTier, int totalIronAvail, double commuteFriction, long now
    ) {
        int emptySlots = ItemValuationService.countEmptyMainSlots(bot.getInventory());
        double toolDeficit = (bestPickTier < 3.0 && totalIronAvail >= 3) ? 1.0 : (bestPickTier < 3.0 ? 0.55 : 0.0);
        FoodProvisioner.FoodReserveProfile fp = FoodProvisioner.analyzeInventory(level, bot);
        double cookDeficit = (fp.rawCookableCount() >= 2 && fp.cookedNutritionTotal() < 24)
            ? UtilityCurves.linear(24.0 - fp.cookedNutritionTotal(), 0.0, 24.0)
            : 0.0;
        SubjectiveWorldView wv = bot.getController().getWorldView();
        boolean sub = wv.isSubterranean(level, bot.blockPosition());
        boolean inActiveVein = sub && wv.getTopologyGraph().computeObservedCaveScalePrior(bot.blockPosition(), true, now) >= 0.35;
        return computeStoreSurplusUtility(invFullness, commuteFriction, emptySlots, toolDeficit, cookDeficit, inActiveVein);
    }

    static int countSmeltableIronCarried(Inventory inv) {
        return TechTreePlanner.countCarried(inv, Items.RAW_IRON)
            + TechTreePlanner.countCarried(inv, Items.IRON_ORE)
            + TechTreePlanner.countCarried(inv, Items.DEEPSLATE_IRON_ORE);
    }

    static int totalKnownIronEquivalent(HomesteadManager hm, Inventory inv) {
        return TechTreePlanner.countCarried(inv, Items.IRON_INGOT)
            + countSmeltableIronCarried(inv)
            + hm.getBelievedItemCount(Items.IRON_INGOT)
            + hm.getBelievedItemCount(Items.RAW_IRON)
            + hm.getBelievedItemCount(Items.IRON_ORE)
            + hm.getBelievedItemCount(Items.DEEPSLATE_IRON_ORE);
    }

    static double bestToolTier(Inventory inv, Class<?> itemClass) {
        double best = 0.0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && itemClass.isInstance(st.getItem())) {
                best = Math.max(best, ItemValuationService.toolTierScore(st));
            }
        }
        return best;
    }

    static Item pickBiomePlankTarget(Inventory inv) {
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (st.is(Items.BIRCH_LOG) || st.is(Items.BIRCH_WOOD)) return Items.BIRCH_PLANKS;
            if (st.is(Items.SPRUCE_LOG) || st.is(Items.SPRUCE_WOOD)) return Items.SPRUCE_PLANKS;
            if (st.is(Items.JUNGLE_LOG) || st.is(Items.JUNGLE_WOOD)) return Items.JUNGLE_PLANKS;
            if (st.is(Items.ACACIA_LOG) || st.is(Items.ACACIA_WOOD)) return Items.ACACIA_PLANKS;
            if (st.is(Items.DARK_OAK_LOG) || st.is(Items.DARK_OAK_WOOD)) return Items.DARK_OAK_PLANKS;
            if (st.is(Items.MANGROVE_LOG) || st.is(Items.MANGROVE_WOOD)) return Items.MANGROVE_PLANKS;
            if (st.is(Items.CHERRY_LOG) || st.is(Items.CHERRY_WOOD)) return Items.CHERRY_PLANKS;
            if (st.is(Items.OAK_LOG) || st.is(Items.OAK_WOOD)) return Items.OAK_PLANKS;
        }
        return Items.OAK_PLANKS;
    }
}
