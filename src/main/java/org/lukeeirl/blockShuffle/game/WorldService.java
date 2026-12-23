package org.lukeeirl.blockShuffle.game;

import io.papermc.paper.math.Position;
import org.bukkit.Bukkit;
import org.bukkit.GameRules;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.lukeeirl.blockShuffle.BlockShuffle;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Creates and tears down the per-game worlds.
 *
 * <p>World creation has to happen on the main thread, and Paper refuses it outright while worlds
 * are being ticked, so every call here needs to come from a scheduler task rather than straight out
 * of an event handler. The expensive part — generating the terrain players actually land in — is
 * handled separately by {@link ChunkPregenerator} while the start countdown plays.
 */
public class WorldService {

    private final Plugin plugin;

    public WorldService(Plugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Creates a single dimension. All three dimensions of one game share a seed, the way vanilla
     * does it.
     *
     * @throws IllegalStateException if the server refuses to create the world
     */
    public World createWorld(String name, World.Environment environment, long seed) {
        World world = new WorldCreator(name)
                .environment(environment)
                .seed(seed)
                // Skip vanilla's synchronous spawn search. Only the validated locations are used for players.
                .forcedSpawnPosition(Position.block(8, 80, 8), 0f, 0f)
                .createWorld();

        if (world == null) {
            throw new IllegalStateException("Server returned no world for " + name);
        }

        applyWorldSettings(world);
        return world;
    }

    private void applyWorldSettings(World world) {
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setGameRule(GameRules.SPAWN_PHANTOMS, false);
        world.setViewDistance(16);
        world.setSimulationDistance(10);
    }

    /**
     * Unloads an overworld along with its linked nether and end, then deletes the folders off the
     * main thread. Only call this once nothing is still generating chunks into them, or the delete
     * will race the worldgen threads still writing region files.
     */
    public void deleteWorlds(World overworld) {
        if (overworld == null) {
            return;
        }

        String baseName = overworld.getName();
        File container = overworld.getWorldFolder().getParentFile();
        List<File> foldersToDelete = new ArrayList<>();

        for (String name : linkedWorldNames(baseName)) {
            World loaded = Bukkit.getWorld(name);

            if (loaded != null) {
                evacuate(loaded);

                if (!Bukkit.unloadWorld(loaded, false)) {
                    // Leaving the folder alone is the safe call — deleting a loaded world's files
                    // corrupts it out from under the server.
                    BlockShuffle.logger.warning("[World] Could not unload " + name + ", leaving its folder in place");
                    continue;
                }
            }

            foldersToDelete.add(new File(container, name));
        }

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> foldersToDelete.forEach(WorldService::deleteRecursively));
    }

    static List<String> linkedWorldNames(String baseName) {
        return List.of(baseName, baseName + "_nether", baseName + "_the_end");
    }

    /** Anyone still standing in a world blocks the unload, so move stragglers to the lobby first. */
    private void evacuate(World world) {
        World lobby = Bukkit.getWorlds().getFirst();
        if (lobby.equals(world)) {
            return;
        }

        for (Player player : world.getPlayers()) {
            player.teleport(lobby.getSpawnLocation());
        }
    }

    private static void deleteRecursively(File folder) {
        File[] children = folder.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        folder.delete();
    }
}
