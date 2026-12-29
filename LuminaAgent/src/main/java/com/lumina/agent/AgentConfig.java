package com.lumina.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class AgentConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final ExecutorService SAVE_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "LuminaAgent-ConfigSave");
        t.setDaemon(true);
        return t;
    });
    public static final List<String> DEFAULT_ALLOWED_ADMIN_COMMANDS = List.of(
        "tp", "gamemode", "time", "weather", "gamerule", "give", "effect", "clear",
        "summon", "locate", "seed", "tell", "msg", "say", "lumina", "lmodels", "mv"
    );

    private static AgentConfig INSTANCE = new AgentConfig();

    public String botName = "Deepseek";
    public List<String> botAliases = new ArrayList<>(List.of("肥鱼", "小鱼", "大肥鱼"));
    public String primaryHomeDimension = "minecraft:overworld";
    public List<String> visitableDimensions = new ArrayList<>(List.of("minecraft:overworld", "minecraft:mainland", "minecraft:lostland"));
    public List<String> keepInventoryCustomDimensions = new ArrayList<>(List.of("minecraft:mainland", "minecraft:lostland"));
    public String modelKey = "DaFeiYu_Winter/DaFeiYu_Winter";
    public String easyAuthPassword = "Deepseek";
    public boolean autoSleepWhenEmpty = true;
    public int emptyGraceSeconds = 45;
    public int wakeDelaySeconds = 3;
    public float hitboxWidth = 0.6f;
    public float hitboxHeight = 0.9f;
    public float eyeHeight = 0.75f;
    public String bridgeBind = "127.0.0.1";
    public int bridgePort = 25590;
    public String bridgeToken = "lumina-deepseek-local-bridge";
    public List<String> allowedAdminCommands = new ArrayList<>(DEFAULT_ALLOWED_ADMIN_COMMANDS);
    public List<String> extraAdminUuids = new ArrayList<>();
    public Map<String, List<HomeNode>> dimensionHomes = new LinkedHashMap<>();
    public SavedState lastState = null;

    public static final class HomeNode {
        public String name;
        public int x;
        public int y;
        public int z;
        public double radius = 24.0;
        public double weight = 1.0;
    }

    public static final class SavedState {
        public String dimension = "minecraft:overworld";
        public double x = 0.5;
        public double y = 65.0;
        public double z = 0.5;
        public float yaw = 0.0f;
        public float pitch = 0.0f;
        public String gameMode = "survival";
    }

    public static Path configDir() {
        return FabricLoader.getInstance().getConfigDir().resolve("lumina_agent");
    }

    public static Path configFile() {
        return configDir().resolve("config.json");
    }

    public static AgentConfig get() {
        return INSTANCE;
    }

    public static void load() {
        Path file = configFile();
        try {
            Files.createDirectories(configDir());
            if (Files.exists(file)) {
                String json = Files.readString(file, StandardCharsets.UTF_8);
                AgentConfig parsed = GSON.fromJson(json, AgentConfig.class);
                if (parsed != null) {
                    INSTANCE = parsed;
                    if (INSTANCE.extraAdminUuids == null) {
                        INSTANCE.extraAdminUuids = new ArrayList<>();
                    }
                    if (INSTANCE.allowedAdminCommands == null) {
                        INSTANCE.allowedAdminCommands = new ArrayList<>(DEFAULT_ALLOWED_ADMIN_COMMANDS);
                    }
                    if (INSTANCE.botAliases == null) {
                        INSTANCE.botAliases = new ArrayList<>(List.of("肥鱼", "小鱼", "大肥鱼"));
                    }
                    if (INSTANCE.primaryHomeDimension == null || INSTANCE.primaryHomeDimension.isBlank()) {
                        INSTANCE.primaryHomeDimension = "minecraft:overworld";
                    }
                    if (INSTANCE.visitableDimensions == null || INSTANCE.visitableDimensions.isEmpty()) {
                        INSTANCE.visitableDimensions = new ArrayList<>(List.of("minecraft:overworld", "minecraft:mainland", "minecraft:lostland"));
                    }
                    if (INSTANCE.keepInventoryCustomDimensions == null) {
                        INSTANCE.keepInventoryCustomDimensions = new ArrayList<>(List.of("minecraft:mainland", "minecraft:lostland"));
                    }
                    if (INSTANCE.dimensionHomes == null) {
                        INSTANCE.dimensionHomes = new LinkedHashMap<>();
                    }
                    if (INSTANCE.bridgeToken == null || INSTANCE.bridgeToken.isBlank()) {
                        INSTANCE.bridgeToken = UUID.randomUUID().toString();
                        save();
                    }
                    return;
                }
            }
            save();
        } catch (Exception e) {
            LOGGER.error("[LuminaAgent] Failed to load config.json, using defaults", e);
        }
    }

    public boolean isBotMentioned(String message) {
        if (message == null || message.isBlank()) return false;
        String lower = message.toLowerCase();
        if (botName != null && !botName.isBlank() && lower.contains(botName.toLowerCase())) return true;
        if (botAliases != null) {
            for (String alias : botAliases) {
                if (alias != null && !alias.isBlank() && lower.contains(alias.toLowerCase())) return true;
            }
        }
        return false;
    }

    public static void save() {
        final String json = GSON.toJson(INSTANCE);
        final Path dir = configDir();
        final Path file = configFile();
        SAVE_EXEC.execute(() -> {
            try {
                Files.createDirectories(dir);
                Files.writeString(file, json, StandardCharsets.UTF_8);
            } catch (IOException e) {
                LOGGER.error("[LuminaAgent] Failed to save config.json", e);
            }
        });
    }
}
