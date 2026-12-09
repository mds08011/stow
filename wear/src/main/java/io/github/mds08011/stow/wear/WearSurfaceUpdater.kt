package io.github.mds08011.stow.wear

import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester

/** Refreshes the Wear OS Tile and watch-face Complication when recording or queue state changes. */
object WearSurfaceUpdater {

    private const val TAG = "StowWear"

    fun refreshAll(context: Context) {
        val appContext = context.applicationContext
        try {
            TileService.getUpdater(appContext).requestUpdate(StowTileService::class.java)
        } catch (e: Exception) {
            Log.w(TAG, "Tile update request failed", e)
        }
        try {
            ComplicationDataSourceUpdateRequester.create(
                appContext,
                ComponentName(appContext, StowComplicationService::class.java)
            ).requestUpdateAll()
        } catch (e: Exception) {
            Log.w(TAG, "Complication update request failed", e)
        }
    }
}
