package ir.binercraft.connector.paper;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import ir.binercraft.connector.common.ConnectorApi;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.user.User;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

public final class BinerConnectorPaper extends JavaPlugin implements Listener, CommandExecutor {
    private static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    private static final Pattern SERVER_ID = Pattern.compile("^[A-Za-z0-9._-]{1,48}$");
    private static final Pattern COMMAND_SAFE = Pattern.compile("^[^\\r\\n;\\x60]{1,300}$");

    private final Map<UUID, Long> totals = new HashMap<>();
    private final Map<UUID, Long> sessionStarts = new HashMap<>();
    private final Map<UUID, String> knownNames = new HashMap<>();
    private final Map<UUID, String> knownRanks = new HashMap<>();
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private ConnectorApi api;
    private YamlConfiguration playtimeData;
    private File playtimeFile;
    private String serverId;
    private long lastQueuePollWarningAt;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        String apiUrl = getConfig().getString("api-base-url", "");
        String apiKey = getConfig().getString("api-key", "");
        serverId = getConfig().getString("server-id", "survival").trim();
        if (apiUrl.isBlank() || apiKey.isBlank() || !SERVER_ID.matcher(serverId).matches()) {
            getLogger().severe("Set api-base-url, api-key and a valid unique server-id in config.yml. Connector tasks are disabled.");
            return;
        }

        api = new ConnectorApi(apiUrl, apiKey);
        playtimeFile = new File(getDataFolder(), "playtime.yml");
        loadPlaytime();
        Bukkit.getPluginManager().registerEvents(this, this);
        if (getCommand("connect-site") != null) {
            getCommand("connect-site").setExecutor(this);
        }

        for (Player player : Bukkit.getOnlinePlayers()) {
            beginSession(player);
        }

