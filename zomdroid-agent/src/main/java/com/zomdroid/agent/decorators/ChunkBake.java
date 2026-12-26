package com.zomdroid.agent.decorators;

import net.bytebuddy.asm.Advice;

import java.lang.reflect.Method;

/**
 * Two savings where Build 42 draws a map chunk into its picture.
 *
 * <p><b>Flies.</b> {@code FliesSound$ChunkLevelData.update} takes the flies off the square they were
 * on and puts them on the square they belong to now, usually the same one. Each step marks the
 * chunk's picture as out of date, so chunks with corpses were drawn again for nothing. The removal
 * now waits for the next step and is dropped when the square has not changed.
 * {@code ZOMDROID_FLIES_FIX=0} turns it off.</p>
 *
 * <p><b>Smaller copies.</b> After every drawing the game makes all ten smaller copies of the
 * 1024-pixel picture, one pass of the video chip each. At the farthest zoom, 250%, it reads no
 * further than the second, so three are kept. ZINK and NG_GL4ES only: MobileGlues already leaves
 * this work out where it is not needed. {@code ZOMDROID_CHUNK_MIPS=0} turns it off.</p>
 */
public final class ChunkBake {
    private static final int GL_TEXTURE_MAX_LEVEL = 0x813D;
    private static final int LAST_COPY = 3;

    // Game thread.
    private static Object left;
    private static Method setHasFlies;
    static volatile int keptFlies;

    // Render thread.
    private static Method texParameter;
    private static Method generateMipmap;

    private ChunkBake() {
    }

    public static boolean fliesEnabled() {
        return !"0".equals(System.getenv("ZOMDROID_FLIES_FIX"));
    }

    public static boolean mipsEnabled(String renderer) {
        return (renderer.startsWith("ZINK") || renderer.equals("NG_GL4ES"))
                && !"0".equals(System.getenv("ZOMDROID_CHUNK_MIPS"));
    }

    /** In place of {@code IsoGridSquare.setHasFlies(boolean)} inside {@code ChunkLevelData.update}. */
    public static void setHasFlies(Object square, boolean flies) {
        if (!flies) {
            finishFlies();
            left = square;
            return;
        }
        if (left == square) {
            left = null;
            keptFlies++;
        } else {
            finishFlies();
        }
        apply(square, true);
    }

    public static void finishFlies() {
        Object square = left;
        left = null;
        if (square != null) apply(square, false);
    }

    private static void apply(Object square, boolean flies) {
        try {
            if (setHasFlies == null) setHasFlies = square.getClass().getMethod("setHasFlies", boolean.class);
            setHasFlies.invoke(square, flies);
        } catch (Throwable t) {
            System.out.println("[chunk-bake] flies: " + t);
        }
    }

    /** In place of {@code GL30.glGenerateMipmap(int)} inside {@code FBORenderChunk.endRenderThread}. */
    public static void generateMipmap(int target) {
        try {
            if (generateMipmap == null) {
                ClassLoader loader = ChunkBake.class.getClassLoader();
                texParameter = Class.forName("org.lwjgl.opengl.GL11", true, loader)
                        .getMethod("glTexParameteri", int.class, int.class, int.class);
                generateMipmap = Class.forName("org.lwjgl.opengl.GL30", true, loader)
                        .getMethod("glGenerateMipmap", int.class);
            }
            texParameter.invoke(null, target, GL_TEXTURE_MAX_LEVEL, LAST_COPY);
            generateMipmap.invoke(null, target);
        } catch (Throwable t) {
            System.out.println("[chunk-bake] smaller copies: " + t);
        }
    }

    /** {@code zombie.FliesSound$ChunkLevelData.update}: the flies are gone and no square took them. */
    public static class Update {
        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit() {
            finishFlies();
        }
    }
}
