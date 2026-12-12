package com.brunomendessm.cleanlauncher;

import android.content.Context;
import android.database.Cursor;
import android.media.tv.TvContract;
import android.os.Build;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Reads the system "Watch Next" list (Android TV's continue-watching row) that TV apps publish.
 * Needs READ_TV_LISTINGS (asked at runtime) plus READ_EPG_DATA (granted at install).
 */
final class WatchNext {
    static final int LIMIT = 20;

    static final class Item {
        long id;
        String pkg, title, episodeTitle, season, episode, art, intentUri;
        long position, duration, engaged;

        /** Playback progress 0..1, or -1 when unknown. */
        float progress() {
            return duration > 0 && position > 0 ? Math.min(1f, (float) position / duration) : -1f;
        }
    }

    private static final String[] PROJECTION = {
            "_id", "package_name", "title", "episode_title", "season_display_number", "episode_display_number",
            "poster_art_uri", "thumbnail_uri", "intent_uri", "last_playback_position_millis", "duration_millis",
            "last_engagement_time_utc_millis", "browsable",
    };

    /** Most recent first, one entry per show and app, only browsable items. Empty when unavailable. */
    static List<Item> load(Context c) {
        List<Item> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT < 26) return out;
        Set<String> seen = new HashSet<>();
        try (Cursor cur = c.getContentResolver().query(TvContract.WatchNextPrograms.CONTENT_URI, PROJECTION,
                null, null, "last_engagement_time_utc_millis DESC")) {
            if (cur == null) return out;
            while (cur.moveToNext() && out.size() < LIMIT) {
                if (cur.getInt(12) == 0) continue;
                Item it = new Item();
                it.id = cur.getLong(0);
                it.pkg = cur.getString(1);
                it.title = cur.getString(2);
                it.episodeTitle = cur.getString(3);
                it.season = cur.getString(4);
                it.episode = cur.getString(5);
                String poster = cur.getString(6), thumb = cur.getString(7);
                it.art = thumb != null ? thumb : poster;
                it.intentUri = cur.getString(8);
                it.position = cur.getLong(9);
                it.duration = cur.getLong(10);
                it.engaged = cur.getLong(11);
                if (it.pkg == null || it.title == null) continue;
                if (!seen.add(it.pkg + "\n" + it.title)) continue;
                out.add(it);
            }
        } catch (Throwable ignored) {
            // No permission or no TV provider on this device: no row.
        }
        return out;
    }

    /** Cheap fingerprint to skip rebuilding the row when nothing changed. */
    static String signature(List<Item> items) {
        StringBuilder sb = new StringBuilder();
        for (Item it : items) sb.append(it.id).append(':').append(it.engaged).append(':').append(it.position).append(';');
        return sb.toString();
    }
}
