package org.playerpoop.plugin;

import com.hypixel.hytale.server.core.entity.Entity;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.logger.HytaleLogger;

import org.hytaledevlib.lib.BlockHelper;
import org.hytaledevlib.lib.EntityHelper;
import org.hytaledevlib.lib.EventHelper;
import org.hytaledevlib.lib.PlayerHelper;
import org.hytaledevlib.lib.WorldHelper;

import javax.annotation.Nonnull;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

/**
 * PlayerPoop - A mod that makes players poop at random times during the day.
 * 
 * Poop is used for fertilizer in Hytale but can be hard to get early on.
 * This mod adds a mechanic where players poop 1-3 times per day at random times.
 */
public class PlayerPoopPlugin extends JavaPlugin {
    
    private static final HytaleLogger LOGGER = HytaleLogger.forEnclosingClass();
    private static final Random RANDOM = new Random();
    
    public PlayerPoopPlugin(@Nonnull com.hypixel.hytale.server.core.plugin.JavaPluginInit init) {
        super(init);
    }
    
    // Track scheduled poop times per player (UUID -> next poop hour)
    private static final Map<UUID, Integer> playerNextPoopHour = new ConcurrentHashMap<>();
    
    // Track last day we checked (to detect new days)
    private static final Map<UUID, Integer> playerLastPoopDay = new ConcurrentHashMap<>();
    
    // Track how many times player has pooped today
    private static final Map<UUID, Integer> playerPoopCountToday = new ConcurrentHashMap<>();
    
    // Configuration
    private static final int MIN_POOPS_PER_DAY = 1;      // Minimum poops per day
    private static final int MAX_POOPS_PER_DAY = 3;      // Maximum poops per day
    private static final int MIN_POOP_HOUR = 6;          // Earliest hour to poop (6 AM)
    private static final int MAX_POOP_HOUR = 22;         // Latest hour to poop (10 PM)
    
    // JSON persistence
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private File playerDataFolder;
    private static final int CHECK_INTERVAL_TICKS = 100; // Check every 5 seconds
    
    // Poop block ID - we'll place poop as a block
    private static final String POOP_BLOCK_ID = "Ingredient_Poop";
    
    private World world;
    private boolean timerStarted = false;
    
    @Override
    public void setup() {
        LOGGER.at(Level.INFO).log("=================================");
        LOGGER.at(Level.INFO).log("  PlayerPoop v1.0.0 Loading...");
        LOGGER.at(Level.INFO).log("  Natural fertilizer production!");
        LOGGER.at(Level.INFO).log("=================================");
        
        // Initialize player data folder
        playerDataFolder = getDataDirectory().resolve("playerdata").toFile();
        if (!playerDataFolder.exists()) {
            playerDataFolder.mkdirs();
            LOGGER.at(Level.INFO).log("Created player data folder: " + playerDataFolder.getAbsolutePath());
        }
        
        LOGGER.at(Level.INFO).log("PlayerPoop loaded successfully!");
    }
    
    @Override
    public void start() {
        // Register player join event directly (EventHelper.onPlayerJoinWorld is not implemented)
        this.getEventRegistry().registerGlobal(
            com.hypixel.hytale.server.core.event.events.player.AddPlayerToWorldEvent.class,
            event -> {
                World world = event.getWorld();
                
                // Set world reference if not already set
                if (this.world == null) {
                    this.world = world;
                    LOGGER.at(Level.INFO).log("World initialized: " + world.getName());
                }
                
                // Start scheduler if not already started
                if (!timerStarted) {
                    startPoopScheduler();
                }
                
                // Get player UUID from the holder
                com.hypixel.hytale.component.Holder<com.hypixel.hytale.server.core.universe.world.storage.EntityStore> holder = event.getHolder();
                com.hypixel.hytale.server.core.entity.UUIDComponent uuidComp = holder.getComponent(
                    com.hypixel.hytale.server.core.entity.UUIDComponent.getComponentType()
                );
                
                if (uuidComp != null) {
                    UUID uuid = uuidComp.getUuid();
                    
                    // Always try to load data (in case player reconnected)
                    if (!playerLastPoopDay.containsKey(uuid)) {
                        // Try to load saved data first
                        if (!loadPlayerData(uuid)) {
                            // No saved data, initialize fresh
                            int currentDay = WorldHelper.getDayOfYear(world);
                            playerLastPoopDay.put(uuid, currentDay - 1); // Set to yesterday so it triggers on first check
                            LOGGER.at(Level.INFO).log("Player " + uuid + " joined - poop tracking initialized (new)");
                        } else {
                            LOGGER.at(Level.INFO).log("Player " + uuid + " joined - poop tracking loaded from file");
                        }
                    } else {
                        LOGGER.at(Level.INFO).log("Player " + uuid + " already tracked (still in memory)");
                    }
                }
            }
        );
        
        // Register player disconnect event to save data and clear from memory
        this.getEventRegistry().registerGlobal(
            com.hypixel.hytale.server.core.event.events.player.PlayerDisconnectEvent.class,
            event -> {
                UUID uuid = event.getPlayerRef().getUuid();
                savePlayerData(uuid);
                
                // Clear from memory so it loads fresh on reconnect
                playerLastPoopDay.remove(uuid);
                playerNextPoopHour.remove(uuid);
                playerPoopCountToday.remove(uuid);
                
                LOGGER.at(Level.INFO).log("Saved and cleared poop data for player " + uuid);
            }
        );
        
        LOGGER.at(Level.INFO).log("PlayerPoop plugin started - waiting for players to join");
    }
    
