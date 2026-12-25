package dev.simpleplatform;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldType;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/** One player's one-level history. No world, player or loaded chunk references. */
final class PlatformEdit {
    static final int BATCH_SIZE = 8;
    private static final int UPDATE_CLIENTS_NO_OBSERVERS = 2 | 16;

    final int dimension;
    final PlatformLayout layout;
    private final boolean replace;
    private final IBlockState inside, edge;
    private final boolean plainLayer;
    private final Deque<Changes> history = new ArrayDeque<>();
    private int next, cell;
    private Changes current;
    int changed, restored, skipped;
    long undoDeadline;

    // States are shared immutable objects. One reference per affected cell, not
    // a BlockPos + snapshot object for every block in a 1,937,664-cell edit.
    private static final class Changes {
        final ChunkPos chunk;
        final IBlockState[] oldStates = new IBlockState[256];
        final Map<Integer, NBTTagCompound> oldData = new HashMap<>();
        final Map<Integer, NBTTagCompound> placedData = new HashMap<>();
        boolean wasOpenSky;
        int undoCursor = 256;

        Changes(ChunkPos chunk) { this.chunk = chunk; }
    }

    PlatformEdit(int dimension, PlatformLayout layout, boolean replace, IBlockState inside, IBlockState edge) {
        this.dimension = dimension;
        this.layout = layout;
        this.replace = replace;
        this.inside = inside;
        this.edge = edge;
        plainLayer = (layout.borderWidth == 0 || plain(edge))
                && (layout.borderWidth * 2 == layout.tileWidth || plain(inside));
    }

    // Only inert vanilla cubes with no ticking, light emission, placement
    // callbacks or block entities can skip individual world.setBlockState calls.
    private static boolean plain(IBlockState state) {
        Block b = state.getBlock();
        return b == Blocks.CONCRETE || b == Blocks.STONE || b == Blocks.COBBLESTONE
                || b == Blocks.IRON_BLOCK || b == Blocks.GOLD_BLOCK || b == Blocks.DIAMOND_BLOCK
                || b == Blocks.BRICK_BLOCK || b == Blocks.WOOL;
    }

    boolean tryWholeLayer(WorldServer world, SkyLightBatch lighting, boolean undo) {
        if (!plainLayer || !world.provider.hasSkyLight() || world.captureBlockSnapshots
                || world.restoringBlockSnapshots || world.getWorldInfo().getTerrainType() == WorldType.DEBUG_ALL_BLOCK_STATES) {
            return false;
        }
        if (undo ? !history.getLast().wasOpenSky || history.getLast().undoCursor != 256 : cell != 0) return false;
        ChunkPos pos = nextChunk(undo);
        Chunk[] area = SkyLightBatch.loadedArea(world, pos);
        if (area == null) return false;
        Chunk chunk = area[4];
        int y = layout.y;
        int lowest = y;
        IBlockState air = Blocks.AIR.getDefaultState();
        for (int i = 0; i < 256; i++) {
            int x = i & 15, z = i >> 4;
            BlockPos p = pos.getBlock(x, y, z);
            int height = chunk.getHeightValue(x, z);
            if (undo) {
                // A later change or a new light source needs the ordinary undo
                // path, which checks each changed cell independently.
                if (height != y + 1 || chunk.getBlockState(p) != target(p)
                        || SkyLightBatch.hasNearbyBlockLight(world, p)) return false;
            } else {
                if (height > y || chunk.getBlockState(p) != air
                        || chunk.getLightFor(EnumSkyBlock.BLOCK, p) != 0) return false;
                lowest = Math.min(lowest, height);
            }
        }

        ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
        ExtendedBlockStorage section = sections[y >> 4];
        if (section == Chunk.NULL_BLOCK_STORAGE) {
            section = new ExtendedBlockStorage(y & ~15, true);
            sections[y >> 4] = section;
        }
        if (!undo) {
            Changes changes = new Changes(pos);
            changes.wasOpenSky = true;
            Arrays.fill(changes.oldStates, air);
            history.addLast(changes);
            changed += 256;
        }
        for (int i = 0; i < 256; i++) {
            int x = i & 15, z = i >> 4;
            section.set(x, y & 15, z, undo ? air : target(pos.getBlock(x, y, z)));
        }
        // Vanilla also invalidates the precipitation cache here. Clear old
        // heights first on undo so columns in void worlds can return to zero.
        if (undo) Arrays.fill(chunk.getHeightMap(), 0);
        chunk.generateSkylightMap();
        if (undo) {
            for (int height : chunk.getHeightMap()) lowest = Math.min(lowest, height);
        }
        lighting.rebuild(world, area, lowest, y);
        if (undo) {
            history.removeLast();
            restored += 256;
        } else {
            next++;
        }
        return true;
    }

