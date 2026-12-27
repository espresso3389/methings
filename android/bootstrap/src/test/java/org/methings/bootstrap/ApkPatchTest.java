package org.methings.bootstrap;

import static org.junit.Assert.*;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

/** manifest.bin is a small manifest compiled with aapt2: package com.example.app.v2, version 7. */
public class ApkPatchTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String OLD = "com.example.app.v2", NEW = "org.example.a.much.longer.name";

    private static byte[] manifest() throws IOException { return fixture("/manifest.bin"); }
    private static byte[] fixture(String name) throws IOException {
        try (InputStream i = ApkPatchTest.class.getResourceAsStream(name)) { return i.readAllBytes(); }
    }

    /** "tag attribute=value" for every attribute. */
    private static List<String> read(byte[] xml) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(xml).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(xml.length, b.getInt(4));
        List<String> strings = ApkPatch.readPool(b, 8), out = new ArrayList<>();
        for (int p = 8 + b.getInt(12); p < xml.length; p += b.getInt(p + 4)) {
            if (b.getShort(p) != 0x0102) continue;
            int ext = p + b.getShort(p + 2);
            for (int i = 0; i < b.getShort(ext + 12); i++) {
                int a = ext + b.getShort(ext + 8) + i * b.getShort(ext + 10), v = b.getInt(a + 16);
                out.add(strings.get(b.getInt(ext + 4)) + " " + strings.get(b.getInt(a + 4)) + "=" + (b.get(a + 15) == 3 ? strings.get(v) : "#" + v));
            }
        }
        return out;
    }

    @Test public void changesOnlyTheNameTheVersionAndTheLabel() throws Exception {
        List<String> before = read(manifest()), after = read(ApkPatch.manifest(manifest(), OLD, NEW, 41, "体"));
        assertEquals(before.size(), after.size());
        Set<String> changed = new TreeSet<>();
        for (int i = 0; i < before.size(); i++) if (!before.get(i).equals(after.get(i))) changed.add(after.get(i));
        assertEquals(new TreeSet<>(Arrays.asList("manifest package=" + NEW, "manifest versionCode=#41", "permission name=" + NEW + ".PERM",
            "application label=体", "provider authorities=" + NEW + ".files")), changed);
        assertTrue(after.contains("activity name=com.example.app.v22.Other"));
        assertTrue(after.contains("activity label=Screen"));
        assertTrue(after.contains("manifest versionName=1.2 日本語"));
    }

    /** manifest-icon.bin has an icon, a round icon and the meta-data that names a third one. */
    @Test public void usesTheIconForAppsThatAreNotOfficial() throws Exception {
        List<String> before = read(fixture("/manifest-icon.bin")), after = read(ApkPatch.manifest(fixture("/manifest-icon.bin"), OLD, NEW, 41, "x"));
        String own = find(before, "meta-data resource=");
        assertNotEquals(own, find(before, "application icon="));
        assertEquals(own, find(after, "application icon="));
        assertEquals(own, find(after, "application roundIcon="));
        assertEquals(find(before, "activity icon="), find(after, "activity icon="));
    }
    private static String find(List<String> l, String start) {
        return l.stream().filter(s -> s.startsWith(start)).map(s -> s.substring(start.length())).findFirst().orElseThrow();
    }

    @Test public void canBePatchedAgainAndRefusesAnotherApp() throws Exception {
        byte[] once = ApkPatch.manifest(manifest(), OLD, NEW, 41, "a");
        assertTrue(read(ApkPatch.manifest(once, NEW, NEW, 42, "b")).contains("application label=b"));
        assertThrows(IOException.class, () -> ApkPatch.manifest(manifest(), "com.other", NEW, 1, "x"));
        assertThrows(IOException.class, () -> ApkPatch.manifest(new byte[64], OLD, NEW, 1, "x"));
    }

    @Test public void keepsTheOtherFilesAndDropsTheOldSignature() throws Exception {
        File in = temp.newFile(), out = temp.newFile();
        byte[] big = new byte[200_000];
        new Random(1).nextBytes(big);
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(in))) {
            for (Object[] e : new Object[][] { { "AndroidManifest.xml", manifest() }, { "classes.dex", big }, { "META-INF/CERT.RSA", big }, { "META-INF/services/x", "y".getBytes() } }) {
                z.putNextEntry(new ZipEntry((String) e[0])); z.write((byte[]) e[1]); z.closeEntry();
            }
            ZipEntry s = new ZipEntry("resources.arsc");
            CRC32 c = new CRC32(); c.update(big);
            s.setMethod(ZipEntry.STORED); s.setSize(big.length); s.setCrc(c.getValue());
            z.putNextEntry(s); z.write(big); z.closeEntry();
        }
        ApkPatch.run(in, out, OLD, NEW, 41, "x");
        try (ZipFile z = new ZipFile(out)) {
            assertNull(z.getEntry("META-INF/CERT.RSA"));
            assertEquals("y", new String(z.getInputStream(z.getEntry("META-INF/services/x")).readAllBytes(), StandardCharsets.UTF_8));
            assertArrayEquals(big, z.getInputStream(z.getEntry("classes.dex")).readAllBytes());
            assertEquals("must stay uncompressed", ZipEntry.STORED, z.getEntry("resources.arsc").getMethod());
            assertArrayEquals(big, z.getInputStream(z.getEntry("resources.arsc")).readAllBytes());
        }
    }
}
