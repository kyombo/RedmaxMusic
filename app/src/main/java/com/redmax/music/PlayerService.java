package com.redmax.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Plays the queue with the framework MediaPlayer. Keeps playing with the screen off (foreground service),
 * shows a notification with controls, supports lock-screen / Bluetooth / headset buttons through a MediaSession,
 * pauses for calls and when headphones are unplugged.
 */
public class PlayerService extends Service {
    static final String ACT_TOGGLE = "com.redmax.music.TOGGLE";
    static final String ACT_NEXT = "com.redmax.music.NEXT";
    static final String ACT_PREV = "com.redmax.music.PREV";
    private static final String CHANNEL = "redmax_playback";
    private static final int NOTIF_ID = 11;

    interface Listener {
        void onPlayerChanged();
    }

    class LocalBinder extends Binder {
        PlayerService get() {
            return PlayerService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Song> original = new ArrayList<>();
    private final List<Song> queue = new ArrayList<>();
    private int index = -1;
    private boolean shuffle;
    private int repeat; // 0 = off, 1 = all, 2 = one

    private MediaPlayer mp;
    private boolean prepared;
    private boolean wantPlay;
    private boolean resumeOnFocus;
    private boolean foreground;
    private int errorStreak;

    private MediaSession session;
    private AudioManager am;
    private NotificationManager nm;
    private AudioFocusRequest focusReq;
    private Listener listener;
    private Bitmap artBmp;
    private Song artFor;
    private long sleepAt;

    private final AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build();

    private final Runnable sleepRun = new Runnable() {
        @Override
        public void run() {
            sleepAt = 0;
            pause();
        }
    };

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (isPlaying()) pause();
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = new AudioManager.OnAudioFocusChangeListener() {
        @Override
        public void onAudioFocusChange(int change) {
            try {
                switch (change) {
                    case AudioManager.AUDIOFOCUS_GAIN:
                        if (mp != null && prepared) {
                            mp.setVolume(1f, 1f);
                            if (resumeOnFocus) {
                                resumeOnFocus = false;
                                mp.start();
                            }
                        }
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS:
                        wantPlay = false;
                        resumeOnFocus = false;
                        if (mp != null && prepared && mp.isPlaying()) mp.pause();
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                        if (mp != null && prepared && mp.isPlaying()) {
                            mp.pause();
                            resumeOnFocus = true;
                        }
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                        if (mp != null && prepared) mp.setVolume(0.2f, 0.2f);
                        break;
                    default:
                        break;
                }
            } catch (IllegalStateException ignored) {
            }
            publish();
        }
    };

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        SharedPreferences sp = getSharedPreferences("redmax_player", MODE_PRIVATE);
        shuffle = sp.getBoolean("shuffle", false);
        repeat = sp.getInt("repeat", 0);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW));
        }
        session = new MediaSession(this, "Redmax");
        setSessionFlags();
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                resume();
            }

            @Override
            public void onPause() {
                pause();
            }

            @Override
            public void onSkipToNext() {
                next();
            }

            @Override
            public void onSkipToPrevious() {
                prev();
            }

            @Override
            public void onSeekTo(long pos) {
                seekTo((int) pos);
            }

            @Override
            public void onStop() {
                pause();
            }
        });
        registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
    }

    @SuppressWarnings("deprecation")
    private void setSessionFlags() {
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String a = intent.getAction();
            if (ACT_TOGGLE.equals(a)) toggle();
            else if (ACT_NEXT.equals(a)) next();
            else if (ACT_PREV.equals(a)) prev();
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!isPlaying()) stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(noisy);
        } catch (Exception ignored) {
        }
        releasePlayer();
        abandonFocus();
        session.setActive(false);
        session.release();
        nm.cancel(NOTIF_ID);
        super.onDestroy();
    }

    // ------------------------------------------------------------------ public API (main thread)

    void setListener(Listener l) {
        listener = l;
    }

    Song current() {
        return index >= 0 && index < queue.size() ? queue.get(index) : null;
    }

    List<Song> getQueue() {
        return new ArrayList<>(queue);
    }

    int getIndex() {
        return index;
    }

    boolean isShuffle() {
        return shuffle;
    }

    int getRepeat() {
        return repeat;
    }

    boolean isPlaying() {
        if (mp == null) return false;
        if (!prepared) return wantPlay;
        try {
            return mp.isPlaying();
        } catch (IllegalStateException e) {
            return false;
        }
    }

    int position() {
        if (mp == null || !prepared) return 0;
        try {
            return mp.getCurrentPosition();
        } catch (IllegalStateException e) {
            return 0;
        }
    }

    int duration() {
        if (mp != null && prepared) {
            try {
                int d = mp.getDuration();
                if (d > 0) return d;
            } catch (IllegalStateException ignored) {
            }
        }
        Song s = current();
        return s == null ? 0 : (int) s.durationMs;
    }

    void playQueue(List<Song> songs, int start) {
        if (songs.isEmpty() || start < 0 || start >= songs.size()) return;
        original.clear();
        original.addAll(songs);
        queue.clear();
        queue.addAll(songs);
        index = start;
        if (shuffle) shuffleKeeping(queue.get(index));
        errorStreak = 0;
        startCurrent(true);
    }

    void shuffleAll(List<Song> songs) {
        if (songs.isEmpty()) return;
        shuffle = true;
        saveFlags();
        playQueue(songs, new Random().nextInt(songs.size()));
    }

    void playAt(int i) {
        if (i < 0 || i >= queue.size()) return;
        index = i;
        errorStreak = 0;
        startCurrent(true);
    }

    void enqueue(Song s) {
        if (queue.isEmpty()) {
            List<Song> one = new ArrayList<>();
            one.add(s);
            playQueue(one, 0);
            return;
        }
        original.add(s);
        queue.add(s);
        publish();
    }

    void playNext(Song s) {
        if (queue.isEmpty()) {
            enqueue(s);
            return;
        }
        original.add(s);
        queue.add(Math.min(index + 1, queue.size()), s);
        publish();
    }

    void toggle() {
        if (isPlaying()) pause();
        else resume();
    }

    void resume() {
        if (current() == null) return;
        if (mp == null) {
            startCurrent(true);
            return;
        }
        wantPlay = true;
        if (prepared) startPlayback();
        else publish();
    }

    void pause() {
        wantPlay = false;
        resumeOnFocus = false;
        try {
            if (mp != null && prepared && mp.isPlaying()) mp.pause();
        } catch (IllegalStateException ignored) {
        }
        abandonFocus();
        publish();
    }

    void next() {
        if (queue.isEmpty()) return;
        index = index + 1 < queue.size() ? index + 1 : 0;
        errorStreak = 0;
        startCurrent(true);
    }

    void prev() {
        if (queue.isEmpty()) return;
        if (position() > 3000) {
            seekTo(0);
            return;
        }
        index = index > 0 ? index - 1 : (repeat == 1 ? queue.size() - 1 : 0);
        errorStreak = 0;
        startCurrent(true);
    }

    void seekTo(int ms) {
        if (mp == null || !prepared) return;
        try {
            mp.seekTo(Math.max(0, ms));
        } catch (IllegalStateException ignored) {
        }
        updateSession();
    }

    void setShuffle(boolean on) {
        shuffle = on;
        saveFlags();
        Song cur = current();
        if (cur != null) {
            if (on) {
                shuffleKeeping(cur);
            } else {
                queue.clear();
                queue.addAll(original);
                index = Math.max(0, queue.indexOf(cur));
            }
        }
        publish();
    }

    void cycleRepeat() {
        repeat = (repeat + 1) % 3;
        saveFlags();
        publish();
    }

    /** 0 turns the timer off. */
    void setSleepTimer(int minutes) {
        main.removeCallbacks(sleepRun);
        if (minutes > 0) {
            sleepAt = SystemClock.elapsedRealtime() + minutes * 60_000L;
            main.postDelayed(sleepRun, minutes * 60_000L);
        } else {
            sleepAt = 0;
        }
        publish();
    }

    /** Milliseconds until the sleep timer fires, or 0 when it is off. */
    long sleepRemaining() {
        return sleepAt == 0 ? 0 : Math.max(0, sleepAt - SystemClock.elapsedRealtime());
    }

    // ------------------------------------------------------------------ internals

    private void saveFlags() {
        getSharedPreferences("redmax_player", MODE_PRIVATE).edit()
                .putBoolean("shuffle", shuffle).putInt("repeat", repeat).apply();
    }

    private void shuffleKeeping(Song first) {
        queue.clear();
        queue.addAll(original);
        Collections.shuffle(queue);
        queue.remove(first);
        queue.add(0, first);
        index = 0;
    }

    private void startCurrent(boolean play) {
        Song s = current();
        if (s == null) return;
        wantPlay = play;
        resumeOnFocus = false;
        releasePlayer();
        mp = new MediaPlayer();
        mp.setAudioAttributes(attrs);
        mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        final MediaPlayer me = mp;
        mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override
            public void onPrepared(MediaPlayer m) {
                if (m != me || me != mp) return;
                prepared = true;
                errorStreak = 0;
                if (wantPlay) startPlayback();
                else publish();
            }
        });
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer m) {
                if (m != me || me != mp) return;
                onSongEnded();
            }
        });
        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer m, int what, int extra) {
                if (m == me && me == mp) onBadSong();
                return true;
            }
        });
        try {
            mp.setDataSource(getApplicationContext(), s.uri);
            mp.prepareAsync();
        } catch (Exception e) {
            onBadSong();
            return;
        }
        if (play) Store.get(this).addPlay(s.id);
        session.setActive(true);
        loadArt(s);
        publish();
    }

    private void startPlayback() {
        if (mp == null || !prepared) return;
        if (!requestFocus()) {
            wantPlay = false;
            publish();
            return;
        }
        try {
            mp.setVolume(1f, 1f);
            mp.start();
        } catch (IllegalStateException e) {
            onBadSong();
            return;
        }
        resumeOnFocus = false;
        publish();
    }

    private void onSongEnded() {
        if (repeat == 2) {
            try {
                mp.seekTo(0);
                mp.start();
                Song s = current();
                if (s != null) Store.get(this).addPlay(s.id);
            } catch (IllegalStateException e) {
                onBadSong();
            }
            return;
        }
        errorStreak = 0;
        if (index + 1 < queue.size()) {
            index++;
            startCurrent(true);
        } else if (repeat == 1) {
            index = 0;
            startCurrent(true);
        } else {
            index = 0;
            startCurrent(false); // end of queue: show the first song again, paused
        }
    }

    private void onBadSong() {
        errorStreak++;
        if (errorStreak >= Math.max(1, Math.min(queue.size(), 5)) || index + 1 >= queue.size()) {
            errorStreak = 0;
            wantPlay = false;
            releasePlayer();
            Toast.makeText(this, "This file can't be played", Toast.LENGTH_SHORT).show();
            publish();
            return;
        }
        Toast.makeText(this, "Skipping a file that can't be played", Toast.LENGTH_SHORT).show();
        index++;
        startCurrent(true);
    }

    private void releasePlayer() {
        if (mp != null) {
            mp.setOnPreparedListener(null);
            mp.setOnCompletionListener(null);
            mp.setOnErrorListener(null);
            try {
                mp.release();
            } catch (Exception ignored) {
            }
            mp = null;
        }
        prepared = false;
    }

    private boolean requestFocus() {
        int r;
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusReq == null) {
                focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(focusListener)
                        .build();
            }
            r = am.requestAudioFocus(focusReq);
        } else {
            r = requestFocusLegacy();
        }
        return r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    @SuppressWarnings("deprecation")
    private int requestFocusLegacy() {
        return am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
    }

    private void abandonFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusReq != null) am.abandonAudioFocusRequest(focusReq);
        } else {
            abandonFocusLegacy();
        }
    }

    @SuppressWarnings("deprecation")
    private void abandonFocusLegacy() {
        am.abandonAudioFocus(focusListener);
    }

    private void loadArt(final Song s) {
        artBmp = null;
        artFor = null;
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Bitmap b = Art.loadOrTile(app, s, 512);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (current() == s) {
                            artBmp = b;
                            artFor = s;
                            publish();
                        }
                    }
                });
            }
        }).start();
    }

    // ------------------------------------------------------------------ session + notification

    private void updateSession() {
        Song s = current();
        if (s != null) {
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, s.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, s.artist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, s.album)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, duration());
            if (artBmp != null && artFor == s) mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artBmp);
            session.setMetadata(mb.build());
        }
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_STOP;
        boolean playing = isPlaying();
        int st = s == null ? PlaybackState.STATE_NONE : (playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED);
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(st, position(), playing ? 1f : 0f, SystemClock.elapsedRealtime())
                .build());
    }

    private PendingIntent actionIntent(String action, int req) {
        Intent i = new Intent(this, PlayerService.class).setAction(action);
        return PendingIntent.getService(this, req, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildNotification() {
        Song s = current();
        boolean playing = isPlaying();
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        b.setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(s == null ? "Redmax" : s.title)
                .setContentText(s == null ? "" : s.artist)
                .setContentIntent(content)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(playing);
        if (artBmp != null && artFor == s) b.setLargeIcon(artBmp);
        b.addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_prev),
                "Previous", actionIntent(ACT_PREV, 1)).build());
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, playing ? R.drawable.ic_pause : R.drawable.ic_play),
                playing ? "Pause" : "Play", actionIntent(ACT_TOGGLE, 2)).build());
        b.addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_next),
                "Next", actionIntent(ACT_NEXT, 3)).build());
        b.setStyle(new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    /** Pushes the current state to the media session, the notification and the open screen. */
    private void publish() {
        updateSession();
        if (current() != null) {
            Notification n = buildNotification();
            if (isPlaying()) {
                try {
                    if (!foreground) {
                        if (Build.VERSION.SDK_INT >= 29) {
                            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                        } else {
                            startForeground(NOTIF_ID, n);
                        }
                        foreground = true;
                    } else {
                        nm.notify(NOTIF_ID, n);
                    }
                } catch (Exception e) {
                    nm.notify(NOTIF_ID, n); // the system refused foreground mode; playback itself is not affected
                }
            } else {
                if (foreground) {
                    leaveForeground();
                    foreground = false;
                }
                nm.notify(NOTIF_ID, n);
            }
        }
        if (listener != null) listener.onPlayerChanged();
    }

    @SuppressWarnings("deprecation")
    private void leaveForeground() {
        stopForeground(false);
    }
}
