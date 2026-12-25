package dev.simpleplatform;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.util.math.ChunkPos;

/** Immutable horizontal layout. Block and chunk coordinates are absolute. */
final class PlatformLayout {
    final int minX, minZ, maxX, maxZ;
    final int tileWidth, tilesPerSide, y, borderWidth;
    final List<ChunkPos> chunks;

    PlatformLayout(int x, int y, int z, int size, int radius) {
        this(x, y, z, size, radius, 1);
    }

    PlatformLayout(int x, int y, int z, int size, int radius, int borderWidth) {
        if (size < 1 || size > 3 || radius < 1 || radius > 15) {
            throw new IllegalArgumentException("Invalid platform size or radius");
        }
        this.y = y;
        if (borderWidth < 0 || borderWidth > size * 8) {
            throw new IllegalArgumentException("Invalid border width");
        }
        this.borderWidth = borderWidth;
        tileWidth = size * 16;
        tilesPerSide = 2 * radius - 1;
        // Arithmetic shift floors negative positions. For size 2 the anchor is NW.
        int anchorX = x >> 4;
        int anchorZ = z >> 4;
        int offset = (radius - 1) * size + (size - 1) / 2;
        minX = (anchorX - offset) * 16;
        minZ = (anchorZ - offset) * 16;
        maxX = minX + tilesPerSide * tileWidth - 1;
        maxZ = minZ + tilesPerSide * tileWidth - 1;
        chunks = new ArrayList<>();
        for (int cz = minZ >> 4; cz <= (maxZ >> 4); cz++) {
            for (int cx = minX >> 4; cx <= (maxX >> 4); cx++) {
                chunks.add(new ChunkPos(cx, cz));
            }
        }
        // Place the chunk below the player first, then expand in square rings.
        chunks.sort(Comparator.comparingInt(c ->
                Math.max(Math.abs(c.x - anchorX), Math.abs(c.z - anchorZ))));
    }

    boolean isEdge(int x, int z) {
        int dx = (x - minX) % tileWidth;
        int dz = (z - minZ) % tileWidth;
        return dx < borderWidth || dx >= tileWidth - borderWidth
                || dz < borderWidth || dz >= tileWidth - borderWidth;
    }

    boolean overlaps(PlatformLayout other) {
        return y == other.y && minX <= other.maxX && maxX >= other.minX
                && minZ <= other.maxZ && maxZ >= other.minZ;
    }
}
