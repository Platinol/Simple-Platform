package dev.simpleplatform;

import com.mojang.authlib.GameProfile;
import io.netty.buffer.Unpooled;
import java.io.File;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.advancements.PlayerAdvancements;
import net.minecraft.block.state.IBlockState;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommand;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.network.EnumPacketDirection;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.PacketBuffer;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.network.play.server.SPacketUpdateBossInfo;
import net.minecraft.profiler.Profiler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.management.PlayerInteractionManager;
import net.minecraft.server.management.PlayerChunkMap;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.server.management.PlayerList;
import net.minecraft.stats.StatisticsManagerServer;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.util.datafix.DataFixer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.world.EnumDifficulty;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.GameType;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.storage.SaveHandlerMP;
import net.minecraft.world.storage.WorldInfo;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.DummyModContainer;
import net.minecraftforge.fml.common.LoadController;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.ModMetadata;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartingEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppedEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.FMLInjectionData;

/** Standalone Forge integration tests. No port, live save or game client is used. */
public final class PlatformTest {
    private static String message;
    private static EntityPlayerMP player;
    private static Server server;
    private static Level level;
    private static ICommand command;
    private static int peak;
    private static long elapsed;
    private static int barsStarted, barsFinished, barUpdates;
    private static UUID visibleBar;
    private static float lastPercent;
    private static final Map<UUID, EntityPlayerMP> online = new HashMap<>();

    private static void connect(EntityPlayerMP p) {
        online.put(p.getUniqueID(), p);
        new NetHandlerPlayServer(server, new NetworkManager(EnumPacketDirection.SERVERBOUND), p) {
            @Override public void sendPacket(Packet<?> packet) {
                if (!(packet instanceof SPacketUpdateBossInfo)) return;
                SPacketUpdateBossInfo bar = (SPacketUpdateBossInfo) packet;
                switch (bar.getOperation()) {
                    case ADD:
                        assert visibleBar == null;
                        assert bar.getName().getUnformattedText().contains("平台");
                        visibleBar = bar.getUniqueId();
                        lastPercent = bar.getPercent();
                        barsStarted++;
                        break;
                    case UPDATE_PCT:
                        assert bar.getUniqueId().equals(visibleBar);
                        assert bar.getPercent() > lastPercent && bar.getPercent() <= 1;
                        lastPercent = bar.getPercent();
                        if (lastPercent < 1) barUpdates++;
                        break;
                    case REMOVE:
                        assert bar.getUniqueId().equals(visibleBar);
                        visibleBar = null;
                        barsFinished++;
                        break;
                    default: break;
                }
            }
        };
    }

    private static final class Server extends MinecraftServer {
        WorldServer level;
        Server() {
            super(new File("."), Proxy.NO_PROXY, new DataFixer(1343), null, null, null, null);
            setPlayerList(new PlayerList(this) {
                @Override public EntityPlayerMP getPlayerByUUID(UUID id) {
                    return online.get(id);
                }
                @Override public StatisticsManagerServer getPlayerStatsFile(EntityPlayer p) { return null; }
                @Override public PlayerAdvancements getPlayerAdvancements(EntityPlayerMP p) { return null; }
            });
        }
        @Override public WorldServer getWorld(int id) { return id == 0 ? level : null; }
        public boolean init() { return false; }
        public boolean canStructuresSpawn() { return false; }
        public GameType getGameType() { return GameType.CREATIVE; }
        public EnumDifficulty getDifficulty() { return EnumDifficulty.PEACEFUL; }
        public boolean isHardcore() { return false; }
        public int getOpPermissionLevel() { return 4; }
        public boolean shouldBroadcastRconToOps() { return false; }
        public boolean shouldBroadcastConsoleToOps() { return false; }
        public boolean isDedicatedServer() { return false; }
        public boolean shouldUseNativeTransport() { return false; }
        public boolean isCommandBlockEnabled() { return false; }
        public String shareToLAN(GameType type, boolean cheats) { return null; }
    }

