package com.mediakraft.roomlights.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import com.mediakraft.roomlights.R
import com.mediakraft.roomlights.data.AppContainer
import com.mediakraft.roomlights.data.MoodPreset
import com.mediakraft.roomlights.protocol.Cmd
import com.mediakraft.roomlights.protocol.LightState
import com.mediakraft.roomlights.protocol.Rgb
import com.mediakraft.roomlights.protocol.StripConfig
import com.mediakraft.roomlights.protocol.StripInfo
import com.mediakraft.roomlights.protocol.Zone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The home-screen widget. One row high: Bed, Desk and All off. Made taller, it also has a
 * switch for every strip. It is see-through glass in the colour that is playing: the desk's
 * (its mood, or its plain colour) when the desk is lit, otherwise the bed's.
 *
 * A tap works without opening the app: the app's own connection to the light is used (and
 * made first, when the app was not running).
 */
class RoomWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = show(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) =
        show(context)

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (action != ACTION_BED && action != ACTION_DESK && action != ACTION_ALL_OFF && action != ACTION_STRIP) return
        val strip = intent.getIntExtra(EXTRA_STRIP, 0)

        // the light answers within a few seconds or not at all; a broadcast may take 10 s
        val pending = goAsync()
        scope.launch {
            try {
                val sent = withTimeoutOrNull(TAP_TIMEOUT_MS) {
                    val state = AppContainer.awaitLight()
                    val repo = AppContainer.lightingRepository
                    if (action == ACTION_STRIP) {
                        // the strips arrive in the CONFIG line, just after the first STATE
                        var info = repo.stripConfig.value.strips.firstOrNull { it.number == strip }
                        if (repo.stats.value.linesIn < 3) {
                            delay(400)
                            info = repo.stripConfig.value.strips.firstOrNull { it.number == strip }
                        }
                        if (info != null) AppContainer.setStripEnabled(strip, info.leds == 0)
                        info != null
                    } else {
                        repo.send(commandFor(action, state))
                    }
                } == true
                if (!sent) withContext(Dispatchers.Main) {
                    Toast.makeText(context, R.string.widget_no_light, Toast.LENGTH_SHORT).show()
                }
            } finally {
                AppContainer.widgetDone()
                pending.finish()
            }
        }
    }

    companion object {
        private const val ACTION_BED = "com.mediakraft.roomlights.widget.BED"
        private const val ACTION_DESK = "com.mediakraft.roomlights.widget.DESK"
        private const val ACTION_ALL_OFF = "com.mediakraft.roomlights.widget.ALL_OFF"
        private const val ACTION_STRIP = "com.mediakraft.roomlights.widget.STRIP"
        private const val EXTRA_STRIP = "strip"
        private const val TAP_TIMEOUT_MS = 8500L

        /** From this height (dp) on, the widget also shows the strips. */
        private const val TALL_FROM_DP = 100

        private const val GLASS = 0x101014      // the widget's own dark, before the light tints it
        private const val WHITE = 0xFFFFFF

        private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

        private val STRIP_CELLS = intArrayOf(
            R.id.widget_strip_1, R.id.widget_strip_2, R.id.widget_strip_3, R.id.widget_strip_4,
            R.id.widget_strip_5, R.id.widget_strip_6, R.id.widget_strip_7, R.id.widget_strip_8
        )
        private val STRIP_BGS = intArrayOf(
            R.id.widget_strip_1_bg, R.id.widget_strip_2_bg, R.id.widget_strip_3_bg, R.id.widget_strip_4_bg,
            R.id.widget_strip_5_bg, R.id.widget_strip_6_bg, R.id.widget_strip_7_bg, R.id.widget_strip_8_bg
        )
        private val STRIP_TEXTS = intArrayOf(
            R.id.widget_strip_1_text, R.id.widget_strip_2_text, R.id.widget_strip_3_text, R.id.widget_strip_4_text,
            R.id.widget_strip_5_text, R.id.widget_strip_6_text, R.id.widget_strip_7_text, R.id.widget_strip_8_text
        )

        /** The desk counts as lit while a mood plays on it, like the power button of the Desk tab. */
        private fun deskLit(state: LightState) = state.moodId != 0 || state.desk.on

        private fun commandFor(action: String, state: LightState): String = when (action) {
            ACTION_BED -> if (state.bed.on) Cmd.bedOff() else Cmd.bedOn()
            // DESK_ON brings back the mood that DESK_OFF switched off (firmware 4.0.1+)
            ACTION_DESK -> if (deskLit(state)) Cmd.deskOff() else Cmd.deskOn()
            else -> Cmd.allOff()
        }

        private fun tap(context: Context, action: String, strip: Int = 0): PendingIntent = PendingIntent.getBroadcast(
            context, strip,
            Intent(context, RoomWidgetProvider::class.java).setAction(action).putExtra(EXTRA_STRIP, strip),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // ---- colours ----

        /** The colour at full strength: a dim red is still shown as red, not as near black. */
        private fun vivid(c: Rgb): Int {
            val max = maxOf(c.r, c.g, c.b)
            if (max == 0) return WHITE
            return ((c.r * 255 / max) shl 16) or ((c.g * 255 / max) shl 8) or (c.b * 255 / max)
        }

        private fun rgbOf(color: Int) = Rgb((color shr 16) and 0xFF, (color shr 8) and 0xFF, color and 0xFF)

        private fun blend(a: Int, b: Int, share: Float): Int {
            val x = rgbOf(a)
            val y = rgbOf(b)
            fun mix(p: Int, q: Int) = (p + (q - p) * share).toInt().coerceIn(0, 255)
            return (mix(x.r, y.r) shl 16) or (mix(x.g, y.g) shl 8) or mix(x.b, y.b)
        }

        /** Dark writing on a bright button, white on a dark or see-through one. */
        private fun inkOn(color: Int): Int {
            val c = rgbOf(color)
            return if (c.r * 0.299 + c.g * 0.587 + c.b * 0.114 > 150) 0xFF16130E.toInt() else 0xFFFFFFFF.toInt()
        }

        private fun RemoteViews.paint(bgId: Int, color: Int, alpha: Int) {
            setInt(bgId, "setColorFilter", 0xFF000000.toInt() or color)
            setInt(bgId, "setImageAlpha", alpha)
        }

        /** A button of the light: filled with the light's colour when on, a trace of glass when off. */
        private fun RemoteViews.button(bgId: Int, textId: Int, on: Boolean, color: Int) {
            if (on) {
                paint(bgId, color, 235)
                setTextColor(textId, inkOn(color))
            } else {
                paint(bgId, WHITE, 34)
                setTextColor(textId, 0xE6FFFFFF.toInt())
            }
        }

        /** Draws every placed widget from what the light last reported. */
        fun show(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, RoomWidgetProvider::class.java))
            if (ids.isEmpty()) return

            val repo = AppContainer.lightingRepository
            val state = repo.lightState.value
            val config = repo.stripConfig.value
            val mood = state?.takeIf { it.moodId != 0 }?.let { s -> AppContainer.moodPresets.value.firstOrNull { it.wireId == s.moodId } }

            for (id in ids) {
                val tall = manager.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) >= TALL_FROM_DP
                manager.updateAppWidget(id, build(context, state, config, mood, tall))
            }
        }

        private fun build(context: Context, state: LightState?, config: StripConfig, mood: MoodPreset?, tall: Boolean): RemoteViews {
            val views = RemoteViews(context.packageName, if (tall) R.layout.widget_room_tall else R.layout.widget_room)

            val bedOn = state?.bed?.on == true
            val deskOn = state != null && deskLit(state)
            val bedColor = state?.let { vivid(it.bed.color) } ?: WHITE
            // a mood shows its brightest colour; without one the desk has its plain colour
            val deskColor = when {
                state == null -> WHITE
                state.moodId != 0 -> mood?.colors?.maxByOrNull { c -> rgbOf(c).let { it.r + it.g + it.b } }?.let { vivid(rgbOf(it)) } ?: vivid(state.desk.color)
                else -> vivid(state.desk.color)
            }

            // the glass takes the colour that is playing: the desk first, otherwise the bed
            val playing = if (deskOn) deskColor else if (bedOn) bedColor else null
            if (playing != null) views.paint(R.id.widget_bg, blend(GLASS, playing, 0.26f), 150)
            else views.paint(R.id.widget_bg, GLASS, 125)

            views.button(R.id.widget_bed_bg, R.id.widget_bed_text, bedOn, bedColor)
            views.button(R.id.widget_desk_bg, R.id.widget_desk_text, deskOn, deskColor)
            views.button(R.id.widget_all_off_bg, R.id.widget_all_off_text, false, WHITE)
            views.setTextViewText(R.id.widget_desk_text, mood?.name?.takeIf { deskOn } ?: context.getString(R.string.widget_desk))

            views.setOnClickPendingIntent(R.id.widget_bed, tap(context, ACTION_BED))
            views.setOnClickPendingIntent(R.id.widget_desk, tap(context, ACTION_DESK))
            views.setOnClickPendingIntent(R.id.widget_all_off, tap(context, ACTION_ALL_OFF))

            if (tall) strips(context, views, state, config, bedOn, deskOn, bedColor, deskColor)
            return views
        }

        /** One switch per strip: in its colour while its light is on, plain when its light is off, faint when the strip is off. */
        private fun strips(
            context: Context, views: RemoteViews, state: LightState?, config: StripConfig,
            bedOn: Boolean, deskOn: Boolean, bedColor: Int, deskColor: Int
        ) {
            // before the light has said which strips it has, none is shown
            val list: List<StripInfo> = if (state == null) emptyList() else config.strips.take(STRIP_CELLS.size)
            for (i in STRIP_CELLS.indices) {
                val strip = list.getOrNull(i)
                views.setViewVisibility(STRIP_CELLS[i], if (strip == null) View.INVISIBLE else View.VISIBLE)
                if (strip == null) continue

                val zoneOn = if (strip.zone == Zone.DESK) deskOn else bedOn
                // a mood plays on every desk strip; otherwise a strip may have a colour of its own
                val moodOnIt = strip.zone == Zone.DESK && state?.moodId != 0
                val color = strip.color?.takeIf { !moodOnIt }?.let { vivid(it) } ?: if (strip.zone == Zone.DESK) deskColor else bedColor
                val label = config.label(strip.number).lowercase().replaceFirstChar { it.uppercase() }
                views.setTextViewText(STRIP_TEXTS[i], label)
                when {
                    strip.leds == 0 -> {
                        views.paint(STRIP_BGS[i], WHITE, 16)
                        views.setTextColor(STRIP_TEXTS[i], 0x73FFFFFF)
                    }
                    zoneOn -> {
                        views.paint(STRIP_BGS[i], color, 205)
                        views.setTextColor(STRIP_TEXTS[i], inkOn(color))
                    }
                    else -> {
                        views.paint(STRIP_BGS[i], WHITE, 60)
                        views.setTextColor(STRIP_TEXTS[i], 0xE6FFFFFF.toInt())
                    }
                }
                views.setOnClickPendingIntent(STRIP_CELLS[i], tap(context, ACTION_STRIP, strip.number))
            }
            views.setViewVisibility(R.id.widget_strips_b, if (list.size > 4) View.VISIBLE else View.GONE)
        }
    }
}
