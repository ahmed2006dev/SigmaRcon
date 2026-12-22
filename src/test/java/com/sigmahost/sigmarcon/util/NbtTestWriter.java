package com.sigmahost.sigmarcon.util;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/** Tiny NBT writer used only to generate a synthetic player .dat for OfflinePlayerInventory tests. */
public final class NbtTestWriter {

    private NbtTestWriter() {}

    static void writeString(ByteArrayOutputStream buf, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (b.length > 0xFFFF) throw new IllegalStateException("string too long");
        writeInt16(buf, b.length);
        buf.write(b, 0, b.length);
    }

    static void writeTag(ByteArrayOutputStream buf, int type, String name, Object value) {
        buf.write(type);
        writeString(buf, name);
        writePayload(buf, type, value);
    }

    static void writePayload(ByteArrayOutputStream buf, int type, Object value) {
        switch (type) {
            case 1: buf.write(((Number) value).intValue()); break;
            case 2: writeInt16(buf, ((Number) value).intValue()); break;
            case 3: writeInt32(buf, ((Number) value).intValue()); break;
            case 6: writeInt64(buf, Double.doubleToLongBits(((Number) value).doubleValue())); break;
            case 8: writeString(buf, (String) value); break;
            case 9: {
                List<?> list = (List<?>) value;
                // element type is implicitly compound for this test writer's item lists
                buf.write(10);
                writeInt32(buf, list.size());
                for (Object o : list) {
                    Map<?, ?> m = (Map<?, ?>) o;
                    for (Map.Entry<?, ?> e : m.entrySet()) {
                        Object v = e.getValue();
                        int t = tagTypeOf(v);
                        writeTag(buf, t, String.valueOf(e.getKey()), v);
                    }
                    buf.write(0);
                }
                break;
            }
            case 10: {
                Map<?, ?> m = (Map<?, ?>) value;
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    writeTag(buf, tagTypeOf(e.getValue()), String.valueOf(e.getKey()), e.getValue());
                }
                buf.write(0);
                break;
            }
            default: throw new IllegalStateException("type " + type);
        }
    }

    static int tagTypeOf(Object v) {
        if (v instanceof Byte) return 1;
        if (v instanceof Short) return 2;
        if (v instanceof Integer) return 3;
        if (v instanceof Long) return 4;
        if (v instanceof Float) return 5;
        if (v instanceof Double) return 6;
        if (v instanceof String) return 8;
        if (v instanceof List) return 9;
        if (v instanceof Map) return 10;
        throw new IllegalStateException("no tag type for " + v);
    }

    static void writeInt16(ByteArrayOutputStream buf, int v) { buf.write((v >> 8) & 0xFF); buf.write(v & 0xFF); }
    static void writeInt32(ByteArrayOutputStream buf, int v) {
        buf.write((v >> 24) & 0xFF); buf.write((v >> 16) & 0xFF); buf.write((v >> 8) & 0xFF); buf.write(v & 0xFF);
    }
    static void writeInt64(ByteArrayOutputStream buf, long v) {
        buf.write((int) (v >> 56) & 0xFF); buf.write((int) (v >> 48) & 0xFF); buf.write((int) (v >> 40) & 0xFF); buf.write((int) (v >> 32) & 0xFF);
        buf.write((int) (v >> 24) & 0xFF); buf.write((int) (v >> 16) & 0xFF); buf.write((int) (v >> 8) & 0xFF); buf.write((int) v & 0xFF);
    }

    static void writeGzip(File file, ByteArrayOutputStream root) throws Exception {
        try (GZIPOutputStream gz = new GZIPOutputStream(new FileOutputStream(file))) {
            gz.write(root.toByteArray());
        }
    }

    static byte[] gzipBytes(ByteArrayOutputStream root) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(root.toByteArray());
        }
        return out.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        // Build a synthetic player.dat
        ByteArrayOutputStream root = new ByteArrayOutputStream();
        root.write(10); // TAG_Compound
        writeString(root, ""); // root name

        java.util.Map<String, Object> pos = new java.util.LinkedHashMap<>();
        pos.put("x", 100.5);
        root.write(10);
        writeString(root, "Pos");
        writePayload(root, 10, pos);

        // Inventory list of item compounds
        java.util.List<Object> inv = new java.util.ArrayList<>();
        java.util.Map<String, Object> sword = new java.util.LinkedHashMap<>();
        sword.put("Slot", 9);
        sword.put("id", "minecraft:diamond_sword");
        sword.put("Count", 1);
        inv.add(sword);

        java.util.Map<String, Object> helmet = new java.util.LinkedHashMap<>();
        helmet.put("Slot", 103);
        helmet.put("id", "minecraft:iron_helmet");
        helmet.put("Count", 1);
        inv.add(helmet);

        java.util.Map<String, Object> offhand = new java.util.LinkedHashMap<>();
        offhand.put("Slot", 150);
        offhand.put("id", "minecraft:oak_planks");
        offhand.put("Count", 3);
        inv.add(offhand);

        // 1.20.5+ modern layout: lowercase "count", a "components" compound that
        // holds enchantments / custom name / potion, and per-slot bytes.
        java.util.Map<String, Object> encLevels = new java.util.LinkedHashMap<>();
        encLevels.put("minecraft:sharpness", 5);
        encLevels.put("minecraft:lunge", 3);
        java.util.Map<String, Object> enchantments = new java.util.LinkedHashMap<>();
        enchantments.put("levels", encLevels);
        enchantments.put("show_in_tooltip", 1);
        java.util.Map<String, Object> components = new java.util.LinkedHashMap<>();
        components.put("minecraft:enchantments", enchantments);
        components.put("minecraft:custom_name", "{\"text\":\"Spear of Dawn\",\"italic\":false}");
        java.util.Map<String, Object> spear = new java.util.LinkedHashMap<>();
        spear.put("id", "minecraft:netherite_spear");
        spear.put("count", 1);
        spear.put("Slot", 10);
        spear.put("components", components);
        inv.add(spear);

        java.util.Map<String, Object> storedLevels = new java.util.LinkedHashMap<>();
        storedLevels.put("minecraft:mending", 1);
        java.util.Map<String, Object> storedEnch = new java.util.LinkedHashMap<>();
        storedEnch.put("levels", storedLevels);
        java.util.Map<String, Object> bookComps = new java.util.LinkedHashMap<>();
        bookComps.put("minecraft:stored_enchantments", storedEnch);
        java.util.Map<String, Object> book = new java.util.LinkedHashMap<>();
        book.put("id", "minecraft:enchanted_book");
        book.put("count", 1);
        book.put("Slot", 11);
        book.put("components", bookComps);
        inv.add(book);

        java.util.Map<String, Object> potionComps = new java.util.LinkedHashMap<>();
        potionComps.put("potion", "minecraft:long_slowness");
        java.util.Map<String, Object> potionData = new java.util.LinkedHashMap<>();
        potionData.put("minecraft:potion_contents", potionComps);
        java.util.Map<String, Object> potion = new java.util.LinkedHashMap<>();
        potion.put("id", "minecraft:potion");
        potion.put("count", 1);
        potion.put("Slot", 12);
        potion.put("components", potionData);
        inv.add(potion);

        // legacy stack with a count (still kept for older saves)
        java.util.Map<String, Object> arrows = new java.util.LinkedHashMap<>();
        arrows.put("Slot", 13);
        arrows.put("id", "minecraft:arrow");
        arrows.put("Count", 8);
        inv.add(arrows);

        root.write(9);
        writeString(root, "Inventory");
        writePayload(root, 9, inv);
        root.write(0); // close root compound with TAG_END

        File tmp = File.createTempFile("playertest", ".dat");
        writeGzip(tmp, root);

        java.util.Map<String, Object> out = OfflinePlayerInventory.read(tmp, "Steve");
        if (out == null) { System.out.println("NBT_TEST_FAIL read returned null"); return; }

        boolean ok = true;
        System.out.println("player=" + out.get("player") + " offline=" + out.get("offline"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> main = (List<Map<String, Object>>) out.get("main");
        if (main.size() != 36) { ok = false; System.out.println("FAIL main size " + main.size()); }
        Map<String, Object> slot9 = main.get(9);
        if (!"DIAMOND_SWORD".equals(slot9.get("material"))) { ok = false; System.out.println("FAIL slot9 " + slot9); }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> armor = (List<Map<String, Object>>) out.get("armor");
        Map<String, Object> helm = armor.get(3);
        if (!"IRON_HELMET".equals(helm.get("material")) || !"helmet".equals(helm.get("armorSlot"))) {
            ok = false; System.out.println("FAIL armor3 " + helm);
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> off = (Map<String, Object>) out.get("offhand");
        if (!"OAK_PLANKS".equals(off.get("material")) || !((Integer) off.get("count")) .equals(3)) {
            ok = false; System.out.println("FAIL offhand " + off);
        }

        // empty slot sanity
        if (!Boolean.TRUE.equals(main.get(0).get("empty"))) { ok = false; System.out.println("FAIL slot0 not empty"); }

        // modern component-format netherite spear: enchantments + custom name,
        // and count field omitted because the stack is exactly 1.
        Map<String, Object> slot10 = main.get(10);
        if (!"NETHERITE_SPEAR".equals(slot10.get("material"))) { ok = false; System.out.println("FAIL slot10 " + slot10); }
        if (slot10.containsKey("count")) { ok = false; System.out.println("FAIL slot10 count should be omitted for 1 " + slot10); }
        if (!"Spear of Dawn".equals(slot10.get("displayName"))) { ok = false; System.out.println("FAIL slot10 displayName " + slot10.get("displayName")); }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> slot10Enc = (List<Map<String, Object>>) slot10.get("enchantments");
        boolean sharp5 = false, lunge3 = false;
        if (slot10Enc != null) for (Map<String, Object> e : slot10Enc) {
            if ("sharpness".equals(e.get("id")) && Integer.valueOf(5).equals(e.get("level"))) sharp5 = true;
            if ("lunge".equals(e.get("id")) && Integer.valueOf(3).equals(e.get("level"))) lunge3 = true;
        }
        if (!sharp5 || !lunge3) { ok = false; System.out.println("FAIL slot10 enchants " + slot10Enc); }

        // enchanted book stored enchant
        Map<String, Object> slot11 = main.get(11);
        if (!Boolean.TRUE.equals(slot11.get("isEnchantedBook"))) { ok = false; System.out.println("FAIL slot11 isEnchantedBook " + slot11); }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> slot11Enc = (List<Map<String, Object>>) slot11.get("enchantments");
        if (slot11Enc == null || slot11Enc.isEmpty() || !"mending".equals(slot11Enc.get(0).get("id"))) {
            ok = false; System.out.println("FAIL slot11 stored " + slot11Enc);
        }

        // potion from potion_contents
        Map<String, Object> slot12 = main.get(12);
        if (!"minecraft:long_slowness".equals(slot12.get("potion"))) { ok = false; System.out.println("FAIL slot12 potion " + slot12); }

        // legacy count still round-trips
        Map<String, Object> slot13 = main.get(13);
        if (!Integer.valueOf(8).equals(slot13.get("count"))) { ok = false; System.out.println("FAIL slot13 count " + slot13); }

        System.out.println(ok ? "NBT_TEST_PASS" : "NBT_TEST_FAIL");
        tmp.delete();
    }
}