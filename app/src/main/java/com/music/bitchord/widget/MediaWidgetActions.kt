package com.music.bitchord.widget

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.music.bitchord.playback.ACTION_CYCLE_REPEAT
import com.music.bitchord.playback.ACTION_TOGGLE_FAVORITE
import com.music.bitchord.playback.ACTION_TOGGLE_PLAYBACK
import com.music.bitchord.playback.ACTION_TOGGLE_SHUFFLE
import com.music.bitchord.playback.PlaybackService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The widget's transport buttons.
 *
 * Playback is reached by **binding** the session, never by starting it. That is
 * the whole reason this is possible at all: `startService` and
 * `startForegroundService` are refused from the background on API 26+ and 31+,
 * and a tap on a home-screen widget is the background — but `bindService` is not
 * restricted, and a `MediaController` binds. Same handshake the app itself uses,
 * from [rememberMediaController][com.music.bitchord.playback.rememberMediaController].
 *
 * Binding also creates [PlaybackService] when needed; its bounded persisted
 * queue is restored before the controller connects, so widget playback works
 * after process death without serializing the full live queue on progress ticks.
 */
class MediaWidgetActions : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action?.takeIf { it in ACTIONS } ?: return
        // Only the queue rows carry one; every other action leaves it at -1.
        val index = intent.getIntExtra(EXTRA_QUEUE_INDEX, INDEX_NONE)
        val app = context.applicationContext

        // Held open across the connect: a controller that arrives after the
        // broadcast has returned arrives in a process that may already be gone.
        val pending = goAsync()
        val handler = Handler(Looper.getMainLooper())
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()

        val done = AtomicBoolean(false)
        fun release() {
            if (!done.compareAndSet(false, true)) return
            MediaController.releaseFuture(future)
            runCatching { pending.finish() }
        }

        future.addListener(
            {
                runCatching { future.get() }.getOrNull()?.let { controller ->
                    runCatching { controller.execute(action, index) }
                }
                // Not released on the spot. The command has been sent, but the
                // service still has a stream to resolve before it goes foreground
                // and can hold itself up; dropping the last binding inside that
                // window is how a tap on play ends with a service that shut down
                // instead of one that started playing.
                handler.postDelayed(::release, SETTLE_MS)
            },
            ContextCompat.getMainExecutor(app),
        )
        // If the service never comes up, nothing above ever runs — and a
        // PendingResult that is never finished is a broadcast the system waits out
        // and then reports as not responding.
        handler.postDelayed(::release, GIVE_UP_MS)
    }

    private fun MediaController.execute(action: String, index: Int) {
        // No live or restored queue means the buttons have nothing to control.
        if (mediaItemCount == 0) return
        when (action) {
            // Play/Pause and Repeat are decided by the service, not here.
            //
            // A controller built for a tap answers `playWhenReady` and
            // `repeatMode` from the state it has heard by the time it connects,
            // and in the moment between connecting and the session's first state
            // it still reports the defaults — so a tap could be read a step
            // behind: Repeat took two taps to reach one and then one to leave it,
            // and Play/Pause could come out a no-op that left the glyph where it
            // was. The service holds the live session, so the decision is made
            // there and the state it changes republishes the widget.
            ACTION_TOGGLE -> sendCustomCommand(
                SessionCommand(ACTION_TOGGLE_PLAYBACK, Bundle.EMPTY),
                Bundle.EMPTY,
            )
            // Skipping does not start anything that wasn't already started —
            // skipping while paused leaves you paused, here as everywhere else.
            // The prepare is so the new track actually loads, and so the session
            // reports it and the widget follows.
            ACTION_NEXT -> {
                seekToNextMediaItem()
                prepareIfIdle()
            }
            ACTION_PREVIOUS -> {
                seekToPreviousMediaItem()
                prepareIfIdle()
            }
            // The same session commands the notification's Favorite and Shuffle
            // send, so the service does the work — optimistic like with a
            // YouTube write behind it, shuffle as one queue transaction — and
            // republishes the widget state when it has.
            ACTION_LIKE -> sendCustomCommand(
                SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY),
                Bundle.EMPTY,
            )
            ACTION_SHUFFLE -> sendCustomCommand(
                SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY),
                Bundle.EMPTY,
            )
            // The service cycles the mode — off → all → one → off, the phone's
            // own order — and persists it, so the widget never reads a repeat
            // mode it might be a step behind on. See the ACTION_TOGGLE note.
            ACTION_REPEAT -> sendCustomCommand(
                SessionCommand(ACTION_CYCLE_REPEAT, Bundle.EMPTY),
                Bundle.EMPTY,
            )
            // A tap on a queue row. The index is the player's own, taken from
            // the snapshot the row was drawn from, so it lands on the item the
            // row named. Starts playing rather than merely cueing, which is
            // what a tap on a queue row means everywhere else in the app.
            ACTION_PLAY_ITEM -> if (index in 0 until mediaItemCount) {
                seekTo(index, 0L)
                prepareIfIdle()
                play()
            }
        }
    }

    /** An idle player ignores transport commands until it is prepared. */
    private fun MediaController.prepareIfIdle() {
        if (playbackState == Player.STATE_IDLE) prepare()
    }

    companion object {

        const val ACTION_TOGGLE = "com.music.bitchord.widget.TOGGLE"
        const val ACTION_NEXT = "com.music.bitchord.widget.NEXT"
        const val ACTION_PREVIOUS = "com.music.bitchord.widget.PREVIOUS"
        const val ACTION_LIKE = "com.music.bitchord.widget.LIKE"
        const val ACTION_SHUFFLE = "com.music.bitchord.widget.SHUFFLE"
        const val ACTION_REPEAT = "com.music.bitchord.widget.REPEAT"
        const val ACTION_PLAY_ITEM = "com.music.bitchord.widget.PLAY_ITEM"

        /** Absolute queue index a row's tap names. On the fill-in Intent, not this one. */
        const val EXTRA_QUEUE_INDEX = "com.music.bitchord.widget.QUEUE_INDEX"

        fun pendingIntent(context: Context, action: String): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                // Distinct per action, so the buttons cannot collapse into
                // one PendingIntent — extras are ignored when they are compared,
                // and only the request code and the action tell them apart.
                REQUEST_BASE + ACTIONS.indexOf(action),
                Intent(context, MediaWidgetActions::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        /**
         * The one PendingIntent behind every row of the queue widget.
         *
         * Its per-row index rides on the fill-in Intent each row carries, which
         * the host merges into this before sending — the only way a collection
         * widget can tell its otherwise identical rows apart, since it may not
         * put a PendingIntent on them itself.
         *
         * **Mutable**, unlike the transport above, and that is deliberate: since
         * API 31 an immutable PendingIntent refuses to be sent with a fill-in
         * Intent at all, so a mutable one is what makes the row taps land.
         */
        fun queueTemplate(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                REQUEST_QUEUE_TEMPLATE,
                Intent(context, MediaWidgetActions::class.java).setAction(ACTION_PLAY_ITEM),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )

        private val ACTIONS =
            listOf(
                ACTION_TOGGLE,
                ACTION_NEXT,
                ACTION_PREVIOUS,
                ACTION_LIKE,
                ACTION_SHUFFLE,
                ACTION_REPEAT,
                ACTION_PLAY_ITEM,
            )

        /** What a row's index reads as when the Intent never carried one. */
        private const val INDEX_NONE = -1

        private const val REQUEST_BASE = 100

        /** The queue rows' shared template, clear of the transport's range. */
        private const val REQUEST_QUEUE_TEMPLATE = 200

        /** How long the binding is kept after the command, so the service can settle. */
        private const val SETTLE_MS = 2_000L

        /** Backstop for a session that never connects. Inside the broadcast window. */
        private const val GIVE_UP_MS = 7_000L
    }
}
