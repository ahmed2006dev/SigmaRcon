package com.sigmahost.sigmarcon.automation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.UUID;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * A tiny real Minecraft: Java Edition client. It opens a genuine connection to a server
 * (handshake -> login -> configuration -> play), stays for a few seconds and leaves.
 * Hosts that put servers to sleep see an ordinary player connecting, so this both
 * wakes a sleeping server and keeps an awake one from falling asleep.
 *
 * No Bukkit / Paper API in here on purpose: it is plain java.net so it can be tested alone
 * and reused by the Fabric / Forge / NeoForge / Quilt builds unchanged.
 */
public final class MinecraftBot {

    /** Outcome of one visit. */
    public static final class Result {
        public boolean connected;
        public String stage = "none";   // none | status | login | encryption | configuration | play | kicked
        public String reply = "";       // the kick / disconnect text, when the server sent one
        public String botName = "";
        public int protocol;
        public long millis;
        public String error = "";
        public boolean stopped;         // the caller asked the bot to leave (Handle.stop()) and it did
        public String trail = "";       // what we saw, e.g. "L02 C0e C03 P2b ... end:closed" (L login, C configuration, P play, hex packet ids)

        public boolean ok() { return connected && error.isEmpty(); }
    }

    /** Lets another thread make a long stay end right now: the socket is closed, so the bot leaves the game at once. */
    public static final class Handle {
        private volatile boolean stopped;
        private volatile Socket socket;
        public void stop() {
            stopped = true;
            Socket s = socket;
            if (s != null) { try { s.close(); } catch (IOException ignored) { } }
        }
        public boolean isStopped() { return stopped; }
    }

    /**
     * Keep Alive packet ids per protocol number: {clientbound, serverbound}. The server sends one about every
     * 15 s and kicks a client that does not answer within 30 s, so a stay longer than ~20 s needs the answer.
     * Ids change with almost every release; this table comes from the minecraft-data project (1.20.2 to 26.1).
     * Returns null for a protocol we have no ids for: the caller must not attempt a long stay then.
     */
    public static int[] keepAliveIds(int protocol) {
        return switch (protocol) {
            case 764 -> new int[]{0x24, 0x14};                 // 1.20.2
            case 765 -> new int[]{0x24, 0x15};                 // 1.20.3 - 1.20.4
            case 766, 767 -> new int[]{0x26, 0x18};            // 1.20.5 - 1.21.1
            case 768, 769 -> new int[]{0x27, 0x1a};            // 1.21.2 - 1.21.4
            case 770 -> new int[]{0x26, 0x1a};                 // 1.21.5
            case 771, 772 -> new int[]{0x26, 0x1b};            // 1.21.6 - 1.21.8
            case 773, 774 -> new int[]{0x2b, 0x1b};            // 1.21.9 - 1.21.11
            case 775 -> new int[]{0x2c, 0x1c};                 // 26.1
            default -> null;
        };
    }

    private static final SecureRandom RNG = new SecureRandom();
    private static final String NAME_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    private final String host;
    private final int port;
    private final String botName;
    private final int stayMillis;
    private final int fallbackProtocol;
    private final boolean hold;          // a long stay: answers Keep Alive and stays until Handle.stop() or maxHoldMillis
    private final long holdMillis;
    private Handle handle;

    private MinecraftBot(String host, int port, String botName, int stayMillis, int fallbackProtocol, boolean hold, long holdMillis) {
        this.host = host;
        this.port = port;
        this.botName = botName;
        this.hold = hold;
        this.holdMillis = Math.max(1000, holdMillis);
        // a visit never outlasts the first Keep Alive window; a hold is bounded by holdMillis instead
        this.stayMillis = hold ? (int) Math.min(Integer.MAX_VALUE, this.holdMillis) : Math.max(1000, Math.min(stayMillis, 20_000));
        this.fallbackProtocol = fallbackProtocol;
    }

    /** A fresh random player name (max 16 chars) such as {@code Sg4kF9aQx2}. */
    public static String newName(String prefix) {
        String p = prefix == null || prefix.isBlank() ? "Sg" : prefix.replaceAll("[^A-Za-z0-9_]", "");
        if (p.length() > 8) p = p.substring(0, 8);
        return p + randomChars(Math.max(3, 14 - p.length()));
    }

