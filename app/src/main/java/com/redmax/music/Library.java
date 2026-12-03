package com.redmax.music;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Reads the songs that Android's media scanner found on the phone. */
final class Library {
    private Library() {
    }

    static List<Song> scan(Context c, boolean includeAllAudio) {
        List<Song> out = new ArrayList<>();
        Uri coll = Build.VERSION.SDK_INT >= 29
                ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        String[] proj = {
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.DATE_ADDED,
                MediaStore.Audio.Media.ALBUM_ID
        };
        String sel = includeAllAudio ? null : MediaStore.Audio.Media.IS_MUSIC + " != 0";
        try (Cursor cur = c.getContentResolver().query(coll, proj, sel, null, null)) {
            if (cur == null) return out;
            while (cur.moveToNext()) {
                long id = cur.getLong(0);
                String title = clean(cur.getString(1), "Unknown title");
                String artist = clean(cur.getString(2), "Unknown artist");
                String album = clean(cur.getString(3), "");
                out.add(new Song(id, title, artist, album, cur.getLong(4), cur.getLong(5), cur.getLong(6),
                        ContentUris.withAppendedId(coll, id)));
            }
        } catch (Exception ignored) {
            // permission missing or media provider busy: return what we have
        }
        Collections.sort(out, new Comparator<Song>() {
            @Override
            public int compare(Song a, Song b) {
                return a.title.toLowerCase(Locale.ROOT).compareTo(b.title.toLowerCase(Locale.ROOT));
            }
        });
        return out;
    }

    private static String clean(String s, String fallback) {
        if (s == null) return fallback;
        s = s.trim();
        if (s.isEmpty() || s.equals("<unknown>")) return fallback;
        return s;
    }

    /** Cheap fingerprint to notice that the library changed. */
    static long signature(List<Song> l) {
        long sum = l.size() * 31L;
        for (Song s : l) sum += s.id * 7L + s.durationMs;
        return sum;
    }
}
