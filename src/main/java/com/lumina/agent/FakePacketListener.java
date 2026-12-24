package com.lumina.agent;

import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.jetbrains.annotations.Nullable;

/**
 * Lightweight packet listener for the server-side AgentPlayer.
 * Avoids keep-alive timeout kicks while keeping ServerPlayer fully compatible with vanilla and Fabric mods.
 */
public final class FakePacketListener extends ServerGamePacketListenerImpl {
    public FakePacketListener(MinecraftServer server, Connection connection, ServerPlayer player, CommonListenerCookie cookie) {
        super(server, connection, player, cookie);
    }

    @Override
    public void send(Packet<?> packet) {
        // No-op for virtual player
    }

    @Override
    public void send(Packet<?> packet, @Nullable PacketSendListener listener) {
        if (listener != null) {
            listener.onSuccess();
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
