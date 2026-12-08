package com.carrothud.app.navi

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared singleton exposing real-time Naver Navi notification snapshots to the HUD UI & Fusion Engine.
 */
object NaverNaviRepository {
    const val NAVER_MAP_PACKAGE = "com.nhn.android.nmap"

    private val _snapshot = MutableStateFlow(NaverNaviSnapshot())
    val snapshot: StateFlow<NaverNaviSnapshot> = _snapshot.asStateFlow()

    private val _listenerConnected = MutableStateFlow(false)
    val listenerConnected: StateFlow<Boolean> = _listenerConnected.asStateFlow()

    internal fun setListenerConnected(connected: Boolean) {
        _listenerConnected.value = connected
    }

    internal fun updateSnapshot(snap: NaverNaviSnapshot) {
        _snapshot.value = snap
    }

    fun clear() {
        _snapshot.value = NaverNaviSnapshot()
    }

    /**
     * Allows testing Naver Navi TBT & camera fusion right from Settings without live driving.
     */
    fun injectSimulatedNotification(
        title: String,
        body: String,
        sub: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val parsed = NaverNaviParser.parse(listOf(title, body, sub), nowMs)
        if (parsed != null) {
            _snapshot.value = parsed
        }
    }

    fun isNotificationAccessEnabled(context: Context): Boolean {
        val enabledListeners = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        ) ?: return false
        val expected = ComponentName(context, NaverNaviNotificationListener::class.java).flattenToString()
        return enabledListeners.contains(expected) || enabledListeners.contains(context.packageName)
    }

    fun openNotificationAccessSettings(context: Context) {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}

/**
 * Real-time Android NotificationListenerService capturing Naver Map (`com.nhn.android.nmap`)
 * background turn-by-turn guidance and speed camera notifications (including custom RemoteViews).
 */
class NaverNaviNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        NaverNaviRepository.setListenerConnected(true)
        // Pick up an already-running Naver Navi notification immediately
        runCatching {
            activeNotifications?.firstOrNull { it.packageName == NaverNaviRepository.NAVER_MAP_PACKAGE }
                ?.let { processNaverNotification(it) }
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        NaverNaviRepository.setListenerConnected(false)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != NaverNaviRepository.NAVER_MAP_PACKAGE) return
        processNaverNotification(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != NaverNaviRepository.NAVER_MAP_PACKAGE) return
        // Only clear if no other ongoing Naver Map notification remains
        val stillActive = runCatching {
            activeNotifications?.any { it.packageName == NaverNaviRepository.NAVER_MAP_PACKAGE && it.isOngoing } == true
        }.getOrDefault(false)
        if (!stillActive) {
            NaverNaviRepository.clear()
        }
    }

    private fun processNaverNotification(sbn: StatusBarNotification) {
        val notification = sbn.notification ?: return
        val texts = ArrayList<String>(12)

        // 1. Standard Android notification extras
        val extras = notification.extras
        if (extras != null) {
            listOf(
                Notification.EXTRA_TITLE,
                Notification.EXTRA_TITLE_BIG,
                Notification.EXTRA_TEXT,
                Notification.EXTRA_BIG_TEXT,
                Notification.EXTRA_SUB_TEXT,
                Notification.EXTRA_SUMMARY_TEXT,
                Notification.EXTRA_INFO_TEXT,
            ).forEach { key ->
                extras.getCharSequence(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
            }
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { line ->
                line?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
            }
        }
        notification.tickerText?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it) }

        // 2. Naver Map frequently uses custom RemoteViews for rich TBT rows — safely inflate text nodes
        extractRemoteViewsText(notification.bigContentView, texts)
        extractRemoteViewsText(notification.contentView, texts)

        val parsed = NaverNaviParser.parse(texts, System.currentTimeMillis())
        if (parsed != null) {
            NaverNaviRepository.updateSnapshot(parsed)
        }
    }

    @Suppress("DEPRECATION")
    private fun extractRemoteViewsText(rv: RemoteViews?, out: MutableList<String>) {
        if (rv == null) return
        runCatching {
            val container = FrameLayout(applicationContext)
            val inflated = rv.apply(applicationContext, container)
            collectTextViews(inflated, out)
        }
    }

    private fun collectTextViews(view: View?, out: MutableList<String>) {
        when (view) {
            is TextView -> {
                val t = view.text?.toString()?.trim()
                if (!t.isNullOrEmpty()) out.add(t)
            }
            is ViewGroup -> {
                for (i in 0 until view.childCount) {
                    collectTextViews(view.getChildAt(i), out)
                }
            }
        }
    }
}
