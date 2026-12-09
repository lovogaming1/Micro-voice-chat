package dev.phonevoice;

import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Accepts one WebSocket per player; the token in the URL decides which player it is. */
class VoiceSocketServer extends WebSocketServer {

    private final PhoneVoicePlugin plugin;
    private final Map<UUID, WebSocket> conns = new ConcurrentHashMap<>();

    VoiceSocketServer(PhoneVoicePlugin plugin, InetSocketAddress addr) {
        super(addr);
        this.plugin = plugin;
    }

    boolean isConnected(UUID id) {
        return conns.containsKey(id);
    }

    void disconnect(UUID id) {
        WebSocket c = conns.remove(id);
        if (c != null) c.close(1000, "player left");
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        String token = queryParam(handshake.getResourceDescriptor(), "t");
        UUID id = token == null ? null : plugin.resolveToken(token);
        if (id == null) {
            conn.close(1008, "invalid token");
            return;
        }
        conn.setAttachment(id);
        WebSocket old = conns.put(id, conn);
        if (old != null && old != conn) old.close(1000, "replaced by a new connection");
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        UUID id = conn.getAttachment();
        if (id != null) conns.remove(id, conn);
    }

    @Override
    public void onMessage(WebSocket conn, ByteBuffer message) {
        UUID id = conn.getAttachment();
        if (id == null) return;
        byte[] data = new byte[message.remaining()];
        message.get(data);
        plugin.relay(id, data);
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        // text frames are ignored (could be used for mute/ping later)
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        plugin.getLogger().warning("Voice socket error: " + ex);
    }

    @Override
    public void onStart() {
        plugin.getLogger().info("Voice WebSocket listening on port " + getPort());
    }

    private static String queryParam(String descriptor, String key) {
        if (descriptor == null) return null;
        int q = descriptor.indexOf('?');
        if (q < 0) return null;
        for (String part : descriptor.substring(q + 1).split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equals(key)) return part.substring(eq + 1);
        }
        return null;
    }
}
