package com.redmax.music;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.util.Size;
import android.widget.ImageView;

import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Album art loading with a memory cache; songs without art get a coloured letter tile. */
final class Art {
    private static final int[] PALETTE = {
            0xFF8E2433, 0xFF2D4A7A, 0xFF2F6B4F, 0xFF6B3F8C,
            0xFFA45A1E, 0xFF1F6F78, 0xFF7A2D5C, 0xFF4A4F8C
    };
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(20 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap b) {
            return b.getByteCount();
        }
    };
    private static final Set<String> MISSING = new HashSet<>(); // main thread only
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private Art() {
    }

    static Bitmap tile(String label, int px) {
        if (label == null) label = "";
        String key = "t:" + label + ":" + px;
        Bitmap b = CACHE.get(key);
        if (b != null) return b;
        b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        cv.drawColor(PALETTE[(label.hashCode() & 0x7fffffff) % PALETTE.length]);
        String t = label.trim();
        String ch = t.isEmpty() ? "\u266A" : new String(Character.toChars(t.codePointAt(0))).toUpperCase();
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xB3FFFFFF);
        p.setTextSize(px * 0.45f);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextAlign(Paint.Align.CENTER);
        float y = px / 2f - (p.descent() + p.ascent()) / 2f;
        cv.drawText(ch, px / 2f, y, p);
        CACHE.put(key, b);
        return b;
    }

    /** Real artwork or null. Blocking: call from a background thread. */
    static Bitmap loadReal(Context c, Song s, int px) {
        ContentResolver cr = c.getContentResolver();
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                return cr.loadThumbnail(s.uri, new Size(px, px), null);
            } catch (Exception e) {
                return null;
            }
        }
        try {
            Uri art = ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), s.albumId);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            InputStream in = cr.openInputStream(art);
            if (in == null) return null;
            try {
                BitmapFactory.decodeStream(in, null, o);
            } finally {
                in.close();
            }
            int sample = 1;
            while (o.outWidth / (sample * 2) >= px && o.outWidth > 0) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            in = cr.openInputStream(art);
            if (in == null) return null;
            try {
                return BitmapFactory.decodeStream(in, null, o2);
            } finally {
                in.close();
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** Artwork, or a letter tile when the song has none. Blocking. */
    static Bitmap loadOrTile(Context c, Song s, int px) {
        String key = s.id + ":" + px;
        Bitmap b = CACHE.get(key);
        if (b != null) return b;
        b = loadReal(c, s, px);
        if (b != null) {
            CACHE.put(key, b);
            return b;
        }
        return tile(s.album.isEmpty() ? s.title : s.album, px);
    }

    /** Shows the tile at once, then swaps in the real artwork when it has loaded. Main thread. */
    static void into(final ImageView iv, final Song s, final int px) {
        final String key = s.id + ":" + px;
        iv.setTag(key);
        Bitmap cached = CACHE.get(key);
        if (cached != null) {
            iv.setImageBitmap(cached);
            return;
        }
        iv.setImageBitmap(tile(s.album.isEmpty() ? s.title : s.album, px));
        if (MISSING.contains(key)) return;
        final Context app = iv.getContext().getApplicationContext();
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                final Bitmap b = loadReal(app, s, px);
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        if (b == null) {
                            MISSING.add(key);
                            return;
                        }
                        CACHE.put(key, b);
                        if (key.equals(iv.getTag())) iv.setImageBitmap(b);
                    }
                });
            }
        });
    }

    static void tileInto(ImageView iv, String label, int px) {
        iv.setTag(null);
        iv.setImageBitmap(tile(label, px));
    }
}