    private static final class Level extends WorldServer {
        int loads, writes;
        WatchingMap watchers;
        @Override public PlayerChunkMap getPlayerChunkMap() {
            return watchers == null ? super.getPlayerChunkMap() : watchers;
        }
        // For the maximum-size stress test, use a dense layer rather than
        // allocating the other 255 unused vertical levels of 7,569 chunks.
        PlatformLayout grid;
        IBlockState[] layer;
        int index(BlockPos p) {
            assert p.getY() == grid.y && p.getX() >= grid.minX && p.getX() <= grid.maxX
                    && p.getZ() >= grid.minZ && p.getZ() <= grid.maxZ : p;
            return (p.getZ() - grid.minZ) * (grid.maxX - grid.minX + 1) + p.getX() - grid.minX;
        }
        @Override public File getChunkSaveLocation() { return new File("."); }
        Level(Server server) {
            super(server, new SaveHandlerMP(), new WorldInfo(new WorldSettings(
                    1L, GameType.CREATIVE, false, false, WorldType.FLAT), "PlatformTest"), 0, new Profiler());
        }
        @Override protected IChunkProvider createChunkProvider() {
            return new ChunkProviderServer(this, null, null) {
                @Override public boolean chunkExists(int x, int z) {
                    return layer != null || super.chunkExists(x, z);
                }
                @Override public Chunk provideChunk(int x, int z) {
                    Chunk result = getLoadedChunk(x, z);
                    if (result == null) {
                        loads++;
                        result = new Chunk(world, x, z);
                        id2ChunkMap.put(ChunkPos.asLong(x, z), result);
                    }
                    return result;
                }
            };
        }
        @Override public boolean setBlockState(BlockPos pos, IBlockState state, int flags) {
            // Count the mod's writes, excluding secondary vanilla actions such
            // as BlockChest checking its own facing with flags 3.
            if (flags == 18) writes++;
            if (layer != null) {
                int id = index(pos);
                assert layer[id] != state;
                layer[id] = state;
                return true;
            }
            return super.setBlockState(pos, state, flags);
        }
        @Override public IBlockState getBlockState(BlockPos pos) {
            if (layer == null) return super.getBlockState(pos);
            IBlockState state = layer[index(pos)];
            return state == null ? Blocks.AIR.getDefaultState() : state;
        }
    }

    // Decode the same partial chunk packets sent to a watching player into
    // separate chunk storage, including empty sections which carry sky light.
    private static final class WatchingMap extends PlayerChunkMap {
        final Map<Long, Chunk> mirrors = new HashMap<>();
        final Map<Long, PlayerChunkMapEntry> entries = new HashMap<>();
        int packets;

        WatchingMap(Level world) { super(world); }

        @Override public PlayerChunkMapEntry getEntry(int x, int z) {
            long id = ChunkPos.asLong(x, z);
            if (!mirrors.containsKey(id)) return null;
            return entries.computeIfAbsent(id, unused -> new PlayerChunkMapEntry(this, x, z) {
                @Override public boolean isSentToPlayers() { return true; }
                @Override public void sendPacket(Packet<?> packet) {
                    PacketBuffer buf = new PacketBuffer(Unpooled.buffer());
                    try {
                        packet.writePacketData(buf);
                        SPacketChunkData decoded = new SPacketChunkData();
                        decoded.readPacketData(buf);
                        assert !decoded.isFullChunk();
                        assert decoded.getChunkX() == x && decoded.getChunkZ() == z;
                        mirrors.get(id).read(decoded.getReadBuffer(), decoded.getExtractedSize(), false);
                        packets++;
                    } catch (java.io.IOException error) {
                        throw new AssertionError(error);
                    } finally {
                        buf.release();
                    }
                }
            });
        }

        Chunk mirror(int x, int z) {
            return mirrors.get(ChunkPos.asLong(x >> 4, z >> 4));
        }
    }

    private static void execute(String args) throws Exception {
        command.execute(server, player, args.split(" "));
    }

