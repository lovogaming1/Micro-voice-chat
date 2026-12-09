package dev.phonevoice;

import com.sun.net.httpserver.HttpServer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PhoneVoicePlugin extends JavaPlugin implements Listener, PluginMessageListener, CommandExecutor {

    /** server -> mod: one audio frame from a speaker (see PROTOCOL.md) */
    public static final String CH_AUDIO = "phonevoice:audio";
    /** mod -> server: "I have the mod installed" handshake */
    public static final String CH_HELLO = "phonevoice:hello";

    private static final int MAX_FRAME = 1400;

    private final SecureRandom random = new SecureRandom();
    private final Map<String, UUID> tokens = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> seqs = new ConcurrentHashMap<>();
    private final Set<UUID> moddedPlayers = ConcurrentHashMap.newKeySet();

    private HttpServer http;
    private ExecutorService httpPool;
    private VoiceSocketServer ws;
    private byte[] pageBytes;
    private double hearDistSq;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        hearDistSq = Math.pow(getConfig().getDouble("hear-distance", 48), 2);

        try (InputStream in = getResource("web/index.html")) {
            pageBytes = in.readAllBytes();
        } catch (IOException | NullPointerException e) {
            getLogger().severe("Could not load web/index.html: " + e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        getServer().getMessenger().registerOutgoingPluginChannel(this, CH_AUDIO);
        getServer().getMessenger().registerIncomingPluginChannel(this, CH_HELLO, this);
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("phonevoice").setExecutor(this);

        try {
            startServers();
        } catch (IOException e) {
            getLogger().severe("Could not start voice servers: " + e);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        if (ws != null) {
            try { ws.stop(500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        if (http != null) http.stop(0);
        if (httpPool != null) httpPool.shutdownNow();
        getServer().getMessenger().unregisterOutgoingPluginChannel(this);
        getServer().getMessenger().unregisterIncomingPluginChannel(this);
    }

    private void startServers() throws IOException {
        String bind = getConfig().getString("bind-address", "0.0.0.0");

        http = HttpServer.create(new InetSocketAddress(bind, getConfig().getInt("http-port", 8080)), 0);
        http.createContext("/", exchange -> {
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.getResponseHeaders().add("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, pageBytes.length);
            exchange.getResponseBody().write(pageBytes);
            exchange.close();
        });
        httpPool = Executors.newFixedThreadPool(2);
        http.setExecutor(httpPool);
        http.start();

        ws = new VoiceSocketServer(this, new InetSocketAddress(bind, getConfig().getInt("ws-port", 8081)));
        ws.setReuseAddr(true);
        ws.start();
    }

    // ---------------------------------------------------------------- tokens

    private String createToken(UUID player) {
        tokens.values().removeIf(player::equals); // one active link per player
        byte[] raw = new byte[18];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        tokens.put(token, player);
        return token;
    }

    UUID resolveToken(String token) {
        return tokens.get(token);
    }

    // ------------------------------------------------------------- commands

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Players only.");
            return true;
        }
        String sub = args.length > 0 ? args[0].toLowerCase() : "link";

        if (sub.equals("status")) {
            p.sendMessage(Component.text("Mod installed: " + moddedPlayers.contains(p.getUniqueId())
                    + " | Phone connected: " + ws.isConnected(p.getUniqueId()), NamedTextColor.YELLOW));
            return true;
        }

        String token = createToken(p.getUniqueId());
        String base = getConfig().getString("public-http-url", "").replaceAll("/+$", "");
        String wsUrl = getConfig().getString("public-ws-url", "");
        String url = base + "/?t=" + token + "&ws=" + URLEncoder.encode(wsUrl, StandardCharsets.UTF_8);

        p.sendMessage(Component.text("Open this link on your phone: ", NamedTextColor.GREEN)
                .append(Component.text("[click / copy]", NamedTextColor.AQUA)
                        .clickEvent(ClickEvent.copyToClipboard(url))));
        p.sendMessage(Component.text("Keep the link private - it is your voice login.", NamedTextColor.GRAY));
        return true;
    }

    // -------------------------------------------------------------- events

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (CH_HELLO.equals(channel)) {
            moddedPlayers.add(player.getUniqueId());
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        moddedPlayers.remove(id);
        seqs.remove(id);
        tokens.values().removeIf(id::equals);
        if (ws != null) ws.disconnect(id);
    }

    // --------------------------------------------------------------- relay

    /** Called from the WebSocket thread with one frame: [codec byte][payload]. */
    void relay(UUID speakerId, byte[] frame) {
        if (frame.length < 2 || frame.length > MAX_FRAME) return;

        Bukkit.getScheduler().runTask(this, () -> {
            Player speaker = Bukkit.getPlayer(speakerId);
            if (speaker == null || !speaker.isOnline()) return;

            Location at = speaker.getEyeLocation();
            int seq = seqs.merge(speakerId, 1, Integer::sum);

            ByteBuffer buf = ByteBuffer.allocate(16 + 4 + 12 + frame.length);
            buf.putLong(speakerId.getMostSignificantBits());
            buf.putLong(speakerId.getLeastSignificantBits());
            buf.putInt(seq);
            buf.putFloat((float) at.getX());
            buf.putFloat((float) at.getY());
            buf.putFloat((float) at.getZ());
            buf.put(frame);
            byte[] packet = buf.array();

            for (Player listener : speaker.getWorld().getPlayers()) {
                if (listener == speaker) continue;
                if (!moddedPlayers.contains(listener.getUniqueId())) continue;
                if (listener.getLocation().distanceSquared(at) > hearDistSq) continue;
                listener.sendPluginMessage(this, CH_AUDIO, packet);
            }
        });
    }
}
