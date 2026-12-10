package io.github.mds08011.stow.wear

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService

/**
 * Watch-face Complication for one-tap Stow dictation directly from the watch face.
 * Supports SHORT_TEXT, MONOCHROMATIC_IMAGE, and SMALL_IMAGE slots.
 */
class StowComplicationService : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        buildData(type, recording = false, waiting = 0, tapAction = null)

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val recording = WearRecordingService.isCapturing()
        val waiting = WearAudioQueueStore.waitingCount(this) +
            WearCompletedTranscriptStore.pendingCount(this)
        return buildData(request.complicationType, recording, waiting, createTapAction())
    }

    private fun buildData(
        type: ComplicationType,
        recording: Boolean,
        waiting: Int,
        tapAction: PendingIntent?
    ): ComplicationData? {
        val iconRes = if (recording) R.drawable.ic_stop else R.drawable.ic_stat_mic
        val icon = Icon.createWithResource(this, iconRes)
        val desc = PlainComplicationText.Builder(
            if (recording) "Stop Stow recording" else "Start Stow dictation"
        ).build()

        return when (type) {
            ComplicationType.SHORT_TEXT -> {
                val label = when {
                    recording -> "Live"
                    waiting > 0 -> "${waiting}Q"
                    else -> "Stow"
                }
                ShortTextComplicationData.Builder(
                    text = PlainComplicationText.Builder(label).build(),
                    contentDescription = desc
                )
                    .setMonochromaticImage(MonochromaticImage.Builder(icon).build())
                    .setTapAction(tapAction)
                    .build()
            }
            ComplicationType.MONOCHROMATIC_IMAGE -> {
                MonochromaticImageComplicationData.Builder(
                    monochromaticImage = MonochromaticImage.Builder(icon).build(),
                    contentDescription = desc
                )
                    .setTapAction(tapAction)
                    .build()
            }
            ComplicationType.SMALL_IMAGE -> {
                SmallImageComplicationData.Builder(
                    smallImage = SmallImage.Builder(icon, SmallImageType.ICON).build(),
                    contentDescription = desc
                )
                    .setTapAction(tapAction)
                    .build()
            }
            else -> null
        }
    }

    private fun createTapAction(): PendingIntent {
        val intent = Intent(this, WearMainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(WearMainActivity.EXTRA_AUTO_START, true)
        }
        return PendingIntent.getActivity(
            this,
            201,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
}