    /** Visits {@code host:port} as {@code botName}. Never throws: everything ends up in the Result. */
    public static Result visit(String host, int port, String botName, int stayMillis, int fallbackProtocol) {
        return visit(host, port, botName, stayMillis, fallbackProtocol, null);
    }

    /** Same, and {@code onJoined} is called the moment the bot is in the game (before the stay is over). */
    public static Result visit(String host, int port, String botName, int stayMillis, int fallbackProtocol, java.util.function.Consumer<Result> onJoined) {
        // like the real game: a domain with a _minecraft._tcp SRV record is a redirect to another host and port
        if ((port <= 0 || port == 25565) && host != null && !host.matches("[0-9.:]+") && !host.equalsIgnoreCase("localhost")) {
            String[] t = srv(host);
            if (t != null) { host = t[0]; port = Integer.parseInt(t[1]); }
        }
        if (port <= 0) port = 25565;
        MinecraftBot b = new MinecraftBot(host, port, botName, stayMillis, fallbackProtocol, false, 0);
        b.onJoined = onJoined;
        return b.run();
    }

    /**
     * Joins and STAYS: answers Keep Alive, and leaves only when {@code handle.stop()} is called, the server drops
     * the bot, or {@code maxMillis} has passed. {@code onJoined} fires as soon as the bot is in the game.
     * Never throws. For a protocol without known Keep Alive ids it does not even connect (Result.error says why).
     */
    public static Result hold(String host, int port, String botName, long maxMillis, int fallbackProtocol,
                              java.util.function.Consumer<Result> onJoined, Handle handle) {
        if ((port <= 0 || port == 25565) && host != null && !host.matches("[0-9.:]+") && !host.equalsIgnoreCase("localhost")) {
            String[] t = srv(host);
            if (t != null) { host = t[0]; port = Integer.parseInt(t[1]); }
        }
        if (port <= 0) port = 25565;
        MinecraftBot b = new MinecraftBot(host, port, botName, 0, fallbackProtocol, true, maxMillis);
        b.onJoined = onJoined;
        b.handle = handle;
        return b.run();
    }

    /** SRV lookup for "_minecraft._tcp.<host>" with the JDK's own DNS client. Returns {target, port} or null. */
    static String[] srv(String host) {
        try {
            java.util.Hashtable<String, String> env = new java.util.Hashtable<>();
            env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
            env.put("com.sun.jndi.dns.timeout.initial", "2000");
            env.put("com.sun.jndi.dns.timeout.retries", "1");
            javax.naming.directory.DirContext ctx = new javax.naming.directory.InitialDirContext(env);
            javax.naming.directory.Attributes a = ctx.getAttributes("_minecraft._tcp." + host, new String[]{"SRV"});
            javax.naming.directory.Attribute at = a.get("SRV");
            if (at == null || at.size() == 0) return null;
            // "priority weight port target."
            String[] f = String.valueOf(at.get(0)).trim().split("\\s+");
            if (f.length < 4) return null;
            String target = f[3].endsWith(".") ? f[3].substring(0, f[3].length() - 1) : f[3];
            return new String[]{target, f[2]};
        } catch (Throwable e) {
            return null;                                  // no SRV record (or no DNS access): use the host as typed
        }
    }

    // ------------------------------------------------------------------ session

    private boolean compression;
    private java.util.function.Consumer<Result> onJoined;
    private boolean joinedFired;
    private boolean inPlain;      // the last frame the server sent was plain although it announced compression (seen on some hosts); we answer in the same framing
    private int threshold = -1;

