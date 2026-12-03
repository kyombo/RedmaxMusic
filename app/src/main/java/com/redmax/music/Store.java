package com.redmax.music;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Favorites, play counts and playlists, saved on the phone. All calls come from the main thread. */
final class Store {
    private static Store inst;

    static synchronized Store get(Context c) {
        if (inst == null) inst = new Store(c.getApplicationContext());
        return inst;
    }

    private final SharedPreferences sp;
    private final Set<Long> favs = new HashSet<>();
    private final Map<Long, Integer> plays = new HashMap<>();
    private final LinkedHashMap<String, List<Long>> lists = new LinkedHashMap<>();

    private Store(Context c) {
        sp = c.getSharedPreferences("redmax_store", Context.MODE_PRIVATE);
        try {
            JSONArray a = new JSONArray(sp.getString("favs", "[]"));
            for (int i = 0; i < a.length(); i++) favs.add(a.getLong(i));
        } catch (Exception ignored) {
        }
        try {
            JSONObject o = new JSONObject(sp.getString("plays", "{}"));
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                plays.put(Long.parseLong(k), o.getInt(k));
            }
        } catch (Exception ignored) {
        }
        try {
            JSONArray a = new JSONArray(sp.getString("lists", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                JSONArray ids = o.getJSONArray("ids");
                List<Long> l = new ArrayList<>();
                for (int j = 0; j < ids.length(); j++) l.add(ids.getLong(j));
                lists.put(o.getString("name"), l);
            }
        } catch (Exception ignored) {
        }
    }

    // ---- favorites ----
    boolean isFav(long id) {
        return favs.contains(id);
    }

    boolean toggleFav(long id) {
        boolean now;
        if (favs.contains(id)) {
            favs.remove(id);
            now = false;
        } else {
            favs.add(id);
            now = true;
        }
        saveFavs();
        return now;
    }

    private void saveFavs() {
        JSONArray a = new JSONArray();
        for (Long id : favs) a.put(id.longValue());
        sp.edit().putString("favs", a.toString()).apply();
    }

    // ---- play counts ----
    int plays(long id) {
        Integer n = plays.get(id);
        return n == null ? 0 : n;
    }

    void addPlay(long id) {
        plays.put(id, plays(id) + 1);
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<Long, Integer> e : plays.entrySet()) o.put(String.valueOf(e.getKey()), e.getValue().intValue());
            sp.edit().putString("plays", o.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    // ---- playlists ----
    List<String> playlistNames() {
        return new ArrayList<>(lists.keySet());
    }

    List<Long> playlistIds(String name) {
        List<Long> l = lists.get(name);
        return l == null ? new ArrayList<Long>() : new ArrayList<>(l);
    }

    boolean createPlaylist(String name) {
        if (name == null || name.trim().isEmpty() || lists.containsKey(name)) return false;
        lists.put(name, new ArrayList<Long>());
        saveLists();
        return true;
    }

    void deletePlaylist(String name) {
        lists.remove(name);
        saveLists();
    }

    boolean renamePlaylist(String oldName, String newName) {
        if (newName == null || newName.trim().isEmpty() || lists.containsKey(newName) || !lists.containsKey(oldName)) return false;
        LinkedHashMap<String, List<Long>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<Long>> e : lists.entrySet()) {
            copy.put(e.getKey().equals(oldName) ? newName : e.getKey(), e.getValue());
        }
        lists.clear();
        lists.putAll(copy);
        saveLists();
        return true;
    }

    boolean addToPlaylist(String name, long id) {
        List<Long> l = lists.get(name);
        if (l == null || l.contains(id)) return false;
        l.add(id);
        saveLists();
        return true;
    }

    void removeFromPlaylist(String name, long id) {
        List<Long> l = lists.get(name);
        if (l == null) return;
        l.remove(Long.valueOf(id));
        saveLists();
    }

    private void saveLists() {
        try {
            JSONArray a = new JSONArray();
            for (Map.Entry<String, List<Long>> e : lists.entrySet()) {
                JSONObject o = new JSONObject();
                o.put("name", e.getKey());
                JSONArray ids = new JSONArray();
                for (Long id : e.getValue()) ids.put(id.longValue());
                o.put("ids", ids);
                a.put(o);
            }
            sp.edit().putString("lists", a.toString()).apply();
        } catch (Exception ignored) {
        }
    }
}
