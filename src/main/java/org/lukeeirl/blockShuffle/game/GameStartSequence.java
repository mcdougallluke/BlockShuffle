package org.lukeeirl.blockShuffle.game;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import org.lukeeirl.blockShuffle.BlockShuffle;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.logging.Level;

import static org.lukeeirl.blockShuffle.util.PlayerUtils.prefixedMessage;

/**
 * Runs the gap between {@code /bs start} and the game actually beginning.
 *
 * <p>The three dimensions are created one tick apart so no single tick pays for all of them, then
 * the overworld's spawn area is generated in the background while a countdown plays. The game
 * launches at whichever comes later — the countdown reaching zero, or generation finishing — with a
 * hard timeout so a slow machine can never strand everyone in the lobby.
 */
public final class GameStartSequence implements Listener {

    private int slowTicks;
    private double worstTick;
    private String phase = "creating worlds";
    private String worstPhase = "starting";
    private World end;

    private final BlockShuffle plugin;
    private final WorldService worldService;
    private final Consumer<World> onReady;
    private final int countdownSeconds;
    private final int chunkRadius;
    private final long generationTimeoutMillis;

    private BukkitTask countdownTask;
    private ChunkPregenerator pregenerator;
    private World overworld;
    private int secondsLeft;
    private long generationDeadline;
    private long startedAt;
    private boolean active;
    private boolean cancelled;

    GameStartSequence(BlockShuffle plugin,
                      WorldService worldService,
                      int countdownSeconds,
                      int chunkRadius,
                      long generationTimeoutMillis,
                      Consumer<World> onReady) {
        this.plugin = plugin;
        this.worldService = worldService;
        this.countdownSeconds = Math.max(0, countdownSeconds);
        this.chunkRadius = Math.clamp(chunkRadius, 0, 16);
        this.generationTimeoutMillis = Math.max(1000L, generationTimeoutMillis);
        this.onReady = onReady;
    }

    void start() {
        active = true;
        startedAt = System.nanoTime();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.broadcast(prefixedMessage(Component.text("The game is starting...", NamedTextColor.GREEN)));

        long seed = ThreadLocalRandom.current().nextLong();
        String baseName = "blockshuffle_" + System.currentTimeMillis();

        // One dimension per tick. Creation itself must be on the main thread and cannot run while
        // worlds are ticking, which is why it goes through the scheduler rather than inline.
        createOnTick(1L, baseName, World.Environment.NORMAL, seed);
        createOnTick(2L, baseName + "_nether", World.Environment.NETHER, seed);
        createOnTick(3L, baseName + "_the_end", World.Environment.THE_END, seed);
        Bukkit.getScheduler().runTaskLater(plugin, this::beginCountdown, 4L);
    }

    private void createOnTick(long delayTicks, String name, World.Environment environment, long seed) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (cancelled) {
                return;
            }

            try {
                phase = "creating " + environment;
                long begunAt = System.nanoTime();
                World world = worldService.createWorld(name, environment, seed);
                long millis = (System.nanoTime() - begunAt) / 1_000_000L;
                BlockShuffle.logger.info("[World Gen] Main thread created " + name + " in " + millis + "ms");

                if (environment == World.Environment.NORMAL) {
                    overworld = world;
                } else if (environment == World.Environment.THE_END) {
                    end = world;
                }
            } catch (RuntimeException e) {
                BlockShuffle.logger.log(Level.SEVERE, "[World Gen] Failed to create " + name, e);
                abort();
            }
        }, delayTicks);
    }

    private void beginCountdown() {
        if (cancelled) {
            return;
        }

        if (overworld == null || end == null) {
            BlockShuffle.logger.severe("[World Gen] Missing game dimension, aborting start");
            abort();
            return;
        }

        phase = "async spawn preparation";
        pregenerator = new ChunkPregenerator(plugin, overworld, end, chunkRadius);
        pregenerator.start();

        generationDeadline = System.nanoTime() + generationTimeoutMillis * 1_000_000L;
        secondsLeft = countdownSeconds;
        countdownTask = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
        tick();
    }

    private void tick() {
        if (cancelled) {
            return;
        }

        if (pregenerator.failed()) {
            abort();
            return;
        }
        if (!pregenerator.future().isDone() && System.nanoTime() >= generationDeadline) {
            BlockShuffle.logger.warning("[World Gen] Spawn preparation timed out after " + generationTimeoutMillis + "ms");
            abort();
            return;
        }
        if (pregenerator.future().isDone()) phase = "countdown";

        if (secondsLeft > 0) {
            if (secondsLeft <= 5) {
                showCountdownTitle(secondsLeft);
            }

            secondsLeft--;
            return;
        }

        if (pregenerator.future().isDone()) {
            launch();
        }
    }

    @EventHandler
    public void onTickEnd(ServerTickEndEvent event) {
        double ms = event.getTickDuration();
        if (ms > 50) slowTicks++;
        if (ms > worstTick) {
            worstTick = ms;
            worstPhase = phase;
        }
        if (!active) {
            HandlerList.unregisterAll(this);
            BlockShuffle.logger.info("[World Gen] " + (cancelled ? "Cancelled" : "Startup")
                    + " elapsed=" + (System.nanoTime() - startedAt) / 1_000_000
                    + "ms, peak server tick=" + Math.round(worstTick * 100) / 100.0
                    + "ms during " + worstPhase + ", ticks over 50ms=" + slowTicks);
        }
    }

    private void launch() {
        active = false;
        stopCountdown();

        phase = "game start and teleports";
        long begunAt = System.nanoTime();
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.playSound(player.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, 0.6f, 1.2f);
        }

        try {
            onReady.accept(overworld);
        } finally {
            pregenerator.releaseTickets();
            BlockShuffle.logger.info("[World Gen] Main thread game start and teleports="
                    + (System.nanoTime() - begunAt) / 1_000_000.0 + "ms");
        }
    }

    /**
     * Stops the sequence and cleans up whatever was built. Safe to call at any point — world
     * deletion waits for in-flight chunk generation to drain first.
     */
    void cancel() {
        if (!active) {
            return;
        }

        active = false;
        cancelled = true;
        stopCountdown();

        if (pregenerator == null) {
            deleteWorlds();
            return;
        }

        pregenerator.cancel();
        pregenerator.future().whenComplete((ignored, error) ->
                Bukkit.getScheduler().runTask(plugin, this::deleteWorlds));
    }

    /** Cancels tasks without touching the worlds — for plugin shutdown, when the scheduler is going away. */
    void abandon() {
        HandlerList.unregisterAll(this);
        active = false;
        cancelled = true;
        stopCountdown();

        if (pregenerator != null) {
            pregenerator.cancel();
        }
    }

    boolean isActive() {
        return active;
    }

    private void abort() {
        Bukkit.broadcast(prefixedMessage(
                Component.text("The world could not be created - the game did not start", NamedTextColor.RED)));
        cancel();
    }

    private void deleteWorlds() {
        worldService.deleteWorlds(overworld);
        overworld = null;
    }

    private void stopCountdown() {
        if (countdownTask != null) {
            countdownTask.cancel();
            countdownTask = null;
        }
    }

    private void showCountdownTitle(int seconds) {
        Title title = Title.title(
                Component.text(seconds, NamedTextColor.YELLOW, TextDecoration.BOLD),
                Component.text("Get ready", NamedTextColor.GRAY),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(900), Duration.ofMillis(200)));

        for (Player player : Bukkit.getOnlinePlayers()) {
            player.showTitle(title);
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 1.0f, 1.0f);
        }
    }
}
