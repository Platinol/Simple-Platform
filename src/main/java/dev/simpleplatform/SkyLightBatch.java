package dev.simpleplatform;

import java.util.Arrays;
import net.minecraft.block.state.IBlockState;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/**
 * Recompute the sky light affected by one 16x16 roof, on the server thread.
 * Direct sunlight is level 15 and indirect light loses at least one per step.
 * A fixed boundary 15 blocks away therefore isolates the affected volume.
 * Buffers are shared between jobs. No chunks are kept between ticks.
 */
final class SkyLightBatch {
    private static final int WIDTH = 48;
    private static final int X = 258; // one sentinel at each end of a Y column
    private static final int Z = X * WIDTH;
    private static final int COUNT = Z * WIDTH;
    private final byte[] light = new byte[COUNT];
    private final byte[] opacity = new byte[COUNT];
    private final int[] next = new int[COUNT];
    private final int[] head = new int[16];
    private final int[] heights = new int[WIDTH * WIDTH];
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

    static Chunk[] loadedArea(WorldServer world, ChunkPos center) {
        Chunk[] chunks = new Chunk[9];
        for (int i = 0; i < chunks.length; i++) {
            long key = ChunkPos.asLong(center.x + i % 3 - 1, center.z + i / 3 - 1);
            // getLoadedChunk would cancel pending unloads in neighboring chunks.
            Chunk c = world.getChunkProvider().id2ChunkMap.get(key);
            if (c == null || !c.isLoaded() || !c.isTerrainPopulated() || !c.isLightPopulated()) return null;
            chunks[i] = c;
        }
        return chunks;
    }

    static boolean hasNearbyBlockLight(WorldServer world, BlockPos pos) {
        for (EnumFacing face : EnumFacing.values()) {
            if (world.getLightFor(EnumSkyBlock.BLOCK, pos.offset(face)) > 1) return true;
        }
        return false;
    }

    void rebuild(WorldServer world, Chunk[] area, int lowest, int roofY) {
        int low = Math.max(0, lowest - 14);
        int high = Math.min(255, roofY + 14);
        Arrays.fill(light, (byte) 0);
        Arrays.fill(opacity, (byte) 0);
        Arrays.fill(head, 0);
        for (int z = 0; z < WIDTH; z++) {
            for (int x = 0; x < WIDTH; x++) {
                heights[z * WIDTH + x] = area[index(x,z)].getHeightValue(x & 15, z & 15);
            }
        }
        for (int z = 1; z <= 46; z++) {
            for (int x = 1; x <= 46; x++) {
                readColumn(world, area[index(x,z)], x, z, low, high);
            }
        }
        // Visit the brightest frontier first. The attenuation is a property of
        // the destination, so the first successful visit is its brightest one.
        for (int level = 15; level > 1; level--) {
            for (int i = head[level]; i != 0; i = next[i]) {
                spread(i - 1, level);
                spread(i + 1, level);
                spread(i - X, level);
                spread(i + X, level);
                spread(i - Z, level);
                spread(i + Z, level);
            }
        }
        int[] dirty = new int[9];
        // The center section changed even if none of its light values did.
        // generateSkylightMap can also have changed lower sections on undo.
        for (int s = low >> 4; s <= (roofY >> 4); s++) dirty[4] |= 1 << s;
        for (int z = 2; z <= 45; z++) {
            for (int x = 2; x <= 45; x++) {
                int slot = index(x, z);
                dirty[slot] |= writeColumn(area[slot], x, z, low, high);
            }
        }
        for (int i = 0; i < 9; i++) {
            if (dirty[i] != 0) sync(world, area[i], dirty[i]);
        }
    }

    private static int index(int x, int z) {
        return (x >> 4) + (z >> 4) * 3;
    }

    private void readColumn(WorldServer world, Chunk chunk, int x, int z, int low, int high) {
        int column = z * WIDTH + x;
        int base = column * X + 1;
        int h = heights[column];
        int localX = x & 15, localZ = z & 15;
        ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
        boolean outside = x == 1 || z == 1 || x == 46 || z == 46;
        for (int y = low - 1; y <= high + 1; y++) {
            int i = base + y;
            if (y < 0) continue;
            if (y >= h) {
                // Interior direct sky is a constant source. Only the surface
                // and the sides facing a shadow need to enter the queue.
                light[i] = 15;
                if (y == h || y < heights[column - 1] || y < heights[column + 1]
                        || y < heights[column - WIDTH] || y < heights[column + WIDTH]) push(i, 15);
                continue;
            }
            ExtendedBlockStorage section = sections[y >> 4];
            if (outside || y < low || y > high) {
                if (section != Chunk.NULL_BLOCK_STORAGE) {
                    push(i, section.getSkyLight(localX, y & 15, localZ));
                }
                continue;
            }
            int cost = 1;
            if (section != Chunk.NULL_BLOCK_STORAGE && !section.isEmpty()) {
                IBlockState state = section.get(localX, y & 15, localZ);
                cursor.setPos((chunk.x << 4) + localX, y, (chunk.z << 4) + localZ);
                cost = Math.max(1, state.getLightOpacity(world, cursor));
            }
            if (cost < 15) opacity[i] = (byte) cost;
        }
    }

    private void spread(int i, int level) {
        int cost = opacity[i];
        if (cost != 0 && cost < level && light[i] == 0) push(i, level - cost);
    }

    private void push(int i, int level) {
        light[i] = (byte) level;
        if (level <= 1) return;
        next[i] = head[level];
        head[level] = i;
    }

    private int writeColumn(Chunk chunk, int x, int z, int low, int high) {
        int column = z * WIDTH + x;
        int base = column * X + 1;
        int mask = 0;
        ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
        for (int y = low; y <= high; y++) {
            ExtendedBlockStorage section = sections[y >> 4];
            int value = light[base + y];
            if (section == Chunk.NULL_BLOCK_STORAGE) {
                // Absent sections implicitly store 15 above the height map
                // and 0 below it. Allocate only if side light needs storage.
                if (value == (y >= heights[column] ? 15 : 0)) continue;
                section = newSkySection(chunk, y & ~15);
                sections[y >> 4] = section;
            } else if (section.getSkyLight(x & 15, y & 15, z & 15) == value) {
                continue;
            }
            section.setSkyLight(x & 15, y & 15, z & 15, value);
            mask |= 1 << (y >> 4);
        }
        return mask;
    }

    private static ExtendedBlockStorage newSkySection(Chunk chunk, int yBase) {
        ExtendedBlockStorage section = new ExtendedBlockStorage(yBase, true);
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            int start = Math.max(0, chunk.getHeightValue(x,z) - yBase);
            for (int y = start; y < 16; y++) section.setSkyLight(x, y, z, 15);
        }
        return section;
    }

    private static void sync(WorldServer world, Chunk chunk, int mask) {
        chunk.markDirty();
        PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(chunk.x, chunk.z);
        if (entry == null || !entry.isSentToPlayers()) return;
        // A full 0xffff packet omits empty sections, which can contain side light.
        if (mask == 0xffff) {
            entry.sendPacket(new SPacketChunkData(chunk, 0xff00));
            mask = 0x00ff;
        }
        entry.sendPacket(new SPacketChunkData(chunk, mask));
    }
}
