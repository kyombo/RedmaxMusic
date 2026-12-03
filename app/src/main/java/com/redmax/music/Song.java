package com.redmax.music;

import android.net.Uri;

/** One audio file in the phone's media library. */
final class Song {
    final long id;
    final String title;
    final String artist;
    final String album;
    final long durationMs;
    final long dateAdded;
    final long albumId;
    final Uri uri;

    Song(long id, String title, String artist, String album, long durationMs, long dateAdded, long albumId, Uri uri) {
        this.id = id;
        this.title = title;
        this.artist = artist;
        this.album = album;
        this.durationMs = durationMs;
        this.dateAdded = dateAdded;
        this.albumId = albumId;
        this.uri = uri;
    }
}
