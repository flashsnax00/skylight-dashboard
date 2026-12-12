package app.skydash;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The parts of updating that don't need Android: reading the manifest, and checking a download
 * is exactly what was published and signed with your private key. Plain Java so it can be tested anywhere.
 *
 * manifest.json (written by tools/release.py):
 *   { "version": 82, "file": "dashboard-82.html", "sha256": "<hex>", "size": 4900000,
 *     "sig": "<base64 ECDSA P-256 / SHA-256 signature of the file's bytes>", "notes": "...", "published": "..." }
 */
public final class UpdateLogic {
    private UpdateLogic() {}

    public static final class Manifest {
        public final int version;
        public final String file, sha256, sig, notes;
        public final long size;
        Manifest(int version, String file, String sha256, String sig, String notes, long size) {
            this.version = version; this.file = file; this.sha256 = sha256; this.sig = sig; this.notes = notes; this.size = size;
        }
    }

    /** The manifest is a small flat JSON object that we write ourselves, so a few patterns are enough. */
    public static Manifest parseManifest(String json) {
        int version = (int) number(json, "version", -1);
        String file = string(json, "file"), sha = string(json, "sha256"), sig = string(json, "sig");
        if (version <= 0 || file == null || sha == null || sig == null) throw new IllegalArgumentException("manifest is missing version, file, sha256 or sig");
        if (!file.matches("[A-Za-z0-9._-]+\\.html")) throw new IllegalArgumentException("manifest names an unexpected file: " + file);
        if (!sha.matches("[0-9a-fA-F]{64}")) throw new IllegalArgumentException("manifest sha256 isn't a SHA-256 hash");
        String notes = string(json, "notes");
        return new Manifest(version, file, sha.toLowerCase(), sig, notes == null ? "" : notes, number(json, "size", -1));
    }

    private static String string(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? m.group(1).replace("\\\"", "\"").replace("\\/", "/").replace("\\\\", "\\") : null;
    }
    private static long number(String json, String key, long fallback) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : fallback;
    }

    /** The dashboard file sits next to manifest.json. Only https is allowed. */
    public static String fileUrl(String manifestUrl, String file) {
        URI u = URI.create(manifestUrl).resolve(file);
        if (!"https".equalsIgnoreCase(u.getScheme())) throw new IllegalArgumentException("updates must come over https");
        return u.toString();
    }

    public static String sha256Hex(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /** True only if the bytes match the manifest's hash AND the signature checks out against your public key. */
    public static boolean verify(byte[] data, Manifest m, String publicKeyB64) throws Exception {
        if (publicKeyB64 == null || publicKeyB64.trim().isEmpty() || publicKeyB64.contains("PASTE")) throw new IllegalStateException("no signing key in update_config.xml");
        if (!sha256Hex(data).equals(m.sha256)) return false;
        PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyB64.trim())));
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initVerify(key);
        s.update(data);
        return s.verify(Base64.getDecoder().decode(m.sig));
    }

    /** The version a dashboard file says it is (const APP_VERSION = 82;), or -1. */
    public static int versionInHtml(byte[] html) {
        String head = new String(html, StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("const APP_VERSION = (\\d+);").matcher(head);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }
}
