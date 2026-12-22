package com.music.bitchord.widget

import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.core.content.ContextCompat
import com.music.bitchord.R

/**
 * The rows of the queue widget — the scrolling half of [MediaWidgetQueue].
 *
 * A [RemoteViewsService] because that is the only way a widget can serve a list:
 * the host binds this and pulls one row at a time, so the widget can scroll
 * without every row being parcelled into a single [RemoteViews].
 *
 * The rows come from [MediaWidgetSnapshot], the same file the header is drawn
 * from. There is no player here and none is needed — [onDataSetChanged] is the
 * whole of it, and it runs on a binder thread, so reading a preferences file is
 * all the work there is.
 */
class MediaWidgetQueueService : RemoteViewsService() {

    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        QueueFactory(applicationContext)
}

private class QueueFactory(private val context: Context) :
    RemoteViewsService.RemoteViewsFactory {

    /**
     * Replaced by [onDataSetChanged] on the binder thread and read again from
     * [getViewAt]; volatile so a row built after a refresh sees the new queue.
     */
    @Volatile
    private var snapshot = MediaWidgetSnapshot.EMPTY

    /**
     * Runs each time the host wants the list again, which is every time
     * [MediaWidgetQueue] pushes a refresh and calls
     * [android.appwidget.AppWidgetManager.notifyAppWidgetViewDataChanged]. The
     * snapshot is re-read here rather than cached across it, because this is the
     * one moment the file is known to have moved.
     */
    override fun onDataSetChanged() {
        snapshot = MediaWidgetSnapshot.load(context)
    }

    override fun onCreate() {}

    override fun onDestroy() {}

    override fun getCount(): Int = snapshot.queue.size

    override fun getViewAt(position: Int): RemoteViews? {
        val item = snapshot.queue.getOrNull(position) ?: return null
        // The snapshot may be a window onto a longer queue, so what marks the
        // playing row and what its tap names are this row's position in the
        // *player's* queue, not in the list.
        val absolute = snapshot.queueStart + position
        val playing = absolute == snapshot.queueCurrent

        val views = RemoteViews(context.packageName, R.layout.widget_media_queue_item)
        views.setTextViewText(R.id.widget_queue_index, (absolute + 1).toString())
        views.setTextViewText(R.id.widget_queue_title, item.title)
        views.setTextViewText(R.id.widget_queue_artist, item.artist)
        views.setTextViewText(R.id.widget_queue_duration, item.durationText)

        // The playing row swaps its number for a play mark, the way the app's
        // own queue does, and takes the accent colour. Both states are written
        // every time: the host recycles these views, so a row that has stopped
        // being the playing one has to be put back to the plain colour by hand.
        views.setViewVisibility(R.id.widget_queue_index, if (playing) View.GONE else View.VISIBLE)
        views.setViewVisibility(R.id.widget_queue_current, if (playing) View.VISIBLE else View.GONE)
        views.setTextColor(
            R.id.widget_queue_title,
            ContextCompat.getColor(
                context,
                if (playing) R.color.bitchord_red_light else R.color.white,
            ),
        )

        // No action and no PendingIntent here: a collection row may not carry
        // one. It names its item, and the host merges this into the template
        // PendingIntent set on the list. See MediaWidgetActions.queueTemplate.
        views.setOnClickFillInIntent(
            R.id.widget_queue_item,
            Intent().putExtra(MediaWidgetActions.EXTRA_QUEUE_INDEX, absolute),
        )
        return views
    }

    /** Rows are cheap to build, so there is nothing to show while they are made. */
    override fun getLoadingView(): RemoteViews? = null

    override fun getViewTypeCount(): Int = 1

    override fun getItemId(position: Int): Long = position.toLong()

    override fun hasStableIds(): Boolean = false
}