    private Result run() {
        Result r = new Result();
        long t0 = System.currentTimeMillis();
        int protocol = fallbackProtocol > 0 ? fallbackProtocol : 767;
        try {
            int p = askProtocol();                       // use the server's own protocol number so the login format matches
            if (p > 0) { protocol = p; r.stage = "status"; }
        } catch (IOException ignored) {
            // the status ping is optional: carry on with the fallback
        }
        r.protocol = protocol;
        r.botName = botName;
        final int[] ka = keepAliveIds(protocol);
        if (hold && ka == null) {
            r.error = "stay mode does not know this Minecraft version yet (protocol " + protocol + ") - use visit mode";
            return finish(r, t0);
        }
        if (handle != null && handle.stopped) { r.stopped = true; return finish(r, t0); }
        try (Socket s = open()) {
            if (handle != null) {
                handle.socket = s;
                if (handle.stopped) { r.stopped = true; return finish(r, t0); }   // stop() raced with connecting
            }
            r.connected = true;
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            compression = false;
            inPlain = false;
            threshold = -1;
            send(out, packet(0x00, handshake(protocol, 2)));
            send(out, packet(0x00, loginStart(protocol, r.botName)));
            r.stage = "login";
            s.setSoTimeout(3000);
            long deadline = System.currentTimeMillis() + stayMillis;
            boolean configuration = false;
            while (System.currentTimeMillis() < deadline && !(handle != null && handle.stopped)) {
                s.setSoTimeout((int) Math.max(300, Math.min(3000, deadline - System.currentTimeMillis())));
                Frame f;
                try {
                    f = readFrame(in);
                } catch (java.net.SocketTimeoutException quiet) {
                    continue;                           // nothing to read right now: just keep the connection open
                }
                if (f == null) { trail(r, "end:closed"); break; }   // the server closed the connection
                trail(r, (configuration ? "C" : r.stage.equals("play") ? "P" : "L") + Integer.toHexString(f.id));
                if (f.data == null) continue;           // a big play packet we do not need to look into
                DataInputStream d = new DataInputStream(new ByteArrayInputStream(f.data));
                if (!configuration && !r.stage.equals("play")) {
                    switch (f.id) {
                        case 0x00 -> {                  // Disconnect (login)
                            r.stage = "kicked";
                            r.reply = chatText(readString(d));
                            return finish(r, t0);
                        }
                        case 0x01 -> r.stage = "encryption";     // online-mode server: the connection counts, we cannot go further
                        case 0x03 -> { threshold = readVarInt(d); compression = threshold >= 0; }   // a negative threshold means "no compression"
                        case 0x02 -> {                  // Login Success
                            if (protocol >= 764) {
                                send(out, packet(0x03, new byte[0]));   // Login Acknowledged
                                configuration = true;
                                r.stage = "configuration";
                            } else {
                                r.stage = "play"; fireJoined(r);
                            }
                        }
                        default -> { }
                    }
                } else if (!configuration) {
                    // in the game: the only thing we must answer is Keep Alive (8 bytes: one long), else the server kicks us after 30 s
                    if (ka != null && f.id == ka[0] && f.data.length == 8) send(out, packet(ka[1], f.data));
                } else {
                    switch (f.id) {
                        case 0x02 -> {                  // Disconnect (configuration)
                            r.stage = "kicked";
                            r.reply = "";
                            return finish(r, t0);
                        }
                        case 0x03 -> {                  // Finish Configuration
                            send(out, packet(0x03, new byte[0]));
                            configuration = false;
                            r.stage = "play"; fireJoined(r);
                        }
                        case 0x04 -> {                  // Keep Alive (configuration): echo the id back
                            long id = d.readLong();
                            ByteArrayOutputStream b = new ByteArrayOutputStream();
                            new DataOutputStream(b).writeLong(id);
                            send(out, packet(0x04, b.toByteArray()));
                        }
                        default -> {
                            // 1.20.5+: the server asks which data packs we already know and will not go on until we answer.
                            // The packet id moves between versions, so recognise it by its content: ("minecraft","core",version)
                            if (isKnownPacksRequest(f.data)) send(out, packet(0x07, new byte[]{0}));   // "I know none": it then sends everything
                        }
                    }
                }
            }
        } catch (IOException e) {
            if (handle != null && handle.stopped) {
                trail(r, "end:stopped");                  // we closed the socket ourselves
            } else {
                if (!r.connected) r.error = "could not connect to " + host + ":" + port + " \u2014 " + e.getMessage();
                if (r.connected) trail(r, "end:" + (e.getMessage() == null ? "io" : e.getMessage().replace(' ', '_')));
                // a reset after we were connected is just the server dropping the bot
            }
        }
        if (handle != null && handle.stopped) r.stopped = true;
        return finish(r, t0);
    }

    private static boolean isKnownPacksRequest(byte[] data) {
        try {
            DataInputStream d = new DataInputStream(new ByteArrayInputStream(data));
            int n = readVarInt(d);
            if (n < 1 || n > 8) return false;
            String ns = readString(d), id = readString(d), ver = readString(d);
            return ns.equals("minecraft") && id.equals("core") && !ver.isEmpty() && ver.length() < 32 && d.available() >= 0
                    && data.length < 400;
        } catch (Exception e) {
            return false;
        }
    }

