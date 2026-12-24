package com.lumina.agent;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;

import java.util.Set;

/**
 * Admin-only /fish command suite for managing Deepseek (wake/sleep/auto/status/tp/motion/audit/ask).
 */
public final class AgentCommands {
    private AgentCommands() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("fish")
            .requires(src -> src.hasPermission(2))
            .then(Commands.literal("wake").executes(ctx -> {
                ServerPlayer sender = ctx.getSource().getPlayer();
                AgentLifecycleManager.setMode(ctx.getSource().getServer(), AgentLifecycleManager.Mode.FORCED_AWAKE);
                if (sender != null && AgentLifecycleManager.getBot() == null) {
                    AgentLifecycleManager.spawn(ctx.getSource().getServer(), sender);
                }
                ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 已手动唤醒并锁定在线。").withStyle(ChatFormatting.GREEN), false);
                return 1;
            }))
            .then(Commands.literal("sleep").executes(ctx -> {
                AgentLifecycleManager.setMode(ctx.getSource().getServer(), AgentLifecycleManager.Mode.FORCED_SLEEP);
                ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 已强制休眠退服。").withStyle(ChatFormatting.YELLOW), false);
                return 1;
            }))
            .then(Commands.literal("auto").executes(ctx -> {
                AgentLifecycleManager.setMode(ctx.getSource().getServer(), AgentLifecycleManager.Mode.AUTO);
                ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 已恢复自动伴随模式（无人静默 / 有人唤醒）。").withStyle(ChatFormatting.AQUA), false);
                return 1;
            }))
            .then(Commands.literal("status").executes(ctx -> {
                AgentPlayer bot = AgentLifecycleManager.getBot();
                String status = bot != null
                    ? String.format("在线 | 坐标=(%d,%d,%d) | HP=%.1f | 模式=%s | 目标=%s | 碰撞箱=%.2fx%.2f | 大脑连接=%d | 待审敏感破坏=%d",
                        bot.blockPosition().getX(), bot.blockPosition().getY(), bot.blockPosition().getZ(),
                        bot.getHealth(), bot.gameMode.getGameModeForPlayer().getName(),
                        bot.getController().getGoalName(),
                        bot.getBbWidth(), bot.getBbHeight(),
                        BridgeServer.getConnectedBrainCount(),
                        SensitiveAuditManager.getUnreviewed().size())
                    : String.format("休眠中 | 生命周期模式=%s | 大脑连接=%d | 待审敏感破坏=%d",
                        AgentLifecycleManager.getMode().name(),
                        BridgeServer.getConnectedBrainCount(),
                        SensitiveAuditManager.getUnreviewed().size());
                ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] " + status).withStyle(ChatFormatting.AQUA), false);
                return 1;
            }))
            .then(Commands.literal("tp").executes(ctx -> {
                ServerPlayer admin = ctx.getSource().getPlayerOrException();
                AgentPlayer bot = AgentLifecycleManager.getBot();
                if (bot == null) {
                    AgentLifecycleManager.spawn(ctx.getSource().getServer(), admin);
                    ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 已在你身边唤醒。").withStyle(ChatFormatting.GREEN), false);
                    return 1;
                }
                bot.teleportTo(admin.serverLevel(), admin.getX() + 1.2, admin.getY(), admin.getZ() + 1.2,
                    Set.of(), admin.getYRot(), 0f, true);
                ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 已传送至你身边。").withStyle(ChatFormatting.GREEN), false);
                return 1;
            }))
            .then(Commands.literal("gamemode")
                .then(Commands.argument("mode", StringArgumentType.word()).executes(ctx -> {
                    AgentPlayer bot = AgentLifecycleManager.getBot();
                    if (bot == null) {
                        ctx.getSource().sendFailure(Component.literal("[Deepseek] 当前休眠中。"));
                        return 0;
                    }
                    String m = StringArgumentType.getString(ctx, "mode");
                    GameType gm = "creative".equalsIgnoreCase(m) ? GameType.CREATIVE : GameType.SURVIVAL;
                    bot.setGameMode(gm);
                    ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 模式已切换为 " + gm.getName()).withStyle(ChatFormatting.GREEN), false);
                    return 1;
                })))
            .then(Commands.literal("goto")
                .then(Commands.argument("x", IntegerArgumentType.integer())
                    .then(Commands.argument("y", IntegerArgumentType.integer())
                        .then(Commands.argument("z", IntegerArgumentType.integer()).executes(ctx -> {
                            AgentPlayer bot = AgentLifecycleManager.getBot();
                            if (bot == null) {
                                ctx.getSource().sendFailure(Component.literal("[Deepseek] 当前休眠中。"));
                                return 0;
                            }
                            BlockPos pos = new BlockPos(
                                IntegerArgumentType.getInteger(ctx, "x"),
                                IntegerArgumentType.getInteger(ctx, "y"),
                                IntegerArgumentType.getInteger(ctx, "z")
                            );
                            bot.getController().setGoto(pos, 1.5, "admin_goto");
                            ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 开始前往 " + pos.toShortString()).withStyle(ChatFormatting.AQUA), false);
                            return 1;
                        })))))
            .then(Commands.literal("pillar")
                .then(Commands.argument("height", IntegerArgumentType.integer(1, 16)).executes(ctx -> {
                    AgentPlayer bot = AgentLifecycleManager.getBot();
                    if (bot == null) {
                        ctx.getSource().sendFailure(Component.literal("[Deepseek] 当前休眠中。"));
                        return 0;
                    }
                    int h = IntegerArgumentType.getInteger(ctx, "height");
                    bot.getController().setPillarUp(h, null, "admin_pillar");
                    ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 开始垫高 " + h + " 格。").withStyle(ChatFormatting.AQUA), false);
                    return 1;
                })))
            .then(Commands.literal("stop").executes(ctx -> {
                AgentPlayer bot = AgentLifecycleManager.getBot();
                if (bot != null) bot.getController().stopAll("admin_stop");
                ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 已停止当前动作。").withStyle(ChatFormatting.YELLOW), false);
                return 1;
            }))
            .then(Commands.literal("dropall").executes(ctx -> {
                AgentPlayer bot = AgentLifecycleManager.getBot();
                if (bot == null) {
                    ctx.getSource().sendFailure(Component.literal("[Deepseek] 当前休眠中。"));
                    return 0;
                }
                int n = InventoryManager.dropItems(bot, "", java.util.List.of(), true);
                ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 已丢出全部背包与装备（共 " + n + " 格）。").withStyle(ChatFormatting.GREEN), false);
                return 1;
            }))
            .then(Commands.literal("say")
                .then(Commands.argument("text", StringArgumentType.greedyString()).executes(ctx -> {
                    AgentLifecycleManager.broadcastBotChat(ctx.getSource().getServer(), StringArgumentType.getString(ctx, "text"));
                    return 1;
                })))
            .then(Commands.literal("ask")
                .then(Commands.argument("prompt", StringArgumentType.greedyString()).executes(ctx -> {
                    ServerPlayer admin = ctx.getSource().getPlayerOrException();
                    String prompt = StringArgumentType.getString(ctx, "prompt");
                    BridgeServer.emitChatEvent(admin, prompt, true);
                    ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek] 已作为管理员指令下发给大脑。").withStyle(ChatFormatting.GRAY), false);
                    return 1;
                })))
            .then(Commands.literal("audit")
                .executes(ctx -> {
                    SensitiveAuditManager.sendAuditList(ctx.getSource().getPlayerOrException());
                    return 1;
                })
                .then(Commands.literal("list").executes(ctx -> {
                    SensitiveAuditManager.sendAuditList(ctx.getSource().getPlayerOrException());
                    return 1;
                }))
                .then(Commands.literal("clear").executes(ctx -> {
                    int n = SensitiveAuditManager.markAllReviewed();
                    ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek 审计] 已将 " + n + " 条记录标为已审。").withStyle(ChatFormatting.GREEN), false);
                    return 1;
                }))
                .then(Commands.literal("tp")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1)).executes(ctx -> {
                        ServerPlayer admin = ctx.getSource().getPlayerOrException();
                        int id = IntegerArgumentType.getInteger(ctx, "id");
                        SensitiveAuditManager.AuditEntry entry = SensitiveAuditManager.findById(id);
                        if (entry == null) {
                            ctx.getSource().sendFailure(Component.literal("[Deepseek 审计] 未找到记录 #" + id));
                            return 0;
                        }
                        ResourceLocation dimLoc = ResourceLocation.tryParse(entry.dimension);
                        ServerLevel lvl = dimLoc != null
                            ? ctx.getSource().getServer().getLevel(ResourceKey.create(Registries.DIMENSION, dimLoc))
                            : admin.serverLevel();
                        if (lvl == null) lvl = admin.serverLevel();
                        admin.teleportTo(lvl, entry.x + 0.5, entry.y + 1.0, entry.z + 0.5, Set.of(), admin.getYRot(), admin.getXRot(), true);
                        ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek 审计] 已传送至 #" + id + " 现场 (" + entry.x + "," + entry.y + "," + entry.z + ")").withStyle(ChatFormatting.AQUA), false);
                        return 1;
                    }))))
        );
    }
}