    private static void reject(String args) throws Exception {
        try {
            execute(args);
            throw new AssertionError("Unexpected success: " + args);
        } catch (CommandException expected) { }
    }

    private static void tick() {
        level.writes = level.loads = 0;
        long begin = System.nanoTime();
        MinecraftForge.EVENT_BUS.post(new TickEvent.ServerTickEvent(TickEvent.Phase.END));
        elapsed += System.nanoTime() - begin;
        peak = Math.max(peak, level.writes);
        assert level.writes <= 1024 : level.writes;
        assert level.loads <= 1 : level.loads;
        assert !message.contains("中断") : message;
    }

    private static int finish(String result) {
        int ticks = 0;
        elapsed = 0;
        while (!message.startsWith("[平台] " + result)) {
            assert ticks < 300000 : message;
            tick();
            ticks++;
        }
        assert visibleBar == null;
        return ticks;
    }

    private static void basic() throws Exception {
        player.setPosition(0, 0, 0);
        reject("generate 1 1 true");
        player.setPosition(0, 257, 0);
        reject("generate 1 1 true");
        player.setPosition(29999990.5, 64, 0);
        reject("generate 3 3 true");
        player.setPosition(-0.1, 80.0, 17);
        for (String args : new String[]{"undo", "generate 0 1 false", "generate 4 1 false",
                "generate 1 0 false", "generate 1 16 true", "generate 1 1 0", "generate 1 1",
                "generate 2 1 true bad_id", "generate 2 1 true minecraft:concrete:16",
                "generate 2 1 true 999999", "generate 1 1 true stone grass extra"}) reject(args);
        assert PlatformCommand.parseBlock("251:15") == Blocks.CONCRETE.getStateFromMeta(15);
        assert PlatformCommand.parseBlock("minecraft:concrete:0") == Blocks.CONCRETE.getStateFromMeta(0);
        assert PlatformCommand.parseBlock("stone") == Blocks.STONE.getDefaultState();
        assert command.getTabCompletions(server, player, new String[]{"generate","1","1","f"}, null).contains("false");
        BlockPos solid = new BlockPos(-8, 79, 19);
        level.setBlockState(solid, Blocks.STONE.getDefaultState(), 2);
        execute("generate 1 1 false");
        finish("生成完成");
        assert message.contains("255") : message;
        assert level.getBlockState(new BlockPos(-1, 79, 17)) == Blocks.CONCRETE.getStateFromMeta(15);
        assert level.getBlockState(new BlockPos(-2, 79, 17)) == Blocks.CONCRETE.getStateFromMeta(0);
        assert level.getBlockState(solid) == Blocks.STONE.getDefaultState();
        assert level.isAirBlock(new BlockPos(0, 79, 17));
        execute("generate 1 1 false");
        finish("没有需要改动");
        level.setBlockState(new BlockPos(-2,79,17), Blocks.GOLD_BLOCK.getDefaultState(), 2);
        execute("undo");
        finish("撤销完成");
        assert message.contains("254") && message.contains("跳过") : message;
        assert level.getBlockState(solid) == Blocks.STONE.getDefaultState();
        assert level.getBlockState(new BlockPos(-2,79,17)) == Blocks.GOLD_BLOCK.getDefaultState();
        assert level.isAirBlock(new BlockPos(-1, 79, 17));
        reject("undo");
        System.out.println("PASS parameters, block IDs, floor/negative coordinates, air-only, no-op and undo");
    }

