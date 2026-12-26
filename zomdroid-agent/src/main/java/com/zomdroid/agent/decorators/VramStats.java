package com.zomdroid.agent.decorators;

import net.bytebuddy.asm.Advice;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Counts the video memory Build 42 holds on to, once in ten seconds, with
 * {@code ZOMDROID_VRAM_STATS=1} (the launcher's debug builds set it).
 *
 * <p>Build 42 draws every map chunk into pictures of its own. A chunk that leaves the screen puts
 * its picture into {@code FBORenderChunkManager.sizeChunkStore}, where it waits to be used again;
 * the game deletes it only when the world is left; see MapPool. "used" is what is on loan, "spare" is what waits.
 * The sizes assume four bytes of colour and four of depth per pixel.</p>
 */
public final class VramStats {
    private static final long PERIOD_NANOS = 10_000_000_000L;

    private static long next;
    private static boolean broken;
    private static Object manager;
    private static Field chunks;
    private static Field store;
    private static Field toRecycle;
    private static Field width;
    private static Field height;
    private static Field fbo;

    private VramStats() {
    }

    public static boolean enabled() {
        return "1".equals(System.getenv("ZOMDROID_VRAM_STATS"));
    }

    /** Game thread. */
    public static void onFrame(ClassLoader loader) {
        ChunkRedraws.onFrame();
        long now = System.nanoTime();
        HeapClasses.onFrame(now);
        if (broken || (next != 0 && now - next < 0)) return;
        next = now + PERIOD_NANOS;
        ChunkRedraws.report();
        try {
            if (manager == null) resolve(loader);
            long[] used = count(((Map<?, ?>) chunks.get(manager)).values());
            List<Object> waiting = new ArrayList<>((Collection<?>) toRecycle.get(manager));
            for (Object list : ((Map<?, ?>) store.get(manager)).values()) waiting.addAll((Collection<?>) list);
            long[] spare = count(waiting);
            if (used[0] + spare[0] + CharacterTextures.replaced == 0) return; // no world yet
            System.out.println("[vram] map pictures used=" + used[0] + " (" + mb(used[1]) + " MB) spare=" + spare[0]
                    + " (" + mb(spare[1]) + " MB) deleted=" + MapPool.deleted + " | character textures replaced=" + CharacterTextures.replaced
                    + " (" + mb(CharacterTextures.replacedBytes) + " MB) returned=" + CharacterTextures.returned
                    + " | flies kept=" + ChunkBake.keptFlies);
        } catch (java.util.ConcurrentModificationException e) {
            // The game was changing the lists on another thread; the next round will do.
        } catch (Throwable t) {
            broken = true;
            System.out.println("[vram] off: " + t);
        }
    }

    private static void resolve(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> owner = Class.forName("zombie.iso.fboRenderChunk.FBORenderChunkManager", true, loader);
        Class<?> picture = Class.forName("zombie.iso.fboRenderChunk.FBORenderChunk", false, loader);
        chunks = field(owner, "chunks");
        store = field(owner, "sizeChunkStore");
        toRecycle = field(owner, "toRecycle");
        width = field(picture, "w");
        height = field(picture, "h");
        fbo = field(picture, "fbo");
        manager = field(owner, "instance").get(null);
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    /** Pictures that exist on the video chip, and their bytes. */
    private static long[] count(Collection<?> pictures) throws IllegalAccessException {
        long[] sum = new long[2];
        for (Object picture : pictures) {
            if (picture == null || fbo.get(picture) == null) continue;
            sum[0]++;
            sum[1] += (long) width.getInt(picture) * height.getInt(picture) * 8;
        }
        return sum;
    }

    private static long mb(long bytes) {
        return bytes >> 20;
    }

    /** {@code zombie.GameWindow.frameStep}. */
    public static class Frame {
        @Advice.OnMethodExit
        public static void exit(@Advice.Origin Class<?> game) {
            onFrame(game.getClassLoader());
        }
    }
}