    private void fireJoined(Result r) {
        if (onJoined != null && !joinedFired) { joinedFired = true; try { onJoined.accept(r); } catch (Throwable ignored) { } }
    }

    private static void trail(Result r, String what) {
        if (r.trail.length() < 300) r.trail += (r.trail.isEmpty() ? "" : " ") + what;
    }

    private static Result finish(Result r, long t0) {
        r.millis = System.currentTimeMillis() - t0;
        return r;
    }

    private Socket open() throws IOException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.connect(new InetSocketAddress(host, port), 7000);
        return s;
    }

    /** Status ping: returns the server's protocol number, or 0 when unknown. */
    private int askProtocol() throws IOException {
        try (Socket s = open()) {
            s.setSoTimeout(4000);
            OutputStream out = s.getOutputStream();
            send(out, packet(0x00, handshake(767, 1)));
            send(out, packet(0x00, new byte[0]));
            compression = false;
            Frame f = readFrame(s.getInputStream());
            if (f == null || f.data == null || f.id != 0x00) return 0;
            String json = readString(new DataInputStream(new ByteArrayInputStream(f.data)));
            int i = json.indexOf("\"protocol\"");
            if (i < 0) return 0;
            int c = json.indexOf(':', i), e = c + 1;
            while (e < json.length() && (Character.isWhitespace(json.charAt(e)))) e++;
            int st = e;
            while (e < json.length() && Character.isDigit(json.charAt(e))) e++;
            return st == e ? 0 : Integer.parseInt(json.substring(st, e));
        }
    }

    // ------------------------------------------------------------------ packets

    private byte[] handshake(int protocol, int next) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        writeVarInt(d, protocol);
        writeString(d, host);
        d.writeShort(port);
        writeVarInt(d, next);
        return b.toByteArray();
    }

    /** The Login Start layout changed several times between 1.8 and 1.20.2. */
    private static byte[] loginStart(int protocol, String name) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        writeString(d, name);
        UUID id = new UUID(RNG.nextLong(), RNG.nextLong());
        if (protocol >= 764) {                 // 1.20.2+: name + uuid
            d.writeLong(id.getMostSignificantBits());
            d.writeLong(id.getLeastSignificantBits());
        } else if (protocol >= 761) {          // 1.19.3 - 1.20.1: name + optional uuid
            d.writeBoolean(true);
            d.writeLong(id.getMostSignificantBits());
            d.writeLong(id.getLeastSignificantBits());
        } else if (protocol >= 759) {          // 1.19 - 1.19.2: name + (no signature) + optional uuid
            d.writeBoolean(false);
            d.writeBoolean(true);
            d.writeLong(id.getMostSignificantBits());
            d.writeLong(id.getLeastSignificantBits());
        }                                      // older: just the name
        return b.toByteArray();
    }

    /** Wraps a payload as [length][id][payload], with the compression framing once the server asked for it. */
    private byte[] packet(int id, byte[] payload) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream bd = new DataOutputStream(body);
        writeVarInt(bd, id);
        bd.write(payload);
        byte[] inner = body.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream od = new DataOutputStream(out);
        if (compression && !inPlain && threshold >= 0) {   // inPlain: the server announced compression but talks plain frames both ways
            // we only ever send tiny packets: below the threshold they go uncompressed with a 0 length marker
            ByteArrayOutputStream withMarker = new ByteArrayOutputStream();
            DataOutputStream wd = new DataOutputStream(withMarker);
            writeVarInt(wd, 0);
            wd.write(inner);
            byte[] m = withMarker.toByteArray();
            writeVarInt(od, m.length);
            od.write(m);
        } else {
            writeVarInt(od, inner.length);
            od.write(inner);
        }
        return out.toByteArray();
    }

    private static void send(OutputStream out, byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }

    private static final class Frame {
        int id;
        byte[] data;      // payload after the id; null when the packet was skipped (too large to be interesting)
    }

    private Frame readFrame(InputStream in) throws IOException {
        int length = readVarIntOrEof(in);
        if (length < 0) return null;
        if (length > 2_097_152) throw new IOException("packet too large");
        byte[] raw = in.readNBytes(length);
        if (raw.length < length) return null;
        DataInputStream d = new DataInputStream(new ByteArrayInputStream(raw));
        byte[] body = raw;
        if (compression) {
            int uncompressed = readVarInt(d);
            int used = raw.length - d.available();
            if (uncompressed > 0) {
                if (uncompressed > 4_194_304) { Frame skip = new Frame(); skip.id = -1; return skip; }
                try {
                    body = inflate(raw, used, uncompressed);
                    inPlain = false;
                } catch (IOException bad) {
                    // not a compressed frame after all: this one is plain (and what we send next should be plain too)
                    inPlain = true;
                    body = raw;
                }
            } else {
                body = java.util.Arrays.copyOfRange(raw, used, raw.length);
                inPlain = false;
            }
        }
        DataInputStream bd = new DataInputStream(new ByteArrayInputStream(body));
        Frame f = new Frame();
        f.id = readVarInt(bd);
        int used = body.length - bd.available();
        f.data = java.util.Arrays.copyOfRange(body, used, body.length);
        return f;
    }

    private static byte[] inflate(byte[] src, int off, int expected) throws IOException {
        try {
            return inflateWith(new Inflater(false), src, off, expected);
        } catch (DataFormatException first) {
            try {
                return inflateWith(new Inflater(true), src, off, expected);     // some proxies send a bare deflate stream
            } catch (DataFormatException second) {
                StringBuilder h = new StringBuilder();
                for (int i = off; i < Math.min(src.length, off + 12); i++) h.append(String.format("%02x", src[i] & 0xff));
                throw new IOException("bad compressed packet (len=" + src.length + " ulen=" + expected + " head=" + h + ")");
            }
        }
    }

    private static byte[] inflateWith(Inflater inf, byte[] src, int off, int expected) throws DataFormatException {
        try {
            inf.setInput(src, off, src.length - off);
            byte[] out = new byte[expected];
            int n = 0;
            while (n < expected && !inf.finished()) {
                int got = inf.inflate(out, n, expected - n);
                if (got == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                n += got;
            }
            if (n != expected) throw new DataFormatException("short");
            return out;
        } finally {
            inf.end();
        }
    }

    // ------------------------------------------------------------------ primitives

    private static void writeVarInt(DataOutputStream d, int value) throws IOException {
        while ((value & ~0x7F) != 0) {
            d.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        d.writeByte(value);
    }

    private static int readVarInt(DataInputStream d) throws IOException {
        int value = 0, shift = 0;
        while (true) {
            int b = d.readUnsignedByte();
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return value;
            shift += 7;
            if (shift > 35) throw new IOException("VarInt too long");
        }
    }

    /** VarInt straight from the socket; -1 at end of stream. */
    private static int readVarIntOrEof(InputStream in) throws IOException {
        int value = 0, shift = 0;
        while (true) {
            int b = in.read();
            if (b < 0) return -1;
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return value;
            shift += 7;
            if (shift > 35) throw new IOException("VarInt too long");
        }
    }

    private static void writeString(DataOutputStream d, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeVarInt(d, b.length);
        d.write(b);
    }

    private static String readString(DataInputStream d) throws IOException {
        int n = readVarInt(d);
        if (n < 0 || n > 65_536) throw new IOException("bad string");
        byte[] b = new byte[n];
        d.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    /** Flattens a JSON chat component to plain text without a JSON library (text / extra only). */
    static String chatText(String json) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while ((i = json.indexOf("\"text\"", i)) >= 0) {
            int c = json.indexOf(':', i);
            int q1 = json.indexOf('"', c + 1);
            if (c < 0 || q1 < 0) break;
            int q2 = q1 + 1;
            while (q2 < json.length() && !(json.charAt(q2) == '"' && json.charAt(q2 - 1) != '\\')) q2++;
            sb.append(json, q1 + 1, Math.min(q2, json.length()));
            i = q2;
        }
        String t = sb.length() == 0 ? json : sb.toString();
        return t.replaceAll("\u00a7.", "").replace("\\n", " ").replace("\\\"", "\"").trim();
    }

    private static String randomChars(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(NAME_CHARS.charAt(RNG.nextInt(NAME_CHARS.length())));
        return sb.toString();
    }
}
