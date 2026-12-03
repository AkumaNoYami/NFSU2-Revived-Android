package io.mininxd.nfsu2;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.text.InputType;
import android.util.Log;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import io.mininxd.nfsu2.net.CloudVault;
import io.mininxd.nfsu2.net.CloudVault.Entry;
import io.mininxd.nfsu2.net.CloudVault.VaultException;
import io.mininxd.nfsu2.net.ServerApiClient;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Cloud saves for PLAY ONLINE (nfsu2.xyz passphrase saves, shared with the website).
 *
 * <ul>
 *   <li>Only PLAY ONLINE touches the cloud: before the game starts the saves are reconciled with the server, and
 *       when the launcher comes back after an online session, a changed save goes up. PLAY OFFLINE never does.</li>
 *   <li>Nothing is deleted anywhere: a profile that exists on one side only is kept and copied to the other side.</li>
 *   <li>A save changed on both sides since the last sync (for example played offline meanwhile) is a conflict: the
 *       player picks, and a copy of this device's profiles is kept in the app's files before they are replaced.</li>
 *   <li>Only the profiles are synced ("NFS Underground 2/&lt;NAME&gt;/..."). What the website also keeps in the same
 *       zip (settings.ini and the like) is passed through untouched.</li>
 * </ul>
 */
final class CloudSaves {
    private static final String TAG = "CloudSaves";
    private static final String DIR = "NFS Underground 2";
    private static final String P_PHRASE = "cloud_phrase", P_REV = "cloud_rev", P_HASH = "cloud_hash",
            P_PENDING = "cloud_pending_upload", P_LAST = "cloud_last_sync";
    private static final Pattern COVER = Pattern.compile("^(.+) ((?:DVD|Magazine) [0-9]+)$");
    private static final int MAX_FILE = 4 << 20;
    private static final int KEEP_BACKUPS = 5;

    private CloudSaves() {}

    // ------------------------------------------------------------------------------------------ settings --

    private static SharedPreferences prefs(Context c) { return GameOptions.prefs(c); }

    static boolean hasPhrase(Context c) { return prefs(c).getString(P_PHRASE, null) != null; }

    /** true if the text is a passphrase and was stored (a changed passphrase forgets the last sync) */
    static boolean setPhrase(Context c, String text) {
        String phrase = CloudVault.normalizePhrase(text);
        if (phrase == null) return false;
        SharedPreferences.Editor e = prefs(c).edit();
        if (!phrase.equals(prefs(c).getString(P_PHRASE, null))) e.remove(P_REV).remove(P_HASH).remove(P_LAST);
        e.putString(P_PHRASE, phrase).apply();
        return true;
    }

    static void clear(Context c) {
        prefs(c).edit().remove(P_PHRASE).remove(P_REV).remove(P_HASH).remove(P_PENDING).remove(P_LAST).apply();
    }

