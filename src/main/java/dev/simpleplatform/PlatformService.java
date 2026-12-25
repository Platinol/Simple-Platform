package dev.simpleplatform;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import net.minecraft.block.state.IBlockState;
import net.minecraft.command.CommandException;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** All world access runs on the server thread, including single-player games. */
public final class PlatformService {
    private static final Logger LOG = LogManager.getLogger("SimplePlatform");
    final PlatformConfig config;
    private final LongSupplier clock;
    private final MinecraftServer server;
    private final SkyLightBatch lighting;
    private final Map<UUID, PlatformEdit> history = new HashMap<>();
    private final Deque<Job> jobs = new ArrayDeque<>();

    private static final class Job {
        final UUID owner;
        final PlatformEdit edit;
        final boolean undo;
        final PlatformProgress progress;
        final long started = System.nanoTime();
        Chunk borrowed;

        Job(EntityPlayerMP player, PlatformEdit edit, boolean undo, boolean showBar) {
            this.owner = player.getUniqueID();
            this.edit = edit;
            this.undo = undo;
            progress = showBar ? new PlatformProgress(player, undo, edit.remainingCells(undo)) : null;
        }

        void close() {
            if (progress != null) progress.close();
        }
    }

    PlatformService(MinecraftServer server, PlatformConfig config, LongSupplier clock) {
        this.server = server;
        this.config = config;
        lighting = config.fastSkyPlatforms && config.maxBlocksPerTick >= 256 ? new SkyLightBatch() : null;
        this.clock = clock;
    }

    void clear() {
        for (Job job : jobs) job.close();
        jobs.clear();
        history.clear();
    }

    private void remember(Job job) {
        if (!job.undo) {
            job.edit.undoDeadline = clock.getAsLong() + TimeUnit.SECONDS.toNanos(config.undoSeconds);
        }
        // Retrying a failed undo must not restart its retention period.
        if (clock.getAsLong() - job.edit.undoDeadline < 0 && job.edit.remaining(true) > 0) {
            history.put(job.owner, job.edit);
        }
    }

    private void expireHistory() {
        if (history.isEmpty()) return;
        long now = clock.getAsLong();
        history.values().removeIf(edit -> now - edit.undoDeadline >= 0);
    }

    private void tell(UUID owner, String message) {
        EntityPlayerMP player = server.getPlayerList().getPlayerByUUID(owner);
        if (player != null) player.sendMessage(new TextComponentString("[平台] " + message));
    }

    private void checkArea(PlatformEdit edit) throws CommandException {
        for (Job job : jobs) {
            if (job.edit.dimension == edit.dimension && job.edit.layout.overlaps(edit.layout)) {
                throw new CommandException("此区域有其他平台操作正在进行，请稍后重试。");
            }
        }
    }

    void generate(EntityPlayerMP player, PlatformLayout layout, boolean replace,
                  IBlockState inside, IBlockState edge) throws CommandException {
        UUID owner = player.getUniqueID();
        for (Job job : jobs) {
            if (job.owner.equals(owner)) throw new CommandException("请先等待当前平台操作完成。");
        }
        PlatformEdit edit = new PlatformEdit(player.dimension, layout, replace, inside, edge);
        checkArea(edit);
        jobs.addLast(new Job(player, edit, false, config.showProgressBar));
        tell(owner, "开始生成 " + layout.tilesPerSide + "×" + layout.tilesPerSide
                + " 块平台，每块边长 " + layout.tileWidth + " 格，高度 Y=" + layout.y
                + "，边宽 " + layout.borderWidth + " 格。生成完成后可用 /platform undo 撤销。");
    }

