package ir.binercraft.connector.velocity;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import ir.binercraft.connector.common.ConnectorApi;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

@Plugin(
        id = "binerconnector",
        name = "BinerConnector",
        version = "1.0.0",
        description = "Connects BinerCraft website accounts and synchronizes the Minecraft network."
)
public final class BinerConnectorVelocity {
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;
    private final AtomicBoolean initialized = new AtomicBoolean(false);
    private ConnectorApi api;
    private Properties config;

    @Inject
    public BinerConnectorVelocity(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        if (!initialized.compareAndSet(false, true)) return;
        try {
            Files.createDirectories(dataDirectory);
            config = loadConfig();
            String apiUrl = config.getProperty("api-base-url", "").trim();
            String apiKey = config.getProperty("api-key", "").trim();
            if (apiUrl.isBlank() || apiKey.isBlank()) {
                logger.error("Set api-base-url and api-key in {}/config.properties. Connector tasks are disabled.", dataDirectory);
                return;
            }

            api = new ConnectorApi(apiUrl, apiKey);
            long syncSeconds = positiveLong("server-sync-interval-seconds", 30L);
            long pollSeconds = positiveLong("command-poll-interval-seconds", 5L);

            proxy.getScheduler().buildTask(this, this::syncServers)
                    .delay(Duration.ofSeconds(2))
                    .repeat(Duration.ofSeconds(syncSeconds))
                    .schedule();

            proxy.getScheduler().buildTask(this, this::pollCommands)
                    .delay(Duration.ofSeconds(3))
                    .repeat(Duration.ofSeconds(pollSeconds))
                    .schedule();

            logger.info("BinerConnector Velocity module enabled. Network server discovery is active.");
        } catch (Exception exception) {
            logger.error("Could not initialize BinerConnector: {}", exception.getMessage());
        }
    }

    private Properties loadConfig() throws IOException {
        Path file = dataDirectory.resolve("config.properties");
        if (!Files.exists(file)) {
            Properties defaults = new Properties();
            defaults.setProperty("api-base-url", "https://binercraft.ir/bapi/api/connector");
            defaults.setProperty("api-key", "REPLACE_WITH_THE_SAME_SECRET_AS_BAPI");
            defaults.setProperty("server-sync-interval-seconds", "30");
            defaults.setProperty("command-poll-interval-seconds", "5");
            defaults.setProperty("allowed-command-prefixes", "send,server,alert");
            try (var writer = Files.newBufferedWriter(file)) {
                defaults.store(writer, "BinerConnector Velocity settings");
            }
            return defaults;
        }

        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(file)) {
            properties.load(reader);
        }
        return properties;
    }

    private long positiveLong(String key, long fallback) {
        try {
            return Math.max(1L, Long.parseLong(config.getProperty(key, Long.toString(fallback)).trim()));
        } catch (RuntimeException exception) {
            return fallback;
        }
    }

    private void syncServers() {
        if (api == null) return;
        JsonArray servers = new JsonArray();

        proxy.getAllServers().forEach(server -> {
            String id = server.getServerInfo().getName();
            JsonObject item = new JsonObject();
            item.addProperty("id", id);
            item.addProperty("name", id);
            servers.add(item);
        });

        JsonObject payload = new JsonObject();
        payload.add("servers", servers);
        try {
            api.post("/servers/sync", payload);
        } catch (Exception exception) {
            logger.warn("Could not publish Velocity backend list: {}", exception.getMessage());
        }
    }

    private void pollCommands() {
        if (api == null) return;
        JsonObject request = new JsonObject();
        request.addProperty("serverId", "velocity");

        try {
            JsonObject response = api.post("/commands/claim", request);
            if (!response.has("commands") || !response.get("commands").isJsonArray()) return;
            for (var element : response.getAsJsonArray("commands")) {
                if (element.isJsonObject()) executeDelivery(element.getAsJsonObject());
            }
        } catch (Exception exception) {
            logger.debug("Velocity command queue poll failed: {}", exception.getMessage());
        }
    }

    private void executeDelivery(JsonObject delivery) {
        String id = string(delivery, "id");
        String raw = string(delivery, "command");
        String username = string(delivery, "playerUsername");
        String uuid = string(delivery, "playerUuid");
        String product = string(delivery, "productId");

        try {
            if (!username.matches("^[A-Za-z0-9_]{3,16}$")) {
                throw new IllegalArgumentException("Invalid player name.");
            }
            if (!raw.matches("[^\\r\\n;\\x60]{1,300}")) {
                throw new IllegalArgumentException("Unsupported characters in command.");
            }

            String command = raw.trim();
            while (command.startsWith("/")) command = command.substring(1);
            command = command.replace("{player}", username)
                    .replace("{uuid}", uuid)
                    .replace("{server}", "velocity")
                    .replace("{product}", product);

            if (command.contains("{") || command.contains("}")) {
                throw new IllegalArgumentException("Unknown command placeholder.");
            }
            if (!isAllowedCommand(command)) {
                throw new IllegalArgumentException("Command prefix is not allowed by Velocity config.");
            }

            final String dispatch = command;
            proxy.getCommandManager()
                    .executeAsync(proxy.getConsoleCommandSource(), dispatch)
                    .whenComplete((accepted, error) -> {
                        boolean ok = error == null && Boolean.TRUE.equals(accepted);
                        String message = error == null
                                ? (ok ? "Proxy command dispatched." : "Velocity rejected the command.")
                                : error.getMessage();
                        acknowledge(id, ok, message);
                    });
        } catch (Exception exception) {
            acknowledge(id, false, exception.getMessage() == null ? "Command rejected." : exception.getMessage());
        }
    }

    private boolean isAllowedCommand(String command) {
        String candidate = command.toLowerCase(Locale.ROOT).trim();
        String raw = config.getProperty("allowed-command-prefixes", "");
        for (String entry : raw.split(",")) {
            String prefix = entry.trim().toLowerCase(Locale.ROOT);
            if (!prefix.isBlank() && (candidate.equals(prefix) || candidate.startsWith(prefix + " "))) return true;
        }
        return false;
    }

    private String string(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : "";
    }

    private void acknowledge(String commandId, boolean success, String message) {
        if (api == null || commandId.isBlank()) return;
        JsonObject body = new JsonObject();
        body.addProperty("commandId", commandId);
        body.addProperty("serverId", "velocity");
        body.addProperty("success", success);
        body.addProperty("result", message == null ? "" : message);
        try {
            api.post("/commands/ack", body);
        } catch (Exception exception) {
            logger.warn("Could not acknowledge Velocity command {}: {}", commandId, exception.getMessage());
        }
    }
}