    static String summary(Context c) {
        String p = prefs(c).getString(P_PHRASE, null);
        if (p == null) return "Off · set a passphrase (PLAY ONLINE only)";
        long last = prefs(c).getLong(P_LAST, 0);
        return "On · " + p.substring(0, Math.min(p.length(), 13)) + "… · "
                + (last == 0 ? "not synced yet" : "synced " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(last)));
    }

    /** the cloud is the nfsu2.xyz server's (not eahub.eu) */
    static boolean serverHasCloud(Context c) { return ServerApiClient.isWsHost(GameOptions.onlineServer(c)); }

    // ------------------------------------------------------------------------------------------ local files --

    static File saveDir(Context c) {
        File viaRoot = new File(LauncherActivity.gameRoot(c), "AppData/Local/" + DIR);
        if (viaRoot.isDirectory()) return viaRoot;
        File fallback = new File(Environment.getExternalStorageDirectory(), "nfsu2/AppData/Local/" + DIR);
        return fallback.isDirectory() ? fallback : viaRoot;
    }

    private static boolean isCoverFolder(String name) { return COVER.matcher(name).matches(); }

    private static boolean safeName(String s) {
        return !s.isEmpty() && !s.equals(".") && !s.equals("..") && s.indexOf('/') < 0 && s.indexOf('\\') < 0 && s.indexOf('\0') < 0;
    }

    /** the profiles' files: "NFS Underground 2/&lt;profile&gt;/&lt;file&gt;" (no cover shoots, no leftovers) */
    static List<Entry> localProfiles(Context c) {
        List<Entry> out = new ArrayList<>();
        File[] dirs = saveDir(c).listFiles(File::isDirectory);
        if (dirs == null) return out;
        Arrays.sort(dirs);
        for (File d : dirs) {
            if (isCoverFolder(d.getName()) || !safeName(d.getName())) continue;
            File[] files = d.listFiles(File::isFile);
            if (files == null) continue;
            Arrays.sort(files);
            for (File f : files) {
                if (f.getName().endsWith(".incoming") || f.length() > MAX_FILE) continue;
                try { out.add(new Entry(DIR + "/" + d.getName() + "/" + f.getName(), readFile(f), f.lastModified())); }
                catch (IOException e) { Log.w(TAG, "cannot read " + f + ": " + e); }
            }
        }
        return out;
    }

    private static byte[] readFile(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(16, f.length()));
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /** the profile files among a zip's entries (3 path parts, no covers, safe names) */
    private static List<Entry> profilesIn(List<Entry> files) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : files) {
            String[] p = e.name.split("/", -1);
            if (p.length == 3 && p[0].equals(DIR) && safeName(p[1]) && safeName(p[2]) && !isCoverFolder(p[1])
                    && e.data.length <= MAX_FILE && !p[2].endsWith(".incoming")) out.add(e);
        }
        return out;
    }

    private static String hashOf(List<Entry> profiles) { return CloudVault.contentHash(profiles); }

    private static long newest(List<Entry> files) {
        long m = 0;
        for (Entry e : files) m = Math.max(m, e.mtime);
        return m;
    }

    private static List<String> profileNames(List<Entry> profiles) {
        TreeSet<String> names = new TreeSet<>();
        for (Entry e : profiles) names.add(e.name.split("/", -1)[1]);
        return new ArrayList<>(names);
    }

    /** a copy of this device's profiles, kept before cloud saves replace any of them */
    private static void backupLocal(Context c, List<Entry> local) {
        if (local.isEmpty()) return;
        try {
            File dir = new File(c.getFilesDir(), "cloud_backups");
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File zip = new File(dir, new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".zip");
            try (FileOutputStream out = new FileOutputStream(zip)) { out.write(CloudVault.zip(local, "")); }
            File[] all = dir.listFiles((d, n) -> n.endsWith(".zip"));
            if (all != null && all.length > KEEP_BACKUPS) {
                Arrays.sort(all);
                for (int i = 0; i < all.length - KEEP_BACKUPS; i++) //noinspection ResultOfMethodCallIgnored
                    all[i].delete();
            }
        } catch (IOException e) { Log.w(TAG, "backup failed: " + e); }
    }

    /** the cloud's profiles over this device's (a profile only here stays; nothing is deleted) */
    private static void applyRemote(Context c, List<Entry> remoteProfiles) throws IOException {
        File root = saveDir(c);
        for (Entry e : remoteProfiles) {
            String[] p = e.name.split("/", -1);
            File dir = new File(root, p[1]);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
            File target = new File(dir, p[2]), tmp = new File(dir, p[2] + ".cloudtmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(e.data); }
            if (e.mtime > 0) //noinspection ResultOfMethodCallIgnored
                tmp.setLastModified(e.mtime);
            if (target.exists() && !target.delete()) throw new IOException("cannot replace " + target);
            if (!tmp.renameTo(target)) throw new IOException("cannot write " + target);
        }
    }

    // --------------------------------------------------------------------------------------------- the sync --

    /** What a reconcile found. */
    private static final class Outcome {
        String message;                       // what happened, for a short toast ("" for nothing to say)
        String error;                         // set when it failed
        boolean conflict;                     // both sides changed: the player picks
        // for a conflict:
        List<Entry> remoteAll, remoteProfiles, local;
        String remoteRev;
        long remoteSaved;
    }

    private static void remember(Context c, String rev, String hash) {
        prefs(c).edit().putString(P_REV, rev).putString(P_HASH, hash).putLong(P_LAST, System.currentTimeMillis()).apply();
    }

    /** the cloud's version with this device's profiles in it (the cloud's other files and profiles stay as they are) */
    private static List<Entry> mergedForUpload(List<Entry> remoteAll, List<Entry> local) {
        Map<String, Entry> map = new LinkedHashMap<>();
        if (remoteAll != null) for (Entry e : remoteAll) map.put(e.name, e);
        for (Entry e : local) map.put(e.name, e);
        return new ArrayList<>(map.values());
    }

    private static boolean upload(Context c, CloudVault.Api api, CloudVault.Keys keys, List<Entry> remoteAll, String remoteRev,
                                  List<Entry> local) throws VaultException {
        CloudVault.Put put = api.put(CloudVault.close(keys, mergedForUpload(remoteAll, local)), remoteRev);
        if (put.conflict) return false;
        remember(c, put.saved.rev, hashOf(local));
        return true;
    }

    /** after the cloud's profiles came in: profiles that exist on this device only go up too, so both sides end alike */
    private static void settleAfterTake(Context c, CloudVault.Api api, CloudVault.Keys keys, List<Entry> remoteAll,
                                        List<Entry> remoteProfiles, String remoteRev) throws VaultException {
        List<Entry> now = localProfiles(c);
        List<String> onlyHere = profileNames(now);
        onlyHere.removeAll(profileNames(remoteProfiles));
        if (!onlyHere.isEmpty() && upload(c, api, keys, remoteAll, remoteRev, now)) return;
        remember(c, remoteRev, hashOf(now));                          // (or the upload found the cloud changed: next sync looks)
    }

    private static Outcome reconcile(Context c) {
        Outcome o = new Outcome();
        o.message = "";
        try {
            String phrase = prefs(c).getString(P_PHRASE, null);
            if (phrase == null) return o;
            CloudVault.Keys keys = CloudVault.keysOf(phrase);
            CloudVault.Api api = new CloudVault.Api(GameOptions.onlineServer(c), keys.token);
            String storedRev = prefs(c).getString(P_REV, null), storedHash = prefs(c).getString(P_HASH, null);
            List<Entry> local = localProfiles(c);
            String localHash = hashOf(local);
            boolean localChanged = storedHash == null ? !local.isEmpty() : !localHash.equals(storedHash);

            for (int attempt = 0; attempt < 2; attempt++) {
                CloudVault.Got got = api.get(null);
                if (got == null) {                                   // nothing in the cloud yet
                    if (local.isEmpty()) return o;
                    if (upload(c, api, keys, null, null, local)) { o.message = "Cloud saves: uploaded"; return o; }
                    continue;                                        // someone saved just now: look again
                }
                List<Entry> remoteAll = CloudVault.open(keys, got.box);
                List<Entry> remoteProfiles = profilesIn(remoteAll);
                boolean remoteChanged = !got.remote.rev.equals(storedRev);

                if (hashOf(remoteProfiles).equals(localHash)) {      // the same profiles on both sides
                    remember(c, got.remote.rev, localHash);
                    return o;
                }
                if (!remoteChanged && !localChanged) return o;
                if (!remoteChanged) {                                // only this device changed: send it
                    if (upload(c, api, keys, remoteAll, got.remote.rev, local)) { o.message = "Cloud saves: uploaded"; return o; }
                    continue;
                }
                if (!localChanged) {                                 // only the cloud changed: take it
                    backupLocal(c, local);
                    applyRemote(c, remoteProfiles);
                    settleAfterTake(c, api, keys, remoteAll, remoteProfiles, got.remote.rev);
                    o.message = "Cloud saves: updated from the cloud";
                    return o;
                }
                o.conflict = true;                                   // both changed: the player picks
                o.remoteAll = remoteAll; o.remoteProfiles = remoteProfiles; o.local = local;
                o.remoteRev = got.remote.rev; o.remoteSaved = got.remote.saved;
                return o;
            }
            o.error = "the cloud saves changed while syncing, try again";
        } catch (VaultException e) {
            o.error = e.getMessage();
        } catch (IOException e) {
            o.error = "could not write the saves: " + e.getMessage();
        } catch (RuntimeException e) {
            Log.w(TAG, "reconcile failed", e);
            o.error = String.valueOf(e);
        }
        return o;
    }

    /** the player chose: the cloud's profiles (true) or this device's (false) */
    private static Outcome resolve(Context c, Outcome conflict, boolean takeCloud) {
        Outcome o = new Outcome();
        o.message = "";
        try {
            CloudVault.Keys keys = CloudVault.keysOf(prefs(c).getString(P_PHRASE, ""));
            CloudVault.Api api = new CloudVault.Api(GameOptions.onlineServer(c), keys.token);
            if (takeCloud) {
                backupLocal(c, conflict.local);
                applyRemote(c, conflict.remoteProfiles);
                settleAfterTake(c, api, keys, conflict.remoteAll, conflict.remoteProfiles, conflict.remoteRev);
                o.message = "Cloud saves: this device now has the cloud's profiles";
            } else {
                if (upload(c, api, keys, conflict.remoteAll, conflict.remoteRev, conflict.local)) o.message = "Cloud saves: this device's profiles are in the cloud";
                else o.error = "the cloud saves changed while you chose, sync again";
            }
        } catch (VaultException e) {
            o.error = e.getMessage();
        } catch (IOException e) {
            o.error = "could not write the saves: " + e.getMessage();
        }
        return o;
    }

    // ------------------------------------------------------------------------------------------------ UI --

    private static String when(long ms) {
        return ms <= 0 ? "unknown" : DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(ms));
    }

    private static String list(List<String> names) {
        return names.isEmpty() ? "none" : android.text.TextUtils.join(", ", names);
    }

    private interface Then { void run(boolean ok); }

    /** Reconcile in the background behind a progress message, then on the UI thread: ok (true: carry on). */
    private static void runSync(Activity a, String title, Then then) {
        AlertDialog progress = new AlertDialog.Builder(a).setTitle(title).setMessage("Syncing cloud saves…").setCancelable(false).create();
        progress.show();
        new Thread(() -> {
            Outcome o = reconcile(a);
            a.runOnUiThread(() -> {
                try { progress.dismiss(); } catch (Throwable ignored) {}
                handle(a, o, then);
            });
        }, "CloudSync").start();
    }

    private static void handle(Activity a, Outcome o, Then then) {
        if (o.conflict) { askConflict(a, o, then); return; }
        if (o.error != null) {
            Log.w(TAG, "cloud sync failed: " + o.error);
            new AlertDialog.Builder(a).setTitle("Cloud saves")
                    .setMessage("Could not sync: " + o.error + "\n\nPlay anyway? Your saves on this device are untouched.")
                    .setPositiveButton("Play anyway", (d, w) -> then.run(true))
                    .setNegativeButton("Cancel", (d, w) -> then.run(false)).show();
            return;
        }
        if (!o.message.isEmpty()) Toast.makeText(a, o.message, Toast.LENGTH_SHORT).show();
        then.run(true);
    }

    private static void askConflict(Activity a, Outcome o, Then then) {
        String text = "Your saves changed on this device and in the cloud since the last sync (for example, you played offline).\n\n"
                + "Cloud: saved " + when(o.remoteSaved) + "\nProfiles: " + list(profileNames(o.remoteProfiles)) + "\n\n"
                + "This device: changed " + when(newest(o.local)) + "\nProfiles: " + list(profileNames(o.local)) + "\n\n"
                + "A copy of this device's profiles is kept before anything is replaced. Profiles that exist on one side only are kept.";
        new AlertDialog.Builder(a).setTitle("Which saves do you want?").setMessage(text).setCancelable(false)
                .setPositiveButton("Use the cloud's", (d, w) -> finishResolve(a, o, true, then))
                .setNeutralButton("Use this device's", (d, w) -> finishResolve(a, o, false, then))
                .setNegativeButton("Cancel", (d, w) -> then.run(false)).show();
    }

    private static void finishResolve(Activity a, Outcome conflict, boolean takeCloud, Then then) {
        AlertDialog progress = new AlertDialog.Builder(a).setTitle("Cloud saves").setMessage("Working…").setCancelable(false).create();
        progress.show();
        new Thread(() -> {
            Outcome o = resolve(a, conflict, takeCloud);
            a.runOnUiThread(() -> {
                try { progress.dismiss(); } catch (Throwable ignored) {}
                handle(a, o, then);
            });
        }, "CloudResolve").start();
    }

    /**
     * PLAY ONLINE: reconcile with the cloud, then carry on to the game. With no passphrase, or on a server with no
     * cloud saves, it carries on at once.
     */
    static void beforePlay(Activity a, Runnable proceed) {
        if (!hasPhrase(a) || !serverHasCloud(a)) { proceed.run(); return; }
        runSync(a, "Cloud saves", ok -> {
            if (!ok) return;
            prefs(a).edit().putBoolean(P_PENDING, true).apply();      // send what this session changes when the launcher is back
            proceed.run();
        });
    }

    /** Launcher back in front: a session that was started online sends its changes up. */
    static void afterPlay(Activity a) {
        if (!prefs(a).getBoolean(P_PENDING, false) || !hasPhrase(a)) return;
        prefs(a).edit().putBoolean(P_PENDING, false).apply();
        new Thread(() -> {
            Outcome o = reconcile(a);
            a.runOnUiThread(() -> {
                if (a.isFinishing()) return;
                if (o.conflict) askConflict(a, o, ok -> {});
                else if (o.error != null) Toast.makeText(a, "Cloud saves not synced: " + o.error, Toast.LENGTH_LONG).show();
                else if (!o.message.isEmpty()) Toast.makeText(a, o.message, Toast.LENGTH_SHORT).show();
            });
        }, "CloudSyncAfter").start();
    }

    /** The launcher's "Cloud saves" row. */
    static void showSettings(Activity a, Runnable changed) {
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * a.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        TextView info = new TextView(a);
        info.setText("Your saves follow you between this device and nfsu2.xyz in the browser. They sync only when you press "
                + "PLAY ONLINE (before the game starts, and when you are back). PLAY OFFLINE never touches the cloud.\n\n"
                + "Make your passphrase on the website (Saves, Enable cloud saving): nfsu2-xyz- and 8 words.\n\n"
                + "Now: " + summary(a));
        box.addView(info);
        EditText input = new EditText(a);
        input.setHint("nfsu2-xyz-word-word-… (leave empty to keep the current one)");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setSingleLine(false);
        box.addView(input);
        new AlertDialog.Builder(a).setTitle("Cloud saves (online only)").setView(box)
                .setPositiveButton("Save & sync now", (d, w) -> {
                    String typed = input.getText().toString().trim();
                    if (!typed.isEmpty() && !setPhrase(a, typed)) {
                        Toast.makeText(a, "That is not a passphrase: it has " + CloudVault.PHRASE_WORDS + " words after nfsu2-xyz.", Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (!hasPhrase(a)) { Toast.makeText(a, "Type your passphrase first.", Toast.LENGTH_SHORT).show(); return; }
                    if (!serverHasCloud(a)) {
                        Toast.makeText(a, "Set the Online Server to nfsu2.xyz first: only it keeps cloud saves.", Toast.LENGTH_LONG).show();
                        changed.run();
                        return;
                    }
                    runSync(a, "Cloud saves", ok -> changed.run());
                })
                .setNeutralButton("Remove", (d, w) -> { clear(a); changed.run(); })
                .setNegativeButton("Close", null).show();
    }
}
