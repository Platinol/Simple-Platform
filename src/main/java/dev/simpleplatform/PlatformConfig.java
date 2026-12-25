package dev.simpleplatform;

import java.io.File;
import net.minecraftforge.common.config.Configuration;

/** Server-side settings. Do not resolve block registry names before mod registration finishes. */
final class PlatformConfig {
    int defaultBorderWidth = 1;
    int defaultHeight = -1;
    String defaultInside = "minecraft:concrete:0";
    String defaultEdge = "minecraft:concrete:15";
    int maxBlocksPerTick = 1024;
    int maxTimePerTickMs = 4;
    int maxNewChunksPerTick = 1;
    boolean fastSkyPlatforms = true;
    int undoSeconds = 600;
    boolean showProgressBar = true;

    static PlatformConfig load(File file) {
        Configuration cfg = new Configuration(file);
        PlatformConfig c = new PlatformConfig();
        c.defaultBorderWidth = cfg.getInt("defaultBorderWidth", "platform", c.defaultBorderWidth, 0, 24,
                "默认边缘宽度，单位为格。0 表示无边缘。超过单块平台边长的一半时按一半计算。");
        c.defaultHeight = cfg.getInt("defaultHeight", "platform", c.defaultHeight, -1, 255,
                "默认平台的绝对 Y 坐标。-1 表示玩家脚下。指令中的 ~ 可强制使用脚下高度。");
        c.defaultInside = cfg.getString("defaultInside", "platform", c.defaultInside,
                "内部方块的 1.12.2 注册名，可附加数据值。").trim();
        c.defaultEdge = cfg.getString("defaultEdge", "platform", c.defaultEdge,
                "边缘方块的 1.12.2 注册名，可附加数据值。").trim();
        c.maxBlocksPerTick = cfg.getInt("maxBlocksPerTick", "performance", c.maxBlocksPerTick, 1, 8192,
                "所有生成与撤销任务每个游戏刻合计最多处理的格数。");
        c.maxTimePerTickMs = cfg.getInt("maxTimePerTickMs", "performance", c.maxTimePerTickMs, 1, 40,
                "每个游戏刻的目标处理时间，单位为毫秒。单次区块加载或光照更新可能超时。");
        c.maxNewChunksPerTick = cfg.getInt("maxNewChunksPerTick", "performance", c.maxNewChunksPerTick, 1, 8,
                "每个游戏刻最多主动加载的区块数。建议保留为 1。");
        c.fastSkyPlatforms = cfg.getBoolean("fastSkyPlatforms", "performance", c.fastSkyPlatforms,
                "在已加载的空中整层铺设普通实心方块时，按区块计算天空光。与其他光照模组冲突时可关闭。");
        c.undoSeconds = cfg.getInt("undoSeconds", "general", c.undoSeconds, 1, 600,
                "从生成完成开始，保留最近一次撤销记录的秒数。上限为 600 秒。");
        c.showProgressBar = cfg.getBoolean("showProgressBar", "general", c.showProgressBar,
                "在发起操作的玩家屏幕顶部显示生成和撤销进度条。");
        if (cfg.hasChanged()) cfg.save();
        return c;
    }
}
