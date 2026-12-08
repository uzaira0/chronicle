package com.openlattice.chronicle.services.notifications

import android.app.LocaleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.os.UserManager
import androidx.core.content.ContextCompat
import com.openlattice.chronicle.utils.Utils

private const val LOCALE_TAGS = "locale_tags"

private fun Context.localePreferences() = createDeviceProtectedStorageContext()
    .getSharedPreferences("notification_locale", Context.MODE_PRIVATE)

internal fun Context.cacheNotificationLocale() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        getSystemService(UserManager::class.java)?.isUserUnlocked != true) return
    val tags = getSystemService(LocaleManager::class.java)?.applicationLocales?.toLanguageTags() ?: return
    val preferences = localePreferences()
    if (preferences.getString(LOCALE_TAGS, "") != tags) preferences.edit().putString(LOCALE_TAGS, tags).apply()
}

internal fun Context.notificationContext(): Context {
    val unlocked = getSystemService(UserManager::class.java)?.isUserUnlocked != false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        return if (unlocked) ContextCompat.getContextForLanguage(this) else this
    }
    val manager = getSystemService(LocaleManager::class.java) ?: return this
    // Android stores its per-app locale in credential-encrypted storage and loads it on unlock.
    val tags = if (unlocked) manager.applicationLocales.toLanguageTags() else localePreferences().getString(LOCALE_TAGS, "")
    if (tags.isNullOrEmpty()) return this
    val locales = (tags.split(',') + manager.systemLocales.toLanguageTags().split(',')).distinct().joinToString(",")
    return createConfigurationContext(Configuration().apply { setLocales(LocaleList.forLanguageTags(locales)) })
}

internal fun Context.createLocalizedNotificationChannels() = Utils.createNotificationChannel(notificationContext())

class NotificationLocaleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_LOCALE_CHANGED) context.cacheNotificationLocale()
    }
}
