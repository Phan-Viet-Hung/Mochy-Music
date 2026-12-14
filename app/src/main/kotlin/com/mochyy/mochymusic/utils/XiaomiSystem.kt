// XiaomiSystem.kt

package com.mochyy.mochymusic.utils

private fun systemProperty(key: String): String? = try {
    Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, key) as? String
} catch (e: Exception) {
    null
}

// miui, or hyperos after it; both bend a few android basics (lock screen access, how live updates are drawn) their own way
internal val isMiui: Boolean by lazy {
    !systemProperty("ro.miui.ui.version.name").isNullOrEmpty() || !systemProperty("ro.mi.os.version.name").isNullOrEmpty()
}

// hyperos 3+ reports its focus notification (super island) protocol here; 3 is the first that draws the island from miui.focus.param
internal fun hyperIslandProtocol(context: android.content.Context): Int =
    if (!isMiui) 0 else runCatching { android.provider.Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0) }.getOrDefault(0)

// SystemUI decides per app whether it may draw the miui.focus.param island template. Xiaomi hands that out to store apps
// on review, so a sideloaded build normally reads false and its focus payload is dropped instead of drawn; the systemui
// call crosses processes, so the answer is kept for a minute rather than asked on every line
private var focusCheckedAt = 0L
private var focusAllowed = false
internal fun canShowFocus(context: android.content.Context): Boolean {
    val now = android.os.SystemClock.elapsedRealtime()
    if (focusCheckedAt != 0L && now - focusCheckedAt < 60_000L) return focusAllowed
    focusCheckedAt = now
    focusAllowed = runCatching {
        val extras = android.os.Bundle().apply { putString("package", context.packageName) }
        context.contentResolver.call(
            android.net.Uri.parse("content://miui.statusbar.notification.public"),
            "canShowFocus",
            null,
            extras,
        )?.getBoolean("canShowFocus", false) == true
    }.getOrDefault(false)
    return focusAllowed
}