    private static void chest() throws Exception {
        BlockPos pos = new BlockPos(-9, 79, 20);
        level.setBlockState(pos, Blocks.CHEST.getDefaultState(), 2);
        TileEntityChest chest = (TileEntityChest) level.getTileEntity(pos);
        chest.setInventorySlotContents(8, new ItemStack(Items.DIAMOND, 17));
        execute("generate 2 1 true minecraft:glass 251:14");
        finish("生成完成");
        assert level.getBlockState(pos).getBlock() == Blocks.GLASS;
        assert level.getBlockState(new BlockPos(15, 79, 47)) == Blocks.CONCRETE.getStateFromMeta(14);
        assert level.isAirBlock(new BlockPos(16, 79, 47));
        assert level.isAirBlock(new BlockPos(-17, 79, 16));
        assert level.isAirBlock(pos.up()) && level.isAirBlock(pos.down());
        assert level.loadedEntityList.isEmpty();
        execute("undo");
        finish("撤销完成");
        chest = (TileEntityChest) level.getTileEntity(pos);
        assert chest.getStackInSlot(8).getItem() == Items.DIAMOND;
        assert chest.getStackInSlot(8).getCount() == 17;
        System.out.println("PASS 2x2 NW anchor, custom materials, one layer, chest items restored");
    }

    private static void layouts() {
        for (int size = 1; size <= 3; size++) {
            for (int radius = 1; radius <= 15; radius++) {
                PlatformLayout grid = new PlatformLayout(-17, 0, -1, size, radius);
                int chunks = (2 * radius - 1) * size;
                assert grid.chunks.size() == chunks * chunks;
                assert grid.chunks.get(0).equals(new ChunkPos(-2, -1));
                assert grid.minX % 16 == 0 && grid.minZ % 16 == 0;
                assert grid.maxX - grid.minX + 1 == 16 * chunks;
                assert grid.maxZ - grid.minZ + 1 == 16 * chunks;
                int x = grid.minX + (radius - 1) * 16 * size;
                int z = grid.minZ + (radius - 1) * 16 * size;
                assert x == (size == 3 ? -48 : -32);
                assert z == (size == 3 ? -32 : -16);
                assert grid.isEdge(x, z) && !grid.isEdge(x + 1, z + 1);
                assert grid.isEdge(x + 16 * size - 1, z + 8);
                if (radius > 1) assert grid.isEdge(x + 16 * size, z + 8);
                PlatformLayout thick = new PlatformLayout(-17, 0, -1, size, radius, 3);
                assert thick.isEdge(x + 2, z + 8) && !thick.isEdge(x + 3, z + 8);
                assert thick.isEdge(x + 16 * size - 3, z + 8);
                if (radius > 1) assert thick.isEdge(x + 16 * size + 2, z + 8);
            }
        }
        System.out.println("PASS all 45 size/radius combinations and shared edges");
    }

