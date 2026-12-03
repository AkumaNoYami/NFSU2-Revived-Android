package io.mininxd.nfsu2.net;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * nfsu2.xyz passphrase saves ("cloud saves"), the same format the website uses (web/src/app/vault.ts, MIT):
 *
 * <ul>
 *   <li>passphrase: "nfsu2-xyz-" and 8 words; PBKDF2-SHA-256 (100,000 rounds, a fixed salt) of it gives 64 bytes:
 *       an AES-256-GCM key (first 32) and the token the server keeps the saves under (last 32, base64url);</li>
 *   <li>what is stored: a zip of the save folder, deflated (raw), then sealed: version byte 1, a 12-byte IV and the
 *       AES-GCM ciphertext with its tag (additional data: the same string as the salt);</li>
 *   <li>server: /vault, "Authorization: Bearer token", GET (If-None-Match: rev), PUT (If-Match: rev, or
 *       If-None-Match: * for a new passphrase); the ETag is the rev, X-Vault-Saved the time it was saved.</li>
 * </ul>
 *
 * Pure Java (no Android classes) so it can be tested on any JVM against the website's own code.
 */
public final class CloudVault {
    private CloudVault() {}

    public static final String PREFIX = "nfsu2-xyz";
    public static final int PHRASE_WORDS = 8;
    public static final int KDF_ROUNDS = 100_000;
    public static final int MAX_BOX = 256 << 10;                 // what the server takes
    public static final long MAX_PLAIN = 256L << 20;             // the most a zip may inflate to
    private static final String SALT = "nfsu2-xyz keyphrase saves v1";
    private static final String AAD = "nfsu2-xyz keyphrase saves v1";
    /** The zip comment every version of the website's page sends: a page that asks before it sends fewer profiles. */
    public static final String GUARDED = "nfsu2 cloud saves: sent by a page that asks before it sends fewer profiles";

    public static final class VaultException extends Exception {
        public final int status;                                 // HTTP status, 0 for none
        public VaultException(String message) { this(message, 0, null); }
        public VaultException(String message, int status, Throwable cause) { super(message, cause); this.status = status; }
    }

    // ------------------------------------------------------------------------------------------ passphrase --

    /** A passphrase as typed or pasted (any case, any separators, the prefix optional), or null if it is not 8 words. */
    public static String normalizePhrase(String text) {
        if (text == null) return null;
        List<String> words = new ArrayList<>();
        for (String w : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) if (!w.isEmpty()) words.add(w);
        if (words.size() >= 2 && words.get(0).equals("nfsu2") && words.get(1).equals("xyz")) {
            words.remove(0); words.remove(0);
        }
        if (words.size() != PHRASE_WORDS) return null;
        StringBuilder sb = new StringBuilder(PREFIX);
        for (String w : words) sb.append('-').append(w);
        return sb.toString();
    }

    public static final class Keys {
        final byte[] key;
        public final String token;
        Keys(byte[] key, String token) { this.key = key; this.token = token; }
    }

    public static Keys keysOf(String phrase) throws VaultException {
        try {
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            // the phrase is plain ASCII, so its UTF-8 bytes (what the website feeds PBKDF2) are its chars
            byte[] bits = f.generateSecret(new PBEKeySpec(phrase.toCharArray(),
                    SALT.getBytes(StandardCharsets.UTF_8), KDF_ROUNDS, 512)).getEncoded();
            byte[] key = new byte[32], tok = new byte[32];
            System.arraycopy(bits, 0, key, 0, 32);
            System.arraycopy(bits, 32, tok, 0, 32);
            return new Keys(key, base64url(tok));
        } catch (GeneralSecurityException e) {
            throw new VaultException("key derivation is not available on this device: " + e.getMessage(), 0, e);
        }
    }

    static String base64url(byte[] b) {
        final String a = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (; i + 2 < b.length; i += 3) {
            int v = (b[i] & 255) << 16 | (b[i + 1] & 255) << 8 | (b[i + 2] & 255);
            sb.append(a.charAt(v >> 18 & 63)).append(a.charAt(v >> 12 & 63)).append(a.charAt(v >> 6 & 63)).append(a.charAt(v & 63));
        }
        if (b.length - i == 1) {
            int v = (b[i] & 255) << 16;
            sb.append(a.charAt(v >> 18 & 63)).append(a.charAt(v >> 12 & 63));
        } else if (b.length - i == 2) {
            int v = (b[i] & 255) << 16 | (b[i + 1] & 255) << 8;
            sb.append(a.charAt(v >> 18 & 63)).append(a.charAt(v >> 12 & 63)).append(a.charAt(v >> 6 & 63));
        }
        return sb.toString();
    }

    // ----------------------------------------------------------------------------------------------- seal --

