package org.methings.bootstrap;

import android.content.Context;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** Generations of the body's data: <time>-<body version>-<reason>.zip */
final class Snapshots {
    private static final long DAY = 24 * 3600_000L, DUE = 20 * 3600_000L;

    private static File dir(Context c) { File d = new File(c.getFilesDir(), "snapshots"); d.mkdirs(); return d; }
    private static File offer(Context c) { return new File(c.getFilesDir(), "restore.zip"); }
    private static long time(File f) { return Long.parseLong(f.getName().substring(0, 13)); }

    /** Newest first. */
    static List<File> all(Context c) {
        File[] f = dir(c).listFiles((d, n) -> n.matches("\\d{13}-.*\\.zip"));
        List<File> l = new ArrayList<>(Arrays.asList(f == null ? new File[0] : f));
        l.sort(Comparator.comparing(File::getName).reversed());
        return l;
    }
    /** Those made at [from] or later, in the same order. */
    static List<File> since(List<File> l, long from) {
        List<File> out = new ArrayList<>(l);
        out.removeIf(f -> time(f) < from);
        return out;
    }
    static File newest(Context c) { List<File> l = all(c); return l.isEmpty() ? null : l.get(0); }
    static boolean due(Context c) { File f = newest(c); return f == null || Math.abs(System.currentTimeMillis() - time(f)) > DUE; }

    static File incoming(Context c, String name) {
        if (name == null || !name.matches("[0-9a-f-]{36}")) throw new SecurityException("bad name");
        File d = new File(c.getFilesDir(), "incoming"); d.mkdirs();
        return new File(d, name);
    }

    static synchronized void commit(Context c, String name, byte[] sha, long code, String reason, int files) throws Exception {
        File in = incoming(c, name);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream i = new DigestInputStream(new FileInputStream(in), md)) { byte[] b = new byte[65536]; while (i.read(b) >= 0) { } }
            if (!MessageDigest.isEqual(md.digest(), sha)) throw new IOException("snapshot arrived damaged");
            long size = in.length();
            File to = new File(dir(c), String.format(Locale.US, "%013d-%d-%s.zip", System.currentTimeMillis(), code, reason.replaceAll("[^a-z]", "")));
            Files.move(in.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE);
            Rescue.log(c, "snapshot kept (" + reason + "): " + files + " files, " + size + " bytes");
        } finally { in.delete(); }
        prune(c);
    }

    /** Keeps the newest 5, and the newest of each of the last 7 days. */
    private static void prune(Context c) {
        List<File> l = all(c);
        List<Long> times = new ArrayList<>();
        for (File f : l) times.add(time(f));
        for (int i : expired(times)) l.get(i).delete();
        File inc = new File(c.getFilesDir(), "incoming");
        File[] stale = inc.listFiles();
        if (stale != null) {
            long cutoff = System.currentTimeMillis() - 3600_000L;
            for (File f : stale) if (f.lastModified() < cutoff) f.delete();
        }
    }

    /** Positions to delete in a list of times that runs from new to old. */
    static List<Integer> expired(List<Long> times) {
        Set<Long> days = new HashSet<>();
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < times.size(); i++) {
            boolean firstOfDay = days.add(times.get(i) / DAY);
            if (i >= 5 && !(firstOfDay && days.size() <= 7)) out.add(i);
        }
        return out;
    }

    /** Only the body version about to start may take it, not a broken one that restarts by itself. */
    static void give(Context c, File snap, long code) throws IOException {
        if (snap == null) { offer(c).delete(); return; }
        Files.write(new File(c.getFilesDir(), "restore.for").toPath(), Long.toString(code).getBytes());
        Path t = new File(c.getFilesDir(), "restore.tmp").toPath();
        Files.copy(snap.toPath(), t, StandardCopyOption.REPLACE_EXISTING);
        Files.move(t, offer(c).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        Rescue.log(c, "offering snapshot " + snap.getName());
    }
    static File offered(Context c) {
        try {
            File f = offer(c);
            return f.exists() && new String(Files.readAllBytes(new File(c.getFilesDir(), "restore.for").toPath()))
                .equals(Long.toString(Rescue.bodyCode(c))) ? f : null;
        } catch (IOException e) { return null; }
    }
    static void restored(Context c) { offer(c).delete(); Rescue.log(c, "body took its data back"); }
}