    private static void options() throws Exception {
        player.setPosition(-0.1, 80, 17);
        reject("generate 1 1 true -1");
        reject("generate 1 1 true 9");
        reject("generate 1 1 true 1 -1");
        reject("generate 3 1 true ~ 256");
        reject("generate 3 1 true 1 50 stone stone extra");
        assert command.getTabCompletions(server, player, new String[]{"generate","1","1","true",""}, null).contains("~");
        execute("generate 1 1 true 3 100 minecraft:glass minecraft:stone");
        finish("生成完成");
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                boolean border = x < 3 || x >= 13 || z < 3 || z >= 13;
                assert level.getBlockState(new BlockPos(x - 16, 100, z + 16)).getBlock()
                        == (border ? Blocks.STONE : Blocks.GLASS);
            }
        }
        assert level.isAirBlock(new BlockPos(-8, 79, 25));
        execute("undo");
        finish("撤销完成");
        execute("generate 1 1 true 0 ~ 20 1");
        finish("生成完成");
        assert level.getBlockState(new BlockPos(-16,79,16)).getBlock() == Blocks.GLASS;
        execute("undo");
        finish("撤销完成");
        execute("generate 1 1 true ~ 255 ~ minecraft:glass");
        finish("生成完成");
        assert level.getBlockState(new BlockPos(-16,255,16)).getBlock() == Blocks.GLASS;
        assert level.getBlockState(new BlockPos(-15,255,17)) == Blocks.CONCRETE.getStateFromMeta(0);
        execute("undo");
        finish("撤销完成");
        execute("generate 1 1 true 2 glass stone");
        finish("生成完成");
        assert level.getBlockState(new BlockPos(-15,79,17)).getBlock() == Blocks.STONE;
        assert level.getBlockState(new BlockPos(-14,79,18)).getBlock() == Blocks.GLASS;
        execute("undo");
        finish("撤销完成");
        System.out.println("PASS explicit/omitted width and Y, optional materials, numeric IDs, bounds");
    }

    private static void configAndExpiry(File defaults) throws Exception {
        player.setPosition(-0.1, 76, 17);
        String cfg = new String(Files.readAllBytes(defaults.toPath()), StandardCharsets.UTF_8);
        assert cfg.contains("I:undoSeconds=600") && cfg.contains("B:showProgressBar=true");
        File custom = new File(defaults.getParentFile(), "test-custom.cfg");
        Files.write(custom.toPath(), cfg.replace("I:undoSeconds=600", "I:undoSeconds=7200")
                .replace("I:maxBlocksPerTick=1024", "I:maxBlocksPerTick=7")
                .replace("B:showProgressBar=true", "B:showProgressBar=false")
                .replace("I:defaultBorderWidth=1", "I:defaultBorderWidth=3")
                .replace("I:defaultHeight=-1", "I:defaultHeight=93")
                .replace("minecraft:concrete:0", "minecraft:glass").getBytes(StandardCharsets.UTF_8));
        PlatformConfig config = PlatformConfig.load(custom);
        assert config.undoSeconds == 600 && config.maxBlocksPerTick == 7 && !config.showProgressBar;
        AtomicLong now = new AtomicLong();
        PlatformService check = new PlatformService(server, config, now::get);
        MinecraftForge.EVENT_BUS.register(check);
        ICommand original = command;
        command = new PlatformCommand(check);
        int starts = barsStarted;
        execute("generate 1 1 true");
        tick();
        assert level.writes <= 7;
        now.set(TimeUnit.MINUTES.toNanos(20));
        reject("undo");
        assert finish("生成完成") >= 36;
        assert level.getBlockState(new BlockPos(-14,93,18)) == Blocks.CONCRETE.getStateFromMeta(15);
        assert level.getBlockState(new BlockPos(-13,93,19)).getBlock() == Blocks.GLASS;
        now.addAndGet(TimeUnit.SECONDS.toNanos(600) - 1);
        execute("undo");
        now.addAndGet(TimeUnit.SECONDS.toNanos(30));
        finish("撤销完成");
        assert level.isAirBlock(new BlockPos(-13,93,19));
        execute("generate 1 1 true ~ ~");
        finish("生成完成");
        assert level.getBlockState(new BlockPos(-13,75,19)).getBlock() == Blocks.GLASS;
        now.addAndGet(TimeUnit.SECONDS.toNanos(600));
        reject("undo");
        assert level.getBlockState(new BlockPos(-13,75,19)).getBlock() == Blocks.GLASS;
        config.undoSeconds = 3;
        execute("generate 1 1 true 2 93");
        finish("生成完成");
        now.addAndGet(TimeUnit.SECONDS.toNanos(3));
        tick();
        java.lang.reflect.Field history = PlatformService.class.getDeclaredField("history");
        history.setAccessible(true);
        assert ((java.util.Map<?, ?>) history.get(check)).isEmpty();
        reject("undo");
        assert barsStarted == starts;
        command = original;
        MinecraftForge.EVENT_BUS.unregister(check);
        check.clear();
        System.out.println("PASS Forge config, 7 cells/tick, bar toggle, 600s cap, expiry, accepted undo completes");
    }

    private static void example() throws Exception {
        player.setPosition(0.5, 80, 0.5);
        execute("generate 3 3 true");
        reject("undo");
        int generateTicks = finish("生成完成");
        assert message.contains("57600") : message;
        assert generateTicks >= 220;
        for (int x = -112; x < 128; x++) {
            for (int z = -112; z < 128; z++) {
                int dx = (x + 112) % 48, dz = (z + 112) % 48;
                boolean edge = dx == 0 || dx == 47 || dz == 0 || dz == 47;
                assert level.getBlockState(new BlockPos(x, 79, z)) == Blocks.CONCRETE.getStateFromMeta(edge ? 15 : 0);
            }
        }
        player.setPosition(-280.5, 190, 75.5);
        execute("undo");
        int undoTicks = finish("撤销完成");
        assert message.contains("57600") : message;
        assert level.getBlockState(new BlockPos(-9, 79, 20)).getBlock() == Blocks.CHEST;
        assert level.getBlockState(new BlockPos(-8, 79, 19)).getBlock() == Blocks.STONE;
        assert level.getBlockState(new BlockPos(-2, 79, 17)).getBlock() == Blocks.GOLD_BLOCK;
        System.out.println("PASS 5x5 platforms in 225 Forge chunks, generate ticks " + generateTicks
                + ", undo ticks " + undoTicks + ", undo mean ms/tick " + (elapsed / 1000000.0 / undoTicks));
    }

    private static void large(int radius) throws Exception {
        player.setPosition(0.5, 123, 0.5);
        PlatformLayout grid = level.grid = new PlatformLayout(0, 122, 0, 3, radius);
        int side = (2 * radius - 1) * 48;
        assert grid.minX == 8 - side / 2 && grid.maxZ == 7 + side / 2;
        assert grid.chunks.size() == side * side / 256;
        level.layer = new IBlockState[side * side];
        execute("generate 3 " + radius + " true");
        reject("undo");
        tick();
        assert level.writes > 0 && level.writes <= 1024;
        assert level.getBlockState(new BlockPos(0, 122, 0)).getBlock() == Blocks.CONCRETE;
        reject("generate 1 1 false");
        reject("undo");
        for (int i = 0; i < 100; i++) tick();
        reject("undo");
        int generateTicks = 101 + finish("生成完成");
        assert generateTicks >= (side * side + 1023) / 1024;
        assert message.contains(String.valueOf(side * side));
        for (int i = 0; i < level.layer.length; i++) {
            int x = i % side % 48, z = i / side % 48;
            boolean edge = x == 0 || x == 47 || z == 0 || z == 47;
            assert level.layer[i] == Blocks.CONCRETE.getStateFromMeta(edge ? 15 : 0) : i;
        }
        execute("undo");
        reject("undo");
        int undoTicks = finish("撤销完成");
        assert undoTicks >= (side * side + 1023) / 1024;
        assert message.contains(String.valueOf(side * side));
        for (IBlockState s : level.layer) assert s == Blocks.AIR.getDefaultState();
        level.layer = null;
        System.out.println("PASS radius " + radius + ", " + side * side + " blocks, generate ticks "
                + generateTicks + ", undo ticks " + undoTicks + ", max writes/tick " + peak);
        System.out.println("PASS undo rejected before first batch, during generation, and during undo");
    }

    private static void players() throws Exception {
        EntityPlayerMP first = player;
        player.setPosition(2, 70, 2);
        execute("generate 1 1 true stone");
        player = new EntityPlayerMP(server, level, new GameProfile(UUID.randomUUID(), "Second"),
                new PlayerInteractionManager(level)) {
            @Override public void sendMessage(ITextComponent text) { message = text.getUnformattedText(); }
        };
        connect(player);
        player.setPosition(2, 70, 2);
        reject("generate 1 1 true glass");
        finish("生成完成");
        reject("undo");
        player.setPosition(25, 70, 2);
        execute("generate 1 1 true glass");
        finish("生成完成");
        execute("undo");
        finish("撤销完成");
        assert level.isAirBlock(new BlockPos(25, 69, 2));
        assert level.getBlockState(new BlockPos(2, 69, 2)).getBlock() == Blocks.STONE;
        player = first;
        execute("undo");
        finish("撤销完成");
        assert level.isAirBlock(new BlockPos(2, 69, 2));
        System.out.println("PASS separate player histories and overlapping edit prevention");
    }

    private static int timedRun(String commandText, String result, boolean pace) throws Exception {
        long start = System.nanoTime(), cost = 0, worst = 0;
        int ticks = 0;
        execute(commandText);
        while (!message.startsWith("[平台] " + result)) {
            long before = System.nanoTime();
            tick();
            long ns = System.nanoTime() - before;
            worst = Math.max(ns, worst);
            cost += ns;
            if (pace && ns < 50_000_000L) TimeUnit.NANOSECONDS.sleep(50_000_000L - ns);
            ticks++;
            assert ticks < 50000 : message;
        }
        assert message.contains("6400") : message;
        System.out.printf("%s: %d ticks, %.3f s elapsed, %.3f s working, %.1f ms worst tick, paced=%b%n",
                commandText, ticks, (System.nanoTime() - start) / 1e9, cost / 1e9, worst / 1e6, pace);
        return ticks;
    }

    private static void speed(boolean baseline) throws Exception {
        WatchingMap watch = new WatchingMap(level);
        // Keep a full two-chunk margin loaded so vanilla actually propagates skylight.
        for (int cx = -4; cx <= 4; cx++) {
            for (int cz = -4; cz <= 4; cz++) {
                Chunk chunk = level.getChunkFromChunkCoords(cx, cz);
                ExtendedBlockStorage ground = new ExtendedBlockStorage(48, true);
                chunk.getBlockStorageArray()[3] = ground;
                for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
                    ground.set(x, 15, z, Blocks.STONE.getDefaultState());
                }
                chunk.generateSkylightMap();
                chunk.setLightPopulated(true);
                chunk.setTerrainPopulated(true);
                chunk.markLoaded(true);
                Chunk mirror = new Chunk(level, cx, cz);
                SPacketChunkData full = new SPacketChunkData(chunk, 0xffff);
                mirror.read(full.getReadBuffer(), full.getExtractedSize(), true);
                watch.mirrors.put(ChunkPos.asLong(cx, cz), mirror);
            }
        }
        player.setPosition(8.5, 136, 8.5);
        if (!baseline) level.watchers = watch;
        assert level.isAreaLoaded(new BlockPos(-32,135,-32), 18, false);
        int ticks = timedRun("generate 1 3 false 1 135", "生成完成", !baseline);
        if (baseline) return;
        assert message.contains("用时");
        assert ticks <= 200 : ticks;
        for (int x = -32; x <= 47; x++) for (int z = -32; z <= 47; z++) {
            boolean edge = (x & 15) == 0 || (x & 15) == 15 || (z & 15) == 0 || (z & 15) == 15;
            BlockPos p = new BlockPos(x, 135, z);
            assert level.getBlockState(p) == Blocks.CONCRETE.getStateFromMeta(edge ? 15 : 0);
            assert watch.mirror(x,z).getBlockState(p) == level.getBlockState(p);
            assert level.getHeight(x,z) == 136;
            assert level.getLightFor(EnumSkyBlock.SKY, p.up()) == 15;
            assert level.getLightFor(EnumSkyBlock.SKY, p) == 0;
            int dist = Math.min(Math.min(x + 33, 48 - x), Math.min(z + 33, 48 - z));
            for (int height : new int[]{64, 96, 128, 134}) {
                int light = level.getLightFor(EnumSkyBlock.SKY, new BlockPos(x, height, z));
                assert light == Math.max(0, 15 - dist) : p + " y=" + height + " sky=" + light;
                assert watch.mirror(x,z).getLightFor(EnumSkyBlock.SKY, new BlockPos(x, height, z)) == light;
            }
        }
        timedRun("undo", "撤销完成", true);
        for (int x = -32; x <= 47; x++) for (int z = -32; z <= 47; z++) {
            assert level.getHeight(x,z) == 64;
            assert level.isAirBlock(new BlockPos(x, 135, z));
            assert watch.mirror(x,z).getBlockState(new BlockPos(x,135,z)).getBlock() == Blocks.AIR;
            assert watch.mirror(x,z).getLightFor(EnumSkyBlock.SKY,new BlockPos(x,66,z)) == 15;
            assert level.getLightFor(EnumSkyBlock.SKY, new BlockPos(x, 66, z)) == 15;
        }
        assert watch.packets >= 50;
        System.out.println("PASS 80x80 platform, height map, side light, air and sky restored. Packets " + watch.packets);
        execute("generate 1 1 true 1 255");
        finish("生成完成");
        assert level.getHeight(8,8) == 256;
        assert watch.mirror(8,8).getBlockState(new BlockPos(8,255,8)).getBlock() == Blocks.CONCRETE;
        execute("undo");
        finish("撤销完成");
        assert level.getHeight(8,8) == 64;
        System.out.println("PASS top build layer and undo");
        execute("generate 3 1 false 1 115");
        finish("生成完成");
        int stacked = timedRun("generate 1 3 true 1 135", "生成完成", true);
        assert stacked < 200;
        assert level.getLightFor(EnumSkyBlock.SKY, new BlockPos(8, 120, 8)) == 0;
        timedRun("undo", "撤销完成", true);
        assert level.getHeight(8,8) == 116 && level.getHeight(40,8) == 64;
        assert level.getLightFor(EnumSkyBlock.SKY, new BlockPos(8,120,8)) == 15;
        assert level.getLightFor(EnumSkyBlock.SKY, new BlockPos(8,110,8)) == 0;
        assert level.getBlockState(new BlockPos(8,115,8)).getBlock() == Blocks.CONCRETE;
        System.out.println("PASS stacked platforms, lower layer and light retained");
    }

    public static void main(String[] args) throws Exception {
        Bootstrap.register();
        DimensionManager.init();
        server = new Server();
        level = new Level(server);
        server.level = level;
        player = new EntityPlayerMP(server, level, new GameProfile(UUID.randomUUID(), "Tester"),
                new PlayerInteractionManager(level)) {
            @Override public void sendMessage(ITextComponent text) { message = text.getUnformattedText(); }
        };
        connect(player);
        // Supply the mod registration context normally installed by LaunchWrapper.
        java.lang.reflect.Field controller = Loader.class.getDeclaredField("modController");
        controller.setAccessible(true);
        controller.set(Loader.instance(), new LoadController(Loader.instance()));
        ModMetadata metadata = new ModMetadata();
        metadata.modId = "simpleplatform";
        DummyModContainer container = new DummyModContainer(metadata);
        Loader.instance().setActiveModContainer(container);
        java.lang.reflect.Field home = FMLInjectionData.class.getDeclaredField("minecraftHome");
        home.setAccessible(true);
        home.set(null, new File(".").getCanonicalFile());
        FMLPreInitializationEvent init = new FMLPreInitializationEvent(null, new File("config"));
        init.applyModContainer(container);
        SimplePlatform mod = new SimplePlatform();
        mod.preInit(init);
        mod.start(new FMLServerStartingEvent(server));
        command = server.getCommandManager().getCommands().get("platform");
        assert command != null;
        if (args.length > 0) {
            boolean baseline = "--baseline".equals(args[0]);
            if (baseline) {
                PlatformConfig cfg = new PlatformConfig();
                cfg.fastSkyPlatforms = false;
                PlatformService original = new PlatformService(server, cfg, System::nanoTime);
                MinecraftForge.EVENT_BUS.register(original);
                command = new PlatformCommand(original);
            }
            speed(baseline);
            mod.stop(new FMLServerStoppedEvent(server));
            return;
        }
        layouts();
        basic();
        chest();
        options();
        configAndExpiry(init.getSuggestedConfigurationFile());
        example();
        large(15);
        assert barsStarted == barsFinished && barUpdates > 50 && lastPercent == 1.0F;
        System.out.println("PASS boss bar lifecycle and progress packets, intermediate updates " + barUpdates);
        players();
        execute("generate 1 1 true stone");
        finish("生成完成");
        mod.stop(new FMLServerStoppedEvent(server));
        mod.start(new FMLServerStartingEvent(server));
        command = server.getCommandManager().getCommands().get("platform");
        reject("undo");
        mod.stop(new FMLServerStoppedEvent(server));
        System.out.println("PASS history cleared on server stop");
    }
}
