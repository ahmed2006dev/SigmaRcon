package com.sigmahost.sigmarcon.util;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Reads a player's saved inventory straight from their Mojang NBT player
 * file (world/playerdata/&lt;uuid&gt;.dat), so the dashboard can show the
 * gear of players who are currently offline.
 *
 * <p>Only the subset of NBT this plugin needs is parsed (Compounds, Lists,
 * scalars, strings, byte/int arrays). The root compound of a player .dat
 * holds an "Inventory" tag: a List of item Compounds, each with a "Slot"
 * byte (0-35 hotbar+main, 100-103 armor, 150 offhand), an "id" string
 * ("minecraft:diamond_sword") and a "Count" byte. Modern worlds (1.21.x)
 * instead carry armour/offhand in the root "equipment" compound; that shape
 * is merged in when the legacy slot scheme leaves them empty.</p>
 */
public final class OfflinePlayerInventory {

    private OfflinePlayerInventory() {}

    /** Slots with special meaning in player .dat files. */
    public static final int SLOT_BOOTS = 100;
    public static final int SLOT_OFFHAND = 150;

    /**
     * @param filePath path to the player's .dat file (may be gzipped)
     * @return map ready for /api/inventory: {player, main, armor, offhand, offline}
     *         or {@code null} when the file is unreadable / has no inventory
     */
    public static Map<String, Object> read(File filePath, String fallbackName) {
        if (filePath == null || !filePath.isFile()) return null;
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(new FileInputStream(filePath)))) {
            if (in.readByte() != 10) return null;         // root must be TAG_Compound
            readString(in);                               // root has no (empty) name
            Map<String, Object> root = readCompoundPayload(in);
            return fromRoot(root, fallbackName);
        } catch (IOException | IllegalStateException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fromRoot(Map<String, Object> root, String fallbackName) {
        Object invRaw = root.get("Inventory");
        if (!(invRaw instanceof List<?> items)) return null;

        List<Map<String, Object>> main = new ArrayList<>();
        for (int i = 0; i < 36; i++) main.add(Map.of("slot", i, "empty", true));

        List<Map<String, Object>> armor = new ArrayList<>();
        String[] armorSlots = {"boots", "leggings", "chestplate", "helmet"};
        for (int i = 0; i < 4; i++) {
            Map<String, Object> j = itemJson(36 + i);
            j.put("armorSlot", armorSlots[i]);
            armor.add(j);
        }

        Map<String, Object> offhand = itemJson(-1);

        for (Object raw : items) {
            if (!(raw instanceof Map<?, ?> imap)) continue;
            int slot = intVal(imap.get("Slot"), -999);
            String id = strVal(imap.get("id"), "");
            int count = intVal(imap.get("Count"), 1);
            if (count == 1) count = intVal(imap.get("count"), 1); // 1.20.5+ uses lowercase "count"
            if (id.isEmpty()) continue;

            // NBT bytes are signed; player slots above 127 (e.g. offhand 150)
            // read back as negative. Treat negative slots/counts as unsigned.
            slot &= 0xFF;
            count &= 0xFF;
            if (count == 0) continue;

            Map<String, Object> j = itemJson(slot, id, count, imap);
            if (slot >= 0 && slot < 36) {
                main.set(slot, j);
            } else if (slot >= SLOT_BOOTS && slot <= SLOT_BOOTS + 3) {
                int idx = slot - SLOT_BOOTS;
                Map<String, Object> withSlot = new HashMap<>(j);
                withSlot.put("slot", 36 + idx);
                withSlot.put("armorSlot", armorSlots[idx]);
                armor.set(idx, withSlot);
            } else if (slot == SLOT_OFFHAND) {
                offhand = j;
            }
        }

        // Modern versions (data component era, e.g. 1.21.x / DataVersion 4671)
        // no longer store armour and offhand inside "Inventory"; they live in
        // the root "equipment" compound, keyed by feet/legs/chest/head/offhand.
        // Fill any armour slot the legacy slot scheme did not already populate.
        Object eqRaw = root.get("equipment");
        if (eqRaw instanceof Map<?, ?> eq) {
            String[] eqKeys = {"feet", "legs", "chest", "head"};
            for (int i = 0; i < 4; i++) {
                if (!Boolean.TRUE.equals(armor.get(i).get("empty"))) continue;
                Object itemRaw = eq.get(eqKeys[i]);
                if (!(itemRaw instanceof Map<?, ?> imap)) continue;
                String id = strVal(imap.get("id"), "");
                if (id.isEmpty()) continue;
                Map<String, Object> j = buildItem(imap, 36 + i);
                j.put("armorSlot", armorSlots[i]);
                armor.set(i, j);
            }
            if (Boolean.TRUE.equals(offhand.get("empty"))) {
                Object itemRaw = eq.get("offhand");
                if (itemRaw instanceof Map<?, ?> imap) {
                    String id = strVal(imap.get("id"), "");
                    if (!id.isEmpty()) offhand = buildItem(imap, -1);
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("player", fallbackName);
        out.put("main", main);
        out.put("armor", armor);
        out.put("offhand", offhand);
        out.put("offline", true);
        return out;
    }

    private static Map<String, Object> itemJson(int slot) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("slot", slot);
        m.put("empty", true);
        return m;
    }

    /** Builds the item JSON from a raw item compound (works both for the
     *  "Inventory" list and the modern "equipment" compound). */
    private static Map<String, Object> buildItem(Map<?, ?> imap, int slot) {
        String id = strVal(imap.get("id"), "");
        if (id.isEmpty()) return itemJson(slot);
        int count = intVal(imap.get("Count"), 1);
        if (count == 1) count = intVal(imap.get("count"), 1); // 1.20.5+ lowercase
        count &= 0xFF;
        return itemJson(slot, id, count, imap);
    }

    private static Map<String, Object> itemJson(int slot, String id, int count, Map<?, ?> raw) {
        String material = id.indexOf(':') >= 0 ? id.substring(id.indexOf(':') + 1) : id;
        material = material.toUpperCase();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("slot", slot);
        m.put("empty", false);
        m.put("material", material);
        // keep payload slim: a stack of 1 doesn't need an explicit count field
        if (count != 1) m.put("count", count);
        m.put("displayName", material.replace('_', ' '));
        enrich(raw, m);
        return m;
    }

    /** Pulls out the interesting NBT the dashboard shows: custom name,
     *  enchantments (incl. stored on enchanted books) and potion data.
     *  Understands BOTH the legacy pre-1.20.5 layout (tag.Enchantments,
     *  tag.display.Name, tag.Potion) and the modern item-components layout
     *  introduced in 1.20.5 (components."minecraft:enchantments".levels,
     *  components."minecraft:custom_name", components."minecraft:potion_contents"). */
    @SuppressWarnings("unchecked")
    private static void enrich(Map<?, ?> raw, Map<String, Object> m) {
        if (raw == null) return;
        Object tagRaw = raw.get("tag");
        Map<?, ?> t = tagRaw instanceof Map<?, ?> tag ? tag : null;
        Object compRaw = raw.get("components");
        Map<?, ?> c = compRaw instanceof Map<?, ?> comp ? comp : null;

        // custom display name — modern component, then legacy display.Name
        String name = null;
        if (c != null) {
            Object cn = c.get("minecraft:custom_name");
            if (cn instanceof String s) name = jsonText(s);
        }
        if (name == null && t != null) {
            Object display = t.get("display");
            if (display instanceof Map<?, ?> d) {
                Object n = d.get("Name");
                if (n instanceof String s) name = jsonText(s);
            }
        }
        if (name != null && !name.isEmpty()) m.put("displayName", name);

        // active enchantments on any item (weapon, tool, armour)
        List<Map<String, Object>> encs = new ArrayList<>();
        if (c != null) collectComponentEnchants(c, "minecraft:enchantments", encs);
        if (t != null) collectLegacyEnchants(t, "Enchantments", encs);
        if (!encs.isEmpty()) m.put("enchantments", encs);

        // stored enchantments (enchanted books)
        List<Map<String, Object>> stored = new ArrayList<>();
        if (c != null) collectComponentEnchants(c, "minecraft:stored_enchantments", stored);
        if (t != null) collectLegacyEnchants(t, "StoredEnchantments", stored);
        if (!stored.isEmpty()) {
            m.put("enchantments", stored);
            m.put("isEnchantedBook", true);
        }

        // potion data — modern component, then legacy tags
        String potion = null;
        int color = -1;
        Object customFx = null;
        if (c != null) {
            Object pc = c.get("minecraft:potion_contents");
            if (pc instanceof Map<?, ?> p) {
                if (p.get("potion") instanceof String s) potion = s;
                if (p.get("custom_color") instanceof Number n) color = n.intValue();
                customFx = p.get("custom_effects");
            }
        }
        if (potion == null && t != null && t.get("Potion") instanceof String s) potion = s;
        if (color < 0 && t != null && t.get("CustomPotionColor") instanceof Number n) color = n.intValue();
        if (customFx == null && t != null) customFx = t.get("CustomPotionEffects");
        if (potion != null && !potion.isEmpty()) {
            m.put("potion", potion);
            if (color >= 0) m.put("potionColorHex", String.format("#%06x", color & 0xFFFFFF));
            if (customFx instanceof List<?> fx && !fx.isEmpty() && fx.get(0) instanceof Map<?, ?> first) {
                Object amp = first.get("Amplifier");
                if (amp == null) amp = first.get("amplifier");
                m.put("potionAmplifier", intVal(amp, 0));
            }
        }
    }

    /** Modern 1.20.5+ layout: component is a compound holding a "levels"
     *  map of {enchantment-id -> level}, or an inline flat {id -> level}. */
    @SuppressWarnings("unchecked")
    private static void collectComponentEnchants(Map<?, ?> comp, String key, List<Map<String, Object>> out) {
        Object compVal = comp.get(key);
        if (!(compVal instanceof Map<?, ?> ce)) return;
        Object levels = ce.get("levels");
        if (levels instanceof Map<?, ?> lm) {
            lm.forEach((k, v) -> {
                if (!(k instanceof String sid) || sid.isEmpty()) return;
                if (sid.indexOf(':') >= 0) sid = sid.substring(sid.indexOf(':') + 1);
                out.add(Map.of("id", sid, "level", intVal(v, 1)));
            });
        } else {
            // inline form: enchantments={sharpness:1}
            ce.forEach((k, v) -> {
                if (!(k instanceof String sid) || sid.isEmpty()) return;
                if (sid.indexOf(':') >= 0) sid = sid.substring(sid.indexOf(':') + 1);
                out.add(Map.of("id", sid, "level", intVal(v, 1)));
            });
        }
    }

    /** Legacy pre-1.20.5 layout: Enchantments/StoredEnchantments is a list of
     *  {id: "minecraft:sharpness", lvl: 5}. */
    @SuppressWarnings("unchecked")
    private static void collectLegacyEnchants(Map<?, ?> tag, String key, List<Map<String, Object>> out) {
        Object enc = tag.get(key);
        if (!(enc instanceof List<?> list)) return;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> e)) continue;
            Object idObj = e.get("id");
            if (!(idObj instanceof String id)) continue;
            if (id.indexOf(':') >= 0) id = id.substring(id.indexOf(':') + 1);
            if (id.isEmpty()) continue;
            Object lvl = e.get("lvl");
            if (lvl == null) lvl = e.get("level");
            out.add(Map.of("id", id, "level", intVal(lvl, 1)));
        }
    }

    /** Extracts readable text from a Minecraft component JSON string, e.g.
     *  {"text":"Enchanted","color":"gold"} -> "Enchanted". Joins the texts
     *  of a {"extra":[...]} array when present. */
    private static String jsonText(String json) {
        if (json == null || json.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        collectText(json, sb);
        return sb.length() == 0 ? null : sb.toString().trim();
    }

    private static void collectText(String s, StringBuilder out) {
        String key = "\"text\"";
        int from = 0;
        while (true) {
            int i = s.indexOf(key, from);
            if (i < 0) break;
            int j = s.indexOf(':', i);
            if (j < 0) break;
            int k = j + 1;
            while (k < s.length() && Character.isWhitespace(s.charAt(k))) k++;
            if (k < s.length() && s.charAt(k) == '"') {
                StringBuilder val = new StringBuilder();
                int c = k + 1;
                boolean esc = false;
                while (c < s.length()) {
                    char ch = s.charAt(c);
                    if (esc) { val.append(ch); esc = false; }
                    else if (ch == '\\') esc = true;
                    else if (ch == '"') break;
                    else val.append(ch);
                    c++;
                }
                if (out.length() > 0) out.append(' ');
                out.append(val);
                from = c + 1;
            } else {
                from = j + 1;
            }
        }
    }

    private static int intVal(Object o, int def) {
        if (o instanceof Number n) return n.intValue();
        return def;
    }

    private static String strVal(Object o, String def) {
        if (o instanceof String s) return s;
        return def;
    }

    /* ----------- minimal NBT reader ---------- */

    private static final int TAG_END = 0;
    private static final int TAG_STRING = 8;
    private static final int TAG_LIST = 9;
    private static final int TAG_COMPOUND = 10;
    private static final int TAG_INT_ARRAY = 11;
    private static final int TAG_LONG_ARRAY = 12;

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
                List<Object> list = new ArrayList<>(len);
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
}