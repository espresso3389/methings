package org.methings.bootstrap;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/**
 * Gives an APK another package name, version code, label and icon by editing its binary manifest; no rebuild.
 * Only the name Android knows the app by changes. Class names stay, because me.things keeps its code in a
 * package that differs from its application ID.
 */
final class ApkPatch {
    private static final int XML = 0x0003, STRINGS = 0x0001, RES_MAP = 0x0180, START_TAG = 0x0102;
    private static final int ATTR_LABEL = 0x01010001, ATTR_VERSION_CODE = 0x0101021b;
    private static final int ATTR_ICON = 0x01010002, ATTR_ROUND_ICON = 0x0101052c, ATTR_NAME = 0x01010003, ATTR_RESOURCE = 0x01010025;
    /** Meta-data with the icon for an app that is not the official one. Older versions have none and keep theirs. */
    private static final String OWN_ICON = "jp.espresso3389.methings.OWN_ICON";
    private static final int UTF8 = 1 << 8, TYPE_STRING = 3, TYPE_REFERENCE = 1;

    private ApkPatch() { }

    static void run(File in, File out, String from, String to, int versionCode, String label) throws IOException {
        try (ZipFile z = new ZipFile(in); ZipOutputStream o = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(out)))) {
            byte[] buf = new byte[65536];
            for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (e.getName().startsWith("META-INF/") && e.getName().matches("META-INF/[^/]+\\.(SF|RSA|EC|DSA|MF)")) continue;
                boolean manifest = e.getName().equals("AndroidManifest.xml");
                ZipEntry n = new ZipEntry(e.getName());
                n.setMethod(e.getMethod());
                if (manifest) {
                    byte[] m = manifest(z.getInputStream(e).readAllBytes(), from, to, versionCode, label);
                    if (e.getMethod() == ZipEntry.STORED) {
                        CRC32 c = new CRC32(); c.update(m);
                        n.setSize(m.length); n.setCompressedSize(m.length); n.setCrc(c.getValue());
                    }
                    o.putNextEntry(n); o.write(m);
                } else {
                    // The signer aligns stored entries, so only their content matters here.
                    if (e.getMethod() == ZipEntry.STORED) { n.setSize(e.getSize()); n.setCompressedSize(e.getSize()); n.setCrc(e.getCrc()); }
                    o.putNextEntry(n);
                    try (InputStream i = z.getInputStream(e)) { for (int k; (k = i.read(buf)) > 0; ) o.write(buf, 0, k); }
                }
                o.closeEntry();
            }
        }
    }

    static byte[] manifest(byte[] xml, String from, String to, int versionCode, String label) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(xml).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getShort(0) != XML || b.getShort(8) != STRINGS) throw new IOException("not a binary manifest");
        int poolSize = b.getInt(12);
        List<String> strings = readPool(b, 8);
        int renamed = 0;
        for (int i = 0; i < strings.size(); i++) {
            String s = strings.get(i);
            if (s.equals(from) || s.startsWith(from + ".")) { strings.set(i, to + s.substring(from.length())); renamed++; }
        }
        if (renamed == 0) throw new IOException("the manifest does not belong to " + from);
        int labelIndex = strings.size();
        strings.add(label);

        byte[] rest = Arrays.copyOfRange(xml, 8 + poolSize, xml.length);
        ByteBuffer r = ByteBuffer.wrap(rest).order(ByteOrder.LITTLE_ENDIAN);
        int[] ids = new int[0];
        boolean code = false, name = false;
        List<Integer> icons = new ArrayList<>();
        int ownIcon = 0;
        for (int p = 0; p < rest.length; ) {
            int type = r.getShort(p) & 0xffff, head = r.getShort(p + 2) & 0xffff, size = r.getInt(p + 4);
            if (size < 8 || p + size > rest.length) throw new IOException("damaged manifest");
            if (type == RES_MAP) {
                ids = new int[(size - head) / 4];
                for (int i = 0; i < ids.length; i++) ids[i] = r.getInt(p + head + 4 * i);
            } else if (type == START_TAG) {
                int ext = p + head;
                String tag = strings.get(r.getInt(ext + 4));
                int start = r.getShort(ext + 8) & 0xffff, each = r.getShort(ext + 10) & 0xffff, count = r.getShort(ext + 12) & 0xffff;
                boolean own = false;
                for (int i = 0; i < count; i++) {
                    int a = ext + start + i * each, n = r.getInt(a + 4), id = n >= 0 && n < ids.length ? ids[n] : 0;
                    if (tag.equals("manifest") && id == ATTR_VERSION_CODE) { r.putInt(a + 16, versionCode); code = true; }
                    if (tag.equals("application") && (id == ATTR_ICON || id == ATTR_ROUND_ICON) && r.get(a + 15) == TYPE_REFERENCE) icons.add(a + 16);
                    // Attributes are sorted by ID, so the name comes before the resource.
                    if (tag.equals("meta-data") && id == ATTR_NAME && r.get(a + 15) == TYPE_STRING) own = OWN_ICON.equals(strings.get(r.getInt(a + 16)));
                    if (own && id == ATTR_RESOURCE && r.get(a + 15) == TYPE_REFERENCE) ownIcon = r.getInt(a + 16);
                    if (tag.equals("application") && id == ATTR_LABEL) {
                        r.putInt(a + 8, labelIndex);
                        r.putShort(a + 12, (short) 8); r.put(a + 14, (byte) 0); r.put(a + 15, (byte) TYPE_STRING);
                        r.putInt(a + 16, labelIndex);
                        name = true;
                    }
                }
            }
            p += size;
        }
        if (ownIcon != 0) for (int at : icons) r.putInt(at, ownIcon);
        if (!code || !name) throw new IOException("no version or label in the manifest");

        byte[] pool = writePool(strings);
        return ByteBuffer.allocate(8 + pool.length + rest.length).order(ByteOrder.LITTLE_ENDIAN)
            .putShort((short) XML).putShort((short) 8).putInt(8 + pool.length + rest.length).put(pool).put(rest).array();
    }

    static List<String> readPool(ByteBuffer b, int at) throws IOException {
        int head = b.getShort(at + 2) & 0xffff, count = b.getInt(at + 8), styles = b.getInt(at + 12), flags = b.getInt(at + 16), data = at + b.getInt(at + 20);
        if (styles != 0) throw new IOException("styled manifest strings");
        List<String> l = new ArrayList<>(count + 1);
        for (int i = 0; i < count; i++) {
            int p = data + b.getInt(at + head + 4 * i);
            if ((flags & UTF8) != 0) {
                p += (b.get(p) & 0x80) != 0 ? 2 : 1;
                int n = b.get(p++) & 0xff;
                if ((n & 0x80) != 0) n = (n & 0x7f) << 8 | b.get(p++) & 0xff;
                l.add(new String(b.array(), p, n, StandardCharsets.UTF_8));
            } else {
                int n = b.getShort(p) & 0xffff; p += 2;
                if ((n & 0x8000) != 0) { n = (n & 0x7fff) << 16 | b.getShort(p) & 0xffff; p += 2; }
                l.add(new String(b.array(), p, 2 * n, StandardCharsets.UTF_16LE));
            }
        }
        return l;
    }

    private static byte[] writePool(List<String> strings) throws IOException {
        ByteArrayOutputStream d = new ByteArrayOutputStream();
        ByteBuffer index = ByteBuffer.allocate(4 * strings.size()).order(ByteOrder.LITTLE_ENDIAN);
        for (String s : strings) {
            index.putInt(d.size());
            if (s.length() > 0x7fff) throw new IOException("manifest string too long");
            d.write(s.length()); d.write(s.length() >> 8);
            d.write(s.getBytes(StandardCharsets.UTF_16LE));
            d.write(0); d.write(0);
        }
        while (d.size() % 4 != 0) d.write(0);
        int data = 28 + index.capacity();
        return ByteBuffer.allocate(data + d.size()).order(ByteOrder.LITTLE_ENDIAN)
            .putShort((short) STRINGS).putShort((short) 28).putInt(data + d.size()).putInt(strings.size()).putInt(0)
            .putInt(0).putInt(data).putInt(0).put(index.array()).put(d.toByteArray()).array();
    }
}
