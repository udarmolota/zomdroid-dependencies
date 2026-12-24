package com.zomdroid.agent.decorators;

import net.bytebuddy.asm.Advice;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

/**
 * Tells the launcher when the on-screen keyboard is wanted: a tap put the cursor into an editable
 * text field, or that field is no longer being typed in. The launcher passes the file to write to
 * as {@code -Dzomdroid.textField.file}; "1" asks for the keyboard and "0" puts it away.
 *
 * <p>Fields the game focuses by itself are left alone: only a tap brings the keyboard up. The game
 * does not take the focus from a field whose window was closed, so a field that has not been drawn
 * for a while counts as left too.
 */
public final class TextFieldTap {
    private static final String FILE = System.getProperty("zomdroid.textField.file");
    /** The game draws its interface at 10 fps or more, so this is many missed frames. */
    private static final long NOT_DRAWN_NANOS = 1_000_000_000L;

    // Everything below belongs to the game thread, except drawnAt: written wherever the UI is drawn.
    private static Method isEditable;
    private static Method isFocused;
    private static volatile Object field;
    private static volatile long drawnAt;

    private TextFieldTap() {
    }

    public static boolean enabled() {
        return FILE != null && !FILE.isEmpty();
    }

    public static void onTap(Object box) {
        try {
            if (isFocused == null) {
                isEditable = box.getClass().getMethod("isEditable");
                isFocused = box.getClass().getMethod("isFocused");
            }
            if (!(Boolean) isEditable.invoke(box) || !(Boolean) isFocused.invoke(box)) return;
            drawnAt = System.nanoTime();
            field = box;
            // Also on a repeated tap: the player may have put the keyboard away in between.
            tell("1");
        } catch (Throwable t) {
            System.out.println("[text-field] " + t);
        }
    }

    public static void onDraw(Object box) {
        if (box == field) drawnAt = System.nanoTime();
    }

    public static void onFrame() {
        Object box = field;
        if (box == null) return;
        try {
            if ((Boolean) isFocused.invoke(box) && System.nanoTime() - drawnAt < NOT_DRAWN_NANOS) return;
        } catch (Throwable t) {
            System.out.println("[text-field] " + t);
        }
        field = null;
        tell("0");
    }

    private static void tell(String state) {
        try {
            Path file = Paths.get(FILE);
            Path fresh = Paths.get(FILE + ".new");
            Files.write(fresh, state.getBytes(StandardCharsets.US_ASCII));
            Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            System.out.println("[text-field] cannot reach the launcher: " + e);
        }
    }

    /** {@code zombie.ui.UITextBox2.onMouseDown(double, double)}. */
    public static class Tap {
        @Advice.OnMethodExit
        public static void exit(@Advice.This Object box, @Advice.Return Boolean handled) {
            if (Boolean.TRUE.equals(handled)) onTap(box);
        }
    }

    /** {@code zombie.ui.UITextBox2.render()}. */
    public static class Draw {
        @Advice.OnMethodEnter
        public static void enter(@Advice.This Object box) {
            onDraw(box);
        }
    }

    /** {@code zombie.GameWindow.frameStep}. */
    public static class Frame {
        @Advice.OnMethodExit
        public static void exit() {
            onFrame();
        }
    }
}
