package com.music.bitchord.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import androidx.media3.common.Player
import com.music.bitchord.MainActivity
import com.music.bitchord.R
import com.music.bitchord.playback.PlayerDeepLink
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/**
 * The queue widget: the track playing now over the list of what comes next.
 *
 * Its own provider rather than a size of [MediaWidget], because most of it is a
 * *collection* — a scrolling list, which a [RemoteViews] cannot express on its
 * own. The list is served by [MediaWidgetQueueService], whose rows are built
 * from the same [MediaWidgetSnapshot] the rest of the widget draws from; this
 * class only draws the header and hands the host the adapter to fill the list
 * with.
 *
 * Unlike the other widgets there is almost nothing to render asynchronously:
 * the header is text and five glyphs, and the two pictures are the header's
 * rounded cover — one size, shared by every instance — and the card's own
 * backdrop, the cover blurred to colour at each card's exact size. Both are
 * remembered by [MediaWidgetArt], so the only await is the cover on a track
 * whose art is not in that cache yet.
 */
class MediaWidgetQueue : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        renderAsync(context, ids)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        id: Int,
        newOptions: Bundle?,
    ) {
        renderAsync(context, intArrayOf(id))
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        for (id in ids) {
            lastCard.remove(id)
            renderSeq.remove(id)
        }
    }

    override fun onDisabled(context: Context) {
        lastArt = null
        lastCard.clear()
        renderSeq.clear()
    }

    private fun renderAsync(context: Context, ids: IntArray) {
        val pending = goAsync()
        val app = context.applicationContext
        scope.launch {
            try {
                render(app, ids)
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    companion object {

        /** Redraws every placed queue widget. Called from [MediaWidget.refresh]. */
        internal fun refresh(context: Context) {
            val app = context.applicationContext
            scope.launch {
                val manager = runCatching { AppWidgetManager.getInstance(app) }.getOrNull() ?: return@launch
                val ids = runCatching {
                    manager.getAppWidgetIds(ComponentName(app, MediaWidgetQueue::class.java))
                }.getOrNull()
                if (ids == null || ids.isEmpty()) return@launch
                render(app, ids)
            }
        }

        private suspend fun render(context: Context, ids: IntArray) {
            val manager = runCatching { AppWidgetManager.getInstance(context) }.getOrNull() ?: return
            val snapshot = MediaWidgetSnapshot.load(context)
            val key = snapshot.artworkUrl
            val resources = context.resources
            val artPx = resources.getDimensionPixelSize(R.dimen.widget_queue_art)
            val artRadiusPx = resources.getDimension(R.dimen.widget_queue_art_radius)
            val cardRadiusPx = resources.getDimension(R.dimen.widget_queue_radius)
            for (id in ids) {
                // Claims this instance for this render. A render started later
                // takes the id over, and any push this one makes afterwards —
                // the cover fetch can run for seconds — is dropped rather than
                // landing last with the snapshot it began on. See push.
                val seq = renderSeq.merge(id, 1, Int::plus) ?: 1
                val size = cardSize(context, manager, id)
                val cachedArt = key?.let { MediaWidgetArt.peekSquare(it, artPx, artRadiusPx) }
                val cachedCard = key?.let { MediaWidgetArt.peekCard(it, size.widthPx, size.heightPx) }
                // The list is a separate view tree the factory rebuilds, and it
                // is not redrawn by pushing this RemoteViews — the host has to
                // be told its data moved. Told before the push, so the push is
                // the last word on the list: it carries the scroll to the
                // playing row, which a list that had just been reset to the top
                // by the reload would otherwise undo.
                runCatching { manager.notifyAppWidgetViewDataChanged(id, R.id.widget_queue_list) }
                // The header first, with whichever of the two pictures is to
                // hand, so a tap on play is answered before any fetch. See
                // MediaWidget.render.
                manager.push(
                    id,
                    seq,
                    views(context, snapshot, id, cachedArt ?: lastArt, cachedCard ?: lastCard[id]),
                )
                if (cachedArt != null && cachedCard != null) continue
                // No cover at all means both pictures are null and the layout's
                // own placeholder is the answer — and the old ones must be
                // cleared rather than kept, which is what the nulls below do.
                val drawn = withTimeoutOrNull(RENDER_TIMEOUT_MS) {
                    val art = cachedArt ?: key?.let {
                        MediaWidgetArt.square(context, snapshot.artworkUrl, artPx, artRadiusPx, it)
                    }
                    val card = cachedCard ?: key?.let {
                        MediaWidgetArt.card(
                            context = context,
                            artworkUrl = snapshot.artworkUrl,
                            widthPx = size.widthPx,
                            heightPx = size.heightPx,
                            cornerRadiusPx = cardRadiusPx,
                            key = it,
                        )
                    }
                    art to card
                } ?: continue
                val (art, card) = drawn
                lastArt = art
                // ConcurrentHashMap refuses null, so a card that has gone is
                // removed rather than stored — which is what makes the next
                // push fall back to the layout's flat panel.
                if (card != null) lastCard[id] = card else lastCard.remove(id)
                manager.push(id, seq, views(context, snapshot, id, art, card))
            }
        }

        private fun views(
            context: Context,
            snapshot: MediaWidgetSnapshot,
            id: Int,
            art: Bitmap?,
            card: Bitmap?,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_media_queue)
            art?.let { views.setImageViewBitmap(R.id.widget_art, it) }
            if (card != null) {
                // The cover, blurred to colour, takes the flat panel's place
                // rather than joining it: both are translucent, so leaving the
                // panel underneath would darken the card twice over.
                views.setImageViewBitmap(R.id.widget_queue_bg, card)
                views.setInt(R.id.widget_queue_card, "setBackgroundResource", 0)
            }

            views.setTextViewText(
                R.id.widget_title,
                if (snapshot.hasTrack) snapshot.title else context.getString(R.string.widget_nothing_played),
            )
            views.setTextViewText(R.id.widget_artist, snapshot.artist)
            views.setViewVisibility(
                R.id.widget_artist,
                if (snapshot.artist.isBlank()) View.GONE else View.VISIBLE,
            )

            views.setTextViewText(
                R.id.widget_queue_label,
                if (snapshot.hasTrack) {
                    context.getString(
                        R.string.widget_queue_position,
                        (snapshot.queueCurrent + 1).coerceAtLeast(1),
                        snapshot.queueTotal,
                    )
                } else {
                    context.getString(R.string.widget_queue_heading)
                },
            )

            // The list and the PendingIntent behind every row of it. The rows
            // themselves set which item they name — see QueueFactory.
            views.setRemoteAdapter(R.id.widget_queue_list, adapterIntent(context, id))
            views.setPendingIntentTemplate(
                R.id.widget_queue_list,
                MediaWidgetActions.queueTemplate(context),
            )
            views.setEmptyView(R.id.widget_queue_list, R.id.widget_queue_empty)
            views.setTextViewText(
                R.id.widget_queue_empty,
                context.getString(R.string.widget_queue_empty),
            )
            // Scroll the list so the playing row is on screen. The list is the
            // host's own AdapterView, filled by the factory, so the one lever
            // here is its scrolling method. The snapshot can be a window onto a
            // longer queue, so the row is counted from where that window opens;
            // everything else — the songs already played included — stays in
            // the list, merely scrolled out of the way. Must come after
            // setRemoteAdapter, so the adapter is in place when the host scrolls.
            val playingRow = (snapshot.queueCurrent - snapshot.queueStart)
                .coerceIn(0, (snapshot.queue.size - 1).coerceAtLeast(0))
            views.setInt(R.id.widget_queue_list, "setSelection", playingRow)

            views.setImageViewResource(
                R.id.widget_toggle,
                if (snapshot.isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
            )
            views.setContentDescription(
                R.id.widget_toggle,
                context.getString(if (snapshot.isPlaying) R.string.widget_pause else R.string.widget_play),
            )

            // Shuffle and Repeat are toggles, so both carry a filled disc behind
            // the glyph when they are on, the way the player's own queue pills
            // do, and the glyph goes dark against it. The disc is what says "on";
            // the ink keeps it legible, and the pair is what tells Repeat's off
            // and all states apart — they share a glyph, so before the disc was
            // the only difference and the two looked the same. Repeat has three
            // states, so it swaps its glyph too — off, all, one.
            views.setInt(
                R.id.widget_shuffle,
                "setBackgroundResource",
                if (snapshot.shuffleEnabled) {
                    R.drawable.widget_toggle_on
                } else {
                    R.drawable.widget_transport_button
                },
            )
            views.setToggleInk(R.id.widget_shuffle, snapshot.shuffleEnabled)
            views.setContentDescription(
                R.id.widget_shuffle,
                context.getString(if (snapshot.shuffleEnabled) R.string.shuffle_on else R.string.shuffle_off),
            )
            views.setImageViewResource(
                R.id.widget_repeat,
                if (snapshot.repeatMode == Player.REPEAT_MODE_ONE) {
                    R.drawable.ic_widget_repeat_one
                } else {
                    R.drawable.ic_widget_repeat
                },
            )
            val repeatOn = snapshot.repeatMode != Player.REPEAT_MODE_OFF
            views.setInt(
                R.id.widget_repeat,
                "setBackgroundResource",
                if (repeatOn) R.drawable.widget_toggle_on else R.drawable.widget_transport_button,
            )
            views.setToggleInk(R.id.widget_repeat, repeatOn)
            views.setContentDescription(
                R.id.widget_repeat,
                context.getString(
                    when (snapshot.repeatMode) {
                        Player.REPEAT_MODE_ONE -> R.string.widget_repeat_one
                        Player.REPEAT_MODE_ALL -> R.string.widget_repeat_all
                        else -> R.string.widget_repeat_off
                    },
                ),
            )

            val open = openPlayer(context)
            views.setOnClickPendingIntent(R.id.widget_now, open)

            if (snapshot.hasTrack) {
                views.setImageAlpha(R.id.widget_toggle, ALPHA_ENABLED)
                views.setImageAlpha(R.id.widget_shuffle, ALPHA_ENABLED)
                views.setImageAlpha(R.id.widget_repeat, ALPHA_ENABLED)
                // Dimmed at the ends of the queue, matching the media
                // notification with the same commands unavailable.
                views.setImageAlpha(
                    R.id.widget_previous,
                    if (snapshot.hasPrevious) ALPHA_ENABLED else ALPHA_DISABLED,
                )
                views.setImageAlpha(
                    R.id.widget_next,
                    if (snapshot.hasNext) ALPHA_ENABLED else ALPHA_DISABLED,
                )
                for ((button, action) in ACTIONS) {
                    views.setOnClickPendingIntent(button, MediaWidgetActions.pendingIntent(context, action))
                }
            } else {
                // Nothing to control; every button opens the app. See MediaWidget.views.
                for ((button, _) in ACTIONS) {
                    views.setImageAlpha(button, ALPHA_DISABLED)
                    views.setOnClickPendingIntent(button, open)
                }
            }
            return views
        }

        /**
         * The Intent the host uses to ask [MediaWidgetQueueService] for the rows.
         *
         * The data URI has to differ per instance: the host caches a factory
         * against this Intent, so two widgets sharing one would scroll together
         * and show each other's rows.
         */
        private fun adapterIntent(context: Context, id: Int): Intent {
            val intent = Intent(context, MediaWidgetQueueService::class.java)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            intent.data = Uri.parse(intent.toUri(Intent.URI_INTENT_SCHEME))
            return intent
        }

        /**
         * The size of this instance's card, in bitmap pixels — the widget's own
         * size less the gutter the layout leaves round it.
         *
         * The options bundle reports a range rather than a size: the smallest
         * the host will make the widget in one orientation and the largest in
         * the other. Portrait wants min-width and max-height, landscape the
         * reverse, read for the orientation in force now so the backdrop lands
         * the way the card on screen is shaped.
         */
        private fun cardSize(context: Context, manager: AppWidgetManager, id: Int): CardSize {
            val options = runCatching { manager.getAppWidgetOptions(id) }.getOrNull()
            val landscape =
                context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val widthDp = options?.getInt(
                if (landscape) {
                    AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH
                } else {
                    AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH
                },
            )?.takeIf { it > 0 } ?: FALLBACK_WIDTH_DP
            val heightDp = options?.getInt(
                if (landscape) {
                    AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT
                } else {
                    AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT
                },
            )?.takeIf { it > 0 } ?: FALLBACK_HEIGHT_DP

            val resources = context.resources
            val density = resources.displayMetrics.density
            val gutter = resources.getDimensionPixelSize(R.dimen.widget_queue_padding)
            val rawWidth = (widthDp * density).roundToInt() - gutter * 2
            val rawHeight = (heightDp * density).roundToInt() - gutter * 2
            // Every widget update parcels this bitmap to the host, which keeps it
            // for as long as the widget is on screen. Bounded so a tablet-sized
            // instance cannot hand over something absurd; at phone sizes it
            // never binds.
            val longest = maxOf(rawWidth, rawHeight)
            val scale = if (longest > MAX_BITMAP_PX) MAX_BITMAP_PX / longest else 1f
            return CardSize(
                widthPx = (rawWidth * scale).roundToInt().coerceAtLeast(1),
                heightPx = (rawHeight * scale).roundToInt().coerceAtLeast(1),
            )
        }

        /** One instance's card, in bitmap pixels. @see cardSize */
        private class CardSize(val widthPx: Int, val heightPx: Int)

        private fun RemoteViews.setImageAlpha(viewId: Int, alpha: Int) =
            setInt(viewId, "setImageAlpha", alpha)

        /**
         * Colours a toggle glyph for its state: dark ink on the disc
         * [R.drawable.widget_toggle_on] fills in when the toggle is on, the
         * plain white glyph when it is off.
         *
         * Without the ink a white glyph would vanish into that white disc; and
         * without both together a toggle that is on looks like one that is off,
         * which is what made Repeat's off state pass for "all" and take a second
         * tap to leave.
         */
        private fun RemoteViews.setToggleInk(viewId: Int, on: Boolean) =
            setInt(viewId, "setColorFilter", if (on) Color.BLACK else Color.WHITE)

        /** Same intent as [MediaWidget]'s, and why it has no action is explained there. */
        private fun openPlayer(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(PlayerDeepLink.EXTRA_OPEN_PLAYER, true)
            return PendingIntent.getActivity(
                context,
                REQUEST_OPEN_PLAYER,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Applies [views] unless a render that began later has since claimed
         * this instance, in which case this push is stale and dropped.
         *
         * The cover fetch can take seconds. Without this, a render started
         * before a play or pause landed after the one that followed it and put
         * the transport back to the state it had been drawn with — the button
         * showing the state before the tap, not after.
         */
        private fun AppWidgetManager.push(id: Int, seq: Int, views: RemoteViews) {
            if (renderSeq[id] != seq) return
            runCatching { updateAppWidget(id, views) }
        }

        /** The five transport buttons, and the action each one sends. */
        private val ACTIONS = listOf(
            R.id.widget_shuffle to MediaWidgetActions.ACTION_SHUFFLE,
            R.id.widget_previous to MediaWidgetActions.ACTION_PREVIOUS,
            R.id.widget_toggle to MediaWidgetActions.ACTION_TOGGLE,
            R.id.widget_next to MediaWidgetActions.ACTION_NEXT,
            R.id.widget_repeat to MediaWidgetActions.ACTION_REPEAT,
        )

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** The cover the header currently shows. @see render */
        @Volatile
        private var lastArt: Bitmap? = null

        /** The card backdrop each instance currently shows. @see render */
        private val lastCard = ConcurrentHashMap<Int, Bitmap>()

        /**
         * The latest render claimed for each instance, so a push from an older
         * one can tell it has been superseded. @see push
         */
        private val renderSeq = ConcurrentHashMap<Int, Int>()

        /**
         * Four cells by the launcher's 70n − 30 arithmetic, for a host that
         * hasn't said. This widget's picker entry is 4×4.
         */
        private const val FALLBACK_WIDTH_DP = 250

        private const val FALLBACK_HEIGHT_DP = 250

        /** Bounds the bitmap parcelled to the host on a tablet-wide instance. */
        private const val MAX_BITMAP_PX = 1_200f

        private const val RENDER_TIMEOUT_MS = 8_000L

        private const val ALPHA_ENABLED = 255
        private const val ALPHA_DISABLED = 90

        private const val REQUEST_OPEN_PLAYER = 0
    }
}
