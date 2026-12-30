package dev.spigenaudio.companion.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import dev.spigenaudio.companion.R
import dev.spigenaudio.companion.ble.HeadphoneBleService
import dev.spigenaudio.companion.protocol.AncMode
import dev.spigenaudio.companion.protocol.AncScene
import dev.spigenaudio.companion.protocol.EqPreset
import dev.spigenaudio.companion.protocol.SpigenDeviceSpec
import dev.spigenaudio.companion.storage.CompanionStore
import dev.spigenaudio.companion.ui.MainActivity

data class AncWidgetEntry(
    val key: String,
    val mode: AncMode,
    val scene: AncScene?,
    val label: String,
    val iconRes: Int,
)

/**
 * Final Style-1 System-Adaptive (Dark/Light) 2x4 Pill Widget:
 * - Header: Dynamic battery-colored Headset/Earbud SVG + %, top [ANC | EQ] toggle,
 *   Gaming Mode toggle SVG, and bare minimal Import ↓ arrow.
 * - Body: Up to 4 user-chosen round 38dp SVG circles per view (no cramped scroll or cutoff).
 */
class EqWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (appWidgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, appWidgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val store = CompanionStore(context)
        when (intent.action) {
            ACTION_WIDGET_PAGE -> {
                val isEq = intent.getBooleanExtra(EXTRA_TO_EQ, false)
                store.setWidgetEqPage(isEq)
                notifyWidgetDataChanged(context)
            }
            ACTION_WIDGET_ANC -> {
                val modeName = intent.getStringExtra(HeadphoneBleService.EXTRA_ANC_MODE) ?: return
                val sceneName = intent.getStringExtra(HeadphoneBleService.EXTRA_ANC_SCENE)
                val cycle = intent.getBooleanExtra(HeadphoneBleService.EXTRA_CYCLE_LEVEL, false)
                HeadphoneBleService.sendCommandIntent(
                    context,
                    Intent(HeadphoneBleService.ACTION_SET_ANC).apply {
                        putExtra(HeadphoneBleService.EXTRA_ANC_MODE, modeName)
                        if (sceneName != null) putExtra(HeadphoneBleService.EXTRA_ANC_SCENE, sceneName)
                        putExtra(HeadphoneBleService.EXTRA_CYCLE_LEVEL, cycle)
                    },
                )
            }
            ACTION_WIDGET_EQ -> {
                val presetId = intent.getStringExtra(HeadphoneBleService.EXTRA_PRESET_ID) ?: return
                HeadphoneBleService.sendCommandIntent(
                    context,
                    Intent(HeadphoneBleService.ACTION_APPLY_EQ).apply {
                        putExtra(HeadphoneBleService.EXTRA_PRESET_ID, presetId)
                    },
                )
            }
            ACTION_WIDGET_GAMING -> {
                HeadphoneBleService.sendCommandIntent(
                    context,
                    Intent(HeadphoneBleService.ACTION_TOGGLE_GAMING),
                )
            }
            ACTION_WIDGET_IMPORT -> {
                HeadphoneBleService.sendCommandIntent(
                    context,
                    Intent(HeadphoneBleService.ACTION_IMPORT_EQ),
                )
                store.setWidgetEqPage(true)
                notifyWidgetDataChanged(context)
            }
        }
    }

    companion object {
        const val ACTION_WIDGET_ANC = "dev.spigenaudio.companion.ACTION_WIDGET_ANC"
        const val ACTION_WIDGET_EQ = "dev.spigenaudio.companion.ACTION_WIDGET_EQ"
        const val ACTION_WIDGET_GAMING = "dev.spigenaudio.companion.ACTION_WIDGET_GAMING"
        const val ACTION_WIDGET_IMPORT = "dev.spigenaudio.companion.ACTION_WIDGET_IMPORT"
        const val ACTION_WIDGET_PAGE = "dev.spigenaudio.companion.ACTION_WIDGET_PAGE"
        private const val EXTRA_TO_EQ = "to_eq"

        private val SLOTS = listOf(
            Triple(R.id.widget_slot_0, R.id.widget_icon_0, R.id.widget_lbl_0),
            Triple(R.id.widget_slot_1, R.id.widget_icon_1, R.id.widget_lbl_1),
            Triple(R.id.widget_slot_2, R.id.widget_icon_2, R.id.widget_lbl_2),
            Triple(R.id.widget_slot_3, R.id.widget_icon_3, R.id.widget_lbl_3),
        )

        fun allAncOptionsForSpec(spec: SpigenDeviceSpec): List<AncWidgetEntry> {
            if (!spec.supportsMultiModeAncScenes || spec.supportedAncScenes.isEmpty()) {
                return listOf(
                    AncWidgetEntry("ANC", AncMode.ANC, null, "ANC", R.drawable.ic_anc_shield),
                    AncWidgetEntry("TRANSPARENCY", AncMode.TRANSPARENCY, null, "Transp", R.drawable.ic_anc_transp),
                    AncWidgetEntry("NORMAL", AncMode.NORMAL, null, "Normal", R.drawable.ic_anc_normal),
                )
            }
            val scenes = spec.supportedAncScenes
            val list = mutableListOf(
                ancSceneEntry(scenes.first()),
                AncWidgetEntry("TRANSPARENCY", AncMode.TRANSPARENCY, null, "Transp", R.drawable.ic_anc_transp),
                AncWidgetEntry("NORMAL", AncMode.NORMAL, null, "Normal", R.drawable.ic_anc_normal),
            )
            scenes.drop(1).forEach { list.add(ancSceneEntry(it)) }
            return list
        }

        private fun ancSceneEntry(scene: AncScene): AncWidgetEntry {
            val icon = when (scene) {
                AncScene.ADAPTIVE -> R.drawable.ic_anc_shield
                AncScene.NOISY -> R.drawable.ic_anc_noisy
                AncScene.COMMUTING -> R.drawable.ic_anc_commute
                AncScene.INDOOR -> R.drawable.ic_anc_indoor
                AncScene.ANTI_WIND -> R.drawable.ic_anc_wind
            }
            return AncWidgetEntry(scene.name, AncMode.ANC, scene, scene.label, icon)
        }

        fun notifyWidgetDataChanged(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, EqWidgetProvider::class.java)
            val ids = mgr.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            for (id in ids) {
                updateWidget(context, mgr, id)
            }
        }

        private fun updateWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val store = CompanionStore(context)
            val snap = store.getWidgetSnapshot()
            val spec = store.getActiveSpec()
            val isEqPage = store.isWidgetEqPage()
            val views = RemoteViews(context.packageName, R.layout.widget_eq_control)

            val mutedColor = context.getColor(R.color.widget_text_muted)
            val idleIconTint = context.getColor(R.color.widget_icon_idle)
            val accentColor = context.getColor(R.color.accent)

            val batColor = when {
                !snap.isConnected -> mutedColor
                (snap.batteryLevel ?: 100) >= 60 -> context.getColor(R.color.green_ok)
                (snap.batteryLevel ?: 50) >= 21 -> context.getColor(R.color.amber_warn)
                else -> context.getColor(R.color.red_err)
            }
            views.setImageViewResource(
                R.id.widget_headset_icon,
                if (snap.isHeadwear) R.drawable.ic_headset_overear else R.drawable.ic_headset_tws,
            )
            views.setInt(R.id.widget_headset_icon, "setColorFilter", batColor)
            views.setTextViewText(
                R.id.widget_battery,
                if (snap.isConnected) snap.batteryText else if (snap.isConnecting) "..." else "Offline",
            )
            views.setTextColor(R.id.widget_battery, batColor)

            val openAppPending = PendingIntent.getActivity(
                context,
                100,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_header_info, openAppPending)

            views.setInt(
                R.id.widget_seg_anc,
                "setBackgroundResource",
                if (!isEqPage) R.drawable.bg_widget_pill_selected else 0,
            )
            views.setTextColor(R.id.widget_seg_anc, if (!isEqPage) Color.WHITE else mutedColor)
            views.setOnClickPendingIntent(
                R.id.widget_seg_anc,
                broadcastPending(context, 105, Intent(context, EqWidgetProvider::class.java).apply {
                    action = ACTION_WIDGET_PAGE
                    putExtra(EXTRA_TO_EQ, false)
                }),
            )

            views.setInt(
                R.id.widget_seg_eq,
                "setBackgroundResource",
                if (isEqPage) R.drawable.bg_widget_pill_selected else 0,
            )
            views.setTextColor(R.id.widget_seg_eq, if (isEqPage) Color.WHITE else mutedColor)
            views.setOnClickPendingIntent(
                R.id.widget_seg_eq,
                broadcastPending(context, 106, Intent(context, EqWidgetProvider::class.java).apply {
                    action = ACTION_WIDGET_PAGE
                    putExtra(EXTRA_TO_EQ, true)
                }),
            )

            views.setInt(
                R.id.widget_btn_gaming,
                "setColorFilter",
                if (snap.isConnected && snap.gamingMode) accentColor else mutedColor,
            )
            views.setOnClickPendingIntent(
                R.id.widget_btn_gaming,
                broadcastPending(context, 107, Intent(context, EqWidgetProvider::class.java).apply {
                    action = ACTION_WIDGET_GAMING
                }),
            )

            views.setInt(
                R.id.widget_btn_import,
                "setColorFilter",
                if (snap.hasUnsavedEq) accentColor else mutedColor,
            )
            views.setOnClickPendingIntent(
                R.id.widget_btn_import,
                broadcastPending(context, 102, Intent(context, EqWidgetProvider::class.java).apply {
                    action = ACTION_WIDGET_IMPORT
                }),
            )

            if (isEqPage) {
                bindEqSlots(context, store, spec, views, snap.selectedPresetId, idleIconTint, mutedColor, accentColor)
            } else {
                bindAncSlots(context, store, spec, views, snap.ancMode, snap.ancScene, snap.ancLevel, idleIconTint, mutedColor, accentColor)
            }

            mgr.updateAppWidget(widgetId, views)
        }

        private fun bindAncSlots(
            context: Context,
            store: CompanionStore,
            spec: SpigenDeviceSpec,
            views: RemoteViews,
            activeMode: AncMode,
            activeScene: AncScene,
            activeLevel: Int,
            idleIconTint: Int,
            mutedColor: Int,
            accentColor: Int,
        ) {
            val allOptions = allAncOptionsForSpec(spec).associateBy { it.key }
            val chosenKeys = store.getWidgetAncKeys(spec)
            val entries = chosenKeys.mapNotNull { allOptions[it] }
                .ifEmpty { allAncOptionsForSpec(spec).take(CompanionStore.MAX_WIDGET_SLOTS) }

            SLOTS.forEachIndexed { idx, (slotId, iconId, lblId) ->
                val entry = entries.getOrNull(idx)
                if (entry == null) {
                    views.setViewVisibility(slotId, View.GONE)
                } else {
                    val active = isAncEntryActive(spec, entry, activeMode, activeScene)
                    val label = if (active && entry.scene?.hasStrengthLevels == true) {
                        val tag = when (activeLevel) {
                            0 -> "L"
                            1 -> "M"
                            else -> "H"
                        }
                        "${entry.label}·$tag"
                    } else {
                        entry.label
                    }
                    views.setViewVisibility(slotId, View.VISIBLE)
                    views.setImageViewResource(iconId, entry.iconRes)
                    views.setInt(iconId, "setColorFilter", if (active) Color.WHITE else idleIconTint)
                    views.setInt(
                        iconId,
                        "setBackgroundResource",
                        if (active) R.drawable.bg_widget_circle_active else R.drawable.bg_widget_circle_idle,
                    )
                    views.setTextViewText(lblId, label)
                    views.setTextColor(lblId, if (active) accentColor else mutedColor)
                    views.setOnClickPendingIntent(
                        slotId,
                        broadcastPending(
                            context,
                            110 + idx,
                            Intent(context, EqWidgetProvider::class.java).apply {
                                action = ACTION_WIDGET_ANC
                                putExtra(HeadphoneBleService.EXTRA_ANC_MODE, entry.mode.name)
                                if (entry.scene != null) {
                                    putExtra(HeadphoneBleService.EXTRA_ANC_SCENE, entry.scene.name)
                                    putExtra(HeadphoneBleService.EXTRA_CYCLE_LEVEL, entry.scene.hasStrengthLevels)
                                }
                            },
                        ),
                    )
                }
            }
        }

        private fun bindEqSlots(
            context: Context,
            store: CompanionStore,
            spec: SpigenDeviceSpec,
            views: RemoteViews,
            selectedPresetId: String,
            idleIconTint: Int,
            mutedColor: Int,
            accentColor: Int,
        ) {
            val allMap = store.getAllEqPresets(spec).associateBy { it.id }
            val chosenIds = store.getWidgetEqIds(spec)
            val presets = chosenIds.mapNotNull { allMap[it] }
                .ifEmpty { store.getAllEqPresets(spec).take(CompanionStore.MAX_WIDGET_SLOTS) }

            SLOTS.forEachIndexed { idx, (slotId, iconId, lblId) ->
                val preset = presets.getOrNull(idx)
                if (preset == null) {
                    views.setViewVisibility(slotId, View.GONE)
                } else {
                    val active = preset.id == selectedPresetId
                    views.setViewVisibility(slotId, View.VISIBLE)
                    views.setImageViewResource(iconId, iconForPreset(preset))
                    views.setInt(iconId, "setColorFilter", if (active) Color.WHITE else idleIconTint)
                    views.setInt(
                        iconId,
                        "setBackgroundResource",
                        if (active) R.drawable.bg_widget_circle_active else R.drawable.bg_widget_circle_idle,
                    )
                    views.setTextViewText(lblId, preset.name)
                    views.setTextColor(lblId, if (active) accentColor else mutedColor)
                    views.setOnClickPendingIntent(
                        slotId,
                        broadcastPending(
                            context,
                            130 + idx,
                            Intent(context, EqWidgetProvider::class.java).apply {
                                action = ACTION_WIDGET_EQ
                                putExtra(HeadphoneBleService.EXTRA_PRESET_ID, preset.id)
                            },
                        ),
                    )
                }
            }
        }

        private fun isAncEntryActive(
            spec: SpigenDeviceSpec,
            entry: AncWidgetEntry,
            activeMode: AncMode,
            activeScene: AncScene,
        ): Boolean {
            if (entry.mode != activeMode) return false
            if (entry.mode != AncMode.ANC || !spec.supportsMultiModeAncScenes) return true
            return entry.scene == activeScene
        }

        private fun iconForPreset(preset: EqPreset): Int = when (preset.id) {
            "preset_default" -> R.drawable.ic_eq_default
            "preset_pop" -> R.drawable.ic_eq_pop
            "preset_bass" -> R.drawable.ic_eq_bass
            "preset_rock" -> R.drawable.ic_eq_rock
            "preset_soft" -> R.drawable.ic_eq_soft
            "preset_classic" -> R.drawable.ic_eq_classic
            else -> R.drawable.ic_eq_custom
        }

        private fun broadcastPending(context: Context, requestCode: Int, intent: Intent): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
    }
}
