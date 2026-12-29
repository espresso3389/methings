package org.methings.bootstrap;

import android.content.Context;
import io.github.muntashirakon.adb.*;
import java.io.*;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.*;
import java.security.cert.*;
import java.security.cert.Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** The bootstrap's own wireless ADB link to this phone, paired once by the user. */
final class Adb extends AbsAdbConnectionManager {
    private static Adb instance;
    private final PrivateKey key;
    private final Certificate cert;

    private Adb(Context c) throws Exception {
        File k = new File(c.getFilesDir(), "adb.pk8"), x = new File(c.getFilesDir(), "adb.der");
        if (!k.exists() || !x.exists()) {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair p = g.generateKeyPair();
            Files.write(k.toPath(), p.getPrivate().getEncoded());
            Files.write(x.toPath(), selfSigned(p));
        }
        key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(k.toPath())));
        cert = CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(Files.readAllBytes(x.toPath())));
        setHostAddress("127.0.0.1");
        setApi(android.os.Build.VERSION.SDK_INT);
        setTimeout(10, TimeUnit.SECONDS);
        setThrowOnUnauthorised(true);
    }
    @Override protected PrivateKey getPrivateKey() { return key; }
    @Override protected Certificate getCertificate() { return cert; }
    @Override protected String getDeviceName() { return "me.things bootstrap"; }

    static synchronized Adb get(Context c) throws Exception { return instance == null ? instance = new Adb(c) : instance; }
    static boolean paired(Context c) { return new File(c.getFilesDir(), "adb.paired").exists(); }

    /** Uses the pairing of the body, so that the user pairs only once. A pairing of our own stays. */
    static synchronized void share(Context c, byte[] key, byte[] cert) throws Exception {
        File shared = new File(c.getFilesDir(), "adb.shared"), k = new File(c.getFilesDir(), "adb.pk8");
        if (paired(c) && !shared.exists()) return;
        if (paired(c) && k.exists() && Arrays.equals(Files.readAllBytes(k.toPath()), key)) return;
        PrivateKey p = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(key));
        Certificate x = CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(cert));
        if (!(p instanceof java.security.interfaces.RSAPrivateKey a) || !(x.getPublicKey() instanceof java.security.interfaces.RSAPublicKey b)
            || !a.getModulus().equals(b.getModulus())) throw new IOException("key and certificate do not belong together");
        new File(c.getFilesDir(), "adb.paired").delete();
        shared.createNewFile();
        Files.write(k.toPath(), key);
        Files.write(new File(c.getFilesDir(), "adb.der").toPath(), cert);
        Adb old = instance;
        instance = null;
        if (old != null) try { old.disconnect(); } catch (IOException ignored) { }
        new File(c.getFilesDir(), "adb.paired").createNewFile();
        Rescue.log(c, "uses the Wireless debugging pairing of me.things");
    }

    static void pair(Context c, String host, int port, String code) throws Exception {
        Adb a = get(c);
        Exception last = null;
        for (String h : new String[] { "127.0.0.1", host }) {
            if (h == null) continue;
            try { if (a.pair(h, port, code)) { new File(c.getFilesDir(), "adb.shared").delete(); new File(c.getFilesDir(), "adb.paired").createNewFile(); return; } }
            catch (Exception e) { if (last == null || last instanceof java.net.ConnectException) last = e; }
        }
        throw last != null ? last : new IOException("pairing refused");
    }

    /** False when wireless debugging is off, there is no Wi-Fi, or the user has not paired. */
    static boolean ready(Context c) {
        if (!paired(c)) return false;
        try {
            Adb a = get(c);
            return a.isConnected() || a.connectTls(c, 8000);
        } catch (Exception e) { Rescue.log(c, "ADB not available: " + e); return false; }
    }

    /**
     * The library waits forever if the phone never answers, for example after Wi-Fi is lost, and holds its lock
     * meanwhile. Then no repair could use ADB again. So interrupt the wait and close the connection.
     */
    private static AdbStream open(Adb a, String service) throws Exception {
        AdbConnection connection = a.getAdbConnection();
        java.util.concurrent.FutureTask<AdbStream> f = new java.util.concurrent.FutureTask<>(() -> a.openStream(service));
        Thread t = new Thread(f, "adb-open");
        t.setDaemon(true);
        t.start();
        try { return f.get(10, TimeUnit.SECONDS); }
        catch (java.util.concurrent.ExecutionException e) { throw e.getCause() instanceof Exception x ? x : e; }
        catch (java.util.concurrent.TimeoutException e) {
            t.interrupt();
            Thread close = new Thread(() -> { try { if (connection != null) connection.close(); a.disconnect(); } catch (IOException ignored) { } }, "adb-abort");
            close.setDaemon(true);
            close.start();
            close.join(3000);
            throw new IOException("wireless debugging did not answer");
        }
    }

    /** Runs a command, first feeding it a file if one is given, and returns its output. */
    static String exec(Context c, String cmd, File in) throws Exception {
        AdbStream s = open(get(c), "exec:" + cmd);
        Thread guard = new Thread(() -> {
            try { Thread.sleep(60_000); s.close(); } catch (InterruptedException | IOException ignored) { }
        });
        guard.start();
        try {
            if (in != null) {
                OutputStream o = s.openOutputStream();
                try (InputStream f = new FileInputStream(in)) {
                    byte[] b = new byte[16384];
                    for (int n; (n = f.read(b)) > 0; ) o.write(b, 0, n);
                }
                o.flush();
            }
            ByteArrayOutputStream r = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            try { for (int n; (n = s.read(b, 0, b.length)) > 0; ) r.write(b, 0, n); }
            catch (IOException closed) { if (r.size() == 0) throw closed; }
            return r.toString("UTF-8").trim();
        } finally { guard.interrupt(); try { s.close(); } catch (IOException ignored) { } }
    }

    /**
     * Streams the APK straight into the package manager, so it is never written anywhere others can read.
     * The answer is sometimes lost when the stream closes, so the installed version decides.
     */
    static String install(Context c, File apk, long code) throws Exception {
        java.util.concurrent.CompletableFuture<String> f = new java.util.concurrent.CompletableFuture<>();
        Thread t = new Thread(() -> {
            try { f.complete(exec(c, "cmd package install -r -i " + c.getPackageName() + " -S " + apk.length(), apk)); }
            catch (Throwable e) { f.completeExceptionally(e); }
        }, "adb-install");
        t.start();
        for (int i = 0; i < 260; i++) {
            try {
                String r = f.get(250, TimeUnit.MILLISECONDS);
                if (r.contains("Success")) return "OK";
                if (!r.isEmpty()) return r;
                break;
            } catch (java.util.concurrent.TimeoutException e) {
                if (Rescue.bodyCode(c) != code) continue;
                Thread.sleep(500);
                if (!f.isDone()) { Rescue.log(c, "ADB answer lost, but the body is installed"); t.interrupt(); }
                return "OK";
            } catch (java.util.concurrent.ExecutionException e) {
                Rescue.log(c, "ADB stream failed: " + e.getCause());
                break;
            }
        }
        return Rescue.bodyCode(c) == code ? "OK" : "no answer over ADB";
    }

    private static byte[] tlv(int tag, byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int n = 0;
        for (byte[] p : parts) n += p.length;
        o.write(tag);
        if (n < 128) o.write(n);
        else if (n < 256) { o.write(0x81); o.write(n); }
        else { o.write(0x82); o.write(n >> 8); o.write(n); }
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }
    private static byte[] time(long t) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x17, f.format(new Date(t)).getBytes(StandardCharsets.US_ASCII));
    }
    private static byte[] selfSigned(KeyPair p) throws Exception {
        byte[] alg = tlv(0x30, tlv(6, new byte[] { 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 1, 1, 0x0B }), new byte[] { 5, 0 });
        byte[] dn = tlv(0x30, tlv(0x31, tlv(0x30, tlv(6, new byte[] { 0x55, 4, 3 }), tlv(0x0C, "me.things bootstrap".getBytes()))));
        long now = System.currentTimeMillis(), day = 86_400_000L;
        byte[] tbs = tlv(0x30, tlv(0xA0, tlv(2, new byte[] { 2 })), tlv(2, new BigInteger(63, new SecureRandom()).add(BigInteger.ONE).toByteArray()),
            alg, dn, tlv(0x30, time(now - day), time(now + 3650 * day)), dn, p.getPublic().getEncoded());
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(p.getPrivate()); s.update(tbs);
        return tlv(0x30, tbs, alg, tlv(3, new byte[1], s.sign()));
    }
}
