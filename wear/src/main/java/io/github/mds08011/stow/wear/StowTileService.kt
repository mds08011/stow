package io.github.mds08011.stow.wear

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material.Button
import androidx.wear.protolayout.material.ButtonColors
import androidx.wear.protolayout.material.Text
import androidx.wear.protolayout.material.Typography
import androidx.wear.protolayout.material.layouts.PrimaryLayout
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Wear OS Tile for one-tap wrist dictation.
 *
 * Swiping to the Stow tile and tapping the circular button launches [WearMainActivity] with
 * [WearMainActivity.EXTRA_AUTO_START] so recording begins (or stops) in one tap.
 */
class StowTileService : TileService() {

    companion object {
        private const val RESOURCES_VERSION = "1"
        private const val ICON_MIC = "ic_stow_tile_mic"
        private const val ICON_STOP = "ic_stow_tile_stop"
        private const val COLOR_IDLE = 0xFF6200EE.toInt()
        private const val COLOR_RECORDING = 0xFFD32F2F.toInt()
        private const val COLOR_WHITE = 0xFFFFFFFF.toInt()
        private const val COLOR_MUTED = 0xFFBDBDBD.toInt()
    }

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest
    ): ListenableFuture<TileBuilders.Tile> {
        val recording = WearRecordingService.isCapturing()
        val waiting = WearAudioQueueStore.waitingCount(this) +
            WearCompletedTranscriptStore.pendingCount(this)

        val launchActivity = ActionBuilders.AndroidActivity.Builder()
            .setPackageName(packageName)
            .setClassName(WearMainActivity::class.java.name)
            .addKeyToExtraMapping(
                WearMainActivity.EXTRA_AUTO_START,
                ActionBuilders.AndroidBooleanExtra.Builder().setValue(true).build()
            )
            .addKeyToExtraMapping(
                WearMainActivity.EXTRA_INTENDED_ACTION,
                ActionBuilders.AndroidStringExtra.Builder()
                    .setValue(if (recording) WearMainActivity.INTENT_ACTION_STOP else WearMainActivity.INTENT_ACTION_START)
                    .build()
            )
            .build()

        val clickable = ModifiersBuilders.Clickable.Builder()
            .setId("stow_tile_toggle")
            .setOnClick(
                ActionBuilders.LaunchAction.Builder()
                    .setAndroidActivity(launchActivity)
                    .build()
            )
            .build()

        val buttonColors = ButtonColors(
            ColorBuilders.argb(if (recording) COLOR_RECORDING else COLOR_IDLE),
            ColorBuilders.argb(COLOR_WHITE)
        )

        val actionButton = Button.Builder(this, clickable)
            .setContentDescription(if (recording) "Stop recording" else "Start recording")
            .setIconContent(if (recording) ICON_STOP else ICON_MIC)
            .setButtonColors(buttonColors)
            .build()

        val primaryLabel = Text.Builder(this, if (recording) "Recording" else "Stow")
            .setTypography(Typography.TYPOGRAPHY_TITLE3)
            .setColor(ColorBuilders.argb(COLOR_WHITE))
            .build()

        val secondaryText = when {
            recording -> "Tap to stop"
            waiting == 1 -> "1 note waiting"
            waiting > 1 -> "$waiting notes waiting"
            else -> "Tap to dictate"
        }

        val secondaryLabel = Text.Builder(this, secondaryText)
            .setTypography(Typography.TYPOGRAPHY_CAPTION1)
            .setColor(ColorBuilders.argb(COLOR_MUTED))
            .build()

        val layout = PrimaryLayout.Builder(requestParams.deviceConfiguration)
            .setPrimaryLabelTextContent(primaryLabel)
            .setContent(actionButton)
            .setSecondaryLabelTextContent(secondaryLabel)
            .build()

        val timeline = TimelineBuilders.Timeline.fromLayoutElement(layout)

        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setTileTimeline(timeline)
            .build()

        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<ResourceBuilders.Resources> {
        val resources = ResourceBuilders.Resources.Builder()
            .setVersion(RESOURCES_VERSION)
            .addIdToImageMapping(
                ICON_MIC,
                ResourceBuilders.ImageResource.Builder()
                    .setAndroidResourceByResId(
                        ResourceBuilders.AndroidImageResourceByResId.Builder()
                            .setResourceId(R.drawable.ic_stat_mic)
                            .build()
                    )
                    .build()
            )
            .addIdToImageMapping(
                ICON_STOP,
                ResourceBuilders.ImageResource.Builder()
                    .setAndroidResourceByResId(
                        ResourceBuilders.AndroidImageResourceByResId.Builder()
                            .setResourceId(R.drawable.ic_stop)
                            .build()
                    )
                    .build()
            )
            .build()
        return Futures.immediateFuture(resources)
    }
}
