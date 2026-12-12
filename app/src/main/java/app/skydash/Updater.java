package app.skydash;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** One update check: read the manifest, download a newer dashboard, check it's yours, hand it to Store as a trial. */
final class Updater {
    interface Done { void found(int version); void finished(); }

    private static final int MAX_BYTES = 40 * 1024 * 1024;
    private final Store store;
    private final String manifestUrl, publicKey;

    Updater(Store store, String manifestUrl, String publicKey) {
        this.store = store; this.manifestUrl = manifestUrl; this.publicKey = publicKey;
    }

    /** Runs on a background thread. */
    void check(Done done) {
        try {
            if (manifestUrl == null || !manifestUrl.startsWith("https://")) throw new IllegalStateException("no https update address in update_config.xml");
            UpdateLogic.Manifest m = UpdateLogic.parseManifest(new String(get(manifestUrl + "?t=" + System.currentTimeMillis()), StandardCharsets.UTF_8));
            int running = Math.max(store.active(), store.current());
            if (m.version <= running || store.isBad(m.version) || m.version == store.trial()) {
                store.noteCheck(m.version, null);
            } else {
                byte[] html = get(UpdateLogic.fileUrl(manifestUrl, m.file));
                if (!UpdateLogic.verify(html, m, publicKey)) throw new SecurityException("v" + m.version + " failed the signature check, so it wasn't installed");
                if (UpdateLogic.versionInHtml(html) != m.version) throw new IllegalStateException("v" + m.version + " has the wrong version inside the file");
                store.addTrial(m.version, html);
                store.noteCheck(m.version, null);
                done.found(m.version);
            }
        } catch (Exception e) {
            store.noteCheck(0, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            done.finished();
        }
    }

    private static byte[] get(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(true);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("update server said HTTP " + code);
            if (c.getContentLengthLong() > MAX_BYTES) throw new IOException("update is too large");
            try (InputStream in = c.getInputStream()) {
                byte[] b = Store.readAll(in);
                if (b.length > MAX_BYTES) throw new IOException("update is too large");
                return b;
            }
        } finally {
            c.disconnect();
        }
    }
}
