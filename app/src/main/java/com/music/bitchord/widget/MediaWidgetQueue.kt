package com.music.bitchord.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import com.music.bitchord.MainActivity
import com.music.bitchord.R
import com.music.bitchord.playback.PlayerDeepLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
 * the header is text and three glyphs, and the one picture is the round cover,
 * which [MediaWidgetArt] caches across every instance. So the push is cheap and
 * the only await is the cover on a track whose art is not in that cache yet.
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

    override fun onDisabled(context: Context) {
        lastArt = null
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
            val artPx = context.resources.getDimensionPixelSize(R.dimen.widget_queue_art)
            for (id in ids) {
                val cached = key?.let { MediaWidgetArt.peekCircle(it, artPx) }
                // The header first, with whatever cover is to hand, so a tap on
                // play is answered before any fetch. See MediaWidget.render.
                manager.push(id, views(context, snapshot, id, cached ?: lastArt))
                // The list is a separate view tree the factory rebuilds, and it
                // is not redrawn by pushing this RemoteViews — the host has to
                // be told its data moved.
                runCatching { manager.notifyAppWidgetViewDataChanged(id, R.id.widget_queue_list) }
                if (cached != null) continue
                // No key at all means no cover to fetch: the placeholder is the
                // answer, and the old one must be cleared rather than kept.
                val art = if (key == null) {
                    null
                } else {
                    withTimeoutOrNull(RENDER_TIMEOUT_MS) {
                        MediaWidgetArt.circle(context, snapshot.artworkUrl, artPx, key)
                    } ?: continue
                }
                lastArt = art
                manager.push(id, views(context, snapshot, id, art))
            }
        }

        private fun views(
            context: Context,
            snapshot: MediaWidgetSnapshot,
            id: Int,
            art: Bitmap?,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_media_queue)
            art?.let { views.setImageViewBitmap(R.id.widget_art, it) }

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

            views.setImageViewResource(
                R.id.widget_toggle,
                if (snapshot.isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
            )
            views.setContentDescription(
                R.id.widget_toggle,
                context.getString(if (snapshot.isPlaying) R.string.widget_pause else R.string.widget_play),
            )

            val open = openPlayer(context)
            views.setOnClickPendingIntent(R.id.widget_now, open)

            if (snapshot.hasTrack) {
                views.setImageAlpha(R.id.widget_toggle, ALPHA_ENABLED)
                views.setImageAlpha(
                    R.id.widget_previous,
                    if (snapshot.hasPrevious) ALPHA_ENABLED else ALPHA_DISABLED,
                )
                views.setImageAlpha(
                    R.id.widget_next,
                    if (snapshot.hasNext) ALPHA_ENABLED else ALPHA_DISABLED,
                )
                views.setOnClickPendingIntent(
                    R.id.widget_toggle,
                    MediaWidgetActions.pendingIntent(context, MediaWidgetActions.ACTION_TOGGLE),
                )
                views.setOnClickPendingIntent(
                    R.id.widget_previous,
                    MediaWidgetActions.pendingIntent(context, MediaWidgetActions.ACTION_PREVIOUS),
                )
                views.setOnClickPendingIntent(
                    R.id.widget_next,
                    MediaWidgetActions.pendingIntent(context, MediaWidgetActions.ACTION_NEXT),
                )
            } else {
                // Nothing to control; every button opens the app. See MediaWidget.views.
                for (button in TRANSPORT) {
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

        private fun RemoteViews.setImageAlpha(viewId: Int, alpha: Int) =
            setInt(viewId, "setImageAlpha", alpha)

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

        private fun AppWidgetManager.push(id: Int, views: RemoteViews) {
            runCatching { updateAppWidget(id, views) }
        }

        private val TRANSPORT =
            intArrayOf(R.id.widget_previous, R.id.widget_toggle, R.id.widget_next)

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** The round cover the header currently shows. @see render */
        @Volatile
        private var lastArt: Bitmap? = null

        private const val RENDER_TIMEOUT_MS = 8_000L

        private const val ALPHA_ENABLED = 255
        private const val ALPHA_DISABLED = 90

        private const val REQUEST_OPEN_PLAYER = 0
    }
}
