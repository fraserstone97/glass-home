package app.glasshome.launcher;

import android.Manifest;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Copies Home's settings to another TV, over adb only (the DUMP permission, which apps can't get):
 *   adb shell content call --uri content://app.glasshome.launcher.copy --method export
 *   adb shell content call --uri content://app.glasshome.launcher.copy --method import --arg DATA
 * Sign-ins never go: a Jellyfin server travels as its address, and the other TV signs in itself.
 * Nor does what belongs to one place (the weather's city, inputs' names, speakers, what's been seen).
 * "guide" says which app the Guide opens for each broadcaster, and with what (FireTv.guide).
 * Close Home after an import (am force-stop): it reads its settings once, as it starts.
 */
public final class CopyProvider extends ContentProvider {
    private static final List<String> STORES = Arrays.asList("home", "sounds", "weather", "suggestions", "inputs", "setup", "jellyfin", FireTv.STORE);
    private static final Set<String> JELLYFIN = new HashSet<>(Arrays.asList(Jellyfin.K_SERVER, Jellyfin.K_NAME, Jellyfin.K_ID));
    private static final Set<String> WEATHER = new HashSet<>(Arrays.asList(
            Weather.K_ENABLED, Weather.K_UNITS, Weather.K_SOURCE, Weather.K_REFRESH));

    private static boolean travels(String store, String key) {
        switch (store) {
            case "jellyfin": return JELLYFIN.contains(key);
            case "weather": return WEATHER.contains(key);
            case "inputs": return key.equals(Inputs.K_CARD);
            case "suggestions": return !key.equals(Suggestions.K_VERSION);
            default: return true;
        }
    }

    private static SharedPreferences store(Context c, String name) {
        return name.equals("home") ? Profiles.homePrefs(c) : c.getSharedPreferences(name, Context.MODE_PRIVATE);
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Context c = getContext();
        c.enforceCallingOrSelfPermission(Manifest.permission.DUMP, "adb only");
        Bundle out = new Bundle();
        try {
            if (method.equals("export")) {
                out.putString("data", Base64.encodeToString(read(c).toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            } else if (method.equals("import") && arg != null) {
                int n = write(c, new JSONObject(new String(Base64.decode(arg, Base64.DEFAULT), StandardCharsets.UTF_8)));
                out.putString("done", n + " settings");
                FireTv.forget();
            } else if (method.equals("guide")) {
                out.putString("data", Base64.encodeToString(FireTv.guide().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            }
        } catch (Exception e) {
            out.putString("error", e.getClass().getSimpleName());
        }
        return out;
    }

    private static JSONObject read(Context c) throws Exception {
        JSONObject all = new JSONObject();
        for (String name : STORES) {
            JSONObject s = new JSONObject();
            for (Map.Entry<String, ?> e : store(c, name).getAll().entrySet()) {
                Object v = e.getValue();
                if (v == null || !travels(name, e.getKey())) continue;
                String type = v instanceof Set ? "set" : v.getClass().getSimpleName();
                s.put(e.getKey(), new JSONObject().put("type", type)
                        .put("value", v instanceof Set ? new JSONArray((Set<?>) v) : v instanceof Float ? ((Float) v).doubleValue() : v));
            }
            all.put(name, s);
        }
        return all;
    }

    private static int write(Context c, JSONObject all) throws Exception {
        int n = 0;
        for (String name : STORES) {
            JSONObject s = all.optJSONObject(name);
            if (s == null) continue;
            SharedPreferences.Editor e = store(c, name).edit();
            for (Iterator<String> keys = s.keys(); keys.hasNext(); ) {
                String key = keys.next();
                if (!travels(name, key)) continue;
                JSONObject o = s.getJSONObject(key);
                switch (o.getString("type")) {
                    case "Boolean": e.putBoolean(key, o.getBoolean("value")); break;
                    case "Integer": e.putInt(key, o.getInt("value")); break;
                    case "Long": e.putLong(key, o.getLong("value")); break;
                    case "Float": e.putFloat(key, (float) o.getDouble("value")); break;
                    case "String": e.putString(key, o.getString("value")); break;
                    case "set": {
                        JSONArray a = o.getJSONArray("value");
                        Set<String> set = new HashSet<>();
                        for (int i = 0; i < a.length(); i++) set.add(a.getString(i));
                        e.putStringSet(key, set);
                        break;
                    }
                    default: continue;
                }
                n++;
            }
            e.commit();
        }
        return n;
    }

    @Override public boolean onCreate() {
        return true;
    }

    @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
        return null;
    }

    @Override public String getType(Uri uri) {
        return null;
    }

    @Override public Uri insert(Uri uri, ContentValues v) {
        return null;
    }

    @Override public int delete(Uri uri, String where, String[] args) {
        return 0;
    }

    @Override public int update(Uri uri, ContentValues v, String where, String[] args) {
        return 0;
    }
}
