package com.zomdroid.agent.decorators;

import net.bytebuddy.asm.Advice;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HexFormat;

/**
 * Lets the no-Steam game join Steam servers. The game keeps its own no-Steam network library; the
 * launcher holds the Steam session and does Steam's part (its SteamJoin class), and these hooks change
 * the few places where a Steam client speaks a different protocol:
 *
 * <ol>
 * <li>UdpEngine.Connect: the server first hears from us through Steam and names its UDP port;</li>
 * <li>UdpEngine.connected: the auth ticket goes out before the login;</li>
 * <li>UdpEngine.decode: the server's verdict on the ticket;</li>
 * <li>ConnectToServerState: a Workshop list comes before the mod list;</li>
 * <li>ConnectedPacket and ScoreboardUpdatePacket: a SteamID per player.</li>
 * </ol>
 *
 * SteamUtils.isSteamModeEnabled answers true only inside the methods of the last two points: anywhere
 * else it would send the game to Steam functions its no-Steam library does not have.
 *
 * <p>Armed by {@code -Dzomdroid.steam.join=<port>:<token file>}. A server that is not a Steam one is
 * joined as always.</p>
 */
public final class SteamServerJoin {
    private static final String LINK = System.getProperty("zomdroid.steam.join", "");
    private static final int TAG = 0xFEE1DEAD, BEGIN_AUTH = 0xC9, AUTH_FAILED = 0x66, AUTH_PASSED = 0x67;
    private static final int WRONG_PASSWORD = 2, BANNED = 3;
    private static final long VERDICT_MS = 20_000;

    /** One join, from the player's "connect" to leaving the server. */
    private static final class Join {
        final Object engine;
        final String host, password;
        final int port;
        final boolean relay;
        volatile String[] answer;      // the launcher's, once it is there
        volatile String refusedText = "";
        volatile Socket socket;
        volatile boolean over;
        volatile long ticketSentAt;
        volatile boolean steam, passed;   // the server is a Steam one; it took the ticket
        long steamId;
        byte[] ticket;

        Join(Object engine, String host, int port, String password, boolean relay) {
            this.engine = engine; this.host = host; this.port = port; this.password = password; this.relay = relay;
        }

        void end() {
            over = true;
            Socket s = socket;
            if (s != null) try { s.close(); } catch (IOException ignored) {}
        }
    }

    private static volatile Join join;
    private static volatile Thread steamPacket;
    private static boolean passThrough;   // game thread only: our own call to Connect

    private SteamServerJoin() {}

    public static boolean enabled() { return !LINK.isEmpty(); }

    private static void log(String s) { System.out.println("[steam-join] " + s); }

    /** Game thread. True: the real Connect waits until the launcher has answered. */
    public static boolean beforeConnect(Object engine, String host, int port, String password, boolean relay) {
        if (passThrough) return false;
        Join old = join;
        if (old != null) old.end();
        Join j = new Join(engine, host, port, password, relay);
        join = j;
        Thread t = new Thread(() -> ask(j), "zomdroid-steam-join");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private static void ask(Join j) {
        try {
            int colon = LINK.indexOf(':');
            String token = Files.readString(new File(LINK.substring(colon + 1)).toPath()).trim();
            Socket s = new Socket(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), Integer.parseInt(LINK.substring(0, colon)));
            j.socket = s;
            if (j.over) { s.close(); return; }
            s.setSoTimeout(90_000);
            s.getOutputStream().write((token + "\t" + j.host + "\t" + j.port + "\t" + version() + "\n").getBytes(StandardCharsets.UTF_8));
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String line = in.readLine();
            if (line == null) throw new IOException("no answer");
            if (line.startsWith("OK ")) {
                String[] a = line.split(" ");
                j.steamId = Long.parseUnsignedLong(a[2]);
                j.ticket = HexFormat.of().parseHex(a[3]);
                j.refusedText = in.readLine();
                j.steam = true;
                j.answer = a;
            } else j.answer = line.split(" ", 2);
        } catch (Exception e) {
            if (j.over) return;
            log("launcher: " + e);
            j.answer = new String[]{"PLAIN"};   // no Steam then: join the way the game always did
        }
    }

