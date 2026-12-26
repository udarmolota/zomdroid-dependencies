package com.zomdroid.agent.decorators;

import net.bytebuddy.asm.Advice;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Counts how often Build 42 draws a map chunk's picture again, and for which reasons. A part of
 * {@link VramStats}: only with {@code ZOMDROID_VRAM_STATS=1}.
 *
 * <p>One drawing can have several reasons and is then counted under each. "walls only" had no other
 * reason than the walls cut away around the player; "nothing new" is how many of those found every
 * square of the chunk with the same cuts and the same hidden squares as at the last drawing. That
 * number is an upper bound: the edge of a chunk can also depend on its neighbour.</p>
 *
 * <p>The second line is what they cost: the game thread's time for putting the drawings together,
 * the render thread's time for sending them, and the worst single frame. The video chip's own work
 * is not in it.</p>
 */
public final class ChunkRedraws {
    private static final String[] NAMES = {"walls", "light", "items", "objects", "blood", "corpses", "other",
            "trees", "in front of player", "new"};
    // FBORenderChunk.DIRTY_*; flies borrow OBJECT_ADD and OBJECT_REMOVE from the objects.
    private static final long[] FLAGS = {2048 | 16384, 32, 4 | 8 | 16, 64 | 128 | 256, 1, 2, 1024, 4096, 8192, 512};
    private static final int WALLS = 0;

    // Game thread only.
    private static final int[] counts = new int[NAMES.length];
    private static final Map<Object, Long> last = new WeakHashMap<>();
    private static int total;
    private static int wallsOnly;
    private static int nothingNew;
    private static boolean broken;

    // Time, in nanoseconds. The needless pictures of this frame: a picture has up to four levels,
    // and the levels of different chunks take turns.
    private static final Map<Object, Boolean> needless = new java.util.IdentityHashMap<>();
    private static long started;
    private static boolean startedNeedless;
    private static long time;
    private static long needlessTime;
    private static int frameCount;
    private static int frameNeedless;
    private static long frameTime;
    private static long frameNeedlessTime;
    private static int worstCount;
    private static int worstNeedless;
    private static long worstTime;
    private static long worstNeedlessTime;

    // Render thread, read by report().
    private static long sendStarted;
    private static volatile long sendTime;
    private static volatile int sent;

    private static Field renderChunk;
    private static Method minLevel;
    private static Method topLevel;
    private static Method renderLevels;
    private static Method isDirty;
    private static Method playerIndex;
    private static Method gridSquare;
    private static Method cutawayFlag;
    private static Method dissolved;
    private static Method cutawayData;
    private static Field squareFlags;

    private ChunkRedraws() {
    }

    public static void onBegin(Object manager, Object chunk, int level, float zoom) {
        if (broken) return;
        try {
            if (renderChunk == null) resolve(manager.getClass(), chunk.getClass());
            Object picture = renderChunk.get(manager);
            int bottom = (Integer) minLevel.invoke(picture);
            if (level != bottom) { // the upper level of the same drawing
                start(picture);
                return;
            }
            Object levels = renderLevels.invoke(picture);
            total++;
            frameCount++;
            boolean walls = false;
            boolean other = false;
            for (int i = 0; i < FLAGS.length; i++) {
                if (!(Boolean) isDirty.invoke(levels, level, FLAGS[i], zoom)) continue;
                counts[i]++;
                if (i == WALLS) walls = true;
                else other = true;
            }
            int player = (Integer) playerIndex.invoke(levels);
            Long look = look(chunk, player, bottom, (Integer) topLevel.invoke(picture));
            Long before = last.put(picture, look);
            if (walls && !other) {
                wallsOnly++;
                if (look.equals(before)) {
                    nothingNew++;
                    frameNeedless++;
                    needless.put(picture, true);
                }
            }
            start(picture);
        } catch (Throwable t) {
            broken = true;
            System.out.println("[redraw] off: " + t);
        }
    }

    /** Last in onBegin, so that counting is not counted. */
    private static void start(Object picture) {
        startedNeedless = needless.containsKey(picture);
        started = System.nanoTime();
    }

    public static void onEnd() {
        if (started == 0) return;
        long spent = System.nanoTime() - started;
        started = 0;
        frameTime += spent;
        if (startedNeedless) frameNeedlessTime += spent;
    }

    static void onFrame() {
        if (frameCount == 0 && frameTime == 0) return;
        time += frameTime;
        needlessTime += frameNeedlessTime;
        worstCount = Math.max(worstCount, frameCount);
        worstTime = Math.max(worstTime, frameTime);
        worstNeedless = Math.max(worstNeedless, frameNeedless);
        worstNeedlessTime = Math.max(worstNeedlessTime, frameNeedlessTime);
        frameCount = 0;
        frameNeedless = 0;
        frameTime = 0;
        frameNeedlessTime = 0;
        needless.clear();
    }

