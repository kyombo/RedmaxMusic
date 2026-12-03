package com.redmax.music;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** The whole user interface, built in code (no layout files). */
public class MainActivity extends Activity implements PlayerService.Listener {
    private static final int RED = 0xFFE5283B;
    private static final int BLACK = 0xFF000000;
    private static final int PANEL = 0xFF0E0E0E;
    private static final int CARD = 0xFF1E1E1E;
    private static final int SUB = 0xFFB3B3B3;
    private static final int WHITE = 0xFFFFFFFF;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int REQ_PERM = 7;
    private static final String[] TAB_NAMES = {"Songs", "Recent", "Most played", "Favorites", "Artists", "Playlists"};
    private static final int KIND_SONG = 0, KIND_ARTIST = 1, KIND_PLAYLIST = 2, KIND_NEW = 3;

    private interface Cb {
        void run(String s);
    }

    private static final class Row {
        int kind;
        Song song;
        String title;
        String sub;
        String key;
    }

    private static final class Holder {
        ImageView art;
        ImageView heart;
        TextView title;
        TextView sub;
        TextView dur;
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Song> all = new ArrayList<>();
    private final Map<Long, Song> byId = new HashMap<>();
    private final List<Row> rows = new ArrayList<>();
    private final List<Runnable> pending = new ArrayList<>();
    private PlayerService svc;
    private Store store;
    private SharedPreferences prefs;
    private int tab = 0;
    private String drill;
    private boolean loaded;
    private long lastSig = -1;
    private boolean dragging;
    private boolean nowVisible;