    int remaining(boolean undo) {
        return undo ? history.size() : layout.chunks.size() - next;
    }

    int remainingCells(boolean undo) {
        if (!undo) return remaining(false) * 256 - cell;
        return history.isEmpty() ? 0 : (history.size() - 1) * 256 + history.getLast().undoCursor;
    }

    ChunkPos nextChunk(boolean undo) {
        return undo ? history.getLast().chunk : layout.chunks.get(next);
    }

    private IBlockState target(BlockPos pos) {
        return layout.isEdge(pos.getX(), pos.getZ()) ? edge : inside;
    }

    private static NBTTagCompound snapshot(World world, BlockPos pos, IBlockState state) {
        if (!state.getBlock().hasTileEntity(state)) return null;
        TileEntity tile = world.getTileEntity(pos);
        return tile == null ? null : tile.writeToNBT(new NBTTagCompound()).copy();
    }

    private static boolean place(World world, BlockPos pos, IBlockState state) {
        // Suppress item drops (e.g. from a replaced chest) to prevent duplication on undo.
        boolean previous = world.restoringBlockSnapshots;
        world.restoringBlockSnapshots = true;
        try {
            return world.setBlockState(pos, state, UPDATE_CLIENTS_NO_OBSERVERS);
        } finally {
            world.restoringBlockSnapshots = previous;
        }
    }

    void generateBatch(World world, long deadline, int limit) {
        ChunkPos chunk = nextChunk(false);
        int end = Math.min(cell + limit, 256);
        for (int i = cell; i < end; i++) {
            BlockPos pos = chunk.getBlock(i & 15, layout.y, i >> 4);
            IBlockState old = world.getBlockState(pos);
            IBlockState desired = target(pos);
            if (old == desired || (!replace && !world.isAirBlock(pos))) continue;
            NBTTagCompound data = snapshot(world, pos, old);
            if (!place(world, pos, desired)) continue;
            if (current == null) {
                current = new Changes(chunk);
                history.addLast(current);
            }
            current.oldStates[i] = old;
            changed++;
            if (data != null) current.oldData.put(i, data);
            NBTTagCompound placed = snapshot(world, pos, desired);
            if (placed != null) current.placedData.put(i, placed);
            // Light updates can be expensive even for one block.
            if (System.nanoTime() - deadline >= 0) {
                end = i + 1;
                break;
            }
        }
        cell = end;
        if (cell == 256) {
            cell = 0;
            current = null;
            next++;
        }
    }

    void undoBatch(World world, long deadline, int limit) {
        Changes changes = history.getLast();
        int end = Math.max(0, changes.undoCursor - limit);
        for (int i = changes.undoCursor - 1; i >= end; i--) {
            IBlockState old = changes.oldStates[i];
            if (old == null) continue;
            BlockPos pos = changes.chunk.getBlock(i & 15, layout.y, i >> 4);
            IBlockState expected = target(pos);
            // Preserve later edits, including items stored in a newly placed container.
            if (world.getBlockState(pos) != expected
                    || !java.util.Objects.equals(changes.placedData.get(i), snapshot(world, pos, expected))
                    || !place(world, pos, old)) {
                skipped++;
            } else {
                NBTTagCompound data = changes.oldData.get(i);
                if (data != null) {
                    TileEntity tile = world.getTileEntity(pos);
                    if (tile == null) throw new IllegalStateException("Missing tile entity at " + pos);
                    tile.readFromNBT(data.copy());
                    tile.markDirty();
                    world.notifyBlockUpdate(pos, old, old, UPDATE_CLIENTS_NO_OBSERVERS);
                }
                restored++;
            }
            changes.oldStates[i] = null;
            if (System.nanoTime() - deadline >= 0) {
                end = i;
                break;
            }
        }
        changes.undoCursor = end;
        if (end == 0) history.removeLast();
    }
}