    public static void onSend(boolean begin) {
        long now = System.nanoTime();
        if (begin) {
            sendStarted = now;
        } else if (sendStarted != 0) {
            sendTime += now - sendStarted;
            sent++;
            sendStarted = 0;
        }
    }

    private static String ms(long nanos) {
        return String.format(java.util.Locale.ROOT, "%.1f", nanos / 1e6);
    }

    /** What decides how the walls of this chunk are cut: equal numbers mean an equal look. */
    private static long look(Object chunk, int player, int bottom, int top) throws ReflectiveOperationException {
        long sum = System.identityHashCode(chunk);
        for (int z = bottom; z <= top; z++) {
            sum = sum * 1_000_003 + z;
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    Object square = gridSquare.invoke(chunk, x, y, z);
                    int state = square == null ? 9
                            : (Integer) cutawayFlag.invoke(square, player, 0L)
                            + ((Boolean) dissolved.invoke(square, player, 0L) ? 4 : 0);
                    sum = sum * 1_000_003 + state;
                }
            }
            Object data = cutawayData.invoke(chunk, z);
            if (data != null) sum = sum * 1_000_003 + Arrays.hashCode(((byte[][]) squareFlags.get(data))[player]);
        }
        return sum;
    }

    static void report() {
        if (broken || total == 0) return;
        StringBuilder line = new StringBuilder("[redraw] ").append(total).append(" in 10 s | walls only=")
                .append(wallsOnly).append(", nothing new=").append(nothingNew).append(" |");
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] != 0) line.append(' ').append(NAMES[i]).append('=').append(counts[i]);
            counts[i] = 0;
        }
        total = 0;
        wallsOnly = 0;
        nothingNew = 0;
        System.out.println(line);
        System.out.println("[redraw] game thread " + ms(time) + " ms, nothing new " + ms(needlessTime)
                + " ms | render thread " + ms(sendTime) + " ms for " + sent + " | worst frame: " + worstCount
                + " drawings, " + ms(worstTime) + " ms; nothing new " + worstNeedless + ", "
                + ms(worstNeedlessTime) + " ms");
        time = 0;
        needlessTime = 0;
        sendTime = 0;
        sent = 0;
        worstCount = 0;
        worstNeedless = 0;
        worstTime = 0;
        worstNeedlessTime = 0;
    }

    private static void resolve(Class<?> owner, Class<?> chunk) throws ReflectiveOperationException {
        ClassLoader loader = owner.getClassLoader();
        Class<?> picture = Class.forName("zombie.iso.fboRenderChunk.FBORenderChunk", false, loader);
        Class<?> levels = Class.forName("zombie.iso.fboRenderChunk.FBORenderLevels", false, loader);
        Class<?> square = Class.forName("zombie.iso.IsoGridSquare", false, loader);
        minLevel = picture.getMethod("getMinLevel");
        topLevel = picture.getMethod("getTopLevel");
        renderLevels = picture.getMethod("getRenderLevels");
        isDirty = levels.getMethod("isDirty", int.class, long.class, float.class);
        playerIndex = levels.getMethod("getPlayerIndex");
        gridSquare = chunk.getMethod("getGridSquare", int.class, int.class, int.class);
        cutawayFlag = square.getMethod("getPlayerCutawayFlag", int.class, long.class);
        dissolved = square.getMethod("getIsDissolved", int.class, long.class);
        cutawayData = chunk.getMethod("getCutawayDataForLevel", int.class);
        squareFlags = cutawayData.getReturnType().getField("squareFlags");
        renderChunk = owner.getField("renderChunk");
    }

    /** {@code FBORenderChunkManager.beginRenderChunkLevel}: true means the picture is drawn now. */
    public static class Begin {
        @Advice.OnMethodExit
        public static void exit(@Advice.This Object manager, @Advice.Argument(0) Object chunk,
                                @Advice.Argument(1) int level, @Advice.Argument(2) float zoom,
                                @Advice.Return boolean drawing) {
            if (drawing) onBegin(manager, chunk, level, zoom);
        }
    }

    /** {@code FBORenderChunkManager.endRenderChunkLevel}. */
    public static class End {
        @Advice.OnMethodExit
        public static void exit() {
            onEnd();
        }
    }

    /** {@code FBORenderChunkManager.renderThreadChunkStart}. */
    public static class SendStart {
        @Advice.OnMethodEnter
        public static void enter() {
            onSend(true);
        }
    }

    /** {@code FBORenderChunkManager.renderThreadChunkEnd}. */
    public static class SendEnd {
        @Advice.OnMethodExit
        public static void exit() {
            onSend(false);
        }
    }
}
