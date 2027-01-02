package com.lumina.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.DiodeBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.TorchBlock;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pre-destruction safety guard + sensitive block audit logger.
 * 1. Hard blocks autonomous pathfinding/combat/unstuck from EVER breaking containers, high-value blocks,
 *    multi-block fixtures, fluid-retaining walls (anti-flood), or blocks supporting gravity/fragile attachments.
 * 2. Logs any explicit player/admin-requested sensitive break asynchronously (zero main-thread disk stall).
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
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_ID = new java.util.concurrent.atomic.AtomicInteger(1);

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
                int maxId = 0;
                for (AuditEntry e : loaded) {
                    if (e.id > maxId) maxId = e.id;
                }
                NEXT_ID.set(Math.max(NEXT_ID.get(), maxId + 1));
            }
        } catch (Exception e) {
            LOGGER.error("[LuminaAgent] Failed to load sensitive_audit.json", e);
        }
    }

    private static void saveAsync() {
        Path dir = AgentConfig.tryConfigDir();
        if (dir == null) return;
        AtomicJsonStore.writeAsync(dir.resolve("sensitive_audit.json"), GSON.toJson(ENTRIES), "sensitive_audit.json");
    }

    /** Records an admin-authorized server command executed through BridgeServer for audit transparency. */
    public static void recordAdminCommand(AgentPlayer bot, String cmd) {
        if (bot == null || cmd == null || cmd.isBlank()) return;
        AuditEntry entry = new AuditEntry();
        entry.id = NEXT_ID.getAndIncrement();
        entry.timestampMs = System.currentTimeMillis();
        entry.dimension = bot.serverLevel().dimension().location().toString();
        BlockPos p = bot.blockPosition();
        entry.x = p.getX();
        entry.y = p.getY();
        entry.z = p.getZ();
        entry.blockId = "admin_command";
        entry.summary = "/" + (cmd.length() > 120 ? cmd.substring(0, 120) : cmd);
        entry.reason = "bridge_run_command";
        entry.reviewed = false;
        ENTRIES.add(entry);
        while (ENTRIES.size() > 200) {
            ENTRIES.remove(0);
        }
        saveAsync();
    }

    /**
     * Hard pre-break safety invariant for ALL autonomous actions (pathfinding, mining, unstuck, cleanup).
     *
     * <p>Architecture (Zero X-Ray + Engine-Polymorphic Physics):
     * 1. Protects genuine structural/ownership assets (BlockEntities, high-value blocks, beds, doors,
     *    redstone logic, rails, crops, banners, lanterns) — never treats lone wild torches as untouchable homes.
     * 2. Uses a zero-copy {@link SingleBlockAirView} + vanilla {@link BlockState#canSurvive(LevelReader, BlockPos)}
     *    to test physical support dependency polymorphically across ALL vanilla and modded blocks (zero hardcoded
     *    direction/instanceof attachment tables!).
     * 3. Strictly gates neighbor fluid/gravity/attachment reads through {@link SubjectiveWorldView#isKnownOrOpenSky}
     *    so opaque walls never leak unseen lava/water/gravel behind them.</p>
     */
    public static boolean isProtectedFromAutonomousBreak(
        ServerLevel level, @Nullable ServerPlayer bot, BlockPos pos, BlockState state
    ) {
        if (state.isAir()) return false;
        if (state.getDestroySpeed(level, pos) < 0.0f) return true; // Bedrock / Barrier / Portal frame
        if (bot != null && !CompatBridge.canBreakInClaim(bot, pos)) return true;

        if (isHardProtectedAsset(state)) return true;

        SubjectiveWorldView wv = (bot instanceof AgentPlayer ap && ap.getController() != null)
            ? ap.getController().getWorldView()
            : null;

        // 1. Observed Anti-Flood / Anti-Lava-Breach (strictly observed neighbors only — zero X-Ray!)
        for (Direction dir : new Direction[]{Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
            BlockPos adjPos = pos.relative(dir);
            if (wv != null && !wv.isKnownOrOpenSky(level, adjPos.getX(), adjPos.getY(), adjPos.getZ())) continue;
            FluidState fluid = level.getFluidState(adjPos);
            if (fluid.is(FluidTags.LAVA) || fluid.is(FluidTags.WATER)) {
                return true;
            }
        }

        // 2. Observed Anti-Collapse for gravity blocks directly above (zero X-Ray behind opaque ceilings!)
        BlockPos above = pos.above();
        if (wv == null || wv.isKnownOrOpenSky(level, above.getX(), above.getY(), above.getZ())) {
            BlockState aboveState = level.getBlockState(above);
            if (!aboveState.isAir() && aboveState.getBlock() instanceof FallingBlock) {
                return true;
            }
        }

        // 3. Engine-Polymorphic Physical Support Dependency via vanilla BlockState.canSurvive(SingleBlockAirView)
        SingleBlockAirView virtualAir = null;
        for (Direction dir : Direction.values()) {
            BlockPos adjPos = pos.relative(dir);
            if (wv != null && !wv.isKnownOrOpenSky(level, adjPos.getX(), adjPos.getY(), adjPos.getZ())) continue;
            BlockState adj = level.getBlockState(adjPos);
            if (adj.isAir()) continue;
            if (!isHardProtectedAsset(adj) && !adj.is(BlockTags.CLIMBABLE)) continue;
            if (virtualAir == null) virtualAir = new SingleBlockAirView(level, pos);
            if (!adj.canSurvive(virtualAir, adjPos)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Genuine irreplaceable, structural, functional, or redstone assets that autonomous actions must never break
     * or cause to detach. Deliberately excludes lone wilderness torches (zero-loss drops, not ownership anchors).
     */
    public static boolean isHardProtectedAsset(BlockState state) {
        if (state.isAir()) return false;
        Block b = state.getBlock();
        if (HIGH_VALUE_BLOCKS.contains(b)) return true;
        if (state.hasBlockEntity()) return true;
        return b instanceof BedBlock
            || b instanceof DoorBlock
            || state.is(BlockTags.PORTALS)
            || state.is(BlockTags.SHULKER_BOXES)
            || b instanceof RedStoneWireBlock
            || b instanceof DiodeBlock
            || b instanceof LanternBlock
            || b instanceof BaseRailBlock
            || b instanceof SignBlock
            || b instanceof FaceAttachedHorizontalDirectionalBlock
            || state.is(BlockTags.BUTTONS)
            || state.is(BlockTags.PRESSURE_PLATES)
            || state.is(BlockTags.CROPS)
            || state.is(BlockTags.BANNERS)
            || state.is(BlockTags.ALL_HANGING_SIGNS);
    }

    /** True for fragile fixtures easily washed away by water buckets or unsuitable as pillar/bridge materials. */
    public static boolean isFragileOrRedstoneFixture(BlockState state) {
        if (state.isAir()) return false;
        Block b = state.getBlock();
        return b instanceof TorchBlock
            || b instanceof CarpetBlock
            || isHardProtectedAsset(state);
    }

    /**
     * Zero-mutation read-only {@link LevelReader} view that substitutes {@code Blocks.AIR} at a single
     * candidate block {@code airPos}, allowing vanilla {@link BlockState#canSurvive} to evaluate exact
     * physical support dependencies for any vanilla or modded block without hardcoded attachment tables.
     */
    static final class SingleBlockAirView implements LevelReader {
        private final ServerLevel delegate;
        private final BlockPos airPos;

        SingleBlockAirView(ServerLevel delegate, BlockPos airPos) {
            this.delegate = delegate;
            this.airPos = airPos;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return pos.equals(airPos) ? Blocks.AIR.defaultBlockState() : delegate.getBlockState(pos);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return pos.equals(airPos) ? Fluids.EMPTY.defaultFluidState() : delegate.getFluidState(pos);
        }

        @Override
        @Nullable
        public BlockEntity getBlockEntity(BlockPos pos) {
            return pos.equals(airPos) ? null : delegate.getBlockEntity(pos);
        }

        @Override public @Nullable ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean load) { return delegate.getChunk(x, z, status, load); }
        @Override public boolean hasChunk(int x, int z) { return delegate.hasChunk(x, z); }
        @Override public int getHeight(Heightmap.Types type, int x, int z) { return delegate.getHeight(type, x, z); }
        @Override public int getSkyDarken() { return delegate.getSkyDarken(); }
        @Override public BiomeManager getBiomeManager() { return delegate.getBiomeManager(); }
        @Override public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) { return delegate.getUncachedNoiseBiome(x, y, z); }
        @Override public boolean isClientSide() { return delegate.isClientSide(); }
        @Override public int getSeaLevel() { return delegate.getSeaLevel(); }
        @Override public DimensionType dimensionType() { return delegate.dimensionType(); }
        @Override public RegistryAccess registryAccess() { return delegate.registryAccess(); }
        @Override public FeatureFlagSet enabledFeatures() { return delegate.enabledFeatures(); }
        @Override public float getShade(Direction dir, boolean shade) { return delegate.getShade(dir, shade); }
        @Override public LevelLightEngine getLightEngine() { return delegate.getLightEngine(); }
        @Override public WorldBorder getWorldBorder() { return delegate.getWorldBorder(); }
        @Override public List<VoxelShape> getEntityCollisions(@Nullable Entity entity, AABB box) { return delegate.getEntityCollisions(entity, box); }
        @Override public int getHeight() { return delegate.getHeight(); }
        @Override public int getMinY() { return delegate.getMinY(); }
    }

    public static void inspectBeforeBreak(Level level, BlockPos pos, BlockState state, @Nullable BlockEntity be, String reason) {
        String detail = describeSensitivity(state, be);
        if (detail == null) return;

        AuditEntry entry = new AuditEntry();
        entry.id = NEXT_ID.getAndIncrement();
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
        while (ENTRIES.size() > 200) {
            ENTRIES.remove(0);
        }
        saveAsync();
        LOGGER.warn("[LuminaAgent] Sensitive block broken by {}: {} at ({},{},{}) - {}",
            AgentConfig.get().botName, entry.blockId, entry.x, entry.y, entry.z, entry.summary);
    }

    @Nullable
    public static String describeSensitivity(BlockState state, @Nullable BlockEntity be) {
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
        if (count > 0) saveAsync();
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
