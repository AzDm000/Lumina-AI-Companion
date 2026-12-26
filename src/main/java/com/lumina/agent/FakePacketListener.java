package com.lumina.agent;

import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Virtual-Client Loopback Packet Listener for AgentPlayer (v2.1.1):
 * Instead of silently discarding clientbound packets like a naive dummy entity, this listener
 * emulates a real Minecraft client's core physics & state reception:
 * - ClientboundSetEntityMotionPacket -> restores real vanilla PvP/Mob knockback (Player.attack wipes server velocity!);
 * - ClientboundExplodePacket -> restores real TNT/Creeper/Wind-Charge explosion knockback;
 * - ClientboundPlayerPositionPacket -> acknowledges authoritative /tp / portal / pearl teleports so passive-push
 *   detection NEVER mistakes an admin /tp for being pushed 300 blocks!
 */
public final class FakePacketListener extends ServerGamePacketListenerImpl {
    public FakePacketListener(MinecraftServer server, Connection connection, ServerPlayer player, CommonListenerCookie cookie) {
        super(server, connection, player, cookie);
    }

    @Override
    public void send(Packet<?> packet) {
        handleVirtualClientPacket(packet);
    }

    @Override
    public void send(Packet<?> packet, @Nullable PacketSendListener listener) {
        handleVirtualClientPacket(packet);
        if (listener != null) {
            listener.onSuccess();
        }
    }

    private void handleVirtualClientPacket(Packet<?> packet) {
        if (!(this.player instanceof AgentPlayer agent)) return;
        if (packet instanceof ClientboundSetEntityMotionPacket motionPkt) {
            if (motionPkt.getId() == agent.getId() && !agent.isApplyingLoopedMotion()) {
                agent.enqueueClientMotionPacket(new Vec3(motionPkt.getXa(), motionPkt.getYa(), motionPkt.getZa()));
            }
        } else if (packet instanceof ClientboundExplodePacket explodePkt) {
            explodePkt.playerKnockback().ifPresent(agent::enqueueClientImpulseAdd);
        } else if (packet instanceof ClientboundPlayerPositionPacket) {
            agent.onServerTeleportPacket();
        }
    }

    @Override
    public void tick() {
        // Keep connection alive without keep-alive timeouts or client movement packet checks
    }

    @Override
    public void disconnect(DisconnectionDetails details) {
        // Managed by AgentLifecycleManager
    }

    @Override
    public void disconnect(Component reason) {
        // Managed by AgentLifecycleManager
    }
}
