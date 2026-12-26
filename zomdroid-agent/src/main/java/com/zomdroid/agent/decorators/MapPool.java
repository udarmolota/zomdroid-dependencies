package com.zomdroid.agent.decorators;

import net.bytebuddy.asm.Advice;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/**
 * Gives back the map chunk pictures Build 42 keeps for later and does not use.
 *
 * <p>A chunk that leaves the screen puts its picture into {@code FBORenderChunkManager.sizeChunkStore},
 * one list per height, and the game deletes them only when the world is left. One zoomed-out look
 * at the map therefore holds hundreds of megabytes of video memory for the rest of the game.</p>
 *
 * <p>The game takes pictures from the end of a list, so the smallest length a list had during ten
 * seconds is the number of pictures at its start that nobody touched all that time. Of those, 64 MB
 * worth stay as a reserve and the others are deleted, one in a tenth of a second. The wait also
 * means that no frame still being drawn can refer to them. {@code ZOMDROID_MAP_POOL=0} turns it
 * off.</p>
 */
public final class MapPool {
    private static final long WINDOW_NANOS = 10_000_000_000L;
    private static final long STEP_NANOS = 100_000_000L;
    private static final long KEEP_BYTES = 64L << 20;

    private static final class Shelf {
        int lowest;
        int surplus;
        long windowEnd;
        long nextStep;
    }

    // Game thread only.
    private static final Map<Object, Shelf> shelves = new HashMap<>();
    private static boolean broken;
    private static Field store;
    private static Field width;
    private static Field height;
    private static Field fbo;
    private static Method destroy;
    private static Method queue;
    static volatile int deleted;

    private MapPool() {
    }

    public static boolean enabled() {
        return !"0".equals(System.getenv("ZOMDROID_MAP_POOL"));
    }

    public static void trim(Object manager) {
        trim(manager, System.nanoTime());
    }

    static void trim(Object manager, long now) {
        if (broken) return;
        try {
            if (store == null) resolve(manager.getClass());
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) store.get(manager)).entrySet())
                trim(entry.getKey(), (ArrayList<?>) entry.getValue(), now);
        } catch (Throwable t) {
            broken = true;
            System.out.println("[map-pool] off: " + t);
        }
    }

    private static void trim(Object key, ArrayList<?> spare, long now) throws ReflectiveOperationException {
        Shelf shelf = shelves.get(key);
        if (shelf == null) {
            shelf = new Shelf();
            shelf.lowest = spare.size();
            shelf.windowEnd = now + WINDOW_NANOS;
            shelves.put(key, shelf);
        }
        shelf.lowest = Math.min(shelf.lowest, spare.size());
        if (spare.isEmpty()) {
            shelf.surplus = 0;
        } else {
            Object first = spare.get(0);
            long bytes = Math.max(1, (long) width.getInt(first) * height.getInt(first) * 8);
            int keep = (int) Math.max(1, KEEP_BYTES / bytes);
            if (shelf.lowest <= keep) shelf.surplus = 0;
            else if (now - shelf.windowEnd >= 0) shelf.surplus = shelf.lowest - keep;
            if (shelf.surplus > 0 && now - shelf.nextStep >= 0) {
                shelf.surplus--;
                shelf.lowest--;
                shelf.nextStep = now + STEP_NANOS;
                delete(spare.remove(0));
            }
        }
        if (now - shelf.windowEnd >= 0) {
            shelf.lowest = spare.size();
            shelf.windowEnd = now + WINDOW_NANOS;
        }
    }

    private static void delete(Object picture) throws ReflectiveOperationException {
        Object target = fbo.get(picture);
        if (target == null) return; // never drawn, so nothing of it is on the video chip
        fbo.set(picture, null);
        deleted++;
        // Queued, not waited for: destroy() called from here would hold the game until the next frame.
        queue.invoke(null, (Runnable) () -> {
            try {
                destroy.invoke(target);
            } catch (Throwable t) {
                System.out.println("[map-pool] delete: " + t);
            }
        });
    }

    private static void resolve(Class<?> owner) throws ReflectiveOperationException {
        ClassLoader loader = owner.getClassLoader();
        Class<?> picture = Class.forName("zombie.iso.fboRenderChunk.FBORenderChunk", false, loader);
        width = picture.getField("w");
        height = picture.getField("h");
        fbo = picture.getField("fbo");
        destroy = fbo.getType().getMethod("destroy");
        queue = Class.forName("zombie.core.opengl.RenderThread", false, loader)
                .getMethod("queueInvokeOnRenderContext", Runnable.class);
        Field field = owner.getDeclaredField("sizeChunkStore");
        field.setAccessible(true);
        store = field;
    }

    /**
     * {@code FBORenderChunkManager.recycle}, called while a frame is put together. On the way in:
     * only this method lengthens the lists, so here they are at their shortest.
     */
    public static class Recycle {
        @Advice.OnMethodEnter
        public static void enter(@Advice.This Object manager) {
            trim(manager);
        }
    }
}
