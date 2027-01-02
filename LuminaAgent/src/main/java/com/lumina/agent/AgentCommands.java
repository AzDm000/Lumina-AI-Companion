package com.lumina.agent;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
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

import java.util.List;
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
                boolean ok = AgentLifecycleManager.getBot() != null
                    || AgentLifecycleManager.spawn(ctx.getSource().getServer(), sender);
                if (!ok) {
                    ctx.getSource().sendFailure(Component.literal("[Deepseek] 唤醒失败，请查看服务端日志。"));
                    return 0;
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
            .then(Commands.literal("relocate")
                .executes(ctx -> {
                    AgentPlayer bot = AgentLifecycleManager.getBot();
                    if (bot == null) {
                        ctx.getSource().sendFailure(Component.literal("[Deepseek] 当前休眠中，无法执行搬家任务。"));
                        return 0;
                    }
                    String res = bot.getController().getHomesteadManager().startRelocation(bot, null, "管理员指令 /fish relocate 自动重新选址搬家");
                    ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek 搬家] 已启动四阶段自主迁址任务 (" + res + ")，将先建新基地再分趟搬空旧箱并无痕拆除旧屋。").withStyle(ChatFormatting.GREEN), false);
                    return 1;
                })
                .then(Commands.argument("x", IntegerArgumentType.integer())
                    .then(Commands.argument("y", IntegerArgumentType.integer())
                        .then(Commands.argument("z", IntegerArgumentType.integer()).executes(ctx -> {
                            AgentPlayer bot = AgentLifecycleManager.getBot();
                            if (bot == null) {
                                ctx.getSource().sendFailure(Component.literal("[Deepseek] 当前休眠中，无法执行搬家任务。"));
                                return 0;
                            }
                            BlockPos hint = new BlockPos(
                                IntegerArgumentType.getInteger(ctx, "x"),
                                IntegerArgumentType.getInteger(ctx, "y"),
                                IntegerArgumentType.getInteger(ctx, "z")
                            );
                            String res = bot.getController().getHomesteadManager().startRelocation(bot, hint, "管理员指定新址附近搬家 " + hint.toShortString());
                            ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek 搬家] 已启动向 " + hint.toShortString() + " 附近的四阶段搬家迁移 (" + res + ")。").withStyle(ChatFormatting.GREEN), false);
                            return 1;
                        })))))
            .then(Commands.literal("autonomy").executes(ctx -> {
                AgentPlayer bot = AgentLifecycleManager.getBot();
                ctx.getSource().sendSuccess(() -> Component.literal("[Deepseek 基地&L3账本] " + HomesteadManager.forBot(bot).describeStatus()).withStyle(ChatFormatting.AQUA), false);
                if (bot != null) {
                    var frontier = bot.getController().getAutonomyEngine().evaluateFrontier(bot.serverLevel(), bot);
                    ctx.getSource().sendSuccess(() -> Component.literal(" 当前活跃自治项目: " + bot.getController().getAutonomyEngine().describeActiveProject()).withStyle(ChatFormatting.GOLD), false);
                    for (var opt : frontier) {
                        ctx.getSource().sendSuccess(() -> Component.literal(
                            String.format("  - [%.2f] %s (%s)", opt.utility(), opt.id(), opt.title())
                        ).withStyle(ChatFormatting.GRAY), false);
                    }
                }
                return 1;
            }))
            .then(Commands.literal("probe").executes(ctx -> {
                List<String> events = AgentTelemetryProbe.recentEvents(15);
                ctx.getSource().sendSuccess(
                    () -> Component.literal("[Deepseek Probe] " + AgentTelemetryProbe.summaryHeader()).withStyle(ChatFormatting.GOLD),
                    false
                );
                if (events.isEmpty()) {
                    ctx.getSource().sendSuccess(() -> Component.literal(" (暂无诊断探针事件)").withStyle(ChatFormatting.GRAY), false);
                } else {
                    for (String ev : events) {
                        ctx.getSource().sendSuccess(() -> Component.literal(" " + ev).withStyle(ChatFormatting.GRAY), false);
                    }
                }
                return 1;
            }))
            .then(homeCommand())
        );
    }

    private static LiteralArgumentBuilder<CommandSourceStack> homeCommand() {
        return Commands.literal("home")
            .then(Commands.literal("list").executes(AgentCommands::listHomes))
            .then(Commands.literal("clear").executes(AgentCommands::clearHomes))
            .then(Commands.literal("debug").executes(AgentCommands::debugHome))
            .then(Commands.literal("remove")
                .then(Commands.argument("name", StringArgumentType.word()).executes(AgentCommands::removeHome)))
            .then(Commands.literal("tp")
                .then(Commands.argument("name", StringArgumentType.word()).executes(AgentCommands::tpHome)))
            .then(Commands.literal("add")
                .then(Commands.argument("name", StringArgumentType.word())
                    .executes(ctx -> addHomeFromAdmin(
                        ctx, HomeGravityField.DEFAULT_RADIUS, HomeGravityField.DEFAULT_WEIGHT))
                    .then(Commands.argument("radius", DoubleArgumentType.doubleArg(4.0, 128.0))
                        .executes(ctx -> addHomeFromAdmin(
                            ctx,
                            DoubleArgumentType.getDouble(ctx, "radius"),
                            HomeGravityField.DEFAULT_WEIGHT
                        ))
                        .then(Commands.argument("weight", DoubleArgumentType.doubleArg(0.2, 5.0))
                            .executes(ctx -> addHomeFromAdmin(
                                ctx,
                                DoubleArgumentType.getDouble(ctx, "radius"),
                                DoubleArgumentType.getDouble(ctx, "weight")
                            ))))
                    .then(Commands.literal("at")
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                            .then(Commands.argument("y", IntegerArgumentType.integer())
                                .then(Commands.argument("z", IntegerArgumentType.integer())
                                    .executes(ctx -> addHomeAt(
                                        ctx, HomeGravityField.DEFAULT_RADIUS, HomeGravityField.DEFAULT_WEIGHT))
                                    .then(Commands.argument("radius", DoubleArgumentType.doubleArg(4.0, 128.0))
                                        .executes(ctx -> addHomeAt(
                                            ctx,
                                            DoubleArgumentType.getDouble(ctx, "radius"),
                                            HomeGravityField.DEFAULT_WEIGHT
                                        ))
                                        .then(Commands.argument("weight", DoubleArgumentType.doubleArg(0.2, 5.0))
                                            .executes(ctx -> addHomeAt(
                                                ctx,
                                                DoubleArgumentType.getDouble(ctx, "radius"),
                                                DoubleArgumentType.getDouble(ctx, "weight")
                                            ))))))))));
    }

    private static String sourceDimKey(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer admin = ctx.getSource().getPlayer();
        ServerLevel level = admin != null ? admin.serverLevel() : ctx.getSource().getServer().overworld();
        return level.dimension().location().toString();
    }

    private static int listHomes(CommandContext<CommandSourceStack> ctx) {
        String dimKey = HomeGravityField.OVERWORLD_DIM;
        List<AgentConfig.HomeNode> homes = HomeGravityField.list(dimKey);
        if (homes.isEmpty()) {
            ctx.getSource().sendSuccess(
                () -> Component.literal("[Deepseek Home] 主世界 (" + dimKey + ") 没有配置家节点。").withStyle(ChatFormatting.YELLOW),
                false
            );
            return 1;
        }
        AgentPlayer bot = AgentLifecycleManager.getBot();
        boolean sameDim = bot != null
            && bot.serverLevel().dimension().location().toString().equals(dimKey);
        ctx.getSource().sendSuccess(
            () -> Component.literal("[Deepseek Home] 主世界 (" + dimKey + ") 共 " + homes.size() + " 个节点：").withStyle(ChatFormatting.AQUA),
            false
        );
        for (AgentConfig.HomeNode home : homes) {
            String line = String.format(" - %s @ (%d,%d,%d) r=%.1f w=%.2f",
                home.name, home.x, home.y, home.z, home.radius, home.weight);
            if (sameDim) {
                double dx = bot.getX() - (home.x + 0.5);
                double dz = bot.getZ() - (home.z + 0.5);
                line += String.format(" dist=%.1f", Math.sqrt(dx * dx + dz * dz));
            }
            final String text = line;
            ctx.getSource().sendSuccess(() -> Component.literal(text).withStyle(ChatFormatting.GRAY), false);
        }
        return 1;
    }

    private static int addHomeFromAdmin(CommandContext<CommandSourceStack> ctx, double radius, double weight) {
        ServerPlayer admin = ctx.getSource().getPlayer();
        if (admin == null) {
            ctx.getSource().sendFailure(Component.literal("[Deepseek Home] 需要玩家执行该子命令。"));
            return 0;
        }
        String name = StringArgumentType.getString(ctx, "name");
        String dimKey = admin.serverLevel().dimension().location().toString();
        if (!HomeGravityField.OVERWORLD_DIM.equals(dimKey)) {
            ctx.getSource().sendFailure(Component.literal("[Deepseek Home] 家节点严格仅限主世界 (minecraft:overworld)！"));
            return 0;
        }
        BlockPos pos = admin.blockPosition();
        HomeGravityField.upsert(dimKey, name, pos, radius, weight);
        ctx.getSource().sendSuccess(
            () -> Component.literal(String.format(
                "[Deepseek Home] 已保存 %s @ (%d,%d,%d) dim=%s r=%.1f w=%.2f",
                name, pos.getX(), pos.getY(), pos.getZ(), dimKey, radius, weight
            )).withStyle(ChatFormatting.GREEN),
            false
        );
        return 1;
    }

    private static int addHomeAt(CommandContext<CommandSourceStack> ctx, double radius, double weight) {
        String name = StringArgumentType.getString(ctx, "name");
        int x = IntegerArgumentType.getInteger(ctx, "x");
        int y = IntegerArgumentType.getInteger(ctx, "y");
        int z = IntegerArgumentType.getInteger(ctx, "z");
        String dimKey = sourceDimKey(ctx);
        if (!HomeGravityField.OVERWORLD_DIM.equals(dimKey)) {
            ctx.getSource().sendFailure(Component.literal("[Deepseek Home] 家节点严格仅限主世界 (minecraft:overworld)！"));
            return 0;
        }
        BlockPos pos = new BlockPos(x, y, z);
        HomeGravityField.upsert(dimKey, name, pos, radius, weight);
        ctx.getSource().sendSuccess(
            () -> Component.literal(String.format(
                "[Deepseek Home] 已保存 %s @ (%d,%d,%d) dim=%s r=%.1f w=%.2f",
                name, x, y, z, dimKey, radius, weight
            )).withStyle(ChatFormatting.GREEN),
            false
        );
        return 1;
    }

    private static int removeHome(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "name");
        String dimKey = HomeGravityField.primaryHomeDim();
        if (!HomeGravityField.remove(dimKey, name)) {
            ctx.getSource().sendFailure(Component.literal("[Deepseek Home] 未找到节点：" + name));
            return 0;
        }
        ctx.getSource().sendSuccess(
            () -> Component.literal("[Deepseek Home] 已删除 " + name + "（" + dimKey + "）。").withStyle(ChatFormatting.YELLOW),
            false
        );
        return 1;
    }

    private static int clearHomes(CommandContext<CommandSourceStack> ctx) {
        String dimKey = HomeGravityField.primaryHomeDim();
        int count = HomeGravityField.clear(dimKey);
        ctx.getSource().sendSuccess(
            () -> Component.literal("[Deepseek Home] 已清空 " + dimKey + " 的 " + count + " 个家节点。").withStyle(ChatFormatting.YELLOW),
            false
        );
        return 1;
    }

    private static int tpHome(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer admin = ctx.getSource().getPlayer();
        if (admin == null) {
            ctx.getSource().sendFailure(Component.literal("[Deepseek Home] 需要玩家执行该子命令。"));
            return 0;
        }
        String name = StringArgumentType.getString(ctx, "name");
        AgentConfig.HomeNode home = HomeGravityField.find(HomeGravityField.OVERWORLD_DIM, name);
        if (home == null) {
            ctx.getSource().sendFailure(Component.literal("[Deepseek Home] 主世界未找到节点：" + name));
            return 0;
        }
        admin.teleportTo(ctx.getSource().getServer().overworld(), home.x + 0.5, home.y, home.z + 0.5,
            Set.of(), admin.getYRot(), 0.0f, true);
        ctx.getSource().sendSuccess(
            () -> Component.literal("[Deepseek Home] 已传送至 " + name + " @ ("
                + home.x + "," + home.y + "," + home.z + ")").withStyle(ChatFormatting.AQUA),
            false
        );
        return 1;
    }

    private static int debugHome(CommandContext<CommandSourceStack> ctx) {
        AgentPlayer bot = AgentLifecycleManager.getBot();
        if (bot == null) {
            ctx.getSource().sendFailure(Component.literal("[Deepseek Home] Bot 当前休眠中。"));
            return 0;
        }
        String dimKey = bot.serverLevel().dimension().location().toString();
        HomeGravityField.GravitySample sample = bot.getController().getCurrentGravitySample();
        int awayTicks = bot.getController().getAwayFromHomeTicks();
        String dominant = sample.dominantHomeName() == null ? "none" : sample.dominantHomeName();
        String yawText = "n/a";
        double towardMultiplier = 1.0;
        double awayMultiplier = 1.0;
        if (sample.pullStrength() >= 1e-4) {
            double yaw = Math.toDegrees(Math.atan2(sample.dirZ(), sample.dirX())) - 90.0;
            yawText = String.format("%.1f", yaw);
            towardMultiplier = HomeGravityField.sectorMultiplier(sample, sample.dirX(), sample.dirZ());
            awayMultiplier = HomeGravityField.sectorMultiplier(sample, -sample.dirX(), -sample.dirZ());
        }
        String message = String.format(
            "[Deepseek Home] dim=%s inAnyComfortZone=%s nonHomeDim=%s mood=%.2f awayTicks=%d nearestDist=%.1f pull=%.3f dominant=%s gravityYaw=%s multToward=%.2f multAway=%.2f",
            dimKey, sample.inAnyComfortZone(), sample.inNonHomeDimension(), sample.moodWanderlust(),
            awayTicks, sample.nearestDist(),
            sample.pullStrength(), dominant, yawText, towardMultiplier, awayMultiplier
        );
        ctx.getSource().sendSuccess(() -> Component.literal(message).withStyle(ChatFormatting.AQUA), false);
        return 1;
    }
}
