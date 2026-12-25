package dev.simpleplatform;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.BossInfo;
import net.minecraft.world.BossInfoServer;

/** One vanilla boss bar per job, visible only to its owner. */
final class PlatformProgress {
    private final BossInfoServer bar;
    private final String label;
    private final int total;
    private int percent;
    private EntityPlayerMP viewer;

    PlatformProgress(EntityPlayerMP player, boolean undo, int total) {
        this.total = total;
        label = undo ? "正在撤销平台  " : "正在生成平台  ";
        bar = new BossInfoServer(new TextComponentString(label + "0%"),
                undo ? BossInfo.Color.BLUE : BossInfo.Color.GREEN, BossInfo.Overlay.PROGRESS);
        bar.setPercent(0.0F);
        update(player, total);
    }

    void update(EntityPlayerMP player, int remaining) {
        if (player != viewer) {
            close();
            if (player != null && player.connection != null) {
                bar.addPlayer(player);
                viewer = player;
            }
        }
        int next = 100 * (total - remaining) / total;
        if (next != percent) {
            percent = next;
            bar.setPercent(percent / 100.0F);
            bar.setName(new TextComponentString(label + percent + "%"));
        }
    }

    void close() {
        if (viewer != null) {
            bar.removePlayer(viewer);
            viewer = null;
        }
    }
}
