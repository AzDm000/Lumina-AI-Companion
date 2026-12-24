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
import java.util.List;
import java.util.UUID;

public final class AgentConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static AgentConfig INSTANCE = new AgentConfig();

    public String botName = "Deepseek";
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
    public List<String> extraAdminUuids = new ArrayList<>();
    public SavedState lastState = null;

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

    public static void save() {
        try {
            Files.createDirectories(configDir());
            Files.writeString(configFile(), GSON.toJson(INSTANCE), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("[LuminaAgent] Failed to save config.json", e);
        }
    }
}
