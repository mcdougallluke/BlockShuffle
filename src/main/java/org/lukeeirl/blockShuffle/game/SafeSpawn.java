package org.lukeeirl.blockShuffle.game;

import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;

final class SafeSpawn {
    private SafeSpawn() {}

    // Stay inside one already loaded chunk, including the entire 3x3 landing area.
    static Location find(Chunk chunk) {
        World world = chunk.getWorld();
        for (int dx = 2; dx <= 14; dx += 2) {
            for (int dz = 2; dz <= 14; dz += 2) {
                int x = (chunk.getX() << 4) + dx;
                int z = (chunk.getZ() << 4) + dz;
                int y = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                if (y >= world.getMinHeight() && y + 2 < world.getMaxHeight()
                        && isClear(world, x, y, z)) {
                    return new Location(world, x + 0.5, y + 1, z + 0.5);
                }
            }
        }
        return null;
    }

    private static boolean isClear(World world, int x, int y, int z) {
        for (int i = x - 1; i <= x + 1; i++) {
            for (int j = z - 1; j <= z + 1; j++) {
                Material ground = world.getBlockAt(i, y, j).getType();
                if (!ground.isOccluding() || !ground.isSolid() || ground == Material.MAGMA_BLOCK
                        || ground == Material.BEDROCK || ground == Material.POWDER_SNOW
                        || !world.getBlockAt(i, y + 1, j).isEmpty()
                        || !world.getBlockAt(i, y + 2, j).isEmpty()) {
                    return false;
                }
            }
        }
        return true;
    }
}
