package com.zomdroid.agent;

import com.zomdroid.agent.decorators.CharacterTextures;
import com.zomdroid.agent.decorators.ChunkBake;
import com.zomdroid.agent.decorators.ChunkRedraws;
import com.zomdroid.agent.decorators.ControllerBuild;
import com.zomdroid.agent.decorators.GL33Mask;
import com.zomdroid.agent.decorators.MapFbo;
import com.zomdroid.agent.decorators.MapPool;
import com.zomdroid.agent.decorators.QuickSave;
import com.zomdroid.agent.decorators.ShaderUnit;
import com.zomdroid.agent.decorators.SpinIdle;
import com.zomdroid.agent.decorators.SteamServerJoin;
import com.zomdroid.agent.decorators.TextFieldTap;
import com.zomdroid.agent.decorators.VboChunk;
import com.zomdroid.agent.decorators.VramStats;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.asm.MemberSubstitution;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy;
import net.bytebuddy.dynamic.scaffold.TypeValidation;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.pool.TypePool;

import java.lang.instrument.Instrumentation;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

public class Main {
    // First member on purpose: static initialisers run in source order, and the fields below
    // already touch Byte Buddy. The jar no longer carries the Class File API bridge (see the shade
    // filter in pom.xml), so Byte Buddy must not pick it on Java 24+; its own ASM 9.8 reads the
    // Java 25 classes of Build 42.20. On Java 21 (Build 41) this is what Byte Buddy does anyway.
    // The key is Byte Buddy's own constant, so it follows the relocated package name.
    static {
        if (System.getProperty(net.bytebuddy.utility.OpenedClassReader.PROCESSOR_PROPERTY) == null)
            System.setProperty(net.bytebuddy.utility.OpenedClassReader.PROCESSOR_PROPERTY, "ASM_ONLY");
    }

    private static ClassLoader classLoader = Main.class.getClassLoader();
    private static TypePool typePool = TypePool.Default.of(classLoader);
    private static ClassFileLocator locator = ClassFileLocator.ForClassLoader.of(classLoader);

    /**
     * REDEFINITION on purpose, not {@code ClassReloadingStrategy.of(inst)}, which picks
     * retransformation: that applies our change through a temporary transformer, so for a class that
     * is already loaded the change is gone as soon as another agent (ZombieBuddy, PZOptimEngine)
     * retransforms the same class. In 1.6.0 that silently took F10, the idle parking and the
     * per-frame hooks out of GameWindow. A redefined class becomes the base later retransforms
     * start from, so our change stays under theirs.
     */
    private static ClassReloadingStrategy reloading(Instrumentation inst) {
        return new ClassReloadingStrategy(inst, ClassReloadingStrategy.Strategy.REDEFINITION);
    }

