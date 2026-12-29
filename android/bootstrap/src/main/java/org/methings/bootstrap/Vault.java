package org.methings.bootstrap;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.io.*;

/** The body deposits its data here. Only a package signed with this device's own key is served. */
public class Vault extends ContentProvider {
    @Override public Bundle call(String method, String arg, Bundle in) {
        try {
            String who = getCallingPackage();
            Rescue.requireBody(getContext(), who);
            Bundle out = new Bundle();
            if (method == null) return out;
            Bundle args = in != null ? in : Bundle.EMPTY;
            Context c = getContext();
            if (method.equals("heartbeat")) Rescue.heartbeat(c, args.getLong("code"), args.getString("state", ""), args.getBoolean("asleep"));
            else if (method.equals("trouble")) Rescue.trouble(c, args.getLong("code"), arg);
            else if (method.equals("adb")) Rescue.easySetup(c, args.getByteArray("key"), args.getByteArray("cert"));
            else if (method.equals("inherited")) History.add(c, History.Kind.PERMITTED, "");
            else if (method.equals("refused")) Rescue.refused(c);
            else if (method.equals("waking")) Rescue.waking(c.getApplicationContext());
            else if (method.equals("prove")) out.putByteArray("proof", Keys.prove(args.getByteArray("nonce")));
            else if (method.equals("commit")) Snapshots.commit(c, arg, args.getByteArray("sha"), args.getLong("code"), args.getString("reason", ""), args.getInt("files"));
            else if (method.equals("restored")) Snapshots.restored(c);
            else if (method.equals("propose")) {
                // Asked without a name first, so that a bootstrap that does not know builds is not sent one.
                if (arg == null) out.putBoolean("ready", true);
                else try {
                    out.putBoolean("auto", Proposal.accept(c.getApplicationContext(), arg, args.getByteArray("sha"), args.getString("note"), args.getString("tag")));
                    out.putBoolean("ok", true);
                }
                catch (Exception e) { Rescue.log(c, "build refused: " + e.getMessage()); out.putString("error", String.valueOf(e.getMessage())); }
            }
            else if (method.equals("answer")) {
                if (arg == null) return Answer.get(c);
                Answer.done(c, arg);
            }
            else if (method.equals("say")) Rescue.log(c, "body: " + arg);
            return out;
        } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new RuntimeException(e); }
    }
    @Override public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
        Context c = getContext();
        Rescue.requireBody(c, getCallingPackage());
        java.util.List<String> segs = u.getPathSegments();
        if (segs.isEmpty()) throw new FileNotFoundException("nothing to give");
        File f;
        switch (segs.get(0)) {
            case "deposit": return ParcelFileDescriptor.open(Snapshots.incoming(c, u.getLastPathSegment()),
                ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE);
            case "restore": f = Snapshots.offered(c); break;
            default: f = null;
        }
        if (f == null) throw new FileNotFoundException("nothing to give");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
