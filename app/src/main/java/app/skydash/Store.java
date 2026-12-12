package app.skydash;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;

/**
 * Which dashboard version runs, and where it lives.
 *
 *   built-in   the copy inside the app (assets/dashboard.html)
 *   current    the newest downloaded version that has started properly
 *   trial      a new download that hasn't yet said "I'm running" (see MainActivity.Bridge.ready)
 *
 * A trial that doesn't report in within 2 minutes, or that fails to start twice, is rolled back and skipped.
 */
final class Store {
    private static final String ASSET = "dashboard.html";
    private final Context ctx;
    private final SharedPreferences p;
    private final File dir;
    private int bundled = -2;

    Store(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.p = this.ctx.getSharedPreferences("updates", Context.MODE_PRIVATE);
        this.dir = new File(this.ctx.getFilesDir(), "versions");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
    }

    File fileFor(int v) { return new File(dir, v + ".html"); }

    synchronized int bundledVersion() {
        if (bundled == -2) {
            try (InputStream in = ctx.getAssets().open(ASSET)) { bundled = UpdateLogic.versionInHtml(readAll(in)); }
            catch (IOException e) { bundled = -1; }
        }
        return bundled;
    }
    synchronized int current() { return p.getInt("current", -1); }
    synchronized int trial() { return p.getInt("trial", -1); }

    /** The version the next page load shows. */
    synchronized int active() {
        int t = trial();
        if (t > 0 && fileFor(t).exists()) return t;
        int c = current();
        return c > bundledVersion() && fileFor(c).exists() ? c : bundledVersion();
    }

    /** The page itself: a downloaded version, or the built-in one. */
    synchronized InputStream open() throws IOException {
        int v = active();
        File f = fileFor(v);
        if (v != bundledVersion() && f.exists()) return new java.io.FileInputStream(f);
        return ctx.getAssets().open(ASSET);
    }

    /** A verified download: save it and run it on trial. */
    synchronized void addTrial(int v, byte[] html) throws IOException {
        File tmp = new File(dir, v + ".html.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(html); out.getFD().sync(); }
        if (!tmp.renameTo(fileFor(v))) throw new IOException("couldn't save the update");
        p.edit().putInt("trial", v).putInt("trialStarts", 0).apply();
    }

    /** Each app start while a trial is waiting; two failed starts and it's rolled back. */
    synchronized boolean countTrialStart() {
        int t = trial();
        if (t <= 0) return false;
        int n = p.getInt("trialStarts", 0) + 1;
        p.edit().putInt("trialStarts", n).apply();
        if (n > 2) { rollback(t); return true; }
        return false;
    }

    /** The page said it's running (APP_VERSION v). */
    synchronized void confirm(int v) {
        if (v != trial()) return;
        p.edit().putInt("current", v).remove("trial").remove("trialStarts").remove("rolledBack").apply();
        // keep this one and the one before it
        int keep = previousOf(v);
        File[] all = dir.listFiles();
        if (all != null) for (File f : all) {
            String n = f.getName();
            if (!n.endsWith(".html")) continue;
            try { int fv = Integer.parseInt(n.replace(".html", "")); if (fv < v && fv != keep) //noinspection ResultOfMethodCallIgnored
                f.delete(); }
            catch (NumberFormatException ignored) { }
        }
    }
    private int previousOf(int v) {
        int best = -1;
        File[] all = dir.listFiles();
        if (all != null) for (File f : all) {
            try { int fv = Integer.parseInt(f.getName().replace(".html", "")); if (fv < v && fv > best) best = fv; }
            catch (NumberFormatException ignored) { }
        }
        return best;
    }

    synchronized void rollback(int v) {
        Set<String> bad = new HashSet<>(p.getStringSet("bad", new HashSet<>()));
        bad.add(String.valueOf(v));
        p.edit().remove("trial").remove("trialStarts").putStringSet("bad", bad).putInt("rolledBack", v).apply();
        //noinspection ResultOfMethodCallIgnored
        fileFor(v).delete();
    }
    synchronized boolean isBad(int v) { return p.getStringSet("bad", new HashSet<>()).contains(String.valueOf(v)); }

    // ----- what Settings → App & updates shows -----
    synchronized void noteCheck(int latest, String error) {
        SharedPreferences.Editor e = p.edit().putLong("lastCheck", System.currentTimeMillis());
        if (latest > 0) e.putInt("latest", latest);
        if (error == null) e.remove("error"); else e.putString("error", error);
        e.apply();
    }
    synchronized String statusJson(String shell, String source, boolean checking) {
        return "{\"shell\":" + q(shell) + ",\"source\":" + q(source) + ",\"lastCheck\":" + p.getLong("lastCheck", 0)
            + ",\"latest\":" + p.getInt("latest", 0) + ",\"running\":" + active() + ",\"trial\":" + trial()
            + ",\"rolledBack\":" + p.getInt("rolledBack", 0) + ",\"checking\":" + checking
            + ",\"error\":" + (p.contains("error") ? q(p.getString("error", "")) : "null") + "}";
    }
    private static String q(String s) {
        return s == null ? "null" : "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