    private void startPoopScheduler() {
        if (world == null || timerStarted) return;
        timerStarted = true;
        
        // Use WorldHelper tick interval to check poop schedules
        WorldHelper.onTickInterval(world, CHECK_INTERVAL_TICKS, (currentTick) -> {
            checkAllPlayersForScheduledPoop();
            LOGGER.at(Level.INFO).log("Current time: " + WorldHelper.getCurrentHour(world));
        });
        
        LOGGER.at(Level.INFO).log("Poop scheduler running (checking every " + (CHECK_INTERVAL_TICKS / 20) + " seconds)");
    }
    
    private void checkAllPlayersForScheduledPoop() {
        if (world == null) return;
        
        // Get current time info using WorldHelper
        int currentDay = WorldHelper.getDayOfYear(world);
        int currentHour = WorldHelper.getCurrentHour(world);
        
        for (Player player : world.getPlayers()) {
            UUID uuid = player.getUuid();
            
            // Check if it's a new day for this player
            int lastDay = playerLastPoopDay.getOrDefault(uuid, -1);
            if (currentDay != lastDay) {
                // New day! Schedule new poop times
                schedulePoopsForDay(uuid);
                playerLastPoopDay.put(uuid, currentDay);
                playerPoopCountToday.put(uuid, 0);
                savePlayerData(uuid); // Save after new day
                LOGGER.at(Level.INFO).log("New day " + currentDay + " - scheduled poops for " + EntityHelper.getName(player));
            }
            
            // Check if it's time to poop
            int nextPoopHour = playerNextPoopHour.getOrDefault(uuid, -1);
            int poopsToday = playerPoopCountToday.getOrDefault(uuid, 0);
            int maxPoops = MIN_POOPS_PER_DAY + RANDOM.nextInt(MAX_POOPS_PER_DAY - MIN_POOPS_PER_DAY + 1);
            
            if (nextPoopHour != -1 && currentHour >= nextPoopHour && poopsToday < maxPoops) {
                // Time to poop!
                spawnPoop(player);
                playerPoopCountToday.put(uuid, poopsToday + 1);
                
                // Schedule next poop for later today (or -1 if done for the day)
                if (poopsToday + 1 < maxPoops) {
                    int nextHour = currentHour + 2 + RANDOM.nextInt(4); // 2-5 hours later
                    if (nextHour <= MAX_POOP_HOUR) {
                        playerNextPoopHour.put(uuid, nextHour);
                        LOGGER.at(Level.INFO).log("Next poop scheduled for hour " + nextHour);
                    } else {
                        playerNextPoopHour.put(uuid, -1); // Done for today
                    }
                } else {
                    playerNextPoopHour.put(uuid, -1); // Done for today
                }
                savePlayerData(uuid); // Save after pooping
            }
        }
    }
    
    private void schedulePoopsForDay(UUID uuid) {
        // Schedule first poop at a random hour between MIN and MAX
        int firstPoopHour = MIN_POOP_HOUR + RANDOM.nextInt(MAX_POOP_HOUR - MIN_POOP_HOUR);
        playerNextPoopHour.put(uuid, firstPoopHour);
        LOGGER.at(Level.INFO).log("First poop scheduled for hour " + firstPoopHour);
        // Note: Caller will save data
    }
    
