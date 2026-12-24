package com.lumina.agent;

import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import org.jetbrains.annotations.Nullable;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

/**
 * In-process virtual connection for the server-side AgentPlayer.
 * Backed by a Netty EmbeddedChannel so Connection.channel is always valid,
 * while absorbing outbound packets silently with zero network overhead.
 */
public final class FakeClientConnection extends Connection {
    private boolean open = true;
    // Must be a resolved InetSocketAddress (non-null InetAddress) for EasyAuth's InetAddresses.toAddrString()
    private final SocketAddress virtualAddr = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    private final EmbeddedChannel embeddedChannel;

    public FakeClientConnection() {
        super(PacketFlow.SERVERBOUND);
        this.embeddedChannel = new EmbeddedChannel(this);
    }

    @Override
    public boolean isConnected() {
        return this.open;
    }

    @Override
    public SocketAddress getRemoteAddress() {
        return this.virtualAddr;
    }

    @Override
    public String getLoggableAddress(boolean logIps) {
        return "127.0.0.1:0";
    }

    @Override
    public boolean isMemoryConnection() {
        return true;
    }

    @Override
    public void send(Packet<?> packet) {
        // Virtual connection: discard clientbound packets
    }

    @Override
    public void send(Packet<?> packet, @Nullable PacketSendListener listener) {
        if (listener != null) {
            listener.onSuccess();
        }
    }

    @Override
    public void send(Packet<?> packet, @Nullable PacketSendListener listener, boolean flush) {
        if (listener != null) {
            listener.onSuccess();
        }
    }

    @Override
    public <T extends PacketListener> void setupInboundProtocol(ProtocolInfo<T> protocolInfo, T packetListener) {
        // No-op for virtual in-memory connection
    }

    @Override
    public void setupOutboundProtocol(ProtocolInfo<?> protocolInfo) {
        // No-op for virtual in-memory connection
    }

    @Override
    public void flushChannel() {
        // No-op for virtual in-memory connection
    }

    @Override
    public void tick() {
        // No Netty channel flush required
    }

    @Override
    public void disconnect(Component reason) {
        this.open = false;
    }

    @Override
    public void handleDisconnection() {
        this.open = false;
    }

    public void closeVirtual() {
        this.open = false;
        try {
            this.embeddedChannel.close();
        } catch (Exception ignored) {}
    }
}
