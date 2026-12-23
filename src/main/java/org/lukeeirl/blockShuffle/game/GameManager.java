package org.lukeeirl.blockShuffle.game;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.lukeeirl.blockShuffle.BlockShuffle;
import org.lukeeirl.blockShuffle.ui.SettingsGUI;
import org.lukeeirl.blockShuffle.util.CreeperManager;
import org.lukeeirl.blockShuffle.util.SkipManager;
import org.lukeeirl.blockShuffle.util.StatsManager;

import java.util.*;

import static org.lukeeirl.blockShuffle.util.PlayerUtils.prefixedMessage;

public class GameManager {
    private final World lobbyWorld;
    private final SettingsGUI settingsGUI;
    private final BlockShuffle plugin;
    private final YamlConfiguration settings;
    private final WorldService worldService;
    private final PlayerTracker tracker;
    private final ClassicBlockShuffle classicMode;
    private final ContinuousBlockShuffle continuousMode;
    private final FirstToBlockShuffle firstToMode;

    private BSGameMode activeMode;
    private GameStartSequence startSequence;

    public GameManager(PlayerTracker tracker, BlockShuffle plugin, YamlConfiguration settings, SettingsGUI settingsGUI, SkipManager skipManager, StatsManager stats, CreeperManager creeperManager) {
        this.settingsGUI = settingsGUI;
        this.tracker = tracker;
        this.plugin = plugin;
        this.settings = settings;
        this.worldService = new WorldService(plugin);
        this.lobbyWorld = Bukkit.getWorlds().getFirst();

        this.classicMode = new ClassicBlockShuffle(tracker, plugin, settings, settingsGUI, this.worldService, lobbyWorld, skipManager, stats, creeperManager);
        this.continuousMode = new ContinuousBlockShuffle(tracker, plugin, settings, settingsGUI, this.worldService, lobbyWorld, creeperManager);
        this.firstToMode = new FirstToBlockShuffle(tracker, plugin, settings, settingsGUI, this.worldService, lobbyWorld, creeperManager, stats);

        if (settingsGUI.isContinuousMode()) {
            this.activeMode = continuousMode;
        } else if (settingsGUI.isFirstToMode()) {
            this.activeMode = firstToMode;
        } else {
            this.activeMode = classicMode;
        }
    }

    public void startGame() {
        if (isInProgress()) {
            return;
        }

        if (settingsGUI.isContinuousMode()) {
            this.activeMode = continuousMode;
        } else if (settingsGUI.isFirstToMode()) {
            this.activeMode = firstToMode;
        } else {
            this.activeMode = classicMode;
        }

        BSGameMode mode = this.activeMode;
        this.startSequence = new GameStartSequence(
                plugin,
                worldService,
                settings.getInt("startCountdownSeconds", 5),
                settings.getInt("spawnPregenChunkRadius", 2),
                settings.getInt("worldGenTimeoutSeconds", 60) * 1000L,
                gameWorld -> {
                    this.startSequence = null;
                    mode.startGame(gameWorld);
                });
        this.startSequence.start();
    }

    public void resetGame() {
        // Stopping mid-countdown never reached the game mode, so there is nothing for it to unwind.
        if (startSequence != null && startSequence.isActive()) {
            startSequence.cancel();
            startSequence = null;
            return;
        }

        if (activeMode != null && activeMode.isInProgress()) {
            activeMode.resetGame();
        }
    }

    /** Drops the start sequence on plugin shutdown without touching worlds the scheduler can no longer delete. */
    public void shutdown() {
        if (startSequence != null) {
            startSequence.abandon();
            startSequence = null;
        }
    }

    public boolean isStarting() {
        return startSequence != null && startSequence.isActive();
    }

    public void playerStandingOnBlock(Player player) {
        if (activeMode != null) {
            activeMode.playerStandingOnBlock(player);
        }
    }

    public void playerJoined(Player player) {
        if (activeMode != null) {
            activeMode.playerJoined(player);
        }
    }

    public void sendPlayerToLobby(Player player) {
        if (activeMode != null) {
            activeMode.sendPlayerToLobby(player);
        }
    }

    public boolean trySkip(UUID uuid) {
        if (activeMode != null) {
            return activeMode.trySkip(uuid);
        }
        return false;
    }

    public void enterSpectatorMode(Player player) {
        if (activeMode != null) {
            activeMode.enterSpectatorMode(player);
        }
    }

    public void readyAllPlayers() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID uuid = player.getUniqueId();
            if (!tracker.getReadyPlayers().contains(uuid)) {
                tracker.getReadyPlayers().add(uuid);
                Bukkit.broadcast(prefixedMessage(
                        Component.text(player.getName() + " ", NamedTextColor.WHITE)
                                .append(Component.text("is now ready (forced)", NamedTextColor.GREEN))));
            }
        }
        BlockShuffle.logger.info("[ReadyAll] All online players have been marked as ready.");
    }

    public World getCurrentGameWorld() {
        if (activeMode != null) {
            return activeMode.getCurrentGameWorld();
        }
        return null;
    }

    public World getLobbyWorld() {
        return this.lobbyWorld;
    }

    public boolean isInProgress() {
        if (isStarting()) {
            return true;
        }
        if (activeMode != null) {
            return activeMode.isInProgress();
        }
        return false;
    }

    public boolean isPvpEnabled() {
        return settingsGUI.isPvpEnabled();
    }

    public boolean tryGetNewBlock(UUID uuid) {
        if (activeMode != null && activeMode instanceof FirstToBlockShuffle) {
            return ((FirstToBlockShuffle) activeMode).tryGetNewBlock(uuid);
        }
        return false;
    }
}