    public static void premain(String args, Instrumentation inst) {
        System.out.println("Hello from zomdroid agent");

        if (args == null)
            args = "";

        String[] argsArray = args.split(",");
        for (String arg: argsArray) {

        }

        String renderer = System.getProperty("zomdroid.renderer");
        boolean isGL4ES = renderer.equals("GL4ES");

        try {
            if (isGL4ES) {
                new ByteBuddy().with(TypeValidation.DISABLED)
                        .rebase(typePool.describe("zombie.core.opengl.ShaderUnit").resolve(), locator)
                        .visit(Advice.to(ShaderUnit.loadShaderFile.class).on(named("loadShaderFile")))
                        .visit(Advice.to(ShaderUnit.preProcessShaderFile.class).on(named("preProcessShaderFile")))
                        .visit(Advice.to(ShaderUnit.processIncludeLine.class).on(named("processIncludeLine")))
                        .make()
                        .load(classLoader, reloading(inst));
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        // Build 42's streaming VBORenderer flushes every 4 KB (two glBufferData each); a bigger
        // chunk sends the same bytes in far fewer calls. Opt-in with ZOMDROID_VBO_KB; nothing is
        // touched while it is off, and Build 41, which has no VBORenderer, only logs a line.
        if (VboChunk.enabled()) {
            try {
                new ByteBuddy().with(TypeValidation.DISABLED)
                        .rebase(typePool.describe("zombie.core.opengl.VBORenderer").resolve(), locator)
                        .visit(Advice.to(VboChunk.create.class).on(named("create")))
                        .visit(Advice.to(VboChunk.setFormat.class).on(named("setFormat")))
                        .make()
                        .load(classLoader, reloading(inst));
                System.out.println("[vbo-chunk] VBORenderer chunk " + VboChunk.KB + " KB");
            } catch (Throwable t) {
                System.out.println("[vbo-chunk] not applied: " + t);
            }
        }

        // World map picture cache, opt-in with ZOMDROID_MAPFBO=1; see MapFbo. Build 41 has its own,
        // different zombie.worldMap, so the hook is matched on the exact zero-argument methods and
        // MapFbo resolves every member it needs before the first use, turning itself off otherwise.
        if (MapFbo.ENABLED) {
            try {
                new ByteBuddy().with(TypeValidation.DISABLED)
                        .rebase(typePool.describe("zombie.worldMap.WorldMapRenderer$Drawer").resolve(), locator)
                        .visit(Advice.to(MapFbo.renderInternal.class).on(named("renderInternal").and(takesArguments(0))))
                        .visit(Advice.to(MapFbo.renderPlayers.class).on(named("renderPlayers").and(takesArguments(0))))
                        .make()
                        .load(classLoader, reloading(inst));
                System.out.println("[map-fbo] armed");
            } catch (Throwable t) {
                System.out.println("[map-fbo] not applied: " + t);
            }
        }

        // ZINK only: GL4ES and NG_GL4ES never report OpenGL 3.3, so the flag is already false there.
        if (renderer.startsWith("ZINK") && !Boolean.getBoolean("zomdroid.keepGL33")) {
            try {
                new ByteBuddy().with(TypeValidation.DISABLED)
                        .rebase(typePool.describe("org.lwjgl.opengl.GL").resolve(), locator)
                        .visit(Advice.to(GL33Mask.createCapabilities.class).on(named("createCapabilities")))
                        .make()
                        .load(classLoader, reloading(inst));
                System.out.println("[gl33-mask] armed");
            } catch (Exception e) {
                System.out.println("[gl33-mask] could not hook GL.createCapabilities: " + e);
            }
        }

        // Before GameWindow is rebased below: its per-frame hook is added only if all of this holds.
        boolean steamJoin = SteamServerJoin.enabled() && armSteamJoin(inst);

        if (ControllerBuild.enabled()) armControllerBuild(inst);

        boolean textField = TextFieldTap.enabled() && armTextField(inst);

        boolean build42 = typePool.describe("zombie.iso.fboRenderChunk.FBORenderChunkManager").isResolved();
        if (build42) {
            armCharacterTextures(inst);
            armChunkManager(inst, MapPool.enabled(), VramStats.enabled());
            if (ChunkBake.fliesEnabled())
                armChunkBake(inst, "zombie.FliesSound$ChunkLevelData", "update", "setHasFlies", "setHasFlies",
                        ChunkBake.Update.class, Object.class, boolean.class);
            if (ChunkBake.mipsEnabled(renderer))
                armChunkBake(inst, "zombie.iso.fboRenderChunk.FBORenderChunk", "endRenderThread", "glGenerateMipmap",
                        "generateMipmap", null, int.class);
        }
        boolean vramStats = build42 && VramStats.enabled();

        // Deliberately outside the renderer check above: quick save has nothing to do with which
        // renderer is in use, and GameWindow.frameStep exists on every build we support, Build 41
        // included. Its own try/catch, so failing here cannot take the shader patch down with it.
        try {
            // Loaded the ordinary way first, for the same reason as SpriteRenderer below.
            Class.forName("zombie.GameWindow", false, classLoader);
            DynamicType.Builder<?> gameWindow = new ByteBuddy().with(TypeValidation.DISABLED)
                    .rebase(typePool.describe("zombie.GameWindow").resolve(), locator)
                    .visit(Advice.to(QuickSave.frameStep.class).on(named("frameStep")))
                    // Same rebase as quick save: GameWindow must not be rebased twice.
                    .visit(Advice.to(SpinIdle.mainThreadStep.class).on(named("mainThreadStep")));
            if (steamJoin) gameWindow = gameWindow.visit(Advice.to(SteamServerJoin.Frame.class).on(named("frameStep")));
            if (textField) gameWindow = gameWindow.visit(Advice.to(TextFieldTap.Frame.class).on(named("frameStep")));
            if (vramStats) gameWindow = gameWindow.visit(Advice.to(VramStats.Frame.class).on(named("frameStep")));
            gameWindow.make()
                    .load(classLoader, reloading(inst));
            System.out.println("[spin-idle] game thread armed (" + SpinIdle.IDLE_NANOS + " ns)");
        } catch (Exception e) {
            System.out.println("[quicksave] could not hook GameWindow.frameStep: " + e);
        }

        // RenderThread spins the same way; see SpinIdle for both loops.
        try {
            // Load the class the ordinary way first. A class the JVM has not loaded yet is
            // injected by ClassReloadingStrategy with no code source, and Build 42.22 signs its
            // jar: when the launcher lets zombie.core load from that jar (see CoreFromGameJar),
            // one unsigned class in the package ends the game with "signer information does
            // not match". Loaded first, it is redefined in place and keeps the jar's signers.
            Class.forName("zombie.core.SpriteRenderer", false, classLoader);
            DynamicType.Builder<?> spriteRenderer = new ByteBuddy().with(TypeValidation.DISABLED)
                    .rebase(typePool.describe("zombie.core.SpriteRenderer").resolve(), locator)
                    .visit(Advice.to(SpinIdle.acquireStateForRendering.class)
                            .on(named("acquireStateForRendering")));
            // Same rebase: SpriteRenderer must not be rebased twice. Frees the map picture once
            // no map has drawn for a few seconds.
            if (MapFbo.ENABLED)
                spriteRenderer = spriteRenderer.visit(Advice.to(MapFbo.tick.class).on(named("acquireStateForRendering")));
            spriteRenderer.make()
                    .load(classLoader, reloading(inst));
            System.out.println("[spin-idle] render thread armed (" + SpinIdle.IDLE_NANOS + " ns)");
        } catch (Exception e) {
            System.out.println("[spin-idle] could not hook SpriteRenderer.acquireStateForRendering: " + e);
        }
    }

    /** Build 42.22: the controller's A on "pick a tile" cursors; see ControllerBuild. */
    private static void armControllerBuild(Instrumentation inst) {
        try {
            net.bytebuddy.description.type.TypeDescription type = typePool.describe("zombie.iso.IsoCell").resolve();
            ElementMatcher.Junction<net.bytebuddy.description.method.MethodDescription> method =
                    named("doBuildingInternal").and(takesArguments(int.class, boolean.class));
            if (type.getDeclaredMethods().filter(method).size() != 1
                    || type.getDeclaredFields().filter(named("drag")).size() != 1)
                throw new NoSuchMethodException("IsoCell.doBuildingInternal or drag");
            // Loaded the ordinary way first, for the same reason as SpriteRenderer above.
            Class.forName("zombie.iso.IsoCell", false, classLoader);
            new ByteBuddy().with(TypeValidation.DISABLED)
                    .redefine(type, locator)
                    .visit(Advice.to(ControllerBuild.DoBuilding.class).on(method))
                    .make()
                    .load(classLoader, reloading(inst));
            System.out.println("[controller-build] armed");
        } catch (Throwable t) {
            System.out.println("[controller-build] not applied: " + t);
        }
    }

    /** The on-screen keyboard on a tap; the methods are the same in Build 41 and 42. */
    private static boolean armTextField(Instrumentation inst) {
        try {
            // Loaded the ordinary way first, for the same reason as SpriteRenderer above.
            Class.forName("zombie.ui.UITextBox2", false, classLoader);
            new ByteBuddy().with(TypeValidation.DISABLED)
                    .redefine(typePool.describe("zombie.ui.UITextBox2").resolve(), locator)
                    .visit(Advice.to(TextFieldTap.Tap.class).on(named("onMouseDown").and(takesArguments(double.class, double.class))))
                    .visit(Advice.to(TextFieldTap.Draw.class).on(named("render").and(takesArguments(0))))
                    .make()
                    .load(classLoader, reloading(inst));
            System.out.println("[text-field] armed");
            return true;
        } catch (Throwable t) {
            System.out.println("[text-field] not applied: " + t);
            return false;
        }
    }

    /** Inside one method of one class, calls ours instead of the game's own call; see ChunkBake. */
    private static void armChunkBake(Instrumentation inst, String className, String method, String call,
                                     String ours, Class<?> advice, Class<?>... arguments) {
        try {
            net.bytebuddy.description.type.TypeDescription type = typePool.describe(className).resolve();
            if (type.getDeclaredMethods().filter(named(method)).size() != 1)
                throw new NoSuchMethodException(className + "." + method);
            // Loaded the ordinary way first, for the same reason as SpriteRenderer above.
            Class.forName(className, false, classLoader);
            DynamicType.Builder<?> builder = new ByteBuddy().with(TypeValidation.DISABLED)
                    .redefine(type, locator)
                    .visit(MemberSubstitution.relaxed().method(named(call))
                            .replaceWith(ChunkBake.class.getMethod(ours, arguments)).on(named(method)));
            if (advice != null) builder = builder.visit(Advice.to(advice).on(named(method)));
            builder.make().load(classLoader, reloading(inst));
            System.out.println("[chunk-bake] " + ours + " armed");
        } catch (Throwable t) {
            System.out.println("[chunk-bake] " + ours + " not applied: " + t);
        }
    }

    /** Deletes map pictures nobody uses (MapPool), and counts their drawings (ChunkRedraws). */
    private static void armChunkManager(Instrumentation inst, boolean pool, boolean count) {
        if (!pool && !count) return;
        String className = "zombie.iso.fboRenderChunk.FBORenderChunkManager";
        try {
            net.bytebuddy.description.type.TypeDescription type = typePool.describe(className).resolve();
            ElementMatcher.Junction<net.bytebuddy.description.method.MethodDescription> recycle =
                    named("recycle").and(takesArguments(0));
            if (type.getDeclaredMethods().filter(recycle).size() != 1
                    || type.getDeclaredFields().filter(named("sizeChunkStore")).size() != 1)
                throw new NoSuchMethodException("FBORenderChunkManager.recycle or sizeChunkStore");
            // Loaded the ordinary way first, for the same reason as SpriteRenderer above.
            Class.forName(className, false, classLoader);
            // One redefinition for both: a second one would start from the original class again.
            DynamicType.Builder<?> manager = new ByteBuddy().with(TypeValidation.DISABLED).redefine(type, locator);
            if (pool) manager = manager.visit(Advice.to(MapPool.Recycle.class).on(recycle));
            if (count) manager = manager
                    .visit(Advice.to(ChunkRedraws.Begin.class).on(named("beginRenderChunkLevel")))
                    .visit(Advice.to(ChunkRedraws.End.class).on(named("endRenderChunkLevel")))
                    .visit(Advice.to(ChunkRedraws.SendStart.class).on(named("renderThreadChunkStart")))
                    .visit(Advice.to(ChunkRedraws.SendEnd.class).on(named("renderThreadChunkEnd")));
            manager.make().load(classLoader, reloading(inst));
            System.out.println("[map-pool] " + (pool ? "armed" : "off") + (count ? ", drawings counted" : ""));
        } catch (Throwable t) {
            System.out.println("[map-pool] not applied: " + t);
        }
    }

    /** Build 42 loses a texture every time a character's look changes; see CharacterTextures. */
    private static void armCharacterTextures(Instrumentation inst) {
        try {
            net.bytebuddy.description.type.TypeDescription type =
                    typePool.describe("zombie.core.textures.SmartTexture").resolve();
            ElementMatcher.Junction<net.bytebuddy.description.method.MethodDescription> method =
                    named("calculate").and(takesArguments(0));
            if (type.getDeclaredMethods().filter(method).size() != 1
                    || type.getDeclaredFields().filter(named("result")).size() != 1)
                throw new NoSuchMethodException("SmartTexture.calculate or result");
            // Loaded the ordinary way first, for the same reason as SpriteRenderer above.
            Class.forName("zombie.core.textures.SmartTexture", false, classLoader);
            new ByteBuddy().with(TypeValidation.DISABLED)
                    .redefine(type, locator)
                    .visit(Advice.to(CharacterTextures.Calculate.class).on(method))
                    .make()
                    .load(classLoader, reloading(inst));
            System.out.println("[char-texture] armed, fix " + CharacterTextures.state());
        } catch (Throwable t) {
            System.out.println("[char-texture] not applied: " + t);
        }
    }

    /**
     * All or nothing: every class and method the Steam server join needs is looked up before the first
     * one is changed, so a build where one of them differs (Build 41 does) stays as it was.
     */
    private static boolean armSteamJoin(Instrumentation inst) {
        Object[][] hooks = {
                {"zombie.core.znet.SteamUtils", SteamServerJoin.SteamMode.class, "isSteamModeEnabled", ""},
                {"zombie.core.raknet.UdpEngine", SteamServerJoin.Connect.class, "Connect", "java.lang.String int java.lang.String boolean",
                        SteamServerJoin.Connected.class, "connected", "",
                        SteamServerJoin.Decode.class, "decode", "zombie.core.network.ByteBufferReader"},
                {"zombie.gameStates.ConnectToServerState", SteamServerJoin.SteamPacket.class, "TestTCP", "",
                        SteamServerJoin.Workshop.class, "WorkshopInit", ""},
                {"zombie.network.packets.connection.ConnectedPacket", SteamServerJoin.SteamPacket.class, "parse",
                        "zombie.core.network.ByteBufferReader zombie.network.IConnection"},
                {"zombie.network.packets.service.ScoreboardUpdatePacket", SteamServerJoin.SteamPacket.class, "parse",
                        "zombie.core.network.ByteBufferReader zombie.network.IConnection"},
        };
        try {
            java.util.List<DynamicType.Unloaded<?>> ready = new java.util.ArrayList<>();
            for (Object[] hook : hooks) {
                String name = (String) hook[0];
                net.bytebuddy.description.type.TypeDescription type = typePool.describe(name).resolve();
                DynamicType.Builder<?> builder = new ByteBuddy().with(TypeValidation.DISABLED).redefine(type, locator);
                for (int i = 1; i < hook.length; i += 3) {
                    ElementMatcher.Junction<net.bytebuddy.description.method.MethodDescription> method = named((String) hook[i + 1]);
                    String[] args = ((String) hook[i + 2]).isEmpty() ? new String[0] : ((String) hook[i + 2]).split(" ");
                    method = method.and(takesArguments(args.length));
                    for (int k = 0; k < args.length; k++) method = method.and(takesArgument(k, named(args[k])));
                    if (type.getDeclaredMethods().filter(method).size() != 1)
                        throw new NoSuchMethodException(name + "." + hook[i + 1]);
                    builder = builder.visit(Advice.to((Class<?>) hook[i]).on(method));
                }
                ready.add(builder.make());
            }
            // Loaded the ordinary way first, for the same reason as SpriteRenderer below.
            for (Object[] hook : hooks) Class.forName((String) hook[0], false, classLoader);
            for (DynamicType.Unloaded<?> type : ready) type.load(classLoader, reloading(inst));
            System.out.println("[steam-join] armed");
            return true;
        } catch (Throwable t) {
            System.out.println("[steam-join] not for this game build: " + t);
            return false;
        }
    }
}
