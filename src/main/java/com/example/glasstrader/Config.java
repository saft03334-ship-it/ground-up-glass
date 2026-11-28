package com.example.glasstrader;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class Config {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("glasstrader.json");

    /** One point on the circuit. type = walk | input | trade | output */
    public static class Stop {
        public String type;
        public double x, y, z;      // where the player stands
        public int cx, cy, cz;      // chest position (input / output only)
    }

    /** Each time the input chest is visited, the inventory is topped up to this many emeralds. */
    public int emeraldsPerRound = 16;
    /** Only trades whose result is this item are used. */
    public String tradeItem = "minecraft:glass";
    /** Ticks to wait after each trade so the server can sync. */
    public int tradeDelayTicks = 3;
    /** Inventory clicks sent per tick while moving items. */
    public int clicksPerTick = 2;
    /** How close (blocks) to a stop counts as "arrived". */
    public double arriveRadius = 0.4;
    /** Ticks to stand still after arriving before acting (lets momentum die). */
    public int settleTicks = 5;
    /** Sprint between stops. Walking is more accurate; sprinting can overshoot tight stops. */
    public boolean sprint = false;

    public List<Stop> stops = new ArrayList<>();

    public static Config load() {
        try {
            if (Files.exists(FILE)) {
                Config c = GSON.fromJson(Files.readString(FILE), Config.class);
                if (c != null) {
                    if (c.stops == null) c.stops = new ArrayList<>();
                    return c;
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        Config c = new Config();
        c.save();
        return c;
    }

    public void save() {
        try {
            Files.writeString(FILE, GSON.toJson(this));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