    public static byte[] seal(Keys k, byte[] plain) throws VaultException {
        try {
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(k.key, "AES"), new GCMParameterSpec(128, iv));
            c.updateAAD(AAD.getBytes(StandardCharsets.UTF_8));
            byte[] ct = c.doFinal(plain);
            byte[] out = new byte[13 + ct.length];
            out[0] = 1;
            System.arraycopy(iv, 0, out, 1, 12);
            System.arraycopy(ct, 0, out, 13, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new VaultException("could not seal the saves: " + e.getMessage(), 0, e);
        }
    }

    public static byte[] unseal(Keys k, byte[] box) throws VaultException {
        if (box == null || box.length < 13 + 16 || box[0] != 1)
            throw new VaultException("what the server holds for this passphrase is not a passphrase's saves");
        try {
            byte[] iv = new byte[12];
            System.arraycopy(box, 1, iv, 0, 12);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k.key, "AES"), new GCMParameterSpec(128, iv));
            c.updateAAD(AAD.getBytes(StandardCharsets.UTF_8));
            return c.doFinal(box, 13, box.length - 13);
        } catch (GeneralSecurityException e) {
            throw new VaultException("these saves do not open with this passphrase");
        }
    }

    // ------------------------------------------------------------------------------------------- pack, zip --

    /** raw deflate (what CompressionStream('deflate-raw') makes) */
    public static byte[] deflate(byte[] zip) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Deflater d = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        try (DeflaterOutputStream z = new DeflaterOutputStream(out, d)) { z.write(zip); }
        d.end();
        return out.toByteArray();
    }

    public static byte[] inflate(byte[] packed) throws VaultException {
        Inflater inf = new Inflater(true);
        try (InflaterInputStream in = new InflaterInputStream(new ByteArrayInputStream(packed), inf)) {
            return readAll(in, MAX_PLAIN);
        } catch (IOException e) {
            throw new VaultException("these saves are damaged (" + e.getMessage() + ")", 0, e);
        } finally {
            inf.end();
        }
    }

    public static final class Entry {
        public final String name;
        public final byte[] data;
        public final long mtime;                                  // ms, 0 when unknown
        public Entry(String name, byte[] data, long mtime) { this.name = name; this.data = data; this.mtime = mtime; }
    }

    private static byte[] readAll(InputStream in, long max) throws IOException, VaultException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        long n = 0;
        int r;
        while ((r = in.read(buf)) > 0) {
            n += r;
            if (n > max) throw new VaultException("these saves are larger than a passphrase keeps");
            out.write(buf, 0, r);
        }
        return out.toByteArray();
    }

    public static List<Entry> unzip(byte[] zip) throws VaultException {
        List<Entry> out = new ArrayList<>();
        long total = 0;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName();
                // a name that climbs out of the save folder is never taken
                if (name.startsWith("/") || name.contains("..") || name.contains("\\"))
                    throw new VaultException("these saves hold a file with an unsafe name");
                byte[] data = readAll(in, MAX_PLAIN - total);
                total += data.length;
                out.add(new Entry(name, data, e.getTime() < 0 ? 0 : e.getTime()));
            }
        } catch (IOException e) {
            throw new VaultException("these saves are damaged (" + e.getMessage() + ")", 0, e);
        }
        return out;
    }

    public static byte[] zip(List<Entry> entries, String comment) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            if (comment != null && !comment.isEmpty()) z.setComment(comment);
            for (Entry e : entries) {
                ZipEntry ze = new ZipEntry(e.name);
                if (e.mtime > 0) ze.setTime(e.mtime);
                z.putNextEntry(ze);
                z.write(e.data);
                z.closeEntry();
            }
        }
        return out.toByteArray();
    }

    /** What the files hold, whatever their times: SHA-256 over their paths and bytes, in path order (as the website). */
    public static String contentHash(List<Entry> files) {
        try {
            List<Entry> sorted = new ArrayList<>(files);
            Collections.sort(sorted, (a, b) -> a.name.compareTo(b.name));
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Entry f : sorted) {
                byte[] name = f.name.getBytes(StandardCharsets.UTF_8);
                md.update(new byte[]{(byte) (name.length >> 24), (byte) (name.length >> 16), (byte) (name.length >> 8), (byte) name.length,
                        (byte) (f.data.length >> 24), (byte) (f.data.length >> 16), (byte) (f.data.length >> 8), (byte) f.data.length});
                md.update(name);
                md.update(f.data);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b & 255));
            return sb.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** the plain zip inside a sealed box */
    public static List<Entry> open(Keys k, byte[] box) throws VaultException {
        return unzip(inflate(unseal(k, box)));
    }

    /** the sealed box for these files (zip, deflated, sealed) */
    public static byte[] close(Keys k, List<Entry> files) throws VaultException {
        try {
            byte[] box = seal(k, deflate(zip(files, GUARDED)));
            if (box.length > MAX_BOX) throw new VaultException("these saves are larger than the server takes");
            return box;
        } catch (IOException e) {
            throw new VaultException("could not pack the saves: " + e.getMessage(), 0, e);
        }
    }

    // --------------------------------------------------------------------------------------------- server --

    /** A version on the server: rev (the ETag), when it was saved (ms), when the copy of an earlier day was (0: none). */
    public static final class Remote {
        public final String rev;
        public final long saved;
        public final long earlier;
        Remote(String rev, long saved, long earlier) { this.rev = rev; this.saved = saved; this.earlier = earlier; }
    }

    public static final class Got {
        public final byte[] box;                                  // null when the server still has the rev we sent
        public final Remote remote;
        Got(byte[] box, Remote remote) { this.box = box; this.remote = remote; }
    }

    public static final class Put {
        public final Remote saved;                                // set when the put went through
        public final boolean conflict;                            // the server has another version than rev
        Put(Remote saved, boolean conflict) { this.saved = saved; this.conflict = conflict; }
    }

    /** /vault of one passphrase's token on a server ("nfsu2.xyz" or "https://nfsu2.xyz"). */
    public static final class Api {
        private final String base, token;

        public Api(String host, String token) {
            String h = host.trim();
            if (h.endsWith("/")) h = h.substring(0, h.length() - 1);
            this.base = h.startsWith("http://") || h.startsWith("https://") ? h : "https://" + h;
            this.token = token;
        }

        private HttpURLConnection open(String method, String query) throws IOException {
            HttpURLConnection c = (HttpURLConnection) new URL(base + "/vault" + query).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(10_000);
            c.setReadTimeout(30_000);
            c.setUseCaches(false);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", "NFSU2-Revived-Android");
            c.setRequestProperty("Authorization", "Bearer " + token);
            c.setRequestProperty("Cache-Control", "no-store");
            return c;
        }

        private static Remote remoteOf(HttpURLConnection c) {
            String rev = c.getHeaderField("ETag");
            long saved = parse(c.getHeaderField("X-Vault-Saved"));
            String e = c.getHeaderField("X-Vault-Earlier");
            return rev != null && saved != 0 ? new Remote(rev, saved, e == null ? 0 : parse(e)) : null;
        }

        private static long parse(String s) { try { return s == null ? 0 : Long.parseLong(s.trim()); } catch (NumberFormatException e) { return 0; } }

        private static VaultException failure(int status) {
            String m = status == 429 ? "the server asks this address to wait a minute (too many requests)"
                    : status == 507 ? "the server has no room for more saves now"
                    : status == 503 ? "the server takes no more new cloud saves for now: try again in an hour"
                    : status == 413 ? "these saves are larger than the server takes"
                    : status == 404 ? "this server keeps no cloud saves"
                    : "the server answered " + status;
            return new VaultException(m, status, null);
        }

        /** The current version; null when there is none; a Got with no box when it is still `rev`. */
        public Got get(String rev) throws VaultException {
            HttpURLConnection c = null;
            try {
                c = open("GET", "");
                if (rev != null) c.setRequestProperty("If-None-Match", rev);
                int code = c.getResponseCode();
                if (code == 404) return null;
                Remote r = remoteOf(c);
                if (code == 304) {
                    if (r == null) throw new VaultException("the server's answer is incomplete");
                    return new Got(null, r);
                }
                if (code < 200 || code >= 300) throw failure(code);
                if (r == null) throw new VaultException("the server's answer is incomplete");
                try (InputStream in = c.getInputStream()) { return new Got(readAll(in, MAX_BOX + 1024), r); }
            } catch (IOException e) {
                throw new VaultException("no connection to the server (" + e.getMessage() + ")", 0, e);
            } finally {
                if (c != null) c.disconnect();
            }
        }

        /** Saved over `rev` (null: as a new passphrase), or what is there instead. */
        public Put put(byte[] box, String rev) throws VaultException {
            HttpURLConnection c = null;
            try {
                c = open("PUT", "");
                if (rev != null) c.setRequestProperty("If-Match", rev); else c.setRequestProperty("If-None-Match", "*");
                c.setRequestProperty("Content-Type", "application/octet-stream");
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(box.length);
                try (OutputStream out = c.getOutputStream()) { out.write(box); }
                int code = c.getResponseCode();
                if (code == 412) return new Put(null, true);
                if (code < 200 || code >= 300) throw failure(code);
                Remote r = remoteOf(c);
                if (r == null) throw new VaultException("the server's answer is incomplete");
                return new Put(r, false);
            } catch (IOException e) {
                throw new VaultException("no connection to the server (" + e.getMessage() + ")", 0, e);
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }
}