        long statsTicks = Math.max(20L, getConfig().getLong("stats-sync-seconds", 60L) * 20L);
        long commandTicks = Math.max(20L, getConfig().getLong("command-poll-seconds", 5L) * 20L);
        Bukkit.getScheduler().runTaskTimer(this, this::flushAndReport, statsTicks, statsTicks);
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::pollCommands, 40L, commandTicks);
        getLogger().info("BinerConnector Paper module enabled for server '" + serverId + "'.");
    }

    private void loadPlaytime() {
        if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
            getLogger().warning("Could not create plugin data directory.");
        }
        playtimeData = playtimeFile.exists()
                ? YamlConfiguration.loadConfiguration(playtimeFile)
                : new YamlConfiguration();

        for (String key : playtimeData.getKeys(false)) {
            try {
                UUID uuid = UUID.fromString(key);
                totals.put(uuid, Math.max(0L, playtimeData.getLong(key + ".seconds", 0L)));
                knownNames.put(uuid, playtimeData.getString(key + ".username", ""));
                knownRanks.put(uuid, playtimeData.getString(key + ".rank", "member"));
            } catch (IllegalArgumentException ignored) {
                getLogger().warning("Ignoring invalid UUID in playtime.yml: " + key);
            }
        }
    }

    private void savePlaytime() {
        try {
            playtimeData.save(playtimeFile);
        } catch (IOException exception) {
            getLogger().warning("Could not save playtime.yml: " + exception.getMessage());
        }
    }

    private void beginSession(Player player) {
        UUID uuid = player.getUniqueId();
        sessionStarts.putIfAbsent(uuid, System.currentTimeMillis());
        knownNames.put(uuid, player.getName());
        knownRanks.put(uuid, readRank(player));
    }

    private String readRank(Player player) {
        try {
            if (Bukkit.getPluginManager().isPluginEnabled("LuckPerms")) {
                LuckPerms luckPerms = LuckPermsProvider.get();
                User user = luckPerms.getUserManager().getUser(player.getUniqueId());
                if (user != null) {
                    String group = user.getPrimaryGroup();
                    if (group != null && !group.isBlank() && !group.equalsIgnoreCase("default")) {
                        return group;
                    }
                }
            }
        } catch (Throwable exception) {
            getLogger().fine("LuckPerms rank lookup unavailable: " + exception.getMessage());
        }
        return "member";
    }

    private long flushPlayer(Player player, boolean keepSession) {
        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();
        long started = sessionStarts.getOrDefault(uuid, now);
        long total = totals.getOrDefault(uuid, 0L) + Math.max(0L, (now - started) / 1000L);
        totals.put(uuid, total);

        if (keepSession) {
            sessionStarts.put(uuid, now);
        } else {
            sessionStarts.remove(uuid);
        }

        knownNames.put(uuid, player.getName());
        knownRanks.put(uuid, readRank(player));
        String key = uuid.toString();
        playtimeData.set(key + ".seconds", total);
        playtimeData.set(key + ".username", player.getName());
        playtimeData.set(key + ".rank", knownRanks.get(uuid));
        return total;
    }

    private JsonObject playerStat(UUID uuid, String username, String rank, long seconds, boolean online) {
        JsonObject row = new JsonObject();
        row.addProperty("uuid", uuid.toString());
        row.addProperty("username", username);
        row.addProperty("rank", rank == null || rank.isBlank() ? "member" : rank);
        row.addProperty("playtimeSeconds", seconds);
        row.addProperty("online", online);
        return row;
    }

    private void flushAndReport() {
        if (api == null) return;
        JsonArray rows = new JsonArray();

        for (Player player : Bukkit.getOnlinePlayers()) {
            long total = flushPlayer(player, true);
            rows.add(playerStat(player.getUniqueId(), player.getName(),
                    knownRanks.get(player.getUniqueId()), total, true));
        }

        savePlaytime();
        sendStats(rows);
    }

    private void sendStats(JsonArray rows) {
        if (api == null || rows.isEmpty()) return;
        JsonObject body = new JsonObject();
        body.addProperty("serverId", serverId);
        body.add("players", rows);

        io.execute(() -> {
            try {
                api.post("/stats", body);
            } catch (Exception exception) {
                getLogger().warning("Could not sync Minecraft stats: " + exception.getMessage());
            }
        });
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        beginSession(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        long total = flushPlayer(player, false);
        savePlaytime();

        JsonArray rows = new JsonArray();
        rows.add(playerStat(player.getUniqueId(), player.getName(),
                knownRanks.get(player.getUniqueId()), total, false));
        sendStats(rows);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("This command can only be used by a player in-game.");
            return true;
        }
        if (args.length != 1 || !args[0].matches("^[0-9]{6}$")) {
            player.sendMessage("§bBinerCraft §7» §fUsage: §b/connect-site <6-digit-code>");
            return true;
        }
        if (api == null) {
            player.sendMessage("§cBinerConnector is not configured on this server.");
            return true;
        }

        String code = args[0];
        player.sendMessage("§bBinerCraft §7» §fChecking your one-time link code...");
        io.execute(() -> {
            JsonObject body = new JsonObject();
            body.addProperty("code", code);
            body.addProperty("uuid", player.getUniqueId().toString());
            body.addProperty("username", player.getName());
            body.addProperty("serverId", serverId);

            try {
                api.post("/link/consume", body);
                Bukkit.getScheduler().runTask(this,
                        () -> player.sendMessage("§aBinerCraft §7» §fYour Minecraft account is now linked."));
            } catch (Exception exception) {
                String message = exception.getMessage() == null ? "Could not link account." : exception.getMessage();
                Bukkit.getScheduler().runTask(this,
                        () -> player.sendMessage("§cBinerCraft §7» §f" + message));
            }
        });
        return true;
    }

    private void pollCommands() {
        if (api == null) return;
        JsonObject request = new JsonObject();
        request.addProperty("serverId", serverId);

        try {
            JsonObject response = api.post("/commands/claim", request);
            JsonArray commands = response.has("commands") && response.get("commands").isJsonArray()
                    ? response.getAsJsonArray("commands") : new JsonArray();

            for (JsonElement element : commands) {
                if (element.isJsonObject()) {
                    JsonObject delivery = element.getAsJsonObject();
                    Bukkit.getScheduler().runTask(this, () -> executeDelivery(delivery));
                }
            }
        } catch (Exception exception) {
            long now = System.currentTimeMillis();
            if (now - lastQueuePollWarningAt >= 60_000L) {
                lastQueuePollWarningAt = now;
                getLogger().warning("Could not poll the BinerCraft shop command queue: " + exception.getMessage());
            }
        }
    }

    private void executeDelivery(JsonObject delivery) {
        String id = string(delivery, "id");
        String raw = string(delivery, "command");
        String username = string(delivery, "playerUsername");
        String uuid = string(delivery, "playerUuid");
        String product = string(delivery, "productId");

        boolean success = false;
        String result;
        try {
            if (!USERNAME.matcher(username).matches()) {
                throw new IllegalArgumentException("Invalid target player name.");
            }
            if (!COMMAND_SAFE.matcher(raw).matches()) {
                throw new IllegalArgumentException("Command template contains unsupported characters.");
            }

            String commandLine = raw.trim();
            while (commandLine.startsWith("/")) commandLine = commandLine.substring(1);
            commandLine = commandLine.replace("{player}", username)
                    .replace("{uuid}", uuid)
                    .replace("{server}", serverId)
                    .replace("{product}", product);

            if (commandLine.contains("{") || commandLine.contains("}")) {
                throw new IllegalArgumentException("Unknown command placeholder.");
            }
            if (!isAllowedCommand(commandLine)) {
                throw new IllegalArgumentException("Command prefix is not allowed by this server's config.");
            }

            success = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), commandLine);
            result = success ? "Command dispatched." : "Bukkit rejected the command.";
        } catch (Exception exception) {
            result = exception.getMessage() == null ? "Command rejected." : exception.getMessage();
        }

        if (success) {
            getLogger().info("Dispatched BinerConnector shop command " + id + " for " + username + " on " + serverId + ".");
        } else {
            getLogger().warning("BinerConnector shop command " + id + " was not dispatched on " + serverId + ": " + result);
        }
        acknowledge(id, success, result);
    }

    private boolean isAllowedCommand(String commandLine) {
        List<String> prefixes = getConfig().getStringList("allowed-command-prefixes");
        String candidate = commandLine.toLowerCase(Locale.ROOT).trim();
        for (String item : prefixes) {
            String prefix = item == null ? "" : item.toLowerCase(Locale.ROOT).trim();
            if (!prefix.isBlank() && (candidate.equals(prefix) || candidate.startsWith(prefix + " "))) {
                return true;
            }
        }
        return false;
    }

    private String string(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : "";
    }

    private void acknowledge(String commandId, boolean success, String result) {
        if (api == null || commandId.isBlank()) return;
        JsonObject body = new JsonObject();
        body.addProperty("commandId", commandId);
        body.addProperty("serverId", serverId);
        body.addProperty("success", success);
        body.addProperty("result", result);

        io.execute(() -> {
            try {
                api.post("/commands/ack", body);
            } catch (Exception exception) {
                getLogger().warning("Could not acknowledge shop command " + commandId + ": " + exception.getMessage());
            }
        });
    }

    @Override
    public void onDisable() {
        if (api != null && playtimeData != null) {
            JsonArray rows = new JsonArray();
            for (Player player : Bukkit.getOnlinePlayers()) {
                long total = flushPlayer(player, false);
                rows.add(playerStat(player.getUniqueId(), player.getName(),
                        knownRanks.get(player.getUniqueId()), total, false));
            }
            savePlaytime();
            if (!rows.isEmpty()) sendStats(rows);
        }

        Bukkit.getScheduler().cancelTasks(this);
        io.shutdown();
    }
}