    void undo(EntityPlayerMP player) throws CommandException {
        UUID owner = player.getUniqueID();
        for (Job job : jobs) {
            if (job.owner.equals(owner)) {
                throw new CommandException(job.undo ? "正在撤销，请等待完成。"
                        : "平台正在生成，请等待生成完成后再撤销。");
            }
        }
        expireHistory();
        PlatformEdit edit = history.get(owner);
        if (edit == null) throw new CommandException("没有可撤销的平台，或记录已过期。");
        checkArea(edit);
        jobs.addLast(new Job(player, edit, true, config.showProgressBar));
        // Once accepted, an undo owns the data until it finishes, even if it
        // spans the deadline. The record is no longer available for reuse.
        history.remove(owner);
        tell(owner, "开始撤销上一次生成的平台。");
    }

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        expireHistory();
        if (jobs.isEmpty()) return;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.maxTimePerTickMs);
        int budget = config.maxBlocksPerTick;
        int loads = 0;
        while (budget > 0 && !jobs.isEmpty()) {
            Job job = jobs.removeFirst();
            try {
                int processed = runBatch(job, deadline, budget);
                if (processed == 0) loads++;
                else budget -= processed;
                if (job.edit.remaining(job.undo) == 0) {
                    if (job.progress != null) job.progress.update(server.getPlayerList().getPlayerByUUID(job.owner), 0);
                    job.close();
                    finish(job);
                } else {
                    jobs.addLast(job);
                }
            } catch (RuntimeException failure) {
                job.close();
                releaseChunk(job);
                LOG.error("Platform edit interrupted for " + job.owner, failure);
                if (job.edit.changed > 0) remember(job);
                tell(job.owner, "操作中断，请查看游戏日志。" + (history.get(job.owner) == job.edit
                        ? "可用 /platform undo 撤销已生成的部分或重试撤销。" : ""));
            }
            if (loads >= config.maxNewChunksPerTick || System.nanoTime() - deadline >= 0) break;
        }
        for (Job job : jobs) {
            if (job.progress != null) {
                job.progress.update(server.getPlayerList().getPlayerByUUID(job.owner), job.edit.remainingCells(job.undo));
            }
        }
    }

    // Returns the number of cells processed, or zero for a chunk load.
    private int runBatch(Job job, long deadline, int budget) {
        PlatformEdit edit = job.edit;
        WorldServer world = server.getWorld(edit.dimension);
        if (world == null || world.provider.getDimension() != edit.dimension) {
            throw new IllegalStateException("Unavailable dimension " + edit.dimension);
        }
        ChunkPos pos = edit.nextChunk(job.undo);
        ChunkProviderServer provider = world.getChunkProvider();
        if (!provider.chunkExists(pos.x, pos.z)) {
            // Loading/generating terrain can itself exceed the time budget.
            // The default load limit yields before the first block batch.
            job.borrowed = provider.provideChunk(pos.x, pos.z);
            return 0;
        }
        int before = edit.remainingCells(job.undo);
        if (budget >= 256 && lighting != null && edit.tryWholeLayer(world, lighting, job.undo)) {
            releaseChunk(job);
            return 256;
        }
        int limit = Math.min(PlatformEdit.BATCH_SIZE, budget);
        if (job.undo) edit.undoBatch(world, deadline, limit);
        else edit.generateBatch(world, deadline, limit);
        int left = edit.remainingCells(job.undo);
        if (left % 256 == 0) releaseChunk(job);
        return before - left;
    }

    private void releaseChunk(Job job) {
        Chunk chunk = job.borrowed;
        if (chunk == null) return;
        job.borrowed = null;
        WorldServer world = (WorldServer) chunk.getWorld();
        if (!world.getPlayerChunkMap().contains(chunk.x, chunk.z)
                && !world.getPersistentChunks().containsKey(chunk.getPos())) {
            world.getChunkProvider().queueUnload(chunk);
        }
    }

    private void finish(Job job) {
        PlatformEdit edit = job.edit;
        String timing = String.format(Locale.ROOT, "用时 %.2f 秒。", (System.nanoTime() - job.started) / 1e9);
        if (job.undo) {
            history.remove(job.owner);
            tell(job.owner, "撤销完成，已恢复 " + edit.restored + " 格，" + timing
                    + (edit.skipped == 0 ? "" : "另有 " + edit.skipped + " 格已变化或无法恢复，已跳过。"));
        } else if (edit.changed > 0) {
            remember(job);
            String window = config.undoSeconds % 60 == 0 ? (config.undoSeconds / 60) + " 分钟"
                    : config.undoSeconds + " 秒";
            tell(job.owner, "生成完成，共改动 " + edit.changed + " 格，" + timing + window + "内可用 /platform undo 撤销。");
        } else {
            tell(job.owner, "没有需要改动的方块，原有撤销记录已保留。");
        }
    }
}
