// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** The store's list of apps: the catalog file (store/catalog.json in the repository). */
final class StoreCatalog {
    /** One app. A source that is missing is null; StoreActivity picks the first that works. */
    static final class App {
        String id, name, subtitle, icon;
        String bundle;               // the iOS bundle identifier, to match the App Store's listing
        String ipa, ipaSha256;       // an unencrypted IPA: runs inside iPadOS
        String apk, apkSha256;       // an Android APK, downloaded and installed
        String androidPackage;       // the Android app's package, to open it when installed
        String play;                 // the Play Store package, the last resort
    }

    private StoreCatalog() { }

    static List<App> parse(String json) throws JSONException {
        List<App> out = new ArrayList<>();
        JSONArray apps = new JSONObject(json).getJSONArray("apps");
        for (int i = 0; i < apps.length(); i++) {
            JSONObject o = apps.getJSONObject(i);
            App a = new App();
            a.id = o.optString("id", "");
            a.name = o.optString("name", "");
            if (a.id.isEmpty() || a.name.isEmpty()) continue;
            a.bundle = text(o, "bundle");
            a.subtitle = text(o, "subtitle");
            a.icon = url(o, "icon");
            a.ipa = url(o, "ipa");
            a.ipaSha256 = text(o, "ipaSha256");
            a.apk = url(o, "apk");
            a.apkSha256 = text(o, "apkSha256");
            a.androidPackage = text(o, "package");
            a.play = text(o, "play");
            if (a.androidPackage == null) a.androidPackage = a.play;
            out.add(a);
        }
        return out;
    }

    private static String text(JSONObject o, String key) {
        String s = o.optString(key, "").trim();
        return s.isEmpty() ? null : s;
    }

    /** Only https: nothing is fetched in the clear. */
    private static String url(JSONObject o, String key) {
        String s = text(o, key);
        return s != null && s.startsWith("https://") ? s : null;
    }
}
