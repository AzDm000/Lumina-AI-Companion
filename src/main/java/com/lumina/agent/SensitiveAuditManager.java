package com.lumina.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Monitors blocks broken by Deepseek before destruction.
 * If the block contains sensitive data (containers with items, signs/books/displays, or high-value blocks),
 * records it for Admin login review with one-click teleport and Ledger rollback buttons.
 */
public final class SensitiveAuditManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
        .withZone(ZoneId.systemDefault());

    private static final Set<Block> HIGH_VALUE_BLOCKS = Set.of(
        Blocks.BEACON,
        Blocks.CONDUIT,
        Blocks.DRAGON_EGG,
        Blocks.RESPAWN_ANCHOR,
        Blocks.ENCHANTING_TABLE,
        Blocks.ENDER_CHEST,
        Blocks.SPAWNER,
        Blocks.TRIAL_SPAWNER,
        Blocks.VAULT,
        Blocks.ANCIENT_DEBRIS,
        Blocks.LODESTONE,
        Blocks.NETHERITE_BLOCK,
        Blocks.DIAMOND_BLOCK,
        Blocks.EMERALD_BLOCK
    );

    public static final class AuditEntry {
        public int id;
        public long timestampMs;
        public String dimension;
        public int x, y, z;
        public String blockId;
        public String summary;
        public String reason;
        public boolean reviewed;
    }

    private static final List<AuditEntry> ENTRIES = new CopyOnWriteArrayList<>();
    private static int nextId = 1;

    private SensitiveAuditManager() {}

    private static Path auditFile() {
        return AgentConfig.configDir().resolve("sensitive_audit.json");
    }

    public static void load() {
        ENTRIES.clear();
        Path file = auditFile();
        if (!Files.exists(file)) return;
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            Type listType = new TypeToken<List<AuditEntry>>() {}.getType();
            List<AuditEntry> loaded = GSON.fromJson(json, listType);
            if (loaded != null) {
                ENTRIES.addAll(loaded);
                for (AuditEntry e : loaded) {
                    if (e.id >= nextId) nextId = e.id + 1;
                }
            }
        } catch (Exception e) {
            LOGGER.error("[LuminaAgent] Failed to load sensitive_audit.json", e);
        }
    }

    private static void save() {
        try {
            Files.createDirectories(AgentConfig.configDir());
            Files.writeString(auditFile(), GSON.toJson(ENTRIES), StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOGGER.error("[LuminaAgent] Failed to save sensitive_audit.json", e);
        }
    }

    /**
     * Called right before AgentPlayer breaks a block. Never blocks breaking (Ledger handles rollback),
     * only records sensitive blocks for admin review.
     */
    public static void inspectBeforeBreak(Level level, BlockPos pos, BlockState state, @Nullable BlockEntity be, String reason) {
        String detail = describeSensitivity(state, be);
        if (detail == null) return;

        AuditEntry entry = new AuditEntry();
        entry.id = nextId++;
        entry.timestampMs = System.currentTimeMillis();
        entry.dimension = level.dimension().location().toString();
        entry.x = pos.getX();
        entry.y = pos.getY();
        entry.z = pos.getZ();
        entry.blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        entry.summary = detail;
        entry.reason = reason != null ? reason : "autonomous";
        entry.reviewed = false;

        ENTRIES.add(entry);
        // Keep last 200 records max
        while (ENTRIES.size() > 200) {
            ENTRIES.remove(0);
        }
        save();
        LOGGER.warn("[LuminaAgent] Sensitive block broken by {}: {} at ({},{},{}) - {}",
            AgentConfig.get().botName, entry.blockId, entry.x, entry.y, entry.z, entry.summary);
    }

    @Nullable
    private static String describeSensitivity(BlockState state, @Nullable BlockEntity be) {
        if (be instanceof SignBlockEntity sign) {
            List<String> lines = new ArrayList<>();
            for (Component c : sign.getFrontText().getMessages(false)) {
                String s = c.getString().trim();
                if (!s.isEmpty()) lines.add(s);
            }
            for (Component c : sign.getBackText().getMessages(false)) {
                String s = c.getString().trim();
                if (!s.isEmpty()) lines.add(s);
            }
            return lines.isEmpty() ? "告示牌(空)" : "告示牌内容: \"" + String.join(" / ", lines) + "\"";
        }
        if (be instanceof LecternBlockEntity lectern && lectern.hasBook()) {
            return "讲台(含书籍: " + lectern.getBook().getHoverName().getString() + ")";
        }
        if (be instanceof JukeboxBlockEntity jukebox && !jukebox.getTheItem().isEmpty()) {
            return "唱片机(含唱片: " + jukebox.getTheItem().getHoverName().getString() + ")";
        }
        if (be instanceof ChiseledBookShelfBlockEntity shelf && shelf.count() > 0) {
            return "雕纹书架(含 " + shelf.count() + " 本书)";
        }
        if (be instanceof Container container) {
            int nonEmpty = 0;
            int totalItems = 0;
            List<String> sample = new ArrayList<>();
            for (int i = 0; i < container.getContainerSize(); i++) {
                ItemStack stack = container.getItem(i);
                if (!stack.isEmpty()) {
                    nonEmpty++;
                    totalItems += stack.getCount();
                    if (sample.size() < 4) {
                        sample.add(stack.getHoverName().getString() + "x" + stack.getCount());
                    }
                }
            }
            if (nonEmpty > 0) {
                return "容器含 " + nonEmpty + " 格/" + totalItems + " 件物品: " + String.join(", ", sample);
            }
        }
        if (HIGH_VALUE_BLOCKS.contains(state.getBlock())) {
            return "高价值方块";
        }
        return null;
    }

    public static List<AuditEntry> getUnreviewed() {
        List<AuditEntry> list = new ArrayList<>();
        for (AuditEntry e : ENTRIES) {
            if (!e.reviewed) list.add(e);
        }
        return list;
    }

    @Nullable
    public static AuditEntry findById(int id) {
        for (AuditEntry e : ENTRIES) {
            if (e.id == id) return e;
        }
        return null;
    }

    public static int markAllReviewed() {
        int count = 0;
        for (AuditEntry e : ENTRIES) {
            if (!e.reviewed) {
                e.reviewed = true;
                count++;
            }
        }
        if (count > 0) save();
        return count;
    }

    public static void notifyAdminOnJoin(ServerPlayer admin) {
        if (!CompatBridge.isAdmin(admin)) return;
        List<AuditEntry> pending = getUnreviewed();
        if (pending.isEmpty()) return;

        MutableComponent header = Component.literal("[Deepseek 审计提醒] ")
            .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
            .append(Component.literal("有 " + pending.size() + " 条敏感方块破坏记录待审核：")
                .withStyle(ChatFormatting.YELLOW));

        MutableComponent listBtn = Component.literal(" [查看详情]")
            .withStyle(s -> s.withColor(ChatFormatting.AQUA).withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/fish audit list"))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("列出所有待审核的敏感方块破坏记录"))));

        MutableComponent clearBtn = Component.literal(" [全部标为已审]")
            .withStyle(s -> s.withColor(ChatFormatting.GREEN).withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/fish audit clear"))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("清空待审核提醒"))));

        admin.sendSystemMessage(header.append(listBtn).append(clearBtn));
    }

    public static void sendAuditList(ServerPlayer admin) {
        List<AuditEntry> pending = getUnreviewed();
        if (pending.isEmpty()) {
            admin.sendSystemMessage(Component.literal("[Deepseek 审计] 当前没有待审核的敏感破坏记录。").withStyle(ChatFormatting.GREEN));
            return;
        }
        admin.sendSystemMessage(Component.literal("=== Deepseek 敏感破坏待审列表 (" + pending.size() + " 条) ===").withStyle(ChatFormatting.GOLD));
        int start = Math.max(0, pending.size() - 10);
        for (int i = start; i < pending.size(); i++) {
            AuditEntry e = pending.get(i);
            String time = TIME_FMT.format(Instant.ofEpochMilli(e.timestampMs));
            MutableComponent line = Component.literal(String.format("#%d [%s] %s (%d,%d,%d) %s",
                    e.id, time, e.blockId.replace("minecraft:", ""), e.x, e.y, e.z, e.summary))
                .withStyle(ChatFormatting.YELLOW);

            MutableComponent tpBtn = Component.literal(" [传送]")
                .withStyle(s -> s.withColor(ChatFormatting.AQUA).withUnderlined(true)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/fish audit tp " + e.id))
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("传送至该方块坐标"))));

            String ledgerCmd = String.format("/ledger rollback player:%s range:3", AgentConfig.get().botName);
            MutableComponent rbBtn = Component.literal(" [Ledger回滚]")
                .withStyle(s -> s.withColor(ChatFormatting.RED).withUnderlined(true)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, ledgerCmd))
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("建议执行: " + ledgerCmd + " (请先传送到现场)"))));

            admin.sendSystemMessage(line.append(tpBtn).append(rbBtn));
        }
    }
}