    private static String version() throws Exception {
        Class<?> core = Class.forName("zombie.core.Core");
        return (String) core.getMethod("getVersionNumber").invoke(core.getMethod("getInstance").invoke(null));
    }

    /** Game thread, every frame. */
    public static void frame() {
        Join j = join;
        if (j == null) return;
        try {
            if (!client()) {   // the player gave up, or left the server
                j.end();
                join = null;
                return;
            }
            String[] a = j.answer;
            if (a != null) {
                j.answer = null;
                if (a[0].equals("ERR")) {
                    fail(j, a.length > 1 ? a[1] : "");
                    return;
                }
                int port = a[0].equals("OK") ? Integer.parseInt(a[1]) : j.port;
                log(a[0].equals("OK") ? "the server expects us, udp port " + port : "plain join");
                passThrough = true;
                try {
                    j.engine.getClass().getMethod("Connect", String.class, int.class, String.class, boolean.class)
                            .invoke(j.engine, j.host, port, j.password, j.relay);
                } finally { passThrough = false; }
            }
            long sent = j.ticketSentAt;
            if (sent != 0 && !j.passed && System.currentTimeMillis() - sent > VERDICT_MS) {
                log("no verdict on the ticket");
                fail(j, j.refusedText);
            }
        } catch (Exception e) {
            log("frame: " + e);
            j.end();
            join = null;
        }
    }

    /** The game's own translation, or the launcher's text if it cannot be had. */
    private static String text(String key, String otherwise) {
        try {
            return (String) Class.forName("zombie.core.Translator").getMethod("getText", String.class, Object[].class)
                    .invoke(null, key, new Object[0]);
        } catch (Exception e) {
            log("text " + key + ": " + e);
            return otherwise;
        }
    }

    private static boolean client() throws Exception {
        return Class.forName("zombie.network.GameClient").getField("client").getBoolean(null);
    }

    private static Object connection() throws Exception {
        return Class.forName("zombie.network.GameClient").getField("connection").get(null);
    }

    /** Shows the text on the game's own "connecting" screen and drops the connection, if there is one. */
    private static void fail(Join j, String text) throws Exception {
        boolean connected = j.ticketSentAt != 0;
        j.end();
        join = null;
        Class.forName("zombie.Lua.LuaEventManager").getMethod("triggerEvent", String.class, Object.class)
                .invoke(null, "OnConnectFailed", text);
        Object c = connected ? connection() : null;
        if (c != null) c.getClass().getMethod("forceDisconnect", String.class).invoke(c, "steam-auth");
    }

    /** Network thread. True: the login waits, the ticket went out instead. */
    public static boolean beforeConnected(Object engine) {
        Join j = join;
        if (j == null || !j.steam || j.passed) return false;
        try {
            Object c = connection();
            long guid = (Long) c.getClass().getMethod("getConnectedGUID").invoke(c);
            Field f = engine.getClass().getDeclaredField("peer");
            f.setAccessible(true);
            Object peer = f.get(engine);
            String hash = (String) engine.getClass().getMethod("hashServerPassword", String.class).invoke(engine, j.password);
            // u32 tag, u32 type, u64 SteamID, char[256] password hash, u32 ticket size, byte[1024] ticket.
            ByteBuffer b = ByteBuffer.allocateDirect(0x514).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(TAG).putInt(BEGIN_AUTH).putLong(j.steamId);
            if (hash != null) {
                byte[] h = hash.getBytes(StandardCharsets.UTF_8);
                b.put(h, 0, Math.min(h.length, 255));
            }
            b.putInt(0x110, j.ticket.length);
            b.position(0x114);
            b.put(j.ticket);
            b.clear();
            Method send = peer.getClass().getDeclaredMethod("sendNative", ByteBuffer.class, int.class, int.class,
                    int.class, byte.class, long.class, boolean.class);
            send.setAccessible(true);
            send.invoke(peer, b, 0x514, 1, 2, (byte) 0, guid, false);   // high priority, reliable
            j.ticketSentAt = System.currentTimeMillis();
            log("ticket sent");
        } catch (Exception e) {
            log("cannot send the ticket: " + e);
            j.answer = new String[]{"ERR", j.refusedText};
        }
        return true;
    }

