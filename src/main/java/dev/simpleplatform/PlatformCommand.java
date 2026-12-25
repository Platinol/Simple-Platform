package dev.simpleplatform;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.WorldServer;

final class PlatformCommand extends CommandBase {
    private final PlatformService service;

    PlatformCommand(PlatformService service) {
        this.service = service;
    }

    @Override public String getName() { return "platform"; }
    @Override public int getRequiredPermissionLevel() { return 2; }

    @Override
    public String getUsage(ICommandSender sender) {
        return "/platform generate <大小 1-3> <半径 1-15> <true|false> [边缘宽度] [高度] [内部方块] [边缘方块] 或 /platform undo";
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) throws CommandException {
        if (args.length == 0 || "help".equalsIgnoreCase(args[0])) {
            PlatformConfig cfg = service.config;
            sender.sendMessage(new TextComponentString(getUsage(sender)
                    + "\n用 ~ 跳过选项。高度填 ~ 表示脚下。示例 /platform generate 3 3 false ~ 100"
                    + "\n默认边宽 " + cfg.defaultBorderWidth + "，高度 "
                    + (cfg.defaultHeight == -1 ? "脚下" : cfg.defaultHeight)
                    + "，内部 " + cfg.defaultInside + "，边缘 " + cfg.defaultEdge
                    + "。\n生成完成后 " + cfg.undoSeconds + " 秒内可撤销。"));
            return;
        }
        EntityPlayerMP player = getCommandSenderAsPlayer(sender);
        if ("undo".equalsIgnoreCase(args[0]) && args.length == 1) {
            service.undo(player);
            return;
        }
        if (!"generate".equalsIgnoreCase(args[0]) || args.length < 4 || args.length > 8) {
            throw new WrongUsageException(getUsage(sender));
        }
        int size = parseInt(args[1], 1, 3);
        int radius = parseInt(args[2], 1, 15);
        if (!"true".equalsIgnoreCase(args[3]) && !"false".equalsIgnoreCase(args[3])) {
            throw new CommandException("替换方块只能填写 true 或 false。");
        }
        boolean replace = Boolean.parseBoolean(args[3]);
        PlatformConfig cfg = service.config;
        BlockPos feet = new BlockPos(player).down();
        int width = Math.min(cfg.defaultBorderWidth, size * 8);
        int y = cfg.defaultHeight < 0 ? feet.getY() : cfg.defaultHeight;
        int cursor = 4;
        // A named block starts the material list immediately. Bare integers in
        // the first two optional slots are width and Y, in that order.
        if (cursor < args.length && isNumberSlot(args[cursor])) {
            String value = args[cursor++];
            if (!"~".equals(value)) width = parseInt(value, 0, size * 8);
            if (cursor < args.length && isNumberSlot(args[cursor])) {
                value = args[cursor++];
                y = "~".equals(value) ? feet.getY() : parseInt(value, 0, 255);
            }
        }
        if (args.length - cursor > 2) throw new WrongUsageException(getUsage(sender));
        IBlockState inside = material(args, cursor, cfg.defaultInside);
        IBlockState edge = material(args, cursor + 1, cfg.defaultEdge);
        PlatformLayout layout = new PlatformLayout(feet.getX(), y, feet.getZ(), size, radius, width);
        WorldServer world = player.getServerWorld();
        if (world.isOutsideBuildHeight(new BlockPos(feet.getX(), y, feet.getZ()))) {
            throw new CommandException("平台高度超出了世界建筑范围。");
        }
        if (!insideWorld(world, new BlockPos(layout.minX, layout.y, layout.minZ))
                || !insideWorld(world, new BlockPos(layout.maxX, layout.y, layout.maxZ))) {
            throw new CommandException("平台超出世界边界，请减小半径或换个位置。");
        }
        service.generate(player, layout, replace, inside, edge);
    }

    private static boolean isNumberSlot(String value) {
        return "~".equals(value) || value.matches("[+-]?[0-9]+");
    }

    private static IBlockState material(String[] args, int index, String fallback) throws CommandException {
        return parseBlock(index < args.length && !"~".equals(args[index]) ? args[index] : fallback);
    }

    private static boolean insideWorld(WorldServer world, BlockPos pos) {
        return world.isValid(pos) && world.getWorldBorder().contains(pos);
    }

    // Accept stone, mod:block, minecraft:concrete:15, concrete:15 and legacy 251:15.
    static IBlockState parseBlock(String input) throws CommandException {
        String id = input;
        int colon = input.lastIndexOf(':');
        int meta = -1;
        if (colon > 0 && input.substring(colon + 1).matches("[0-9]+")) {
            id = input.substring(0, colon);
            meta = parseInt(input.substring(colon + 1), 0, 15);
        }
        Block block = null;
        if (id.matches("[0-9]+")) {
            int number = parseInt(id, 0);
            block = Block.getBlockById(number);
            if (Block.getIdFromBlock(block) != number) block = null;
        } else if (id.matches("([a-z0-9_.-]+:)?[a-z0-9_./-]+")) {
            ResourceLocation key = new ResourceLocation(id);
            // Missing keys in the defaulted registry would otherwise silently become air.
            if (Block.REGISTRY.containsKey(key)) block = Block.REGISTRY.getObject(key);
        }
        if (block == null) throw new CommandException("找不到方块 " + input + "，请使用 1.12.2 的方块 ID。");
        try {
            return meta < 0 ? block.getDefaultState() : block.getStateFromMeta(meta);
        } catch (RuntimeException invalidMeta) {
            throw new CommandException("方块数据值无效 " + input);
        }
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender,
                                          String[] args, BlockPos targetPos) {
        if (args.length == 1) return getListOfStringsMatchingLastWord(args, "generate", "undo", "help");
        if (args.length > 1 && "generate".equalsIgnoreCase(args[0])) {
            switch (args.length) {
                case 2: return getListOfStringsMatchingLastWord(args, "1", "2", "3");
                case 3: return getListOfStringsMatchingLastWord(args,
                        "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15");
                case 4: return getListOfStringsMatchingLastWord(args, "true", "false");
                case 5:
                case 6:
                case 7:
                case 8:
                    List<String> choices = new ArrayList<>();
                    int firstBlock = 4;
                    while (firstBlock < 6 && firstBlock < args.length - 1 && isNumberSlot(args[firstBlock])) {
                        firstBlock++;
                    }
                    if (args.length - 1 > firstBlock + 1) return Collections.emptyList();
                    choices.addAll(getListOfStringsMatchingLastWord(args, "~"));
                    if (args.length == 5 && args[1].matches("[1-3]")) {
                        for (int i = 0; i <= Integer.parseInt(args[1]) * 8; i++) {
                            if (String.valueOf(i).startsWith(args[4])) choices.add(String.valueOf(i));
                        }
                    } else if (args.length == 6 && firstBlock == 5) {
                        choices.addAll(getListOfStringsMatchingLastWord(args, "0", "64", "100", "128", "255"));
                    }
                    choices.addAll(getListOfStringsMatchingLastWord(args, Block.REGISTRY.getKeys()));
                    return choices;
                default: break;
            }
        }
        return Collections.emptyList();
    }
}
