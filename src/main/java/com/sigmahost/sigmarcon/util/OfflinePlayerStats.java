package com.sigmahost.sigmarcon.util;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Reads a player's health / hunger / gamemode straight from their Mojang
 * NBT player file (world/playerdata/&lt;uuid&gt;.dat), the same way
 * {@link OfflinePlayerInventory} reads the inventory. This powers the
 * dashboard's player info for people who are currently offline.
 *
 * <p>Only the NBT subset this plugin needs is parsed. The root compound of
 * a player .dat holds: "Health" (float, hit points 0-20), "foodLevel" (int,
 * full hunger bar is 20), "foodSaturationLevel" (float), "playerGameType"
 * (int: 0 survival, 1 creative, 2 adventure, 3 spectator), "Pos" (list of
 * 3 doubles), "Rotation" (list of 2 floats, yaw/pitch), "Dimension"
 * (string since 1.16.2, int in older saves) and "Attributes" (list of
 * compounds that carries a player's modified max health).</p>
 */
public final class OfflinePlayerStats {

    private OfflinePlayerStats() {}

    /**
     * @param filePath path to the player's .dat file (usually gzipped)
     * @return map ready for /api/player-stats, missing keys are omitted, or
     *         {@code null} when the file is unreadable
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> read(File filePath) {
        if (filePath == null || !filePath.isFile()) return null;
        Map<String, Object> root;
        try (DataInputStream in = gzippedOrRaw(filePath)) {
            if (in.readByte() != 10) return null;               // root must be TAG_Compound
            readString(in);                                     // root compound has no name
            root = readCompoundPayload(in);
        } catch (IOException | IllegalStateException e) {
            return null;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        Number health = numVal(root.get("Health"));
        if (health != null) out.put("health", health.doubleValue());
        Number food = numVal(root.get("foodLevel"));
        if (food != null) out.put("foodLevel", food.intValue());
        Number sat = numVal(root.get("foodSaturationLevel"));
        if (sat != null) out.put("saturation", sat.doubleValue());
        out.put("maxHealth", maxHealth(root));
        Integer type = intVal(root.get("playerGameType"));
        if (type != null) out.put("gameType", type);

        Object pos = root.get("Pos");
        if (pos instanceof List<?> l && l.size() >= 3) {
            Number x = numVal(l.get(0)), y = numVal(l.get(1)), z = numVal(l.get(2));
            if (x != null && y != null && z != null) {
                out.put("x", x.doubleValue());
                out.put("y", y.doubleValue());
                out.put("z", z.doubleValue());
            }
        }
        String dim = dimensionOf(root.get("Dimension"));
        if (dim != null) out.put("dimension", dim);
        Object rot = root.get("Rotation");
        if (rot instanceof List<?> r && r.size() >= 2) {
            Number yaw = numVal(r.get(0)), pitch = numVal(r.get(1));
            if (yaw != null) out.put("yaw", yaw.floatValue());
            if (pitch != null) out.put("pitch", pitch.floatValue());
        }
        return out;
    }

    private static double maxHealth(Map<String, Object> root) {
        Object attrs = root.get("Attributes");
        if (attrs instanceof List<?> list) {
            for (Object raw : list) {
                if (!(raw instanceof Map<?, ?> m)) continue;
                if (!"minecraft:generic.max_health".equals(strVal(m.get("Name"), null))) continue;
                Number base = numVal(m.get("Base"));
                if (base != null) return base.doubleValue();
            }
        }
        return 20.0;
    }

    /** Dimension is a string in 1.16.2+ saves and an int in older ones. */
    private static String dimensionOf(Object v) {
        if (v instanceof String s) {
            switch (s) {
                case "minecraft:overworld":   return "world";
                case "minecraft:the_nether":  return "world_nether";
                case "minecraft:the_end":     return "world_the_end";
                default:
                    return s.indexOf(':') >= 0 ? s.substring(s.indexOf(':') + 1) : s;
            }
        }
        Integer n = intVal(v);
        if (n == null) return null;
        switch (n) {
            case 0:  return "world";
            case -1: return "world_nether";
            case 1:  return "world_the_end";
            default: return "world";
        }
    }

    /* ----------- minimal NBT reader (mirrors OfflinePlayerInventory) ---------- */

    private static DataInputStream gzippedOrRaw(File file) throws IOException {
        DataInputStream out;
        try {
            out = new DataInputStream(new GZIPInputStream(new FileInputStream(file)));
        } catch (IOException e) {
            // some hosts re-save player files plain gzip-less; fall back to raw
            out = new DataInputStream(new FileInputStream(file));
        }
        return out;
    }

    private static Map<String, Object> readCompoundPayload(DataInputStream in) throws IOException {
        Map<String, Object> map = new LinkedHashMap<>();
        while (true) {
            int type = in.readByte();
            if (type == TAG_END) break;
            String name = readString(in);
            map.put(name, readTag(in, type));
        }
        return map;
    }

    private static Object readTag(DataInputStream in, int type) throws IOException {
        switch (type) {
            case 1:  return (int) in.readByte();
            case 2:  return (int) in.readShort();
            case 3:  return in.readInt();
            case 4:  return in.readLong();
            case 5:  return in.readFloat();
            case 6:  return in.readDouble();
            case 7: {
                int len = in.readInt();
                byte[] arr = new byte[len];
                in.readFully(arr);
                return arr;
            }
            case TAG_STRING:
                return readString(in);
            case TAG_LIST: {
                int elemType = in.readByte();
                int len = in.readInt();
                List<Object> list = new java.util.ArrayList<>(len);
                for (int i = 0; i < len; i++) list.add(readTag(in, elemType));
                return list;
            }
            case TAG_COMPOUND:
                return readCompoundPayload(in);
            case TAG_INT_ARRAY: {
                int len = in.readInt();
                int[] arr = new int[len];
                for (int i = 0; i < len; i++) arr[i] = in.readInt();
                return arr;
            }
            case TAG_LONG_ARRAY: {
                int len = in.readInt();
                long[] arr = new long[len];
                for (int i = 0; i < len; i++) arr[i] = in.readLong();
                return arr;
            }
            default:
                throw new IllegalStateException("unsupported NBT tag " + type);
        }
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static Number numVal(Object o) {
        if (o instanceof Number n) return n;
        return null;
    }

    private static Integer intVal(Object o) {
        if (o instanceof Number n) return n.intValue();
        return null;
    }

    private static String strVal(Object o, String def) {
        if (o instanceof String s) return s;
        return def;
    }

    private static final int TAG_END = 0;
    private static final int TAG_STRING = 8;
    private static final int TAG_LIST = 9;
    private static final int TAG_COMPOUND = 10;
    private static final int TAG_INT_ARRAY = 11;
    private static final int TAG_LONG_ARRAY = 12;
}