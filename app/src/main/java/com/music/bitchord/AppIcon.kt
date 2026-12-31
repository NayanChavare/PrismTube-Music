package com.music.bitchord

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The home-screen icon choices. Combined with [AppLabel], each pair maps to an
 * `<activity-alias>` in the manifest carrying the launcher intent filter;
 * exactly one alias is enabled at a time.
 */
enum class AppIcon(val alias: String, val iconRes: Int, val labelRes: Int, val previewRes: Int? = null) {
    Default("LauncherDefault", R.mipmap.ic_launcher, R.string.app_icon_default),
    Monochrome("LauncherMonochrome", R.mipmap.ic_monochrome, R.string.app_icon_monochrome);

    companion object {
        fun current(context: Context): AppIcon = activeLauncher(context).first

        /** Enables [icon] with the current [AppLabel] before disabling all other aliases. */
        fun apply(context: Context, icon: AppIcon) {
            applyLauncher(context, icon, AppLabel.current(context))
        }
    }
}

/**
 * Preset home-screen launcher labels. Android reads `android:label` from static
 * manifest resources, so switching uses `<activity-alias>` pairs with [AppIcon].
 */
enum class AppLabel(val aliasSuffix: String, val labelRes: Int) {
    PTMusic("", R.string.app_name),
    YTMusic("YtMusic", R.string.app_label_yt_music);

    companion object {
        private val activeState = MutableStateFlow(AppLabel.PTMusic)
        private var initialized = false

        fun active(context: Context): StateFlow<AppLabel> {
            if (!initialized) {
                initialized = true
                activeState.value = current(context)
            }
            return activeState.asStateFlow()
        }

        internal fun publish(label: AppLabel) {
            initialized = true
            activeState.value = label
        }

        fun current(context: Context): AppLabel = activeLauncher(context).second

        /** Enables [label] with the current [AppIcon] before disabling all other aliases. */
        fun apply(context: Context, label: AppLabel) {
            applyLauncher(context, AppIcon.current(context), label)
        }
    }
}

private fun launcherComponent(context: Context, icon: AppIcon, label: AppLabel) =
    ComponentName(context.packageName, "com.music.bitchord.${icon.alias}${label.aliasSuffix}")

private fun activeLauncher(context: Context): Pair<AppIcon, AppLabel> {
    val pm = context.packageManager
    for (icon in AppIcon.entries) {
        for (label in AppLabel.entries) {
            if (pm.getComponentEnabledSetting(launcherComponent(context, icon, label)) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            ) {
                return icon to label
            }
        }
    }
    return AppIcon.Default to AppLabel.PTMusic
}

private fun applyLauncher(context: Context, icon: AppIcon, label: AppLabel) {
    AppLabel.publish(label)
    val pm = context.packageManager
    val target = launcherComponent(context, icon, label)
    pm.setComponentEnabledSetting(
        target,
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        PackageManager.DONT_KILL_APP,
    )
    for (otherIcon in AppIcon.entries) {
        for (otherLabel in AppLabel.entries) {
            val comp = launcherComponent(context, otherIcon, otherLabel)
            if (comp != target) {
                pm.setComponentEnabledSetting(
                    comp,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
    }
}
