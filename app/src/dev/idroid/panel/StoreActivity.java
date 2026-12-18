// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The store: a list of apps from the catalog, each with a GET button that picks the way by
 * itself. An unencrypted IPA goes into iPadOS (Installer); one the App Store encrypted, or an
 * app with no IPA, comes as an Android app: an APK downloaded and installed, or its Play Store
 * page. The circle on the icon is the download. Nothing is installed without a tap.
 */
public final class StoreActivity extends Activity {
    private static final String TAG = "iDroidStore";
    /** The repository whose store/catalog.json is read; the build puts the building repository here. */
    static final String REPO = "tiann/iDroid";
    private static final String RESULT = "dev.idroid.panel.STORE_RESULT";
    private static final String PREFS = "store";

    private static final String DEFAULT_CATALOG = "{\"apps\":["
            + "{\"id\":\"roblox\",\"name\":\"Roblox\",\"subtitle\":\"Android\",\"play\":\"com.roblox.client\"},"
            + "{\"id\":\"discord\",\"name\":\"Discord\",\"subtitle\":\"Android\",\"play\":\"com.discord\"},"
            + "{\"id\":\"whatsapp\",\"name\":\"WhatsApp\",\"subtitle\":\"Android\",\"play\":\"com.whatsapp\"},"
            + "{\"id\":\"spotify\",\"name\":\"Spotify\",\"subtitle\":\"Android\",\"play\":\"com.spotify.music\"},"
            + "{\"id\":\"youtube\",\"name\":\"YouTube\",\"subtitle\":\"Android\",\"play\":\"com.google.android.youtube\"}"
            + "]}";

    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Row> rows = new ArrayList<>();
    private LinearLayout list;
    private SharedPreferences prefs;
    private final BroadcastReceiver installResult = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } else if (status != PackageInstaller.STATUS_SUCCESS) {
                toast(t("Install failed", "فشل التثبيت"));
            }
            refresh();
        }
    };

    private static final class Row {
        StoreCatalog.App app;
        View view;
        StoreViews.Icon icon;
        StoreViews.Get get;
        TextView sub;
        boolean busy;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        float d = getResources().getDisplayMetrics().density;
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(0xFFF2F2F7);
        page.setPadding(Math.round(24 * d), Math.round(28 * d), Math.round(24 * d), 0);

        TextView title = new TextView(this);
        title.setText(t("Store", "المتجر"));
        title.setTextSize(34);
        title.setTextColor(0xFF000000);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        page.addView(title);

        EditText search = new EditText(this);
        search.setHint(t("Search", "بحث"));
        search.setSingleLine(true);
        search.setTextColor(0xFF000000);
        search.setHintTextColor(0xFF8E8E93);
        GradientDrawable box = new GradientDrawable();
        box.setColor(0xFFE3E3E8);
        box.setCornerRadius(10 * d);
        search.setBackground(box);
        search.setPadding(Math.round(14 * d), Math.round(10 * d), Math.round(14 * d), Math.round(10 * d));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = Math.round(12 * d);
        sp.bottomMargin = Math.round(12 * d);
        page.addView(search, sp);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable e) { filter(e.toString()); }
        });

        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(page);

        IntentFilter filter = new IntentFilter(RESULT);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(installResult, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(installResult, filter);

        io.execute(this::cleanCache);
        io.execute(() -> {
            String json = loadCatalog();
            List<StoreCatalog.App> apps;
            try {
                apps = StoreCatalog.parse(json);
            } catch (Exception e) {
                Log.w(TAG, "catalog unreadable, using the built-in one", e);
                try { apps = StoreCatalog.parse(DEFAULT_CATALOG); }
                catch (Exception never) { apps = new ArrayList<>(); }
            }
            final List<StoreCatalog.App> shown = apps;
            ui.post(() -> populate(shown));
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(installResult); } catch (IllegalArgumentException ignored) { }
        io.shutdownNow();
        super.onDestroy();
    }

    // ---- catalog ----

    private String loadCatalog() {
        File cache = new File(getFilesDir(), "store-catalog.json");
        try {
            String url = "https://raw.githubusercontent.com/" + REPO + "/main/store/catalog.json";
            byte[] data = fetch(url, 8000, 1 << 20);
            String json = new String(data, "UTF-8");
            StoreCatalog.parse(json);  // only a catalog that reads is kept
            try (FileOutputStream out = new FileOutputStream(cache)) { out.write(data); }
            return json;
        } catch (Exception e) {
            Log.i(TAG, "catalog not fetched: " + e);
        }
        try (FileInputStream in = new FileInputStream(cache)) {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int k; (k = in.read(buf)) > 0; ) all.write(buf, 0, k);
            return all.toString("UTF-8");
        } catch (IOException e) {
            return DEFAULT_CATALOG;
        }
    }

    private static byte[] fetch(String url, int timeoutMs, int max) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        try (InputStream in = c.getInputStream()) {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int k; (k = in.read(buf)) > 0; ) {
                out.write(buf, 0, k);
                if (out.size() > max) throw new IOException("too large");
            }
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    // ---- list ----

    private void populate(List<StoreCatalog.App> apps) {
        float d = getResources().getDisplayMetrics().density;
        list.removeAllViews();
        rows.clear();
        for (StoreCatalog.App app : apps) {
            Row r = new Row();
            r.app = app;
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable card = new GradientDrawable();
            card.setColor(0xFFFFFFFF);
            card.setCornerRadius(16 * d);
            line.setBackground(card);
            line.setPadding(Math.round(14 * d), Math.round(12 * d), Math.round(14 * d), Math.round(12 * d));

            r.icon = new StoreViews.Icon(this);
            r.icon.setLetter(app.name);
            line.addView(r.icon, new LinearLayout.LayoutParams(Math.round(60 * d), Math.round(60 * d)));

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(this);
            name.setText(app.name);
            name.setTextSize(17);
            name.setTextColor(0xFF000000);
            name.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            r.sub = new TextView(this);
            r.sub.setTextSize(13);
            r.sub.setTextColor(0xFF8E8E93);
            texts.addView(name);
            texts.addView(r.sub);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tp.leftMargin = tp.rightMargin = Math.round(14 * d);
            line.addView(texts, tp);

            r.get = new StoreViews.Get(this);
            line.addView(r.get, new LinearLayout.LayoutParams(Math.round(76 * d), Math.round(32 * d)));
            r.get.setOnClickListener(v -> onGet(r));

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = Math.round(10 * d);
            list.addView(line, lp);
            r.view = line;
            rows.add(r);
            if (app.icon != null) loadIcon(r);
            else iconFromPackage(r);
        }
        refresh();
    }

    private void filter(String q) {
        String s = q.trim().toLowerCase(Locale.ROOT);
        for (Row r : rows)
            r.view.setVisibility(s.isEmpty() || r.app.name.toLowerCase(Locale.ROOT).contains(s) ? View.VISIBLE : View.GONE);
    }

    private void loadIcon(Row r) {
        io.execute(() -> {
            try {
                byte[] data = fetch(r.app.icon, 8000, 2 << 20);
                Bitmap bm = BitmapFactory.decodeByteArray(data, 0, data.length);
                if (bm != null) ui.post(() -> r.icon.setBitmap(bm));
            } catch (IOException | RuntimeException e) {
                Log.i(TAG, "no icon for " + r.app.id + ": " + e);
            }
        });
    }

    /** An app already on the tablet shows its own icon. */
    private void iconFromPackage(Row r) {
        if (r.app.androidPackage == null) return;
        try {
            android.graphics.drawable.Drawable dr = getPackageManager().getApplicationIcon(r.app.androidPackage);
            Bitmap bm = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(bm);
            dr.setBounds(0, 0, 192, 192);
            dr.draw(c);
            r.icon.setBitmap(bm);
        } catch (Exception e) {
            // not installed: the letter stays
        }
    }

    private boolean androidInstalled(StoreCatalog.App a) {
        return a.androidPackage != null && getPackageManager().getLaunchIntentForPackage(a.androidPackage) != null;
    }

    private void refresh() {
        for (Row r : rows) {
            if (r.busy) continue;
            StoreCatalog.App a = r.app;
            if (androidInstalled(a)) {
                r.get.setLabel(t("OPEN", "فتح"));
                r.sub.setText(t("Android app", "تطبيق أندرويد"));
                iconFromPackage(r);
            } else if (prefs.getBoolean("sent_" + a.id, false)) {
                r.get.setLabel(t("OPEN", "فتح"));
                r.sub.setText(t("In iPadOS", "داخل iPadOS"));
            } else {
                r.get.setLabel(t("GET", "احصل"));
                r.sub.setText(a.subtitle != null ? a.subtitle : kind(a));
            }
        }
    }

    private String kind(StoreCatalog.App a) {
        if (a.ipa != null) return t("iPadOS app", "تطبيق iPadOS");
        return t("Android app", "تطبيق أندرويد");
    }

    // ---- GET ----

    private void onGet(Row r) {
        StoreCatalog.App a = r.app;
        if (r.busy) return;  // the ring is not a cancel yet: a second tap changes nothing
        if (androidInstalled(a)) {
            Intent i = getPackageManager().getLaunchIntentForPackage(a.androidPackage);
            if (i != null) startActivity(i);
            return;
        }
        if (prefs.getBoolean("sent_" + a.id, false)) {
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
            return;
        }
        boolean iosReady = !Setup.needed(this) && Device.current(this).ios();
        if (a.ipa != null && iosReady) {
            r.busy = true;
            r.get.setProgress(0f);
            io.execute(() -> ipaFlow(r));
        } else if (a.apk != null) {
            r.busy = true;
            r.get.setProgress(0f);
            io.execute(() -> apkFlow(r));
        } else if (a.play != null) {
            openPlay(a.play);
        } else {
            toast(t("No source for this app", "ما فيه مصدر لهذا التطبيق"));
        }
    }

    private void ipaFlow(Row r) {
        StoreCatalog.App a = r.app;
        File file = new File(cacheDir(), safe(a.id) + ".ipa");
        try {
            download(a.ipa, file, r);
            verify(file, a.ipaSha256);
            if (StoreIpaCheck.encrypted(file)) {
                file.delete();
                ui.post(() -> {
                    done(r);
                    toast(t("This IPA is protected by the App Store; using the Android version",
                            "هذا التطبيق محمي من آب ستور، أستخدم نسخة أندرويد"));
                    if (a.apk != null) { r.busy = true; r.get.setProgress(0f); io.execute(() -> apkFlow(r)); }
                    else if (a.play != null) openPlay(a.play);
                });
                return;
            }
            ui.post(() -> {
                Intent send = new Intent(Installer.ACTION);
                send.setClipData(ClipData.newRawUri(null, Uri.fromFile(file)));
                Installer.handle(this, send);  // unpacks it into iOS and shows the install history
                prefs.edit().putBoolean("sent_" + a.id, true).apply();
                done(r);
                refresh();
            });
        } catch (Exception e) {
            Log.w(TAG, "IPA of " + a.id + " failed", e);
            file.delete();
            ui.post(() -> {
                done(r);
                toast(t("Download failed", "فشل التحميل") + ": " + e.getMessage());
            });
        }
    }

    private void apkFlow(Row r) {
        StoreCatalog.App a = r.app;
        File file = new File(cacheDir(), safe(a.id) + ".apk");
        try {
            download(a.apk, file, r);
            verify(file, a.apkSha256);
            ui.post(() -> {
                done(r);
                try {
                    installApk(file);
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "APK install failed", e);
                    toast(t("Install failed", "فشل التثبيت"));
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "APK of " + a.id + " failed", e);
            file.delete();
            ui.post(() -> {
                done(r);
                toast(t("Download failed", "فشل التحميل") + ": " + e.getMessage());
            });
        }
    }

    private void done(Row r) {
        r.busy = false;
        r.icon.setProgress(-1f);
        r.get.setLabel("GET");
        refresh();
    }

    private void openPlay(String pkg) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg)));
        } catch (RuntimeException e) {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=" + pkg)));
        }
    }

    /** Android asks the person to confirm: the system's own sheet (the receiver starts it). */
    private void installApk(File apk) throws IOException {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            toast(t("Allow installing apps from the store, then tap GET again",
                    "فعّل السماح بتثبيت التطبيقات من المتجر ثم اضغط احصل مرة ثانية"));
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        PackageInstaller installer = getPackageManager().getPackageInstaller();
        int id = installer.createSession(new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL));
        try (PackageInstaller.Session s = installer.openSession(id)) {
            try (OutputStream out = s.openWrite("app", 0, apk.length());
                 InputStream in = new FileInputStream(apk)) {
                byte[] buf = new byte[65536];
                for (int k; (k = in.read(buf)) > 0; ) out.write(buf, 0, k);
                s.fsync(out);
            }
            Intent result = new Intent(RESULT).setPackage(getPackageName());
            PendingIntent pending = PendingIntent.getBroadcast(this, id, result,
                    PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0));
            s.commit(pending.getIntentSender());
        }
    }

    // ---- files ----

    private File cacheDir() {
        File d = new File(getCacheDir(), "store");
        d.mkdirs();
        return d;
    }

    /** Old downloads go: an IPA is read by the installer long before the next visit. */
    private void cleanCache() {
        File[] files = cacheDir().listFiles();
        if (files == null) return;
        long old = System.currentTimeMillis() - 24L * 3600 * 1000;
        for (File f : files) if (f.lastModified() < old) f.delete();
    }

    private static String safe(String id) {
        return id.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    /** Fetches `url` into `file`; the ring on the icon and on the button follows the bytes. */
    private void download(String url, File file, Row r) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            long total = c.getContentLengthLong();
            long got = 0, shown = 0;
            File part = new File(file.getPath() + ".part");
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[65536];
                for (int k; (k = in.read(buf)) > 0; ) {
                    out.write(buf, 0, k);
                    got += k;
                    long now = System.currentTimeMillis();
                    if (now - shown > 80) {
                        shown = now;
                        final float p = total > 0 ? got / (float) total : 2f;
                        ui.post(() -> {
                            if (p <= 1f) r.icon.setProgress(p); else r.icon.setProgress(0f);
                            r.get.setProgress(p);
                        });
                    }
                }
            }
            if (total > 0 && got != total) throw new IOException("incomplete");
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

    // ---- small ----

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private static String t(String en, String ar) {
        return "ar".equals(Locale.getDefault().getLanguage()) ? ar : en;
    }
}
