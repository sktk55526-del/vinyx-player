package com.rusttune.player.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.rusttune.player.MainActivity
import com.rusttune.player.PlayerStateHolder
import com.rusttune.player.service.PlaybackService
import uniffi.rusttune_core.PlaybackStatus
import java.io.File

class RustTuneWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = RustTuneWidget()
}

class WidgetPlayPauseAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        context.startService(Intent(context, PlaybackService::class.java).setAction(PlaybackService.ACTION_PLAY_PAUSE))
    }
}

class WidgetNextAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        context.startService(Intent(context, PlaybackService::class.java).setAction(PlaybackService.ACTION_NEXT))
    }
}

class WidgetPrevAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        context.startService(Intent(context, PlaybackService::class.java).setAction(PlaybackService.ACTION_PREV))
    }
}

class RustTuneWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val state = PlayerStateHolder.state.value
        val title = state.currentTrack?.title ?: "留声 · Vinyx"
        val artist = state.currentTrack?.artist ?: "点击打开曲库开始播放"
        val isPlaying = state.status == PlaybackStatus.PLAYING
        val coverBmp = loadScaledCover(state.currentTrack?.coverPath)

        provideContent {
            WidgetContent(title = title, artist = artist, isPlaying = isPlaying, coverBitmap = coverBmp)
        }
    }

    private fun loadScaledCover(coverPath: String?): Bitmap? {
        if (coverPath.isNullOrBlank()) return null
        val file = File(coverPath)
        if (!file.exists()) return null
        return runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            val raw = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            Bitmap.createScaledBitmap(raw, 128, 128, true)
        }.getOrNull()
    }

    companion object {
        suspend fun refreshAll(context: Context) {
            RustTuneWidget().updateAll(context)
        }
    }
}

@Composable
private fun WidgetContent(title: String, artist: String, isPlaying: Boolean, coverBitmap: Bitmap?) {
    Row(
        modifier = GlanceModifier
            .fillMaxSize()
            .cornerRadius(20.dp)
            .background(Color(0xFF18181C))
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .clickable(actionStartActivity<MainActivity>()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (coverBitmap != null) {
            Image(
                provider = ImageProvider(coverBitmap),
                contentDescription = "专辑封面",
                contentScale = ContentScale.Crop,
                modifier = GlanceModifier.size(48.dp).cornerRadius(10.dp),
            )
            Spacer(modifier = GlanceModifier.width(12.dp))
        }
        Column(modifier = GlanceModifier.defaultWeight()) {
            Text(
                text = title,
                maxLines = 1,
                style = TextStyle(
                    color = ColorProvider(Color(0xFFF5F5F7)),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                ),
            )
            Text(
                text = artist,
                maxLines = 1,
                style = TextStyle(
                    color = ColorProvider(Color(0xFFA1A1AA)),
                    fontSize = 12.sp,
                ),
            )
        }
        Spacer(modifier = GlanceModifier.width(10.dp))
        Text(
            text = "⏮",
            modifier = GlanceModifier.padding(6.dp).clickable(actionRunCallback<WidgetPrevAction>()),
            style = TextStyle(color = ColorProvider(Color(0xFFF5F5F7)), fontSize = 18.sp),
        )
        Text(
            text = if (isPlaying) "⏸" else "▶",
            modifier = GlanceModifier.padding(6.dp).clickable(actionRunCallback<WidgetPlayPauseAction>()),
            style = TextStyle(color = ColorProvider(Color(0xFFFF4F6B)), fontSize = 20.sp),
        )
        Text(
            text = "⏭",
            modifier = GlanceModifier.padding(6.dp).clickable(actionRunCallback<WidgetNextAction>()),
            style = TextStyle(color = ColorProvider(Color(0xFFF5F5F7)), fontSize = 18.sp),
        )
    }
}
