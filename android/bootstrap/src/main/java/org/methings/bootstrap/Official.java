package org.methings.bootstrap;

import android.content.Context;
import android.content.pm.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.function.IntConsumer;
import org.json.*;

/** The official me.things release from methings.org. */
final class Official {
    private static final long MAX_APK = 500L << 20;

    static final class Release {
        final int code;
        final String name, url, sha256;
        final long size;

        Release(int code, String name, String url, String sha256, long size) {
            this.code = code; this.name = name; this.url = url; this.sha256 = sha256; this.size = size;
        }
    }

    private Official() { }

    static Release parse(String json, String feed) throws IOException {
        try {
            JSONObject o = new JSONObject(json);
            String sha = o.getString("sha256").toLowerCase(Locale.ROOT), url = o.getString("apkUrl");
            long size = o.getLong("sizeBytes");
            URI u = new URI(url);
            if (!"https".equals(u.getScheme()) || !new URI(feed).getHost().equals(u.getHost())) throw new IOException("unexpected download address");
            if (!sha.matches("[0-9a-f]{64}") || size <= 0 || size > MAX_APK) throw new IOException("incomplete release information");
            return new Release(o.getInt("versionCode"), o.getString("versionName"), url, sha, size);
        } catch (JSONException | URISyntaxException e) { throw new IOException("unreadable release information", e); }
    }

    static Release latest() throws IOException {
        HttpURLConnection c = open(BuildConfig.FEED);
        try (InputStream i = c.getInputStream()) {
            byte[] b = i.readNBytes(1 << 20);
            return parse(new String(b, StandardCharsets.UTF_8), BuildConfig.FEED);
        } finally { c.disconnect(); }
    }

    /** Downloads the release and accepts it only with the announced content and the official signature. */
    static void download(Context c, Release r, File to, IntConsumer percent) throws Exception {
        HttpURLConnection h = open(r.url);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream i = h.getInputStream(); OutputStream o = new FileOutputStream(to)) {
            byte[] b = new byte[65536];
            long done = 0;
            int shown = -1;
            for (int n; (n = i.read(b)) > 0; ) {
                done += n;
                if (done > r.size) throw new IOException("the download is larger than announced");
                md.update(b, 0, n);
                o.write(b, 0, n);
                int p = (int) (done * 100 / r.size);
                if (p != shown) percent.accept(shown = p);
            }
        } finally { h.disconnect(); }
        if (!hex(md.digest()).equals(r.sha256)) throw new IOException("the download does not match its checksum");
        PackageInfo p = c.getPackageManager().getPackageArchiveInfo(to.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (p == null || !BuildConfig.OFFICIAL.equals(p.packageName) || p.getLongVersionCode() != r.code) throw new IOException("the download is not the announced app");
        Signature[] s = p.signingInfo == null ? null : p.signingInfo.getApkContentsSigners();
        if (s == null || s.length != 1 || !hex(MessageDigest.getInstance("SHA-256").digest(s[0].toByteArray())).equals(BuildConfig.OFFICIAL_CERT))
            throw new IOException("the download is not signed by the official project");
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20_000);
        c.setReadTimeout(60_000);
        c.setInstanceFollowRedirects(false);
        if (c.getResponseCode() != 200) { c.disconnect(); throw new IOException("the server answered " + c.getResponseCode()); }
        return c;
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x));
        return s.toString();
    }
}