    /** Network thread. True: it was the verdict, nothing for the game to decode. */
    public static boolean beforeDecode(Object engine, Object reader) {
        Join j = join;
        if (j == null || !j.steam || j.passed || j.ticketSentAt == 0) return false;
        try {
            ByteBuffer b = ((ByteBuffer) reader.getClass().getField("bb").get(reader)).duplicate().order(ByteOrder.LITTLE_ENDIAN);
            if (b.remaining() < 8 || b.getInt(b.position()) != TAG) return false;
            int type = b.getInt(b.position() + 4);
            if (type == AUTH_PASSED) {
                j.passed = true;
                log("the server accepted the ticket");
                engine.getClass().getMethod("connected").invoke(engine);
            } else if (type == AUTH_FAILED) {
                // Two bytes: the kind of refusal and its code.
                int kind = b.remaining() > 8 ? b.get(b.position() + 8) & 0xFF : 0;
                int code = b.remaining() > 9 ? b.get(b.position() + 9) & 0xFF : 0;
                log("the server refused us: " + kind + "/" + code);
                String text = kind == WRONG_PASSWORD ? text("UI_OnConnectFailed_InvalidServerPassword", j.refusedText)
                        : kind == BANNED ? text("UI_OnConnectFailed_Banned", j.refusedText) : j.refusedText;
                j.answer = new String[]{"ERR", text};   // shown from the game thread
            }
            return true;
        } catch (Exception e) {
            log("decode: " + e);
            return false;
        }
    }

    /**
     * Reads past the Workshop list (count, then id and time stamp for each item) and goes on to the mod
     * check, which names whatever mod is missing. Its own version would ask Steam to download them.
     */
    public static boolean beforeWorkshop(Object state) {
        Join j = join;
        if (j == null || !j.steam) return false;
        try {
            Field f = state.getClass().getDeclaredField("connectionDetails");
            f.setAccessible(true);
            Object reader = f.get(state);
            ByteBuffer b = (ByteBuffer) reader.getClass().getField("bb").get(reader);
            Field st = state.getClass().getDeclaredField("state");
            st.setAccessible(true);
            Object checkMods = null;
            for (Object o : st.getType().getEnumConstants()) if (((Enum<?>) o).name().equals("CheckMods")) checkMods = o;
            if (checkMods == null) throw new NoSuchFieldException("CheckMods");
            int n = b.getShort();
            StringBuilder ids = new StringBuilder();
            for (int i = 0; i < n; i++) {
                ids.append(' ').append(Long.toUnsignedString(b.getLong()));
                b.getLong();
            }
            log("Workshop items on the server: " + n + ids);
            st.set(state, checkMods);
            return true;
        } catch (Exception e) {
            log("workshop list: " + e);
            return false;
        }
    }

    public static void steamPacket(boolean on) {
        Join j = join;
        steamPacket = on && j != null && j.steam ? Thread.currentThread() : null;
    }

    public static boolean inSteamPacket() {
        Thread t = steamPacket;
        return t != null && t == Thread.currentThread();
    }

    public static class Connect {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object self, @Advice.Argument(0) String host, @Advice.Argument(1) int port,
                                    @Advice.Argument(2) String password, @Advice.Argument(3) boolean relay) {
            return SteamServerJoin.beforeConnect(self, host, port, password, relay);
        }
    }

    public static class Connected {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object self) { return SteamServerJoin.beforeConnected(self); }
    }

    public static class Decode {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object self, @Advice.Argument(0) Object reader) {
            return SteamServerJoin.beforeDecode(self, reader);
        }
    }

    public static class Workshop {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object self) { return SteamServerJoin.beforeWorkshop(self); }
    }

    public static class SteamPacket {
        @Advice.OnMethodEnter
        public static void enter() { SteamServerJoin.steamPacket(true); }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit() { SteamServerJoin.steamPacket(false); }
    }

    public static class SteamMode {
        @Advice.OnMethodExit
        public static void exit(@Advice.Return(readOnly = false) boolean on) {
            if (SteamServerJoin.inSteamPacket()) on = true;
        }
    }

    public static class Frame {
        @Advice.OnMethodEnter
        public static void enter() { SteamServerJoin.frame(); }
    }
}