    // main screen views
    private EditText search;
    private TextView[] tabViews;
    private TextView crumb;
    private ListView list;
    private LinearLayout empty;
    private TextView emptyMsg;
    private Button emptyBtn;
    // mini player
    private LinearLayout mini;
    private ImageView miniArt, miniHeart, miniPlay;
    private TextView miniTitle, miniSub;
    private ProgressBar miniProgress;
    // now playing
    private LinearLayout now;
    private ImageView nowArt, nowHeart, nowPlay, nowShuffle, nowRepeat;
    private TextView nowTitle, nowArtist, nowElapsed, nowTotal;
    private SeekBar seek;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            svc = ((PlayerService.LocalBinder) binder).get();
            svc.setListener(MainActivity.this);
            List<Runnable> todo = new ArrayList<>(pending);
            pending.clear();
            for (Runnable r : todo) r.run();
            onPlayerChanged();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            svc = null;
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            updateProgress();
            ui.postDelayed(this, 500);
        }
    };

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int i) {
            return rows.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public View getView(int pos, View v, ViewGroup parent) {
            Holder h;
            if (v == null) {
                h = new Holder();
                v = buildRow(h);
                v.setTag(h);
            } else {
                h = (Holder) v.getTag();
            }
            Row r = rows.get(pos);
            h.title.setText(r.title);
            h.sub.setText(r.sub);
            if (r.kind == KIND_SONG) {
                clip(h.art, dp(6));
                Art.into(h.art, r.song, dp(52));
                Song cs = svc == null ? null : svc.current();
                h.title.setTextColor(cs != null && cs.id == r.song.id ? RED : WHITE);
                h.heart.setVisibility(store.isFav(r.song.id) ? View.VISIBLE : View.GONE);
                h.dur.setText(fmt(r.song.durationMs));
                h.dur.setVisibility(View.VISIBLE);
            } else {
                clip(h.art, r.kind == KIND_ARTIST ? dp(26) : dp(6));
                Art.tileInto(h.art, r.kind == KIND_NEW ? "+" : r.title, dp(52));
                h.title.setTextColor(r.kind == KIND_NEW ? RED : WHITE);
                h.heart.setVisibility(View.GONE);
                h.dur.setVisibility(View.GONE);
            }
            return v;
        }
    };

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        store = Store.get(this);
        prefs = getSharedPreferences("redmax_ui", MODE_PRIVATE);
        getWindow().setStatusBarColor(BLACK);
        getWindow().setNavigationBarColor(BLACK);
        buildUi();
        Intent si = new Intent(this, PlayerService.class);
        startService(si);
        bindService(si, conn, BIND_AUTO_CREATE);
        if (!prefs.getBoolean("asked", false) || !hasPerm()) askPerm();
        refresh();
        rescan(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(tick);
        if (loaded) rescan(false);
        onPlayerChanged();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (svc != null) svc.setListener(null);
        try {
            unbindService(conn);
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (nowVisible) {
            hideNow();
        } else if (drill != null) {
            drill = null;
            refresh();
        } else if (search.getText().length() > 0) {
            search.setText("");
        } else {
            moveTaskToBack(true); // music keeps playing
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        rescan(true);
        refresh();
    }

    // ------------------------------------------------------------------ permissions + scanning

    private String audioPerm() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_AUDIO : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasPerm() {
        return checkSelfPermission(audioPerm()) == PackageManager.PERMISSION_GRANTED;
    }

    private void askPerm() {
        List<String> need = new ArrayList<>();
        if (!hasPerm()) need.add(audioPerm());
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        prefs.edit().putBoolean("asked", true).apply();
        if (need.isEmpty()) return;
        requestPermissions(need.toArray(new String[0]), REQ_PERM);
    }

    private void rescan(final boolean force) {
        if (!hasPerm()) return;
        final boolean allAudio = prefs.getBoolean("all_audio", false);
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<Song> l = Library.scan(app, allAudio);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        long sig = Library.signature(l) + (allAudio ? 1 : 0);
                        if (!force && loaded && sig == lastSig) return;
                        lastSig = sig;
                        loaded = true;
                        all.clear();
                        all.addAll(l);
                        byId.clear();
                        for (Song s : l) byId.put(s.id, s);
                        refresh();
                    }
                });
            }
        }).start();
    }

    // ------------------------------------------------------------------ small helpers

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int color, int radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    private void clip(View v, final int radiusPx) {
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline o) {
                o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        v.setClipToOutline(true);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        return t;
    }

    private ImageView icon(int res, int sizeDp, int tint) {
        ImageView v = new ImageView(this);
        v.setImageResource(res);
        v.setColorFilter(tint);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int pad = dp(sizeDp) / 5;
        v.setPadding(pad, pad, pad, pad);
        TypedValue tv = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
            v.setBackgroundResource(tv.resourceId);
        }
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return v;
    }

    private static String fmt(long ms) {
        long s = Math.max(0, ms) / 1000;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(search.getWindowToken(), 0);
        search.clearFocus();
    }

    private void withService(Runnable r) {
        if (svc != null) r.run();
        else pending.add(r);
    }

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK);
    }

    // ------------------------------------------------------------------ building the UI

    private View buildRow(Holder h) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(6), dp(12), dp(6));
        h.art = new ImageView(this);
        h.art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        row.addView(h.art, new LinearLayout.LayoutParams(dp(52), dp(52)));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        clp.leftMargin = dp(12);
        h.title = text("", 16, WHITE, false);
        h.title.setSingleLine(true);
        h.title.setEllipsize(TextUtils.TruncateAt.END);
        h.sub = text("", 13, SUB, false);
        h.sub.setSingleLine(true);
        h.sub.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(h.title);
        col.addView(h.sub);
        row.addView(col, clp);
        h.heart = new ImageView(this);
        h.heart.setImageResource(R.drawable.ic_heart);
        h.heart.setColorFilter(RED);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(16), dp(16));
        hlp.leftMargin = dp(8);
        row.addView(h.heart, hlp);
        h.dur = text("", 12, SUB, false);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(WRAP, WRAP);
        dlp.leftMargin = dp(8);
        row.addView(h.dur, dlp);
        return row;
    }

    private void buildUi() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(BLACK);
        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        frame.addView(main, new FrameLayout.LayoutParams(MATCH, MATCH));

        // header: logo, shuffle-all, menu
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(16), dp(8), dp(8), dp(2));
        head.addView(text("Redmax", 24, RED, true), new LinearLayout.LayoutParams(0, WRAP, 1f));
        ImageView shuffleAll = icon(R.drawable.ic_shuffle, 44, WHITE);
        shuffleAll.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                shuffleAll();
            }
        });
        ImageView menu = icon(R.drawable.ic_more, 44, WHITE);
        menu.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showMenu();
            }
        });
        head.addView(shuffleAll);
        head.addView(menu);
        main.addView(head, new LinearLayout.LayoutParams(MATCH, WRAP));

        // search
        search = new EditText(this);
        search.setHint("Search songs, artists, albums");
        search.setHintTextColor(SUB);
        search.setTextColor(WHITE);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        search.setSingleLine(true);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setBackground(rounded(CARD, dp(22)));
        search.setPadding(dp(16), 0, dp(16), 0);
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                refresh();
            }

            @Override
            public void afterTextChanged(Editable e) {
            }
        });
        search.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent e) {
                hideKeyboard();
                return true;
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, dp(44));
        slp.setMargins(dp(12), dp(4), dp(12), dp(8));
        main.addView(search, slp);

        // tabs
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setPadding(dp(8), 0, dp(8), dp(6));
        tabViews = new TextView[TAB_NAMES.length];
        for (int i = 0; i < TAB_NAMES.length; i++) {
            final int idx = i;
            TextView t = text(TAB_NAMES[i], 14, WHITE, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(16), 0, dp(16), 0);
            t.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    tab = idx;
                    drill = null;
                    refresh();
                }
            });
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(WRAP, dp(34));
            tlp.setMargins(dp(4), 0, dp(4), 0);
            tabRow.addView(t, tlp);
            tabViews[i] = t;
        }
        hs.addView(tabRow);
        main.addView(hs, new LinearLayout.LayoutParams(MATCH, WRAP));

        // breadcrumb shown inside an artist or playlist
        crumb = text("", 16, RED, true);
        crumb.setPadding(dp(16), dp(6), dp(16), dp(6));
        crumb.setVisibility(View.GONE);
        crumb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                drill = null;
                refresh();
            }
        });
        main.addView(crumb, new LinearLayout.LayoutParams(MATCH, WRAP));

        // list + empty state
        FrameLayout listBox = new FrameLayout(this);
        list = new ListView(this);
        list.setDivider(null);
        list.setSelector(new ColorDrawable(0x22FFFFFF));
        list.setFastScrollEnabled(true);
        list.setAdapter(adapter);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                hideKeyboard();
                onRowClick(rows.get(pos));
            }
        });
        list.setOnItemLongClickListener(new android.widget.AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                onRowLongClick(rows.get(pos));
                return true;
            }
        });
        listBox.addView(list, new FrameLayout.LayoutParams(MATCH, MATCH));
        empty = new LinearLayout(this);
        empty.setOrientation(LinearLayout.VERTICAL);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(32), dp(32), dp(32), dp(32));
        emptyMsg = text("", 16, SUB, false);
        emptyMsg.setGravity(Gravity.CENTER);
        empty.addView(emptyMsg, new LinearLayout.LayoutParams(WRAP, WRAP));
        emptyBtn = new Button(this);
        emptyBtn.setTextColor(WHITE);
        emptyBtn.setAllCaps(false);
        emptyBtn.setBackground(rounded(RED, dp(22)));
        emptyBtn.setPadding(dp(24), 0, dp(24), 0);
        emptyBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onEmptyButton();
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(WRAP, dp(44));
        blp.topMargin = dp(16);
        empty.addView(emptyBtn, blp);
        listBox.addView(empty, new FrameLayout.LayoutParams(MATCH, MATCH));
        main.addView(listBox, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        // mini player
        mini = new LinearLayout(this);
        mini.setOrientation(LinearLayout.VERTICAL);
        mini.setBackground(rounded(CARD, dp(10)));
        mini.setVisibility(View.GONE);
        LinearLayout mrow = new LinearLayout(this);
        mrow.setGravity(Gravity.CENTER_VERTICAL);
        mrow.setPadding(dp(8), dp(8), dp(4), dp(6));
        miniArt = new ImageView(this);
        miniArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
        clip(miniArt, dp(6));
        mrow.addView(miniArt, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout mcol = new LinearLayout(this);
        mcol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mclp = new LinearLayout.LayoutParams(0, WRAP, 1f);
        mclp.leftMargin = dp(10);
        miniTitle = text("", 15, WHITE, true);
        miniTitle.setSingleLine(true);
        miniTitle.setEllipsize(TextUtils.TruncateAt.END);
        miniSub = text("", 12, SUB, false);
        miniSub.setSingleLine(true);
        miniSub.setEllipsize(TextUtils.TruncateAt.END);
        mcol.addView(miniTitle);
        mcol.addView(miniSub);
        mrow.addView(mcol, mclp);
        miniHeart = icon(R.drawable.ic_heart_outline, 44, WHITE);
        miniHeart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleFavCurrent();
            }
        });
        miniPlay = icon(R.drawable.ic_play, 44, WHITE);
        miniPlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (svc != null) svc.toggle();
            }
        });
        mrow.addView(miniHeart);
        mrow.addView(miniPlay);
        mini.addView(mrow, new LinearLayout.LayoutParams(MATCH, WRAP));
        miniProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        miniProgress.setProgressTintList(ColorStateList.valueOf(RED));
        miniProgress.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF3A3A3A));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(MATCH, dp(3));
        plp.setMargins(dp(10), 0, dp(10), dp(6));
        mini.addView(miniProgress, plp);
        mini.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showNow();
            }
        });
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        mlp.setMargins(dp(8), dp(4), dp(8), dp(8));
        main.addView(mini, mlp);

        buildNow();
        frame.addView(now, new FrameLayout.LayoutParams(MATCH, MATCH));
        setContentView(frame);
    }

    private void buildNow() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        now = new LinearLayout(this);
        now.setOrientation(LinearLayout.VERTICAL);
        now.setBackgroundColor(PANEL);
        now.setClickable(true); // swallow touches so the list underneath does not react
        now.setVisibility(View.GONE);
        now.setPadding(dp(20), dp(8), dp(20), dp(16));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView down = icon(R.drawable.ic_down, 44, WHITE);
        down.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideNow();
            }
        });
        top.addView(down);
        TextView lbl = text("Now playing", 14, SUB, true);
        lbl.setGravity(Gravity.CENTER);
        top.addView(lbl, new LinearLayout.LayoutParams(0, WRAP, 1f));
        top.addView(new View(this), new LinearLayout.LayoutParams(dp(44), dp(44)));
        now.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

        int artSize = Math.min(dm.widthPixels - dp(56), (int) (dm.heightPixels * 0.38f));
        nowArt = new ImageView(this);
        nowArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
        clip(nowArt, dp(14));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(artSize, artSize);
        alp.gravity = Gravity.CENTER_HORIZONTAL;
        alp.topMargin = dp(16);
        now.addView(nowArt, alp);

        LinearLayout tr = new LinearLayout(this);
        tr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout tcol = new LinearLayout(this);
        tcol.setOrientation(LinearLayout.VERTICAL);
        nowTitle = text("", 22, WHITE, true);
        nowTitle.setSingleLine(true);
        nowTitle.setEllipsize(TextUtils.TruncateAt.END);
        nowArtist = text("", 15, SUB, false);
        nowArtist.setSingleLine(true);
        nowArtist.setEllipsize(TextUtils.TruncateAt.END);
        tcol.addView(nowTitle);
        tcol.addView(nowArtist);
        tr.addView(tcol, new LinearLayout.LayoutParams(0, WRAP, 1f));
        nowHeart = icon(R.drawable.ic_heart_outline, 48, WHITE);
        nowHeart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleFavCurrent();
            }
        });
        tr.addView(nowHeart);
        LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        trlp.topMargin = dp(22);
        now.addView(tr, trlp);

        seek = new SeekBar(this);
        seek.setProgressTintList(ColorStateList.valueOf(RED));
        seek.setThumbTintList(ColorStateList.valueOf(RED));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF3A3A3A));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) nowElapsed.setText(fmt(p));
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
                dragging = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                if (svc != null) svc.seekTo(s.getProgress());
                dragging = false;
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
        slp.topMargin = dp(12);
        now.addView(seek, slp);
        LinearLayout times = new LinearLayout(this);
        nowElapsed = text("0:00", 12, SUB, false);
        nowTotal = text("0:00", 12, SUB, false);
        nowTotal.setGravity(Gravity.END);
        times.addView(nowElapsed, new LinearLayout.LayoutParams(0, WRAP, 1f));
        times.addView(nowTotal, new LinearLayout.LayoutParams(0, WRAP, 1f));
        now.addView(times, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout ctl = new LinearLayout(this);
        ctl.setGravity(Gravity.CENTER);
        nowShuffle = icon(R.drawable.ic_shuffle, 48, SUB);
        nowShuffle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (svc != null) svc.setShuffle(!svc.isShuffle());
            }
        });
        ImageView prev = icon(R.drawable.ic_prev, 56, WHITE);
        prev.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (svc != null) svc.prev();
            }
        });
        nowPlay = icon(R.drawable.ic_play, 68, WHITE);
        nowPlay.setBackground(rounded(RED, dp(34)));
        int pp = dp(68) / 4;
        nowPlay.setPadding(pp, pp, pp, pp);
        nowPlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (svc != null) svc.toggle();
            }
        });
        ImageView next = icon(R.drawable.ic_next, 56, WHITE);
        next.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (svc != null) svc.next();
            }
        });
        nowRepeat = icon(R.drawable.ic_repeat, 48, SUB);
        nowRepeat.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (svc != null) svc.cycleRepeat();
            }
        });
        ctl.addView(nowShuffle);
        ctl.addView(prev);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(68), dp(68));
        plp.setMargins(dp(8), 0, dp(8), 0);
        ctl.addView(nowPlay, plp);
        ctl.addView(next);
        ctl.addView(nowRepeat);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(MATCH, WRAP);
        clp.topMargin = dp(14);
        now.addView(ctl, clp);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setGravity(Gravity.CENTER);
        bottom.addView(pill("Add to playlist", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Song s = svc == null ? null : svc.current();
                if (s != null) addToPlaylist(s);
            }
        }));
        bottom.addView(pill("Sleep timer", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sleepDialog();
            }
        }));
        bottom.addView(pill("Up next", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                queueDialog();
            }
        }));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(MATCH, WRAP);
        blp.topMargin = dp(18);
        now.addView(bottom, blp);
    }

    private TextView pill(String label, View.OnClickListener l) {
        TextView t = text(label, 13, WHITE, true);
        t.setGravity(Gravity.CENTER);
        t.setBackground(rounded(CARD, dp(18)));
        t.setPadding(dp(14), 0, dp(14), 0);
        t.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, dp(36));
        lp.setMargins(dp(4), 0, dp(4), 0);
        t.setLayoutParams(lp);
        return t;
    }

    // ------------------------------------------------------------------ list content

    private boolean matches(Song s, String q) {
        return s.title.toLowerCase(Locale.ROOT).contains(q)
                || s.artist.toLowerCase(Locale.ROOT).contains(q)
                || s.album.toLowerCase(Locale.ROOT).contains(q);
    }

    private void refresh() {
        final String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        rows.clear();
        List<Song> src = new ArrayList<>();
        boolean groups = false;
        if (drill != null) {
            if (tab == 4) {
                for (Song s : all) if (s.artist.equalsIgnoreCase(drill)) src.add(s);
            } else if (tab == 5) {
                for (Long id : store.playlistIds(drill)) {
                    Song s = byId.get(id);
                    if (s != null) src.add(s);
                }
            }
        } else {
            switch (tab) {
                case 0:
                    src.addAll(all);
                    break;
                case 1:
                    src.addAll(all);
                    Collections.sort(src, new Comparator<Song>() {
                        @Override
                        public int compare(Song a, Song b) {
                            return Long.compare(b.dateAdded, a.dateAdded);
                        }
                    });
                    break;
                case 2:
                    for (Song s : all) if (store.plays(s.id) > 0) src.add(s);
                    Collections.sort(src, new Comparator<Song>() {
                        @Override
                        public int compare(Song a, Song b) {
                            return Integer.compare(store.plays(b.id), store.plays(a.id));
                        }
                    });
                    break;
                case 3:
                    for (Song s : all) if (store.isFav(s.id)) src.add(s);
                    break;
                default:
                    groups = true;
                    break;
            }
        }

        if (groups && tab == 4) {
            TreeMap<String, Integer> counts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Song s : all) {
                Integer n = counts.get(s.artist);
                counts.put(s.artist, n == null ? 1 : n + 1);
            }
            for (Map.Entry<String, Integer> e : counts.entrySet()) {
                if (!q.isEmpty() && !e.getKey().toLowerCase(Locale.ROOT).contains(q)) continue;
                Row r = new Row();
                r.kind = KIND_ARTIST;
                r.title = e.getKey();
                r.key = e.getKey();
                r.sub = e.getValue() + (e.getValue() == 1 ? " song" : " songs");
                rows.add(r);
            }
        } else if (groups && tab == 5) {
            if (q.isEmpty()) {
                Row n = new Row();
                n.kind = KIND_NEW;
                n.title = "New playlist";
                n.sub = "Create a playlist";
                rows.add(n);
            }
            for (String name : store.playlistNames()) {
                if (!q.isEmpty() && !name.toLowerCase(Locale.ROOT).contains(q)) continue;
                int c = store.playlistIds(name).size();
                Row r = new Row();
                r.kind = KIND_PLAYLIST;
                r.title = name;
                r.key = name;
                r.sub = c + (c == 1 ? " song" : " songs");
                rows.add(r);
            }
        } else {
            for (Song s : src) {
                if (!q.isEmpty() && !matches(s, q)) continue;
                Row r = new Row();
                r.kind = KIND_SONG;
                r.song = s;
                r.title = s.title;
                r.sub = s.album.isEmpty() ? s.artist : s.artist + " \u2022 " + s.album;
                rows.add(r);
            }
        }

        for (int i = 0; i < tabViews.length; i++) {
            boolean on = i == tab;
            tabViews[i].setTextColor(WHITE);
            tabViews[i].setBackground(rounded(on ? RED : CARD, dp(17)));
        }
        if (drill != null) {
            crumb.setText("\u2039  " + drill);
            crumb.setVisibility(View.VISIBLE);
        } else {
            crumb.setVisibility(View.GONE);
        }
        adapter.notifyDataSetChanged();
        updateEmpty();
    }

    private void updateEmpty() {
        if (!rows.isEmpty()) {
            empty.setVisibility(View.GONE);
            return;
        }
        empty.setVisibility(View.VISIBLE);
        emptyBtn.setVisibility(View.VISIBLE);
        if (!hasPerm()) {
            emptyMsg.setText("Redmax needs permission to read the music on your phone.");
            emptyBtn.setText("Allow access");
        } else if (!loaded) {
            emptyMsg.setText("Loading your music\u2026");
            emptyBtn.setVisibility(View.GONE);
        } else if (all.isEmpty()) {
            emptyMsg.setText("No music found.\nCopy songs to the Music folder on your phone, then rescan.");
            emptyBtn.setText("Rescan");
        } else if (search.getText().length() > 0) {
            emptyMsg.setText("No matches.");
            emptyBtn.setVisibility(View.GONE);
        } else {
            String m = tab == 3 ? "Tap the heart on a song to add it here."
                    : tab == 2 ? "Songs you play most often will show up here."
                    : drill != null ? "This list is empty."
                    : "Nothing here yet.";
            emptyMsg.setText(m);
            emptyBtn.setVisibility(View.GONE);
        }
    }

    private void onEmptyButton() {
        if (!hasPerm()) {
            if (prefs.getBoolean("asked", false) && !shouldShowRequestPermissionRationale(audioPerm())) {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } else {
                askPerm();
            }
        } else {
            rescan(true);
        }
    }

    // ------------------------------------------------------------------ clicks

    private void onRowClick(final Row r) {
        switch (r.kind) {
            case KIND_ARTIST:
            case KIND_PLAYLIST:
                drill = r.key;
                refresh();
                list.setSelection(0);
                break;
            case KIND_NEW:
                promptName("New playlist", "", new Cb() {
                    @Override
                    public void run(String n) {
                        if (store.createPlaylist(n)) refresh();
                        else toast("That name is already used");
                    }
                });
                break;
            default:
                final List<Song> q = new ArrayList<>();
                int start = 0;
                for (Row x : rows) {
                    if (x.song == null) continue;
                    if (x == r) start = q.size();
                    q.add(x.song);
                }
                final int st = start;
                withService(new Runnable() {
                    @Override
                    public void run() {
                        Song cur = svc.current();
                        if (cur != null && cur.id == r.song.id) {
                            if (!svc.isPlaying()) svc.toggle();
                            showNow();
                        } else {
                            svc.playQueue(q, st);
                        }
                    }
                });
                break;
        }
    }

    private void onRowLongClick(final Row r) {
        if (r.kind == KIND_SONG) {
            songMenu(r.song);
        } else if (r.kind == KIND_PLAYLIST) {
            List<String> labels = new ArrayList<>();
            List<Runnable> acts = new ArrayList<>();
            labels.add("Rename");
            acts.add(new Runnable() {
                @Override
                public void run() {
                    promptName("Rename playlist", r.key, new Cb() {
                        @Override
                        public void run(String n) {
                            if (store.renamePlaylist(r.key, n)) refresh();
                            else toast("That name is already used");
                        }
                    });
                }
            });
            labels.add("Delete");
            acts.add(new Runnable() {
                @Override
                public void run() {
                    dialog().setTitle("Delete \"" + r.key + "\"?")
                            .setMessage("The songs stay on your phone.")
                            .setPositiveButton("Delete", new android.content.DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(android.content.DialogInterface d, int w) {
                                    store.deletePlaylist(r.key);
                                    refresh();
                                }
                            })
                            .setNegativeButton("Cancel", null).show();
                }
            });
            choose(r.key, labels, acts);
        }
    }

    private void songMenu(final Song s) {
        List<String> labels = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        labels.add("Play next");
        acts.add(new Runnable() {
            @Override
            public void run() {
                withService(new Runnable() {
                    @Override
                    public void run() {
                        svc.playNext(s);
                        toast("Will play next");
                    }
                });
            }
        });
        labels.add("Add to queue");
        acts.add(new Runnable() {
            @Override
            public void run() {
                withService(new Runnable() {
                    @Override
                    public void run() {
                        svc.enqueue(s);
                        toast("Added to queue");
                    }
                });
            }
        });
        labels.add(store.isFav(s.id) ? "Remove from favorites" : "Add to favorites");
        acts.add(new Runnable() {
            @Override
            public void run() {
                store.toggleFav(s.id);
                refresh();
                onPlayerChanged();
            }
        });
        labels.add("Add to playlist");
        acts.add(new Runnable() {
            @Override
            public void run() {
                addToPlaylist(s);
            }
        });
        if (tab == 5 && drill != null) {
            labels.add("Remove from this playlist");
            acts.add(new Runnable() {
                @Override
                public void run() {
                    store.removeFromPlaylist(drill, s.id);
                    refresh();
                }
            });
        }
        choose(s.title, labels, acts);
    }

    private void choose(String title, List<String> labels, final List<Runnable> acts) {
        dialog().setTitle(title)
                .setItems(labels.toArray(new CharSequence[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        acts.get(which).run();
                    }
                }).show();
    }

    private void promptName(String title, String initial, final Cb cb) {
        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setTextColor(WHITE);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        et.setText(initial);
        et.setSelection(et.getText().length());
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(et);
        dialog().setTitle(title).setView(box)
                .setPositiveButton("OK", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        String n = et.getText().toString().trim();
                        if (!n.isEmpty()) cb.run(n);
                    }
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void addToPlaylist(final Song s) {
        final List<String> names = store.playlistNames();
        List<String> labels = new ArrayList<>(names);
        labels.add("+ New playlist\u2026");
        List<Runnable> acts = new ArrayList<>();
        for (final String n : names) {
            acts.add(new Runnable() {
                @Override
                public void run() {
                    if (store.addToPlaylist(n, s.id)) toast("Added to " + n);
                    else toast("Already in " + n);
                    refresh();
                }
            });
        }
        acts.add(new Runnable() {
            @Override
            public void run() {
                promptName("New playlist", "", new Cb() {
                    @Override
                    public void run(String n) {
                        if (store.createPlaylist(n)) {
                            store.addToPlaylist(n, s.id);
                            toast("Added to " + n);
                            refresh();
                        } else {
                            toast("That name is already used");
                        }
                    }
                });
            }
        });
        choose("Add to playlist", labels, acts);
    }

    private void showMenu() {
        List<String> labels = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        labels.add("Shuffle all songs");
        acts.add(new Runnable() {
            @Override
            public void run() {
                shuffleAll();
            }
        });
        labels.add("Sleep timer");
        acts.add(new Runnable() {
            @Override
            public void run() {
                sleepDialog();
            }
        });
        labels.add("Rescan library");
        acts.add(new Runnable() {
            @Override
            public void run() {
                rescan(true);
                toast("Scanning\u2026");
            }
        });
        labels.add(prefs.getBoolean("all_audio", false) ? "Hide voice notes and ringtones" : "Show all audio files");
        acts.add(new Runnable() {
            @Override
            public void run() {
                prefs.edit().putBoolean("all_audio", !prefs.getBoolean("all_audio", false)).apply();
                rescan(true);
            }
        });
        labels.add("Songs missing?");
        acts.add(new Runnable() {
            @Override
            public void run() {
                dialog().setTitle("Songs missing?")
                        .setMessage("Redmax plays the music that Android has found on your phone.\n\n"
                                + "\u2022 Copy your songs into the Music folder (USB cable, Bluetooth, Files app).\n"
                                + "\u2022 Allow Redmax to access music and audio when asked.\n"
                                + "\u2022 If a song is still missing, choose \"Show all audio files\" in this menu.\n"
                                + "\u2022 Supported: mp3, m4a, aac, flac, wav, ogg, opus.")
                        .setPositiveButton("OK", null).show();
            }
        });
        choose("Redmax", labels, acts);
    }

    private void sleepDialog() {
        final int[] mins = {0, 15, 30, 45, 60, 90};
        List<String> labels = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        for (final int m : mins) {
            labels.add(m == 0 ? "Off" : m + " minutes");
            acts.add(new Runnable() {
                @Override
                public void run() {
                    withService(new Runnable() {
                        @Override
                        public void run() {
                            svc.setSleepTimer(m);
                            toast(m == 0 ? "Sleep timer off" : "Music will pause in " + m + " minutes");
                        }
                    });
                }
            });
        }
        choose("Sleep timer", labels, acts);
    }

    private void queueDialog() {
        if (svc == null || svc.current() == null) return;
        final List<Song> q = svc.getQueue();
        final int cur = svc.getIndex();
        List<String> labels = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        int end = Math.min(q.size(), cur + 150);
        for (int i = Math.max(0, cur); i < end; i++) {
            final int at = i;
            labels.add((i == cur ? "\u25B6  " : "") + q.get(i).title + " \u2013 " + q.get(i).artist);
            acts.add(new Runnable() {
                @Override
                public void run() {
                    if (svc != null) svc.playAt(at);
                }
            });
        }
        choose("Up next", labels, acts);
    }

    private void shuffleAll() {
        if (all.isEmpty()) {
            toast("No songs yet");
            return;
        }
        final List<Song> copy = new ArrayList<>(all);
        withService(new Runnable() {
            @Override
            public void run() {
                svc.shuffleAll(copy);
            }
        });
    }

    private void toggleFavCurrent() {
        Song s = svc == null ? null : svc.current();
        if (s == null) return;
        store.toggleFav(s.id);
        if (tab == 3) refresh();
        onPlayerChanged();
    }

    // ------------------------------------------------------------------ now playing

    private void showNow() {
        if (nowVisible || svc == null || svc.current() == null) return;
        nowVisible = true;
        hideKeyboard();
        now.setVisibility(View.VISIBLE);
        now.setTranslationY(getResources().getDisplayMetrics().heightPixels);
        now.animate().translationY(0).setDuration(220).start();
        onPlayerChanged();
    }

    private void hideNow() {
        if (!nowVisible) return;
        nowVisible = false;
        now.animate().translationY(getResources().getDisplayMetrics().heightPixels).setDuration(200)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (!nowVisible) now.setVisibility(View.GONE);
                    }
                }).start();
    }

    @Override
    public void onPlayerChanged() {
        Song s = svc == null ? null : svc.current();
        if (s == null) {
            mini.setVisibility(View.GONE);
            if (nowVisible) hideNow();
            adapter.notifyDataSetChanged();
            return;
        }
        boolean playing = svc.isPlaying();
        boolean fav = store.isFav(s.id);
        mini.setVisibility(View.VISIBLE);
        miniTitle.setText(s.title);
        miniSub.setText(s.artist);
        Art.into(miniArt, s, dp(44));
        miniPlay.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        miniHeart.setImageResource(fav ? R.drawable.ic_heart : R.drawable.ic_heart_outline);
        miniHeart.setColorFilter(fav ? RED : WHITE);

        nowTitle.setText(s.title);
        nowArtist.setText(s.artist);
        Art.into(nowArt, s, 512);
        nowPlay.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        nowHeart.setImageResource(fav ? R.drawable.ic_heart : R.drawable.ic_heart_outline);
        nowHeart.setColorFilter(fav ? RED : WHITE);
        nowShuffle.setColorFilter(svc.isShuffle() ? RED : SUB);
        int rep = svc.getRepeat();
        nowRepeat.setImageResource(rep == 2 ? R.drawable.ic_repeat_one : R.drawable.ic_repeat);
        nowRepeat.setColorFilter(rep == 0 ? SUB : RED);
        updateProgress();
        adapter.notifyDataSetChanged();
    }

    private void updateProgress() {
        if (svc == null || svc.current() == null) return;
        int pos = svc.position();
        int dur = Math.max(1, svc.duration());
        miniProgress.setMax(dur);
        miniProgress.setProgress(pos);
        if (nowVisible && !dragging) {
            seek.setMax(dur);
            seek.setProgress(pos);
            nowElapsed.setText(fmt(pos));
            nowTotal.setText(fmt(dur));
        }
    }
}