    private void spawnPoop(Player player) {
        try {
            String playerName = EntityHelper.getName(player);
            
            // Get player position using EntityHelper
            com.hypixel.hytale.math.vector.Vector3d pos = EntityHelper.getPosition(player);
            if (pos == null) {
                LOGGER.at(Level.WARNING).log("Could not get player position");
                return;
            }
            
            // Convert to block coordinates
            int blockX = (int) Math.floor(pos.x);
            int blockY = (int) Math.floor(pos.y);
            int blockZ = (int) Math.floor(pos.z);
            
            // Place poop block at player's feet (only if there's air)
            boolean placed = placePoopBlock(blockX, blockY, blockZ);
            
            if (placed) {
                LOGGER.at(Level.INFO).log(playerName + " pooped at (" + blockX + ", " + blockY + ", " + blockZ + ")");
                
                // Send a message to the player using PlayerHelper
                PlayerHelper.sendMessage(player, "You feel relieved...");
            }
            
        } catch (Exception e) {
            LOGGER.at(Level.WARNING).log("Error spawning poop: " + e.getMessage());
        }
    }
    
    private boolean placePoopBlock(int blockX, int blockY, int blockZ) {
        if (world == null) return false;
        
        try {
            // Player position is at their feet level
            // Just try to place poop at the player's feet position
            // BlockHelper will handle if the position is valid
            
            // Place the poop block using BlockHelper
            boolean success = BlockHelper.setBlockByName(world, blockX, blockY, blockZ, POOP_BLOCK_ID);
            
            if (success) {
                LOGGER.at(Level.INFO).log("Placed poop at (" + blockX + ", " + blockY + ", " + blockZ + ")");
            } else {
                LOGGER.at(Level.INFO).log("Could not place poop at (" + blockX + ", " + blockY + ", " + blockZ + ")");
            }
            
            return success;
            
        } catch (Exception e) {
            LOGGER.at(Level.WARNING).log("Error placing poop: " + e.getMessage());
            return false;
        }
    }
    
    /**
     * Save player poop data to JSON file
     */
    private void savePlayerData(UUID uuid) {
        if (playerDataFolder == null) return;
        
        try {
            File playerFile = new File(playerDataFolder, uuid.toString() + ".json");
            JsonObject data = new JsonObject();
            
            // Save all tracking data
            if (playerLastPoopDay.containsKey(uuid)) {
                data.addProperty("lastPoopDay", playerLastPoopDay.get(uuid));
            }
            if (playerNextPoopHour.containsKey(uuid)) {
                data.addProperty("nextPoopHour", playerNextPoopHour.get(uuid));
            }
            if (playerPoopCountToday.containsKey(uuid)) {
                data.addProperty("poopCountToday", playerPoopCountToday.get(uuid));
            }
            
            // Write to file
            try (FileWriter writer = new FileWriter(playerFile)) {
                GSON.toJson(data, writer);
            }
            
        } catch (IOException e) {
            LOGGER.at(Level.WARNING).log("Failed to save player data for " + uuid + ": " + e.getMessage());
        }
    }
    
    /**
     * Load player poop data from JSON file
     * @return true if data was loaded, false if no file exists
     */
    private boolean loadPlayerData(UUID uuid) {
        if (playerDataFolder == null) return false;
        
        try {
            File playerFile = new File(playerDataFolder, uuid.toString() + ".json");
            if (!playerFile.exists()) {
                return false;
            }
            
            // Read from file
            JsonObject data;
            try (FileReader reader = new FileReader(playerFile)) {
                data = GSON.fromJson(reader, JsonObject.class);
            }
            
            if (data == null) {
                return false;
            }
            
            // Load all tracking data
            if (data.has("lastPoopDay")) {
                playerLastPoopDay.put(uuid, data.get("lastPoopDay").getAsInt());
            }
            if (data.has("nextPoopHour")) {
                playerNextPoopHour.put(uuid, data.get("nextPoopHour").getAsInt());
            }
            if (data.has("poopCountToday")) {
                playerPoopCountToday.put(uuid, data.get("poopCountToday").getAsInt());
            }
            
            return true;
            
        } catch (Exception e) {
            LOGGER.at(Level.WARNING).log("Failed to load player data for " + uuid + ": " + e.getMessage());
            return false;
        }
    }
}
