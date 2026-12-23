package org.lukeeirl.blockShuffle.game;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

/** Paper completes getChunkAtAsync on the server thread. Never wait for it on that thread. */
final class ChunkPregenerator {
    private static final int MAX_IN_FLIGHT = 8;
    private static final int[][] DIRECTIONS = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
    private final List<Chunk> tickets = new ArrayList<>();
    private final Plugin plugin;
    private final World overworld;
    private final World end;
    private final int radius;
    private final Deque<int[]> pending = new ArrayDeque<>();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private BukkitTask task;
    private int inFlight;
    private int completed;
    private int probes;
    private boolean cancelled;
    private Throwable failure;
    private long started;
    private long searchNanos;

    ChunkPregenerator(Plugin plugin, World overworld, World end, int radius) {
        this.plugin = plugin;
        this.overworld = overworld;
        this.end = end;
        this.radius = radius;
    }

    void start() {
        started = System.nanoTime();
        // End portals use the End's spawn directly. Nether portals choose their own destination.
        probe(end, 0);
        probe(overworld, 0);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::pump, 1L, 1L);
    }

    private void probe(World world, int attempt) {
        // Sample progressively farther away if the origin is ocean or otherwise unsuitable.
        int ring = Math.max(0, attempt - 1) / DIRECTIONS.length;
        int distance = world == end ? 1 : 4 << ring;
        int[] direction = attempt == 0 ? new int[]{0, 0} : DIRECTIONS[(attempt - 1) % DIRECTIONS.length];
        int x = direction[0] * distance;
        int z = direction[1] * distance;
        probes++;
        request(world, x, z, attempt);
    }

    private void request(World world, int x, int z, int attempt) {
        inFlight++;
        try {
            world.getChunkAtAsync(x, z, true, false).whenComplete((chunk, error) -> {
                inFlight--;
                if (cancelled || failure != null) return;
                if (error != null) {
                    failure = error;
                    return;
                }
                try {
                    if (chunk == null || !chunk.isLoaded()) {
                        throw new IllegalStateException("Missing chunk " + world.getName() + " " + x + "," + z);
                    }
                    if (attempt >= 0) {
                        selectSpawn(chunk, attempt);
                    } else {
                        completed++;
                    }
                } catch (RuntimeException e) {
                    failure = e;
                }
            });
        } catch (RuntimeException e) {
            inFlight--;
            failure = e;
        }
    }

    private void selectSpawn(Chunk chunk, int attempt) {
        World world = chunk.getWorld();
        long before = System.nanoTime();
        Location spawn = SafeSpawn.find(chunk);
        searchNanos += System.nanoTime() - before;
        if (spawn == null) {
            int rings = world == end ? 1 : 3;
            if (attempt >= DIRECTIONS.length * rings) {
                throw new IllegalStateException("No safe spawn in " + world.getName());
            }
            probe(world, attempt + 1);
            return;
        }

        // Keep the destination resident even if generation finishes long before the countdown.
        if (chunk.addPluginChunkTicket(plugin)) tickets.add(chunk);
        if (!world.setSpawnLocation(spawn)) {
            throw new IllegalStateException("Cannot set spawn in " + world.getName());
        }
        plugin.getLogger().info("[World Gen] Safe spawn " + world.getName() + " at "
                + spawn.getBlockX() + "," + spawn.getBlockY() + "," + spawn.getBlockZ()
                + " after " + (attempt + 1) + " probes");
        completed++;
        if (world == overworld) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx != 0 || dz != 0) pending.add(new int[]{chunk.getX() + dx, chunk.getZ() + dz});
                }
            }
        }
    }

    private void pump() {
        int budget = MAX_IN_FLIGHT;
        while (!cancelled && failure == null && inFlight < MAX_IN_FLIGHT && !pending.isEmpty() && budget-- > 0) {
            int[] next = pending.remove();
            request(overworld, next[0], next[1], -1);
        }
        if ((cancelled || failure != null || pending.isEmpty()) && inFlight == 0) {
            task.cancel();
            plugin.getLogger().info("[World Gen] Async preparation elapsed=" + (System.nanoTime() - started) / 1_000_000
                    + "ms, main-thread terrain checks=" + searchNanos / 1_000_000.0
                    + "ms, probes=" + probes + ", ready=" + completed + "/" + total());
            drained.complete(null);
        }
    }

    void releaseTickets() {
        for (Chunk chunk : tickets) chunk.removePluginChunkTicket(plugin);
        tickets.clear();
    }

    void cancel() {
        cancelled = true;
        pending.clear();
        releaseTickets();
    }

    CompletableFuture<Void> future() {
        return drained;
    }

    boolean failed() {
        if (failure == null) return false;
        plugin.getLogger().log(Level.SEVERE, "[World Gen] Spawn preparation failed", failure);
        return true;
    }

    private int total() {
        int width = 2 * radius + 1;
        return width * width + 1;
    }
}
