package com.music.bitchord.widget

import android.content.Context
import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject

/**
 * Everything a home-screen widget needs to know about playback.
 *
 * Persisted rather than read live, because a widget outlives the app. It is on
 * screen while the process is dead, after a reboot, and in the seconds before a
 * launcher's first update reaches us — none of which a
 * [MediaController][androidx.media3.session.MediaController] can serve, since
 * connecting one means starting [PlaybackService][com.music.bitchord.playback.PlaybackService]
 * just to find out what to draw. So the service writes here whenever the answer
 * changes ([publishWidgetState][com.music.bitchord.playback.PlaybackService]) and
 * the widget only ever reads a file.
 */
internal data class MediaWidgetSnapshot(
    val mediaId: String?,
    val title: String,
    val artist: String,
    val artworkUrl: String?,
    /**
     * Whether the transport should show a pause glyph.
     *
     * This tracks `player.playWhenReady`, **not** `player.isPlaying`. The
     * difference matters more here than almost anywhere else in the app: a
     * YouTube track has to be resolved through NewPipe before it can buffer, and
     * that can run for seconds, all of which `isPlaying` spends false. Keyed on
     * it, a widget would answer a tap by leaving the play glyph exactly where it
     * was — the one thing that makes a control feel broken. `playWhenReady`
     * flips the instant the command lands, which is also what the media
     * notification shows.
     */
    val isPlaying: Boolean,
    val hasPrevious: Boolean,
    val hasNext: Boolean,
    /** Whether the track is liked. Drawn by the 4×1 widget's star. */
    val isLiked: Boolean = false,
    /**
     * Whether Like is offered for this track at all — the player's own rule:
     * signed in, and not a local file or a download. The star is hidden, not
     * disabled, when it is false, as it is in the player.
     */
    val canLike: Boolean = false,
    /** Whether shuffle is on. Drawn by the 4×1 widget's Shuffle. */
    val shuffleEnabled: Boolean = false,
    /**
     * The player's repeat mode: [Player.REPEAT_MODE_OFF], [Player.REPEAT_MODE_ALL]
     * or [Player.REPEAT_MODE_ONE]. Drawn by the queue widget's Repeat button,
     * which cycles through the three in that order.
     */
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    /**
     * The rows the queue widget scrolls through.
     *
     * A window of the queue, not necessarily all of it — see [queueStart] and
     * [queueTotal]. Kept here rather than asked of the player by the widget
     * because a [RemoteViewsFactory][android.widget.RemoteViewsService.RemoteViewsFactory]
     * runs without one: binding a
     * [MediaController][androidx.media3.session.MediaController] to read the
     * queue would start the service every time the launcher scrolled a row in.
     */
    val queue: List<MediaWidgetQueueItem> = emptyList(),
    /** Absolute index in the player's queue of [queue]'s first row. */
    val queueStart: Int = 0,
    /** How many items the player's queue holds, of which [queue] may be a window. */
    val queueTotal: Int = 0,
    /** Absolute index of the item playing now, or -1 when none is set. */
    val queueCurrent: Int = -1,
) {
    /** Whether there is a track to draw at all. */
    val hasTrack: Boolean get() = mediaId != null

    companion object {

        val EMPTY = MediaWidgetSnapshot(
            mediaId = null,
            title = "",
            artist = "",
            artworkUrl = null,
            isPlaying = false,
            hasPrevious = false,
            hasNext = false,
        )

        fun save(context: Context, snapshot: MediaWidgetSnapshot) {
            prefs(context).edit()
                .putString(KEY_MEDIA_ID, snapshot.mediaId)
                .putString(KEY_TITLE, snapshot.title)
                .putString(KEY_ARTIST, snapshot.artist)
                .putString(KEY_ARTWORK, snapshot.artworkUrl)
                .putBoolean(KEY_PLAYING, snapshot.isPlaying)
                .putBoolean(KEY_HAS_PREVIOUS, snapshot.hasPrevious)
                .putBoolean(KEY_HAS_NEXT, snapshot.hasNext)
                .putBoolean(KEY_LIKED, snapshot.isLiked)
                .putBoolean(KEY_CAN_LIKE, snapshot.canLike)
                .putBoolean(KEY_SHUFFLE, snapshot.shuffleEnabled)
                .putInt(KEY_REPEAT, snapshot.repeatMode)
                .putString(KEY_QUEUE, encodeQueue(snapshot.queue))
                .putInt(KEY_QUEUE_START, snapshot.queueStart)
                .putInt(KEY_QUEUE_TOTAL, snapshot.queueTotal)
                .putInt(KEY_QUEUE_CURRENT, snapshot.queueCurrent)
                .apply()
        }

        /** The last state published by the live playback service. */
        fun load(context: Context): MediaWidgetSnapshot {
            val prefs = prefs(context)
            val mediaId = prefs.getString(KEY_MEDIA_ID, null)
            if (mediaId != null) {
                return MediaWidgetSnapshot(
                    mediaId = mediaId,
                    title = prefs.getString(KEY_TITLE, "").orEmpty(),
                    artist = prefs.getString(KEY_ARTIST, "").orEmpty(),
                    artworkUrl = prefs.getString(KEY_ARTWORK, null),
                    isPlaying = prefs.getBoolean(KEY_PLAYING, false),
                    hasPrevious = prefs.getBoolean(KEY_HAS_PREVIOUS, false),
                    hasNext = prefs.getBoolean(KEY_HAS_NEXT, false),
                    isLiked = prefs.getBoolean(KEY_LIKED, false),
                    canLike = prefs.getBoolean(KEY_CAN_LIKE, false),
                    shuffleEnabled = prefs.getBoolean(KEY_SHUFFLE, false),
                    repeatMode = prefs.getInt(KEY_REPEAT, Player.REPEAT_MODE_OFF),
                    queue = decodeQueue(prefs.getString(KEY_QUEUE, null)),
                    queueStart = prefs.getInt(KEY_QUEUE_START, 0),
                    queueTotal = prefs.getInt(KEY_QUEUE_TOTAL, 0),
                    queueCurrent = prefs.getInt(KEY_QUEUE_CURRENT, -1),
                )
            }
            return EMPTY
        }

        /** Where the snapshot lives; the Quick Settings tile watches it for changes. */
        fun prefs(context: Context) =
            context.getSharedPreferences("bitchord_widget", Context.MODE_PRIVATE)

        private const val KEY_MEDIA_ID = "media_id"
        private const val KEY_TITLE = "title"
        private const val KEY_ARTIST = "artist"
        private const val KEY_ARTWORK = "artwork"
        private const val KEY_PLAYING = "playing"
        private const val KEY_HAS_PREVIOUS = "has_previous"
        private const val KEY_HAS_NEXT = "has_next"
        private const val KEY_LIKED = "liked"
        private const val KEY_CAN_LIKE = "can_like"
        private const val KEY_SHUFFLE = "shuffle"
        private const val KEY_REPEAT = "repeat"
        private const val KEY_QUEUE = "queue"
        private const val KEY_QUEUE_START = "queue_start"
        private const val KEY_QUEUE_TOTAL = "queue_total"
        private const val KEY_QUEUE_CURRENT = "queue_current"

        private const val JSON_TITLE = "t"
        private const val JSON_ARTIST = "a"
        private const val JSON_DURATION = "d"

        /**
         * The queue as a JSON array of `{t, a, d}` objects, or an empty string
         * when there is none.
         *
         * JSON rather than a delimiter-joined string because a track title is
         * arbitrary text: `A - B` or a title containing whatever separator was
         * chosen would split into the wrong fields, and escaping it correctly
         * is what JSON already is.
         */
        private fun encodeQueue(queue: List<MediaWidgetQueueItem>): String {
            if (queue.isEmpty()) return ""
            val rows = JSONArray()
            for (item in queue) {
                rows.put(
                    JSONObject()
                        .put(JSON_TITLE, item.title)
                        .put(JSON_ARTIST, item.artist)
                        .put(JSON_DURATION, item.durationText),
                )
            }
            return rows.toString()
        }

        /** Never throws: a snapshot that cannot be read is an empty queue, not a crash. */
        private fun decodeQueue(encoded: String?): List<MediaWidgetQueueItem> {
            if (encoded.isNullOrEmpty()) return emptyList()
            return runCatching {
                val rows = JSONArray(encoded)
                buildList(rows.length()) {
                    for (index in 0 until rows.length()) {
                        val row = rows.optJSONObject(index) ?: continue
                        add(
                            MediaWidgetQueueItem(
                                title = row.optString(JSON_TITLE),
                                artist = row.optString(JSON_ARTIST),
                                durationText = row.optString(JSON_DURATION),
                            ),
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}

/**
 * One row of the queue widget: the three things a list row shows.
 *
 * Deliberately not a [Song][com.music.bitchord.data.model.Song]: the widget
 * never resolves, likes or plays one of these directly — tapping a row only
 * names its index, and the service plays whatever is at that index — so
 * carrying ids, artwork and source through SharedPreferences would be weight
 * with no reader.
 */
internal data class MediaWidgetQueueItem(
    val title: String,
    val artist: String,
    val durationText: String,
)
