package com.copilot.android.service

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.copilot.android.R
import timber.log.Timber

/**
 * Home-screen widget provider. Renders quick actions (open Copilot, volume
 * down/up) via [RemoteViews]; button taps are routed through
 * [CopilotWidgetReceiver] broadcasts or a launch [PendingIntent].
 */
class CopilotWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        appWidgetIds.forEach { id ->
            appWidgetManager.updateAppWidget(id, buildViews(context))
        }
    }

    override fun onEnabled(context: Context) {
        Timber.i("Copilot widget added")
    }

    private fun buildViews(context: Context): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_copilot)

        views.setOnClickPendingIntent(
            R.id.widget_btn_ask,
            launchIntent(context),
        )
        views.setOnClickPendingIntent(
            R.id.widget_btn_vol_down,
            broadcastIntent(context, CopilotWidgetReceiver.ACTION_VOLUME_DOWN),
        )
        views.setOnClickPendingIntent(
            R.id.widget_btn_vol_up,
            broadcastIntent(context, CopilotWidgetReceiver.ACTION_VOLUME_UP),
        )
        views.setOnClickPendingIntent(
            R.id.widget_btn_lock,
            broadcastIntent(context, CopilotWidgetReceiver.ACTION_LOCK_SCREEN),
        )
        return views
    }

    private fun launchIntent(context: Context): PendingIntent {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent().setClassName(context.packageName, "com.copilot.android.ui.MainActivity")
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun broadcastIntent(context: Context, action: String): PendingIntent {
        val intent = Intent(context, CopilotWidgetReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context, action.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, CopilotWidgetProvider::class.java),
            )
            if (ids.isNotEmpty()) {
                CopilotWidgetProvider().onUpdate(context, manager, ids)
            }
        }
    }
}
