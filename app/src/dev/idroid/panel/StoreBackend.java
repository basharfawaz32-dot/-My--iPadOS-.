// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * What the App Store inside iPadOS (guest/appstore) asks the bridge for (BridgeServer, over
 * 127.0.0.1): the listings, from Apple's public iTunes Search API merged with the catalog
 * (store/catalog.json), and the installs. GET picks by itself: an unencrypted IPA goes into
 * iPadOS (Installer); otherwise the app is the Android one: a stub app on the Home Screen
 * (bridge-stub) that opens it, and the APK or the Play Store page behind it.
 */
public final class StoreBackend {
    private static final String TAG = "iDroidStore";
    /** The repository whose store/catalog.json is read; the build puts the building repository here. */
    static final String REPO = "tiann/iDroid";
    private static final String RESULT = "dev.idroid.panel.STORE_RESULT";
    private static final String PREFS = "store";
    private static final long FEATURED_TTL = 10 * 60 * 1000L;

    private static final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "idstore");
        t.setDaemon(true);
        return t;
    });
    private static final Map<String, Task> tasks = new ConcurrentHashMap<>();
    private static boolean receiverReady;
    private static String featuredJson;
    private static long featuredAt;

    private static final class Task {
        volatile String state = "busy";   // busy | done | external | error
        volatile float progress = 0f;
        volatile String message = "";
    }

    private StoreBackend() { }

    /** The answer for one request of the store app, as JSON. Never throws. */
    public static String handle(Context context, String path, Map<String, String> q) {
        Context c = context.getApplicationContext();
        try {
            switch (path) {
                case "/ping": return new JSONObject().put("ok", true).toString();
                case "/featured": return featured(c);
                case "/search": return search(c, q.get("q"));
                case "/install": return install(c, q.get("bundle"), q.get("name"), q.get("icon"));
                case "/status": return status(c, q.get("bundle"));
                default: return error("not found");
            }
        } catch (Exception e) {
            Log.w(TAG, path + " failed", e);
            return error(String.valueOf(e.getMessage()));
        }
    }

    private static String error(String message) {
        try { return new JSONObject().put("ok", false).put("error", message).toString(); }
        catch (JSONException e) { return "{\"ok\":false}"; }
    }

    // ---- listings ----

    private static final Object featuredLock = new Object();

    // Not synchronized on the class: the helpers it starts read the catalog (also synchronized),
    // and would wait for the lock it holds while it waits for them.
    private static String featured(Context c) throws Exception {
        long now = System.currentTimeMillis();
        synchronized (featuredLock) {
            if (featuredJson != null && now - featuredAt < FEATURED_TTL) return withStates(c, featuredJson);
        }
        List<StoreCatalog.App> catalog = catalog(c);
        List<Future<JSONObject>> lookups = new ArrayList<>();
        for (StoreCatalog.App a : catalog) lookups.add(pool.submit(() -> listing(c, a)));
        JSONArray today = new JSONArray();
        for (Future<JSONObject> f : lookups) today.put(f.get());
        List<Future<JSONArray>> games = new ArrayList<>(), apps = new ArrayList<>();
        for (String t : new String[]{"games", "action game", "puzzle game", "racing game", "strategy game"})
            games.add(pool.submit(() -> itunes(catalog, t, 100, "Game")));
        for (String t : new String[]{"social", "productivity", "photo video", "music", "education", "utilities"})
            apps.add(pool.submit(() -> itunes(catalog, t, 60, null)));
        JSONObject sections = new JSONObject().put("today", today)
                .put("games", merge(games, 150)).put("apps", merge(apps, 150));
        String json = new JSONObject().put("ok", true).put("sections", sections).toString();
        synchronized (featuredLock) {
            featuredJson = json;
            featuredAt = now;
        }
        return withStates(c, json);
    }

    /** The lists joined, one entry for each app, taken in turn from each so that the first rows are varied. */
    private static JSONArray merge(List<Future<JSONArray>> lists, int max) throws Exception {
        List<JSONArray> all = new ArrayList<>();
        for (Future<JSONArray> f : lists) all.add(f.get());
        java.util.Set<String> seen = new java.util.HashSet<>();
        JSONArray out = new JSONArray();
        for (int i = 0; out.length() < max; i++) {
            boolean any = false;
            for (JSONArray a : all) {
                if (i >= a.length()) continue;
                any = true;
                JSONObject o = a.getJSONObject(i);
                if (seen.add(o.optString("bundle")) && out.length() < max) out.put(o);
            }
            if (!any) break;
        }
        return out;
    }

    /** Arabic names of well-known apps, as the store lists them. */
    private static final String[][] ALIASES = {
        {"واتساب", "whatsapp"}, {"واتس اب", "whatsapp"}, {"ديسكورد", "discord"}, {"دسكورد", "discord"},
        {"يوتيوب", "youtube"}, {"انستقرام", "instagram"}, {"انستغرام", "instagram"}, {"سناب شات", "snapchat"},
        {"سناب", "snapchat"}, {"تيك توك", "tiktok"}, {"تويتر", "x"}, {"فيسبوك", "facebook"}, {"ماسنجر", "messenger"},
        {"تيليجرام", "telegram"}, {"تلقرام", "telegram"}, {"تلغرام", "telegram"}, {"روبلوكس", "roblox"},
        {"سبوتيفاي", "spotify"}, {"انغامي", "anghami"}, {"نتفلكس", "netflix"}, {"شاهد", "shahid"},
        {"قوقل", "google"}, {"جوجل", "google"}, {"جيميل", "gmail"}, {"خرائط", "maps"}, {"ترجمة", "translate"},
        {"جمنيني", "gemini"}, {"شات جي بي تي", "chatgpt"}, {"زوم", "zoom"}, {"تيمز", "teams"}, {"اوبر", "uber"},
        {"كريم", "careem"}, {"نون", "noon"}, {"امازون", "amazon"}, {"ببجي", "pubg"}, {"فورتنايت", "fortnite"},
        {"ماين كرافت", "minecraft"}, {"كاميرا", "camera"}, {"قران", "quran"}, {"القران", "quran"}, {"صلاة", "prayer"},
        {"بنك", "bank"}, {"ألعاب", "games"}, {"العاب", "games"}, {"لعبة", "game"}, {"تطبيقات", "apps"},
    };

    private static String latin(String term) {
        String t = term.trim();
        for (String[] a : ALIASES)
            if (t.contains(a[0])) return t.replace(a[0], a[1]);
        return t;
    }

    private static String search(Context c, String term) throws Exception {
        if (term == null || term.trim().isEmpty()) return new JSONObject().put("ok", true).put("apps", new JSONArray()).toString();
        List<StoreCatalog.App> catalog = catalog(c);
        String mapped = latin(term);
        JSONArray found = itunes(catalog, mapped, 25, null);
        if (!mapped.equals(term.trim())) {   // an Arabic name: also as it was typed
            try {
                JSONArray more = itunes(catalog, term.trim(), 10, null);
                for (int i = 0; i < more.length(); i++) found.put(more.getJSONObject(i));
            } catch (Exception e) {
                Log.i(TAG, "no results for the term as typed: " + e);
            }
        }
        String lower = mapped.toLowerCase(Locale.ROOT);
        java.util.Set<String> seen = new java.util.HashSet<>();
        JSONArray out = new JSONArray();
        for (StoreCatalog.App a : catalog)   // the catalog's own match first
            if (a.name.toLowerCase(Locale.ROOT).contains(lower) && seen.add(a.bundle != null ? a.bundle : a.id)) out.put(listing(c, a));
        for (int i = 0; i < found.length(); i++) {
            JSONObject o = found.getJSONObject(i);
            if (seen.add(o.optString("bundle"))) out.put(o);
        }
        return withStates(c, new JSONObject().put("ok", true).put("apps", out).toString());
    }

    /** A catalog entry as a listing: Apple's, where its bundle is there, and the catalog's own fields over it. */
    private static JSONObject listing(Context c, StoreCatalog.App a) throws JSONException {
        JSONObject o = null;
        if (a.bundle != null) {
            try {
                JSONArray r = new JSONObject(text(fetch("https://itunes.apple.com/lookup?bundleId="
                        + URLEncoder.encode(a.bundle, "UTF-8") + "&country=" + country(), 8000, 1 << 20)))
                        .getJSONArray("results");
                if (r.length() > 0) o = fromItunes(r.getJSONObject(0));
            } catch (Exception e) {
                Log.i(TAG, "no listing for " + a.bundle + ": " + e);
            }
        }
        if (o == null) {
            o = new JSONObject().put("name", a.name).put("subtitle", "").put("icon", "")
                    .put("rating", 0).put("ratings", 0).put("screenshots", new JSONArray()).put("desc", "");
        }
        o.put("bundle", a.bundle != null ? a.bundle : "catalog." + a.id);
        if (a.name != null) o.put("name", a.name);
        if (a.subtitle != null) o.put("subtitle", a.subtitle);
        if (a.icon != null) o.put("icon", a.icon);
        kind(o, a);
        return o;
    }

    /** What GET will do (kind) and the bundle iPadOS opens afterwards (open: the app's own, or its stub's). */
    private static void kind(JSONObject o, StoreCatalog.App a) throws JSONException {
        o.put("kind", a.ipa != null ? "ipa" : (a.androidPackage != null ? "android" : "none"));
        if (a.ipa == null && a.androidPackage != null)
            o.put("open", stubIdentifier(a.androidPackage));
    }

    private static JSONArray itunes(List<StoreCatalog.App> catalog, String term, int limit, String genreContains) throws Exception {
        String url = "https://itunes.apple.com/search?term=" + URLEncoder.encode(term, "UTF-8")
                + "&media=software&entity=software&limit=" + limit + "&country=" + country();
        JSONArray results = new JSONObject(text(fetch(url, 8000, 4 << 20))).getJSONArray("results");
        JSONArray out = new JSONArray();
        for (int i = 0; i < results.length(); i++) {
            JSONObject r = results.getJSONObject(i);
            if (genreContains != null && !r.optString("primaryGenreName").contains(genreContains)) continue;
            JSONObject o = fromItunes(r);
            o.put("kind", "none");
            for (StoreCatalog.App a : catalog)
                if (a.bundle != null && a.bundle.equals(o.optString("bundle"))) kind(o, a);
            out.put(o);
        }
        return out;
    }

    private static JSONObject fromItunes(JSONObject r) throws JSONException {
        JSONArray shots = r.optJSONArray("ipadScreenshotUrls");
        if (shots == null || shots.length() == 0) shots = r.optJSONArray("screenshotUrls");
        String desc = r.optString("description", "");
        if (desc.length() > 500) desc = desc.substring(0, 500) + "…";
        return new JSONObject()
                .put("bundle", r.optString("bundleId"))
                .put("name", r.optString("trackName"))
                .put("subtitle", r.optString("primaryGenreName"))
                .put("icon", r.optString("artworkUrl512", r.optString("artworkUrl100")))
                .put("rating", r.optDouble("averageUserRating", 0))
                .put("ratings", r.optLong("userRatingCount", 0))
                .put("screenshots", shots != null ? shots : new JSONArray())
                .put("desc", desc);
    }

    private static String country() {
        String cc = Locale.getDefault().getCountry();
        return cc.length() == 2 ? cc.toLowerCase(Locale.ROOT) : "us";
    }

    /** The state of each app (get / busy / installed), put in at every answer: the cached part holds none. */
    private static String withStates(Context c, String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONObject sections = root.optJSONObject("sections");
        List<String> plists = null;
        for (String k : prefs.getAll().keySet())
            if (k.startsWith("installed_")) { plists = guestPlists(c); break; }
        if (sections != null) {
            java.util.Iterator<String> keys = sections.keys();
            while (keys.hasNext()) mark(c, prefs, sections.getJSONArray(keys.next()), plists);
        }
        if (root.has("apps")) mark(c, prefs, root.getJSONArray("apps"), plists);
        return root.toString();
    }

    /** The Info.plists of the apps in iOS's root, as text; null where that cannot be told (no system, not started). */
    private static List<String> guestPlists(Context c) {
        try {
            Device device = Device.current(c);
            if (!device.ios() || !device.installed(c)) return null;
            File root = new File(device.home(c), "root");
            File[] dirs = new File(root, "private/var/containers/Bundle/Application").listFiles();
            if (dirs == null) return null;
            File[] waiting = new InstallJobs(device.home(c)).inbox.listFiles();
            if (waiting != null) for (File w : waiting)
                if (!w.getName().startsWith(".")) return null;   // an install is still on its way
            List<String> out = new ArrayList<>();
            for (File d : dirs) {
                File[] apps = d.listFiles();
                if (apps != null) for (File a : apps) {
                    File info = new File(a, "Info.plist");
                    if (a.getName().endsWith(".app") && info.isFile() && info.length() < (1 << 20))
                        out.add(new String(java.nio.file.Files.readAllBytes(info.toPath()), java.nio.charset.StandardCharsets.ISO_8859_1));
                }
            }
            return out;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Whether an app that was got is still on iPadOS: removing it in Settings makes GET come back. */
    private static boolean gone(Context c, SharedPreferences prefs, String bundle, List<String> plists) {
        if (plists == null) return false;
        if (System.currentTimeMillis() - prefs.getLong("installedAt_" + bundle, 0) < 5 * 60 * 1000L) return false;
        StoreCatalog.App app = find(c, bundle);
        String stub = app != null && app.androidPackage != null ? stubIdentifier(app.androidPackage) : null;
        for (String p : plists)
            if (p.contains(bundle) || stub != null && p.contains(stub)) return false;
        return true;
    }

    private static void mark(Context c, SharedPreferences prefs, JSONArray apps, List<String> plists) throws JSONException {
        for (int i = 0; i < apps.length(); i++) {
            JSONObject a = apps.getJSONObject(i);
            String bundle = a.optString("bundle");
            Task t = tasks.get(bundle);
            boolean busy = t != null && "busy".equals(t.state);
            if (!busy && prefs.getBoolean("installed_" + bundle, false) && gone(c, prefs, bundle, plists))
                prefs.edit().remove("installed_" + bundle).apply();
            String state = busy ? "busy"
                    : prefs.getBoolean("installed_" + bundle, false) ? "installed" : "get";
            a.put("state", state);
            if (t != null && "busy".equals(t.state)) a.put("progress", t.progress);
        }
    }

    // ---- catalog ----

    private static List<StoreCatalog.App> catalogCached;
    private static long catalogAt;

    private static synchronized List<StoreCatalog.App> catalog(Context c) {
        long now = System.currentTimeMillis();
        if (catalogCached != null && now - catalogAt < 60 * 1000L) return catalogCached;
        catalogCached = readCatalog(c);
        catalogAt = now;
        return catalogCached;
    }

    private static List<StoreCatalog.App> readCatalog(Context c) {
        File cache = new File(c.getFilesDir(), "store-catalog.json");
        try {
            byte[] data = fetch("https://raw.githubusercontent.com/" + REPO + "/main/store/catalog.json", 6000, 1 << 20);
            List<StoreCatalog.App> apps = StoreCatalog.parse(new String(data, "UTF-8"));  // only one that reads is kept
            try (FileOutputStream out = new FileOutputStream(cache)) { out.write(data); }
            return apps;
        } catch (Exception e) {
            Log.i(TAG, "catalog not fetched: " + e);
        }
        try {
            return StoreCatalog.parse(new String(java.nio.file.Files.readAllBytes(cache.toPath()), "UTF-8"));
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private static StoreCatalog.App find(Context c, String bundle) {
        for (StoreCatalog.App a : catalog(c))
            if (bundle.equals(a.bundle) || bundle.equals("catalog." + a.id)) return a;
        return null;
    }

    // ---- install ----

    private static String install(Context c, String bundle, String name, String icon) throws JSONException {
        if (bundle == null || bundle.isEmpty() || bundle.length() > 200) return error("no app");
        Task running = tasks.get(bundle);
        if (running != null && "busy".equals(running.state)) return new JSONObject().put("ok", true).put("state", "busy").toString();
        Task t = new Task();
        tasks.put(bundle, t);
        final String label = name == null || name.trim().isEmpty() ? bundle : name.trim();
        pool.execute(() -> {
            try {
                run(c, bundle, label, icon, t);
            } catch (Exception e) {
                Log.w(TAG, "install of " + bundle + " failed", e);
                t.message = String.valueOf(e.getMessage());
                t.state = "error";
            }
        });
        return new JSONObject().put("ok", true).put("state", "busy").toString();
    }

    private static String status(Context c, String bundle) throws JSONException {
        Task t = bundle == null ? null : tasks.get(bundle);
        if (t == null) return new JSONObject().put("ok", true).put("state", "idle").toString();
        return new JSONObject().put("ok", true).put("state", t.state).put("progress", t.progress)
                .put("message", t.message).toString();
    }

    private static void run(Context c, String bundle, String name, String icon, Task t) throws Exception {
        StoreCatalog.App app = find(c, bundle);
        Device device = Device.current(c);
        boolean iosReady = device.ios() && !Setup.needed(c) && device.installed(c);
        SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);

        // 1. An IPA the App Store did not encrypt runs inside iPadOS.
        if (app != null && app.ipa != null && iosReady) {
            File file = new File(cacheDir(c), safe(bundle) + ".ipa");
            try {
                download(app.ipa, file, t, 0.9f);
                verify(file, app.ipaSha256);
                if (!StoreIpaCheck.encrypted(file)) {
                    Installer.handleFiles(c, Collections.singletonList(Uri.fromFile(file)));
                    prefs.edit().putBoolean("installed_" + bundle, true).putLong("installedAt_" + bundle, System.currentTimeMillis()).apply();
                    t.progress = 1f;
                    t.state = "done";
                    return;
                }
                file.delete();
                t.message = "protected";  // the Android version below
                t.progress = 0f;
            } catch (IOException e) {
                file.delete();
                if (app.androidPackage == null) throw e;
                Log.w(TAG, "IPA of " + bundle + " not used: " + e);
                t.progress = 0f;
            }
        }

        // 2. The Android app: a stub on iPadOS's Home Screen, and the app behind it.
        String pkg = app != null ? app.androidPackage : null;
        if (pkg == null && app == null && iosReady) pkg = androidByLabel(c, name);   // already on the tablet
        if (pkg == null) {  // nothing known about this app: the app store's search for its name
            openPlaySearch(c, name);
            t.message = "play-search";
            t.state = "external";
            return;
        }
        if (iosReady) makeStub(c, pkg, name, icon != null && !icon.isEmpty() ? icon : (app != null ? app.icon : null));
        t.progress = 0.5f;
        if (!androidInstalled(c, pkg)) {
            if (app != null && app.apk != null) {
                File apk = new File(cacheDir(c), safe(bundle) + ".apk");
                download(app.apk, apk, t, 0.95f);
                verify(apk, app.apkSha256);
                installApk(c, apk);
            } else {
                openPlay(c, pkg);
            }
        }
        prefs.edit().putBoolean("installed_" + bundle, true).putLong("installedAt_" + bundle, System.currentTimeMillis()).apply();
        t.progress = 1f;
        t.state = "done";
    }

    // ---- the stub on iPadOS's Home Screen ----

    private static void makeStub(Context c, String pkg, String name, String iconUrl) throws IOException {
        Device device = Device.current(c);
        File home = device.home(c);
        File inbox = new InstallJobs(home).inbox;
        if (!inbox.isDirectory() && !inbox.mkdirs()) throw new IOException("no inbox");
        String id = InstallJobs.newId();
        File stage = new File(home, "store-stage/" + id);
        File app = new File(stage, "Payload/Stub" + shortHash(pkg) + ".app");
        if (!app.mkdirs()) throw new IOException("cannot stage");
        try {
            File exe = new File(app, "Stub");
            try (InputStream in = c.getAssets().open("bridge-stub/bridge-stub"); OutputStream out = new FileOutputStream(exe)) {
                copy(in, out);
            } catch (IOException e) {
                throw new IOException("this build has no stub app", e);
            }
            exe.setExecutable(true, false);
            Bitmap icon = null;
            if (iconUrl != null && iconUrl.startsWith("https://")) {
                try {
                    byte[] data = fetch(iconUrl, 8000, 4 << 20);
                    icon = BitmapFactory.decodeByteArray(data, 0, data.length);
                } catch (IOException | RuntimeException e) {
                    Log.i(TAG, "no icon for the stub: " + e);
                }
            }
            if (icon == null) icon = tile(name);
            png(icon, new File(app, "AppIcon60x60@2x.png"), 120);
            png(icon, new File(app, "AppIcon76x76@2x~ipad.png"), 152);
            png(icon, new File(app, "AppIcon83.5x83.5@2x~ipad.png"), 167);
            try (OutputStream out = new FileOutputStream(new File(app, "Info.plist"))) {
                out.write(stubPlist(pkg, name).getBytes("UTF-8"));
            }
            File entry = new File(inbox, id);
            if (!stage.renameTo(entry)) throw new IOException("cannot publish the stub");
            Installer.wakeInstaller(inbox);
        } finally {
            InstallJobs.deletePart(stage);
        }
    }

    private static String stubPlist(String pkg, String name) {
        String ident = stubIdentifier(pkg);
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<plist version=\"1.0\"><dict>\n"
                + "<key>CFBundleIdentifier</key><string>" + xml(ident) + "</string>\n"
                + "<key>CFBundleExecutable</key><string>Stub</string>\n"
                + "<key>CFBundleName</key><string>" + xml(name) + "</string>\n"
                + "<key>CFBundleDisplayName</key><string>" + xml(name) + "</string>\n"
                + "<key>CFBundlePackageType</key><string>APPL</string>\n"
                + "<key>CFBundleVersion</key><string>1</string>\n"
                + "<key>CFBundleShortVersionString</key><string>1.0</string>\n"
                + "<key>CFBundleSupportedPlatforms</key><array><string>iPhoneOS</string></array>\n"
                + "<key>UIDeviceFamily</key><array><integer>1</integer><integer>2</integer></array>\n"
                + "<key>MinimumOSVersion</key><string>16.0</string>\n"
                + "<key>LSRequiresIPhoneOS</key><true/>\n"
                + "<key>UILaunchScreen</key><dict/>\n"
                + "<key>IDAndroidPackage</key><string>" + xml(pkg) + "</string>\n"
                + "<key>CFBundleIcons</key><dict><key>CFBundlePrimaryIcon</key><dict>"
                + "<key>CFBundleIconFiles</key><array><string>AppIcon60x60</string></array></dict></dict>\n"
                + "<key>CFBundleIcons~ipad</key><dict><key>CFBundlePrimaryIcon</key><dict>"
                + "<key>CFBundleIconFiles</key><array><string>AppIcon60x60</string><string>AppIcon76x76</string>"
                + "<string>AppIcon83.5x83.5</string></array></dict></dict>\n"
                + "<key>UIApplicationSceneManifest</key><dict>"
                + "<key>UIApplicationSupportsMultipleScenes</key><false/>"
                + "<key>UISceneConfigurations</key><dict><key>UIWindowSceneSessionRoleApplication</key><array><dict>"
                + "<key>UISceneConfigurationName</key><string>Default</string>"
                + "<key>UISceneDelegateClassName</key><string>StubScene</string></dict></array></dict></dict>\n"
                + "</dict></plist>\n";
    }

    static String stubIdentifier(String pkg) {
        return "dev.idroid.stub." + pkg.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.]", "-");
    }

    private static Bitmap tile(String name) {
        Bitmap bm = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFF8E8E93);
        cv.drawRect(0, 0, 512, 512, p);
        p.setColor(0xFFFFFFFF);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextSize(280);
        cv.drawText(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT), 256, 350, p);
        return bm;
    }

    private static void png(Bitmap src, File to, int size) throws IOException {
        Bitmap scaled = Bitmap.createScaledBitmap(src, size, size, true);
        try (OutputStream out = new FileOutputStream(to)) {
            if (!scaled.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new IOException("png");
        }
    }

    private static String shortHash(String s) {
        return Integer.toHexString(s.hashCode());
    }

    private static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ---- Android side ----

    private static boolean androidInstalled(Context c, String pkg) {
        return c.getPackageManager().getLaunchIntentForPackage(pkg) != null;
    }

    /** HONOR's own app market, where this tablet has it. */
    private static final String HONOR_MARKET = "com.hihonor.appmarket";

    private static boolean has(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** `uri` in HONOR's market if it is there, else in what handles market links (Play), else `web`. */
    private static void openMarket(Context c, String uri, String web) {
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (has(c, HONOR_MARKET)) {
            try {
                c.startActivity(new Intent(i).setPackage(HONOR_MARKET));
                return;
            } catch (RuntimeException e) {
                Log.i(TAG, "HONOR's market did not take " + uri);
            }
        }
        try {
            c.startActivity(i);
        } catch (RuntimeException e) {
            c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(web)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
    }

    /** The app market's page for `pkg` (HONOR's, or Play), or the web one. Called also when a stub is tapped and the app is not there. */
    public static void openPlay(Context c, String pkg) {
        openMarket(c, "market://details?id=" + pkg, "https://play.google.com/store/apps/details?id=" + pkg);
    }

    private static void openPlaySearch(Context c, String name) {
        try {
            String q = URLEncoder.encode(name, "UTF-8");
            openMarket(c, "market://search?q=" + q + "&c=apps", "https://play.google.com/store/search?q=" + q + "&c=apps");
        } catch (java.io.UnsupportedEncodingException e) {
            Log.w(TAG, "no UTF-8", e);
        }
    }

    /** The package of an app on the tablet that is called `name` (or starts with it), or null. */
    private static String androidByLabel(Context c, String name) {
        if (name == null) return null;
        String key = name.split("[:\\-\u2013\u2014|]")[0].trim().toLowerCase(Locale.ROOT);
        if (key.length() < 3) return null;
        android.content.pm.PackageManager pm = c.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        String partial = null;
        for (android.content.pm.ResolveInfo r : pm.queryIntentActivities(main, 0)) {
            String pkg = r.activityInfo.packageName;
            if (pkg.equals(c.getPackageName())) continue;
            String label = String.valueOf(r.loadLabel(pm)).trim().toLowerCase(Locale.ROOT);
            if (label.equals(key)) return pkg;
            if (partial == null && label.length() >= 4 && key.length() >= 4 && (label.startsWith(key) || key.startsWith(label)))
                partial = pkg;
        }
        return partial;
    }

    /** Android asks the person to confirm: its own sheet, which the receiver below starts. */
    private static synchronized void installApk(Context c, File apk) throws IOException {
        if (Build.VERSION.SDK_INT >= 26 && !c.getPackageManager().canRequestPackageInstalls()) {
            c.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            throw new IOException("allow installing apps from iDroid, then tap GET again");
        }
        if (!receiverReady) {
            IntentFilter filter = new IntentFilter(RESULT);
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent i) {
                    int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                        if (confirm != null) ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    }
                }
            };
            if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED);
            else c.registerReceiver(r, filter);
            receiverReady = true;
        }
        PackageInstaller installer = c.getPackageManager().getPackageInstaller();
        int id = installer.createSession(new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL));
        try (PackageInstaller.Session s = installer.openSession(id)) {
            try (OutputStream out = s.openWrite("app", 0, apk.length()); InputStream in = new FileInputStream(apk)) {
                copy(in, out);
                s.fsync(out);
            }
            android.app.PendingIntent pending = android.app.PendingIntent.getBroadcast(c, id,
                    new Intent(RESULT).setPackage(c.getPackageName()),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            | (Build.VERSION.SDK_INT >= 31 ? android.app.PendingIntent.FLAG_MUTABLE : 0));
            s.commit(pending.getIntentSender());
        }
    }

    // ---- files and network ----

    private static File cacheDir(Context c) {
        File d = new File(c.getCacheDir(), "store");
        d.mkdirs();
        File[] old = d.listFiles();
        long limit = System.currentTimeMillis() - 24L * 3600 * 1000;
        if (old != null) for (File f : old) if (f.lastModified() < limit) f.delete();
        return d;
    }

    private static String safe(String id) {
        return id.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        for (int k; (k = in.read(buf)) > 0; ) out.write(buf, 0, k);
    }

    private static String text(byte[] data) throws IOException {
        return new String(data, "UTF-8");
    }

    private static byte[] fetch(String url, int timeoutMs, int max) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int k; (k = in.read(buf)) > 0; ) {
                    out.write(buf, 0, k);
                    if (out.size() > max) throw new IOException("too large");
                }
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    /** `url` into `file`; the task's progress goes from 0 to `top` with the bytes. */
    private static void download(String url, File file, Task t, float top) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            long total = c.getContentLengthLong(), got = 0;
            File part = new File(file.getPath() + ".part");
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[65536];
                for (int k; (k = in.read(buf)) > 0; ) {
                    out.write(buf, 0, k);
                    got += k;
                    if (total > 0) t.progress = top * got / total;
                }
            }
            if (total > 0 && got != total) throw new IOException("incomplete download");
            if (!part.renameTo(file)) throw new IOException("cannot keep the file");
        } finally {
            c.disconnect();
        }
    }

    private static void verify(File file, String sha256) throws IOException {
        if (sha256 == null) return;
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int k; (k = in.read(buf)) > 0; ) md.update(buf, 0, k);
            StringBuilder hex = new StringBuilder();
            for (byte x : md.digest()) hex.append(String.format(Locale.ROOT, "%02x", x));
            if (!hex.toString().equalsIgnoreCase(sha256.trim())) throw new IOException("the file does not match its checksum");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }
}
