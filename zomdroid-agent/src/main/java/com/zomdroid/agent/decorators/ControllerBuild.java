package com.zomdroid.agent.decorators;

import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Build 42.22 ignores the controller's A on every "pick a tile" cursor: harvesting, digging, building.
 * The game's {@code DoTileBuilding()} in ISBuildingObject.lua stopped reading the build button for
 * controller players, so {@code draggingItem.build} is never set. 42.21 and 42.23 read it; this sets the
 * flag the way they do, just before the game calls that function.
 *
 * <p>The launcher turns it on with {@code -Dzomdroid.controllerBuild=true}, only for a game whose
 * ISBuildingObject.lua has the broken branch. It replaces a Lua file the launcher used to add to the
 * game: a server that compares Lua files turned those players away.
 */
public final class ControllerBuild {
    // Game thread only.
    private static Object joypads;
    private static Method getFromPlayer;
    private static Field players;
    private static Method isBuildButtonReleased;
    private static Method rawget;
    private static Method rawset;
    private static boolean failed;

    private ControllerBuild() {
    }

    public static boolean enabled() {
        return Boolean.getBoolean("zomdroid.controllerBuild");
    }

    public static void beforeBuilding(Object drag, int playerIndex) {
        if (failed || drag == null) return;
        try {
            Object item = Array.get(drag, playerIndex);
            if (item == null) return;
            if (rawset == null) resolve();
            if (getFromPlayer.invoke(joypads, playerIndex) == null) return;
            Object player = Array.get(players.get(null), playerIndex);
            if (player == null || !(Boolean) isBuildButtonReleased.invoke(player)) return;
            // Only over a tile the game itself has just found valid; it checks again before building.
            Object canBeBuild = rawget.invoke(item, "canBeBuild");
            if (canBeBuild != null && canBeBuild != Boolean.FALSE) rawset.invoke(item, "build", canBeBuild);
        } catch (Throwable t) {
            failed = true;
            System.out.println("[controller-build] off: " + t);
        }
    }

    private static void resolve() throws ReflectiveOperationException {
        ClassLoader loader = ControllerBuild.class.getClassLoader();
        Class<?> manager = Class.forName("zombie.input.JoypadManager", true, loader);
        Class<?> player = Class.forName("zombie.characters.IsoPlayer", true, loader);
        Class<?> table = Class.forName("se.krka.kahlua.vm.KahluaTable", true, loader);
        joypads = manager.getField("instance").get(null);
        getFromPlayer = manager.getMethod("getFromPlayer", int.class);
        players = player.getField("players");
        isBuildButtonReleased = player.getMethod("isBuildButtonReleased");
        rawget = table.getMethod("rawget", Object.class);
        rawset = table.getMethod("rawset", Object.class, Object.class);
    }

    /** {@code zombie.iso.IsoCell.doBuildingInternal(int, boolean)}. */
    public static class DoBuilding {
        @Advice.OnMethodEnter
        public static void enter(@Advice.FieldValue(value = "drag", typing = Assigner.Typing.DYNAMIC) Object drag,
                                 @Advice.Argument(0) int playerIndex) {
            beforeBuilding(drag, playerIndex);
        }
    }
}
