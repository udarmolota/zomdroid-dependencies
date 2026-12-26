package com.zomdroid.agent.decorators;

import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

import java.lang.reflect.Method;

/**
 * Gives a character's old texture back when the game has built a new one.
 *
 * <p>Clothes, blood, dirt and holes are combined into one texture per character by
 * {@code zombie.core.textures.SmartTexture.calculate()}. Whenever they change, Build 42 calculates
 * the same object again and overwrites its {@code result}; the texture that was there is never
 * deleted, so every fight leaves some behind in video memory. {@code TextureCombiner} already keeps
 * returned textures for the next combination, the game just does not return this one.</p>
 *
 * <p>The old texture goes back only after a new one has taken its place: if combining fails, the
 * character keeps what it had. Callers that own a temporary result set the field to null before the
 * next calculation, so nothing is returned twice. {@code ZOMDROID_CHARTEX_FIX=0} turns it off. The
 * same omission was found independently by the mod SmartTextureLeakFix.</p>
 */
public final class CharacterTextures {
    private static final boolean FIX = !"0".equals(System.getenv("ZOMDROID_CHARTEX_FIX"));

    private static Method release;
    private static Object combiner;
    private static Method widthHW;
    private static Method heightHW;
    private static Method isDestroyed;

    // Written on the render thread, read by VramStats on the game thread.
    static volatile int replaced;
    static volatile long replacedBytes;
    static volatile int returned;

    private CharacterTextures() {
    }

    public static void onCalculated(Object before, Object after) {
        if (before == null || after == null || before == after) return;
        try {
            if (release == null) {
                Class<?> texture = Class.forName("zombie.core.textures.Texture", false, before.getClass().getClassLoader());
                Class<?> owner = Class.forName("zombie.core.textures.TextureCombiner", true, texture.getClassLoader());
                widthHW = texture.getMethod("getWidthHW");
                heightHW = texture.getMethod("getHeightHW");
                isDestroyed = texture.getMethod("isDestroyed");
                combiner = owner.getField("instance").get(null);
                release = owner.getMethod("releaseTexture", texture);
            }
            if ((Boolean) isDestroyed.invoke(before)) return;
            replaced++;
            // RGBA with mipmaps.
            replacedBytes += (long) (Integer) widthHW.invoke(before) * (Integer) heightHW.invoke(before) * 16 / 3;
            if (FIX) {
                release.invoke(combiner, before);
                returned++;
            }
        } catch (Throwable t) {
            System.out.println("[char-texture] " + t);
        }
    }

    public static String state() {
        return FIX ? "on" : "off";
    }

    /** {@code zombie.core.textures.SmartTexture.calculate()}, on the render thread. */
    public static class Calculate {
        @Advice.OnMethodEnter
        public static Object enter(@Advice.FieldValue(value = "result", typing = Assigner.Typing.DYNAMIC) Object result) {
            return result;
        }

        @Advice.OnMethodExit
        public static void exit(@Advice.Enter Object before,
                                @Advice.FieldValue(value = "result", typing = Assigner.Typing.DYNAMIC) Object after) {
            onCalculated(before, after);
        }
    }
}
