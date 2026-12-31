package ru.block.panel;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class BlockPanel extends JavaPlugin implements Listener {
    private static final int[] SHUTDOWN_NOTICES = {240, 180, 120, 60, 30, 10, 5, 3, 2, 1};

    private HttpServer http;
    private YamlConfiguration data;
    private File dataFile;
    private Path panelSettingsFile;
    private Path serverPropertiesFile;
    private Path sharedPlayersFile;
    private String apiToken = "";
    private BukkitTask shutdownTask;
    private volatile long shutdownAtMillis;
    private int shutdownNoticeIndex;

    private final Map<UUID, PermissionAttachment> attachments = new ConcurrentHashMap<>();
    private final Set<String> moderatorPermissions = Set.of(
            "minecraft.command.kick",
            "bukkit.command.kick",
            "minecraft.command.ban",
            "minecraft.command.pardon",
            "minecraft.command.teleport",
            "minecraft.command.tp"
    );

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "players.yml");
        Path serverRoot = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        panelSettingsFile = serverRoot.resolve("panel-settings.properties");
        serverPropertiesFile = serverRoot.resolve("server.properties");
        sharedPlayersFile = serverRoot.resolve("panel-players.properties");

        if (!getDataFolder().exists()) {
            getDataFolder().mkdirs();
        }
        data = YamlConfiguration.loadConfiguration(dataFile);
        loadSharedPlayers();
        applySavedChunkSettings();

        getServer().getPluginManager().registerEvents(this, this);
        for (Player player : Bukkit.getOnlinePlayers()) {
            applyRole(player);
        }

        apiToken = PanelProtocol.resolveToken(
                System.getenv("BLOCKPANEL_API_TOKEN"),
                getConfig().getString("panel.token", "")
        );
        if (apiToken.isBlank()) {
            getLogger().severe("BlockPanel HTTP API disabled: set BLOCKPANEL_API_TOKEN or panel.token in plugins/BlockPanel/config.yml");
            return;
        }

        try {
            int port = getConfig().getInt("panel.port", 8766);
            String bind = getConfig().getString("panel.bind", "127.0.0.1");
            http = HttpServer.create(new InetSocketAddress(bind, port), 0);
            http.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "BlockPanel-HTTP");
                t.setDaemon(true);
                return t;
            }));
            http.createContext("/", this::handle);
            http.start();
            getLogger().info("BlockPanel API listening on " + bind + ":" + port);
        } catch (Exception e) {
            getLogger().severe("Could not start BlockPanel HTTP API: " + e.getMessage());
        }
    }

    @Override
    public void onDisable() {
        if (shutdownTask != null) {
            shutdownTask.cancel();
            shutdownTask = null;
        }
        if (http != null) {
            http.stop(0);
            http = null;
        }
        for (var entry : attachments.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null) {
                player.removeAttachment(entry.getValue());
            }
        }
        attachments.clear();
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String pendingKey = PanelProtocol.pendingStorageKey(player.getName());
        String legacyKey = "pending-" + player.getName().toLowerCase(Locale.ROOT);
        String sourceKey = data.getConfigurationSection("players." + pendingKey) != null
                ? pendingKey
                : (!legacyKey.equals(pendingKey) && data.getConfigurationSection("players." + legacyKey) != null ? legacyKey : null);
        String id = player.getUniqueId().toString();
        if (sourceKey != null) {
            for (String field : List.of("name", "role", "mode", "keepInventory")) {
                Object value = data.get("players." + sourceKey + "." + field);
                if (value != null) {
                    data.set("players." + id + "." + field, value);
                }
            }
            data.set("players." + sourceKey, null);
            data.set("players." + id + ".name", player.getName());
            saveData();
        }
        String mode = data.getString("players." + id + ".mode", "");
        if (!mode.isBlank()) {
            try {
                player.setGameMode(GameMode.valueOf(mode));
            } catch (IllegalArgumentException ignored) {
            }
        }
        applyRole(player);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        PermissionAttachment attachment = attachments.remove(event.getPlayer().getUniqueId());
        if (attachment != null) {
            event.getPlayer().removeAttachment(attachment);
        }
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        if (!data.getBoolean("players." + event.getEntity().getUniqueId() + ".keepInventory", false)) {
            return;
        }
        event.setKeepInventory(true);
        event.setKeepLevel(true);
        event.setDroppedExp(0);
    }

    private void applyRole(Player player) {
        PermissionAttachment old = attachments.remove(player.getUniqueId());
        if (old != null) {
            player.removeAttachment(old);
        }
        String role = data.getString("players." + player.getUniqueId() + ".role", player.isOp() ? "Администратор" : "Игрок");
        if (data.contains("players." + player.getUniqueId() + ".role")) {
            player.setOp("Администратор".equals(role));
        }
        if ("Модератор".equals(role)) {
            PermissionAttachment attachment = player.addAttachment(this);
            for (String perm : moderatorPermissions) {
                attachment.setPermission(perm, true);
            }
            attachments.put(player.getUniqueId(), attachment);
        }
    }

    private void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath();
            String method = x.getRequestMethod();
            if (!path.startsWith("/api/")) {
                json(x, 404, "{\"error\":\"Не найдено\"}");
                return;
            }
            if (!PanelProtocol.isAuthorizedHeader(x.getRequestHeaders().getFirst("Authorization"), apiToken)) {
                json(x, 401, "{\"error\":\"Требуется авторизация\"}");
                return;
            }

            if (path.equals("/api/metrics") && method.equals("GET")) {
                json(x, 200, sync(this::metricsJson));
                return;
            }
            if (path.equals("/api/players") && method.equals("GET")) {
                json(x, 200, sync(this::playersJson));
                return;
            }
            if (path.equals("/api/role") && method.equals("POST")) {
                String body = readBody(x);
                String name = PanelProtocol.extractStringField(body, "name");
                String uuid = PanelProtocol.extractStringField(body, "uuid");
                String role = PanelProtocol.extractStringField(body, "role");
                json(x, 200, sync(() -> setRole(name, uuid, role)));
                return;
            }
            if (path.equals("/api/mode") && method.equals("POST")) {
                String body = readBody(x);
                String name = PanelProtocol.extractStringField(body, "name");
                String uuid = PanelProtocol.extractStringField(body, "uuid");
                String mode = PanelProtocol.extractStringField(body, "mode");
                json(x, 200, sync(() -> setMode(name, uuid, mode)));
                return;
            }
            if (path.equals("/api/keep-inventory") && method.equals("POST")) {
                String body = readBody(x);
                String name = PanelProtocol.extractStringField(body, "name");
                String uuid = PanelProtocol.extractStringField(body, "uuid");
                boolean enabled = PanelProtocol.extractBoolField(body, "enabled");
                json(x, 200, sync(() -> setKeepInventory(name, uuid, enabled)));
                return;
            }
            if (path.equals("/api/add") && method.equals("POST")) {
                String body = readBody(x);
                String name = PanelProtocol.extractStringField(body, "name");
                String role = PanelProtocol.extractStringField(body, "role");
                boolean addToWhitelist = PanelProtocol.extractBoolField(body, "whitelist");
                String response = sync(() -> add(name, role, addToWhitelist));
                json(x, response.contains("\"error\"") ? 400 : 200, response);
                return;
            }
            if (path.equals("/api/whitelist") && method.equals("GET")) {
                json(x, 200, sync(this::whitelistStatusJson));
                return;
            }
            if (path.equals("/api/whitelist/toggle") && method.equals("POST")) {
                String body = readBody(x);
                if (!PanelProtocol.hasBoolField(body, "enabled")) {
                    json(x, 400, "{\"error\":\"Укажите boolean-поле enabled\"}");
                    return;
                }
                boolean enabled = PanelProtocol.extractBoolField(body, "enabled");
                String response = sync(() -> setWhitelistEnabled(enabled));
                json(x, response.contains("\"error\"") ? 400 : 200, response);
                return;
            }
            if (path.equals("/api/whitelist/player") && method.equals("POST")) {
                String body = readBody(x);
                String name = PanelProtocol.extractStringField(body, "name");
                String uuid = PanelProtocol.extractStringField(body, "uuid");
                if (!PanelProtocol.hasBoolField(body, "whitelisted")) {
                    json(x, 400, "{\"error\":\"Укажите boolean-поле whitelisted\"}");
                    return;
                }
                boolean whitelisted = PanelProtocol.extractBoolField(body, "whitelisted");
                String response = sync(() -> setPlayerWhitelisted(name, uuid, whitelisted));
                json(x, response.contains("\"error\"") ? 400 : 200, response);
                return;
            }
            if (path.equals("/api/settings/chunks") && method.equals("GET")) {
                json(x, 200, sync(this::chunkSettingsJson));
                return;
            }
            if (path.equals("/api/settings/chunks") && method.equals("POST")) {
                String body = readBody(x);
                int view = PanelProtocol.extractIntField(body, "viewDistance");
                int simulation = PanelProtocol.extractIntField(body, "simulationDistance");
                String response = sync(() -> setChunkSettings(view, simulation));
                json(x, response.contains("\"error\"") ? 400 : 200, response);
                return;
            }
            if (path.equals("/api/stop/schedule") && method.equals("GET")) {
                json(x, 200, stopScheduleJson());
                return;
            }
            if (path.equals("/api/stop/schedule") && method.equals("POST")) {
                String body = readBody(x);
                int delay = PanelProtocol.extractIntField(body, "delaySeconds");
                String response = sync(() -> scheduleShutdown(delay));
                json(x, response.contains("\"error\"") ? 400 : 200, response);
                return;
            }
            if (path.equals("/api/stop/cancel") && method.equals("POST")) {
                String response = sync(this::cancelShutdown);
                json(x, response.contains("\"error\"") ? 400 : 200, response);
                return;
            }
            if (path.equals("/api/stop") && method.equals("POST")) {
                Bukkit.getScheduler().runTaskLater(this, () -> {
                    Bukkit.savePlayers();
                    for (World world : Bukkit.getWorlds()) {
                        world.save();
                    }
                    Bukkit.shutdown();
                }, 1L);
                json(x, 200, "{\"ok\":true}");
                return;
            }
            json(x, 404, "{\"error\":\"Не найдено\"}");
        } catch (PanelProtocol.PayloadTooLargeException e) {
            try {
                json(x, 413, "{\"error\":\"Слишком большой запрос\"}");
            } catch (Exception ignored) {
            }
        } catch (Exception e) {
            getLogger().warning("Panel request failed: " + e.getMessage());
            try {
                json(x, 500, "{\"error\":\"Ошибка сервера\"}");
            } catch (Exception ignored) {
            }
        } finally {
            x.close();
        }
    }

    private String metricsJson() {
        double[] tps = Bukkit.getTPS();
        double mspt = Bukkit.getAverageTickTime();
        World mainWorld = Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0);
        String worldName = mainWorld != null ? mainWorld.getName() : "world";
        int view = mainWorld != null ? mainWorld.getViewDistance() : Bukkit.getServer().getViewDistance();
        int sim = mainWorld != null ? mainWorld.getSimulationDistance() : Bukkit.getServer().getSimulationDistance();
        boolean geyser = Bukkit.getPluginManager().isPluginEnabled("Geyser-Spigot");
        boolean floodgate = Bukkit.getPluginManager().isPluginEnabled("floodgate");
        boolean exposeSeed = getConfig().getBoolean("panel.expose-seed", false);
        String seedJson = (exposeSeed && mainWorld != null) ? ("\"" + mainWorld.getSeed() + "\"") : "null";

        return "{"
                + "\"ok\":true,"
                + "\"online\":" + Bukkit.getOnlinePlayers().size() + ","
                + "\"maxPlayers\":" + Bukkit.getMaxPlayers() + ","
                + "\"tps\":[" + round2(Math.min(20.0, tps[0])) + "," + round2(Math.min(20.0, tps[1])) + "," + round2(Math.min(20.0, tps[2])) + "],"
                + "\"mspt\":" + round2(mspt) + ","
                + "\"world\":\"" + PanelProtocol.escapeJson(worldName) + "\","
                + "\"geyser\":" + geyser + ","
                + "\"floodgate\":" + floodgate + ","
                + "\"whitelistEnabled\":" + Bukkit.hasWhitelist() + ","
                + "\"viewDistance\":" + view + ","
                + "\"simulationDistance\":" + sim + ","
                + "\"seed\":" + seedJson
                + "}";
    }

    private String playersJson() {
        Map<UUID, OfflinePlayer> all = new LinkedHashMap<>();
        for (OfflinePlayer player : Bukkit.getOfflinePlayers()) {
            if (player.getName() != null) {
                all.put(player.getUniqueId(), player);
            }
        }
        Set<String> whitelistedNames = new HashSet<>();
        for (OfflinePlayer player : Bukkit.getWhitelistedPlayers()) {
            if (player.getName() != null) {
                all.putIfAbsent(player.getUniqueId(), player);
                whitelistedNames.add(player.getName().toLowerCase(Locale.ROOT));
            }
        }
        List<String> pendingKeys = new ArrayList<>();
        ConfigurationSection section = data.getConfigurationSection("players");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                if (key.startsWith("pending-")) {
                    pendingKeys.add(key);
                    continue;
                }
                try {
                    UUID id = UUID.fromString(key);
                    OfflinePlayer player = Bukkit.getOfflinePlayer(id);
                    if (player.getName() != null) {
                        all.putIfAbsent(id, player);
                    }
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        Set<String> seenNames = new HashSet<>();
        List<String> rows = new ArrayList<>();
        for (OfflinePlayer op : all.values()) {
            UUID id = op.getUniqueId();
            Player onlinePlayer = op.getPlayer();
            String name = op.getName();
            if (name == null || name.isBlank()) {
                continue;
            }
            seenNames.add(name.toLowerCase(Locale.ROOT));
            String role = data.getString("players." + id + ".role", op.isOp() ? "Администратор" : "Игрок");
            String mode = onlinePlayer != null
                    ? onlinePlayer.getGameMode().name()
                    : data.getString("players." + id + ".mode", "SURVIVAL");
            boolean keep = data.getBoolean("players." + id + ".keepInventory", false);
            boolean bedrock = PanelProtocol.isBedrockPlayer(name, id);
            boolean whitelisted = op.isWhitelisted();
            String seen = onlinePlayer != null ? "Сейчас" : (op.getLastPlayed() > 0 ? relative(op.getLastPlayed()) : "Ожидает входа");
            rows.add("{"
                    + "\"name\":\"" + PanelProtocol.escapeJson(name) + "\","
                    + "\"id\":\"" + id + "\","
                    + "\"online\":" + (onlinePlayer != null) + ","
                    + "\"bedrock\":" + bedrock + ","
                    + "\"whitelisted\":" + whitelisted + ","
                    + "\"mode\":\"" + modeRu(mode) + "\","
                    + "\"role\":\"" + PanelProtocol.escapeJson(role) + "\","
                    + "\"keepInventory\":" + keep + ","
                    + "\"seen\":\"" + PanelProtocol.escapeJson(seen) + "\""
                    + "}");
        }

        for (String pendingKey : pendingKeys) {
            String name = data.getString("players." + pendingKey + ".name", "");
            if (name.isBlank() || seenNames.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            String role = data.getString("players." + pendingKey + ".role", "Игрок");
            String mode = data.getString("players." + pendingKey + ".mode", "SURVIVAL");
            boolean keep = data.getBoolean("players." + pendingKey + ".keepInventory", false);
            boolean bedrock = PanelProtocol.isBedrockPlayer(name, null);
            boolean whitelisted = whitelistedNames.contains(name.toLowerCase(Locale.ROOT));
            rows.add("{"
                    + "\"name\":\"" + PanelProtocol.escapeJson(name) + "\","
                    + "\"id\":\"" + PanelProtocol.escapeJson(pendingKey) + "\","
                    + "\"online\":false,"
                    + "\"bedrock\":" + bedrock + ","
                    + "\"whitelisted\":" + whitelisted + ","
                    + "\"mode\":\"" + modeRu(mode) + "\","
                    + "\"role\":\"" + PanelProtocol.escapeJson(role) + "\","
                    + "\"keepInventory\":" + keep + ","
                    + "\"seen\":\"Ожидает входа\""
                    + "}");
        }

        return "{\"players\":[" + String.join(",", rows) + "],\"maxPlayers\":" + Bukkit.getMaxPlayers()
                + ",\"online\":" + Bukkit.getOnlinePlayers().size()
                + ",\"whitelistEnabled\":" + Bukkit.hasWhitelist() + "}";
    }

    private String setRole(String name, String uuid, String role) {
        if (!PanelProtocol.isValidPlayerName(name) || !Set.of("Игрок", "Модератор", "Администратор").contains(role)) {
            return "{\"error\":\"Имя или роль некорректны\"}";
        }
        String key = resolveStorageKey(name, uuid);
        data.set("players." + key + ".name", name);
        data.set("players." + key + ".role", role);
        saveData();
        if (!key.startsWith("pending-")) {
            OfflinePlayer op = Bukkit.getOfflinePlayer(UUID.fromString(key));
            op.setOp("Администратор".equals(role));
            Player onlinePlayer = op.getPlayer();
            if (onlinePlayer != null) {
                applyRole(onlinePlayer);
            }
        }
        return "{\"ok\":true}";
    }

    private String setMode(String name, String uuid, String mode) {
        if (!PanelProtocol.isValidPlayerName(name)) {
            return "{\"error\":\"Имя некорректно\"}";
        }
        String val = modeEnum(mode);
        if (val == null) {
            return "{\"error\":\"Режим некорректен\"}";
        }
        String key = resolveStorageKey(name, uuid);
        data.set("players." + key + ".name", name);
        data.set("players." + key + ".mode", val);
        saveData();
        if (!key.startsWith("pending-")) {
            Player onlinePlayer = Bukkit.getPlayer(UUID.fromString(key));
            if (onlinePlayer != null) {
                onlinePlayer.setGameMode(GameMode.valueOf(val));
            }
        }
        return "{\"ok\":true}";
    }

    private String setKeepInventory(String name, String uuid, boolean enabled) {
        if (!PanelProtocol.isValidPlayerName(name)) {
            return "{\"error\":\"Имя некорректно\"}";
        }
        String key = resolveStorageKey(name, uuid);
        data.set("players." + key + ".name", name);
        data.set("players." + key + ".keepInventory", enabled);
        saveData();
        return "{\"ok\":true,\"enabled\":" + enabled + "}";
    }

    private String add(String name, String role, boolean addToWhitelist) {
        if (!PanelProtocol.isValidPlayerName(name) || !Set.of("Игрок", "Модератор", "Администратор").contains(role)) {
            return "{\"error\":\"Проверьте имя игрока и роль\"}";
        }
        String resolvedId;
        String resolvedName = name;
        boolean pending = false;

        Player onlinePlayer = Bukkit.getPlayerExact(name);
        if (onlinePlayer != null) {
            resolvedId = onlinePlayer.getUniqueId().toString();
            resolvedName = onlinePlayer.getName();
            data.set("players." + resolvedId + ".name", resolvedName);
            if (data.getString("players." + resolvedId + ".mode") == null) {
                data.set("players." + resolvedId + ".mode", "SURVIVAL");
            }
            data.set("players." + resolvedId + ".role", role);
            saveData();
            onlinePlayer.setOp("Администратор".equals(role));
            applyRole(onlinePlayer);
        } else {
            OfflinePlayer existing = findKnownOfflinePlayer(name, "");
            if (existing != null && existing.getName() != null) {
                resolvedId = existing.getUniqueId().toString();
                resolvedName = existing.getName();
                data.set("players." + resolvedId + ".name", resolvedName);
                if (data.getString("players." + resolvedId + ".mode") == null) {
                    data.set("players." + resolvedId + ".mode", "SURVIVAL");
                }
                data.set("players." + resolvedId + ".role", role);
                saveData();
                existing.setOp("Администратор".equals(role));
            } else {
                pending = true;
                resolvedId = PanelProtocol.pendingStorageKey(name);
                data.set("players." + resolvedId + ".name", name);
                if (data.getString("players." + resolvedId + ".mode") == null) {
                    data.set("players." + resolvedId + ".mode", "SURVIVAL");
                }
                data.set("players." + resolvedId + ".role", role);
                saveData();
            }
        }

        boolean whitelistedApplied = false;
        boolean asyncWhitelist = false;
        if (addToWhitelist) {
            String wlResp = setPlayerWhitelisted(resolvedName, pending ? "" : resolvedId, true);
            if (wlResp.contains("\"error\"")) {
                return wlResp;
            }
            whitelistedApplied = true;
            asyncWhitelist = wlResp.contains("\"async\":true");
        }
        return "{\"ok\":true,\"pending\":" + pending
                + ",\"id\":\"" + PanelProtocol.escapeJson(resolvedId) + "\""
                + ",\"whitelisted\":" + whitelistedApplied
                + ",\"async\":" + asyncWhitelist + "}";
    }

    private String whitelistStatusJson() {
        return "{\"ok\":true,\"enabled\":" + Bukkit.hasWhitelist()
                + ",\"count\":" + Bukkit.getWhitelistedPlayers().size() + "}";
    }

    private String setWhitelistEnabled(boolean enabled) throws IOException {
        Bukkit.setWhitelist(enabled);
        Bukkit.setWhitelistEnforced(enabled);
        PanelProtocol.updateServerPropertiesWhitelist(serverPropertiesFile, enabled);
        Bukkit.reloadWhitelist();
        int kicked = 0;
        if (enabled) {
            for (Player player : new ArrayList<>(Bukkit.getOnlinePlayers())) {
                if (!player.isWhitelisted() && !player.isOp()) {
                    player.kickPlayer("Включён вход по белому списку. Попросите администратора добавить вас в список.");
                    kicked++;
                }
            }
        }
        return "{\"ok\":true,\"enabled\":" + Bukkit.hasWhitelist() + ",\"kicked\":" + kicked + ",\"pendingRestart\":false}";
    }

    private String setPlayerWhitelisted(String name, String uuid, boolean whitelisted) {
        if (!PanelProtocol.isValidPlayerName(name)) {
            return "{\"error\":\"Имя игрока некорректно\"}";
        }
        OfflinePlayer known = findKnownOfflinePlayer(name, uuid);
        if (known != null) {
            known.setWhitelisted(whitelisted);
            Bukkit.reloadWhitelist();
            boolean kicked = false;
            if (!whitelisted && Bukkit.hasWhitelist()) {
                Player online = known.getPlayer();
                if (online != null && !online.isOp()) {
                    online.kickPlayer("Вы удалены из белого списка сервера.");
                    kicked = true;
                }
            }
            return "{\"ok\":true,\"whitelisted\":" + whitelisted
                    + ",\"id\":\"" + known.getUniqueId() + "\""
                    + ",\"kicked\":" + kicked + ",\"async\":false}";
        }

        boolean floodgateEnabled = Bukkit.getPluginManager().isPluginEnabled("floodgate");
        String cmd = PanelProtocol.whitelistCommand(name, whitelisted, floodgateEnabled);
        if (cmd == null) {
            return "{\"error\":\"Плагин Floodgate не активен — невозможно добавить нового Bedrock-игрока до первого входа\"}";
        }
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
        Bukkit.reloadWhitelist();
        boolean isAsync = name.startsWith(".");
        return "{\"ok\":true,\"whitelisted\":" + whitelisted + ",\"kicked\":false,\"async\":" + isAsync + "}";
    }

    private OfflinePlayer findKnownOfflinePlayer(String name, String uuid) {
        if (uuid != null && !uuid.isBlank() && !uuid.startsWith("pending-")) {
            try {
                UUID parsed = UUID.fromString(uuid);
                Player online = Bukkit.getPlayer(parsed);
                if (online != null) {
                    return online;
                }
                for (OfflinePlayer op : Bukkit.getOfflinePlayers()) {
                    if (parsed.equals(op.getUniqueId())) {
                        return op;
                    }
                }
                for (OfflinePlayer op : Bukkit.getWhitelistedPlayers()) {
                    if (parsed.equals(op.getUniqueId())) {
                        return op;
                    }
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (name != null && !name.isBlank()) {
            Player online = Bukkit.getPlayerExact(name);
            if (online != null) {
                return online;
            }
            for (OfflinePlayer op : Bukkit.getOfflinePlayers()) {
                if (op.getName() != null && op.getName().equalsIgnoreCase(name)) {
                    return op;
                }
            }
            for (OfflinePlayer op : Bukkit.getWhitelistedPlayers()) {
                if (op.getName() != null && op.getName().equalsIgnoreCase(name)) {
                    return op;
                }
            }
        }
        return null;
    }

    private String resolveStorageKey(String name, String uuid) {
        if (uuid != null && !uuid.isBlank()) {
            if (uuid.startsWith("pending-") && data.getConfigurationSection("players." + uuid) != null) {
                return uuid;
            }
            try {
                return UUID.fromString(uuid).toString();
            } catch (IllegalArgumentException ignored) {
            }
        }
        String pendingKey = PanelProtocol.pendingStorageKey(name);
        if (data.getConfigurationSection("players." + pendingKey) != null) {
            return pendingKey;
        }
        for (OfflinePlayer op : Bukkit.getOfflinePlayers()) {
            if (op.getName() != null && op.getName().equalsIgnoreCase(name)) {
                return op.getUniqueId().toString();
            }
        }
        return pendingKey;
    }

    private String scheduleShutdown(int delaySeconds) {
        if (!Set.of(30, 60, 300).contains(delaySeconds)) {
            return "{\"error\":\"Выбери срок: 30 секунд, 1 или 5 минут\"}";
        }
        if (shutdownTask != null && !shutdownTask.isCancelled()) {
            return "{\"error\":\"Остановка уже запланирована. Сначала отмени текущий таймер.\"}";
        }
        shutdownAtMillis = System.currentTimeMillis() + delaySeconds * 1000L;
        shutdownNoticeIndex = 0;
        while (shutdownNoticeIndex < SHUTDOWN_NOTICES.length && SHUTDOWN_NOTICES[shutdownNoticeIndex] >= delaySeconds) {
            shutdownNoticeIndex++;
        }
        String worldName = Bukkit.getWorlds().isEmpty() ? "world" : Bukkit.getWorlds().get(0).getName();
        Bukkit.broadcastMessage("Сервер (" + worldName + ") выключится через " + durationText(delaySeconds) + ". Сохраните вещи.");
        shutdownTask = Bukkit.getScheduler().runTaskTimer(this, this::tickShutdownSchedule, 20L, 20L);
        return stopScheduleJson();
    }

    private void tickShutdownSchedule() {
        int remaining = (int) Math.ceil((shutdownAtMillis - System.currentTimeMillis()) / 1000.0);
        if (remaining <= 0) {
            shutdownAtMillis = 0;
            shutdownTask = null;
            Bukkit.broadcastMessage("Сервер сохраняется и выключается сейчас. До встречи!");
            Bukkit.savePlayers();
            for (World world : Bukkit.getWorlds()) {
                world.save();
            }
            Bukkit.shutdown();
            return;
        }
        while (shutdownNoticeIndex < SHUTDOWN_NOTICES.length && remaining <= SHUTDOWN_NOTICES[shutdownNoticeIndex]) {
            int notice = SHUTDOWN_NOTICES[shutdownNoticeIndex++];
            Bukkit.broadcastMessage("Сервер выключится через " + durationText(notice) + ".");
        }
    }

    private String cancelShutdown() {
        if (shutdownTask == null || shutdownTask.isCancelled()) {
            return "{\"error\":\"Запланированного выключения нет\"}";
        }
        shutdownTask.cancel();
        shutdownTask = null;
        shutdownAtMillis = 0;
        shutdownNoticeIndex = 0;
        Bukkit.broadcastMessage("Запланированное выключение сервера отменено.");
        return "{\"ok\":true,\"scheduled\":false,\"remainingSeconds\":0}";
    }

    private String stopScheduleJson() {
        long deadline = shutdownAtMillis;
        int remaining = deadline == 0 ? 0 : (int) Math.max(0, Math.ceil((deadline - System.currentTimeMillis()) / 1000.0));
        return "{\"ok\":true,\"scheduled\":" + (deadline > 0) + ",\"remainingSeconds\":" + remaining + "}";
    }

    private String setChunkSettings(int viewDistance, int simulationDistance) throws IOException {
        if (viewDistance < 2 || viewDistance > 32 || simulationDistance < 2 || simulationDistance > 12) {
            return "{\"error\":\"Дальность видимости должна быть 2–32, симуляции — 2–12\"}";
        }
        Properties settings = loadPanelSettings();
        settings.setProperty("view-distance", Integer.toString(viewDistance));
        settings.setProperty("simulation-distance", Integer.toString(simulationDistance));
        savePropertiesAtomic(panelSettingsFile, settings, "BlockPanel settings");
        PanelProtocol.updateServerPropertiesChunks(serverPropertiesFile, viewDistance, simulationDistance);
        for (World world : Bukkit.getWorlds()) {
            world.setViewDistance(viewDistance);
            world.setSimulationDistance(simulationDistance);
        }
        return "{\"ok\":true,\"viewDistance\":" + viewDistance + ",\"simulationDistance\":" + simulationDistance + ",\"pendingRestart\":false}";
    }

    private String chunkSettingsJson() {
        Properties p = loadPanelSettings();
        World world = Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0);
        int view = world == null ? Bukkit.getServer().getViewDistance() : world.getViewDistance();
        int sim = world == null ? Bukkit.getServer().getSimulationDistance() : world.getSimulationDistance();
        return "{\"viewDistance\":" + intProperty(p, "view-distance", view) + ",\"simulationDistance\":" + intProperty(p, "simulation-distance", sim) + "}";
    }

    private void applySavedChunkSettings() {
        Properties p = loadPanelSettings();
        World world = Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0);
        int view = intProperty(p, "view-distance", world == null ? Bukkit.getServer().getViewDistance() : world.getViewDistance());
        int sim = intProperty(p, "simulation-distance", world == null ? Bukkit.getServer().getSimulationDistance() : world.getSimulationDistance());
        if (view >= 2 && view <= 32) {
            for (World w : Bukkit.getWorlds()) {
                w.setViewDistance(view);
            }
        }
        if (sim >= 2 && sim <= 12) {
            for (World w : Bukkit.getWorlds()) {
                w.setSimulationDistance(sim);
            }
        }
    }

    private Properties loadPanelSettings() {
        Properties p = new Properties();
        if (panelSettingsFile != null && Files.isRegularFile(panelSettingsFile)) {
            try (InputStream in = Files.newInputStream(panelSettingsFile)) {
                p.load(in);
            } catch (IOException e) {
                getLogger().warning("Could not read panel settings: " + e.getMessage());
            }
        }
        return p;
    }

    private void saveData() {
        try {
            data.save(dataFile);
            saveSharedPlayers();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private void loadSharedPlayers() {
        Properties shared = new Properties();
        boolean hasShared = false;
        if (Files.isRegularFile(sharedPlayersFile)) {
            try (InputStream in = Files.newInputStream(sharedPlayersFile)) {
                shared.load(in);
                hasShared = shared.stringPropertyNames().stream().anyMatch(k -> k.startsWith("player."));
            } catch (IOException e) {
                getLogger().warning("Could not read shared player settings: " + e.getMessage());
            }
        }
        if (hasShared) {
            for (String key : shared.stringPropertyNames()) {
                String[] parsed = PanelProtocol.parseSharedPlayerKey(key);
                if (parsed == null) {
                    continue;
                }
                String id = parsed[0];
                String field = parsed[1];
                if (id.startsWith("pending-.")) {
                    id = PanelProtocol.pendingStorageKey("." + id.substring("pending-.".length()));
                }
                Object value = PanelProtocol.parseSharedFieldValue(field, shared.getProperty(key));
                data.set("players." + id + "." + field, value);
            }
        } else {
            try {
                saveSharedPlayers();
            } catch (IOException e) {
                getLogger().warning("Could not initialize shared player settings: " + e.getMessage());
            }
        }
    }

    private void saveSharedPlayers() throws IOException {
        Properties shared = new Properties();
        ConfigurationSection players = data.getConfigurationSection("players");
        if (players != null) {
            for (String id : players.getKeys(false)) {
                for (String field : List.of("name", "role", "mode", "keepInventory")) {
                    Object value = data.get("players." + id + "." + field);
                    if (value != null) {
                        shared.setProperty("player." + id + "." + field, String.valueOf(value));
                    }
                }
            }
        }
        savePropertiesAtomic(sharedPlayersFile, shared, "Shared player settings");
    }

    private static void savePropertiesAtomic(Path target, Properties props, String comment) throws IOException {
        Path temp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        try (OutputStream out = Files.newOutputStream(temp)) {
            props.store(out, comment);
        }
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static int intProperty(Properties p, String key, int fallback) {
        try {
            return Integer.parseInt(p.getProperty(key));
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static String durationText(int seconds) {
        if (seconds < 60) {
            return seconds + " сек.";
        }
        int minutes = seconds / 60;
        int mod = minutes % 10;
        String unit = (minutes % 100 >= 11 && minutes % 100 <= 14)
                ? "минут"
                : mod == 1 ? "минуту" : (mod >= 2 && mod <= 4) ? "минуты" : "минут";
        return minutes + " " + unit;
    }

    private static String modeRu(String m) {
        return switch (m) {
            case "CREATIVE" -> "Творческий";
            case "ADVENTURE" -> "Приключение";
            case "SPECTATOR" -> "Наблюдатель";
            default -> "Выживание";
        };
    }

    private static String modeEnum(String m) {
        return switch (m) {
            case "Выживание" -> "SURVIVAL";
            case "Творческий" -> "CREATIVE";
            case "Приключение" -> "ADVENTURE";
            case "Наблюдатель" -> "SPECTATOR";
            default -> null;
        };
    }

    private static String relative(long ms) {
        if (ms <= 0) {
            return "Неизвестно";
        }
        long mins = Math.max(0, (System.currentTimeMillis() - ms) / 60000);
        return mins < 1
                ? "Меньше минуты назад"
                : mins < 60
                ? mins + " мин назад"
                : mins < 1440
                ? (mins / 60) + " ч назад"
                : Instant.ofEpochMilli(ms).toString().substring(0, 10);
    }

    private static String readBody(HttpExchange x) throws IOException {
        long len = -1L;
        String raw = x.getRequestHeaders().getFirst("Content-Length");
        if (raw != null) {
            try {
                len = Long.parseLong(raw.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return PanelProtocol.readBoundedBody(x.getRequestBody(), len, PanelProtocol.MAX_REQUEST_BYTES);
    }

    private static void json(HttpExchange x, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
    }

    private <T> T sync(Callable<T> call) throws Exception {
        return Bukkit.getScheduler().callSyncMethod(this, call).get(15, TimeUnit.SECONDS);
    }
}
