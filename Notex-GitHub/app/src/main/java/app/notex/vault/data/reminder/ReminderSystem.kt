package app.notex.vault.data.reminder

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.provider.Settings
import android.graphics.drawable.Icon
import org.json.JSONObject
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.notex.vault.R
import app.notex.vault.core.common.IdGenerator
import app.notex.vault.core.common.TimeProvider
import app.notex.vault.core.security.VaultLockState
import app.notex.vault.core.security.VaultSessionManager
import app.notex.vault.data.local.db.NotexDatabase
import app.notex.vault.data.local.db.VaultDatabaseHolder
import app.notex.vault.data.local.entity.ReminderEntity
import app.notex.vault.data.local.entity.ReminderOccurrenceEntity
import app.notex.vault.data.local.entity.TimelineEventEntity
import app.notex.vault.data.local.preferences.UserPreferencesDataSource
import app.notex.vault.domain.model.RecurrenceType
import app.notex.vault.domain.model.ReminderItem
import app.notex.vault.domain.model.ReminderPriority
import app.notex.vault.domain.model.ReminderStatus
import app.notex.vault.domain.model.TimelineEventType
import app.notex.vault.presentation.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Broadcast receivers must never crash the app because a DB read, enum value, or notification call
 * failed. `goAsync()` still finishes in the receivers' `finally` blocks.
 */
private val reminderReceiverErrorHandler = CoroutineExceptionHandler { _, error ->
    Log.e("NotexReminders", "Reminder receiver work failed", error)
}

private fun parseReminderPriority(value: String?): ReminderPriority =
    ReminderPriority.entries.firstOrNull { it.name == value } ?: ReminderPriority.MEDIUM

private fun parseRecurrenceType(value: String?): RecurrenceType =
    RecurrenceType.entries.firstOrNull { it.name == value } ?: RecurrenceType.ONCE

/**
 * The original day-of-month is not stored in the Room entity. Prefer the alarm mirror (explicitly
 * reset when the user edits a reminder), then the first logged occurrence, then the current date.
 * This keeps "31st" monthly reminders from drifting after a clamped February without a DB migration.
 */
internal suspend fun resolveMonthlyAnchorDay(
    db: NotexDatabase,
    scheduler: AlarmReminderScheduler,
    entity: ReminderEntity,
    zoneId: ZoneId
): Int = scheduler.mirroredMonthlyAnchorDay(entity.id)
    ?: db.reminderDao().getEarliestOccurrenceScheduledMillis(entity.id)?.let {
        Instant.ofEpochMilli(it).atZone(zoneId).dayOfMonth
    }
    ?: Instant.ofEpochMilli(entity.scheduledAtMillis).atZone(zoneId).dayOfMonth

/**
 * Pure recurrence calculator handling calendar edge cases (e.g. Jan 31 -> Feb 28/29, DST shifts).
 *
 * The old 1000-iteration loop returned a PAST timestamp for a daily reminder more than ~2.7 years
 * overdue, and repeatedly applying `plusMonths` to a clamped Feb 28 drifted a "31st" reminder to
 * the 28th forever. This version jumps arithmetically and preserves the caller-supplied original
 * day-of-month for monthly recurrences.
 */
object ReminderRecurrenceCalculator {
    fun computeNextOccurrenceMillis(
        currentScheduledMillis: Long,
        recurrence: RecurrenceType,
        nowMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        /** Original day-of-month for MONTHLY (1..31). Null = derive from currentScheduledMillis. */
        monthlyAnchorDay: Int? = null
    ): Long? {
        if (recurrence == RecurrenceType.ONCE) return null
        val start = Instant.ofEpochMilli(currentScheduledMillis).atZone(zoneId)
        val now = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
        val anchorDay = monthlyAnchorDay?.takeIf { it in 1..31 } ?: start.dayOfMonth

        // Jump close to `now` in one step instead of looping thousands of times. We always advance
        // at least one period: the caller has just handled the occurrence at currentScheduledMillis.
        var periods = when (recurrence) {
            RecurrenceType.ONCE -> return null
            RecurrenceType.DAILY -> ChronoUnit.DAYS.between(start.toLocalDate(), now.toLocalDate())
            RecurrenceType.WEEKLY -> ChronoUnit.WEEKS.between(start.toLocalDate(), now.toLocalDate())
            RecurrenceType.MONTHLY -> ChronoUnit.MONTHS.between(YearMonth.from(start), YearMonth.from(now))
        }.coerceAtLeast(1L)

        var candidate = occurrenceAt(periods, start, recurrence, anchorDay, zoneId)
        // The arithmetic estimate can be one period short because of time-of-day or month clamping.
        // A tiny correction loop is enough; NEVER return a past trigger (AlarmManager fires it
        // immediately and the receiver could then loop forever).
        var corrections = 0
        while (candidate.toInstant().toEpochMilli() <= nowMillis && corrections < 4) {
            periods++
            candidate = occurrenceAt(periods, start, recurrence, anchorDay, zoneId)
            corrections++
        }
        val candidateMillis = candidate.toInstant().toEpochMilli()
        if (candidateMillis <= nowMillis) {
            // Defensive fallback for pathological clock/date values: still keep the reminder alive.
            return nowMillis + 60_000L
        }
        return candidateMillis
    }

    private fun occurrenceAt(
        periods: Long,
        start: ZonedDateTime,
        recurrence: RecurrenceType,
        anchorDay: Int,
        zoneId: ZoneId
    ): ZonedDateTime = when (recurrence) {
        RecurrenceType.ONCE -> start
        RecurrenceType.DAILY -> start.plusDays(periods)
        RecurrenceType.WEEKLY -> start.plusWeeks(periods)
        RecurrenceType.MONTHLY -> {
            // Rebuild from the ORIGINAL day-of-month so a clamped Feb 28 still yields Mar 31.
            val targetMonth = YearMonth.from(start).plusMonths(periods)
            val day = anchorDay.coerceAtMost(targetMonth.lengthOfMonth())
            targetMonth.atDay(day)
                .atTime(start.toLocalTime())
                .atZone(zoneId)
        }
    }
}

/**
 * Minimal encrypted-metadata schedule mirror so AlarmManager can reschedule pending alarms
 * after a device reboot even before the user unlocks the SQLCipher vault, WITHOUT storing
 * sensitive record content or notes in plaintext! Only reminderId + triggerEpochMillis + priority
 * are cached in internal device storage.
 */
@Serializable
data class PendingAlarmMirrorEntry(
    val reminderId: String,
    val triggerAtMillis: Long,
    val priority: String,
    /** Stored so MONTHLY reminders keep their original day (Jan 31 -> Feb 28 -> Mar 31). */
    val recurrenceType: String = "ONCE",
    val monthlyAnchorDay: Int = 0
)

@Singleton
class AlarmReminderScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val timeProvider: TimeProvider
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mirrorFile: File
        get() = File(context.filesDir, "vault_keystore/alarm_schedule_mirror.json")

    private val alarmManager: AlarmManager?
        get() = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    fun canScheduleExactAlarms(): Boolean = ReminderDeliveryPermissions.canScheduleExact(context)

    fun hasNotificationPermission(): Boolean = ReminderDeliveryPermissions.canNotify(context)

    /**
     * Schedules an alarm via AlarmManager. Uses exact alarms when permitted, and falls back
     * honestly to setAndAllowWhileIdle when exact alarm permission is denied.
     * Returns true if scheduled as an exact alarm, false if scheduled via best-effort fallback.
     */
    fun scheduleReminder(
        reminder: ReminderItem,
        /** Set when the user explicitly chooses a NEW schedule; preserves the monthly anchor otherwise. */
        resetRecurrenceAnchor: Boolean = false,
        requireExactDelivery: Boolean = false
    ): Boolean {
        if (reminder.status == ReminderStatus.COMPLETED || reminder.status == ReminderStatus.MISSED) {
            cancelReminder(reminder.id)
            return false
        }
        if (requireExactDelivery && (!hasNotificationPermission() || !canScheduleExactAlarms())) return false
        val triggerAt = reminder.effectiveTriggerMillis
        val am = alarmManager ?: return false
        val pendingIntent = buildAlarmPendingIntent(
            reminderId = reminder.id,
            titleHint = reminder.title,
            priority = reminder.priority.name
        )

        // Persist the original day-of-month. `currentScheduledMillis` is clamped for short months,
        // so re-deriving the anchor from every new trigger would turn "31st" into "28th" forever.
        val existingEntry = readMirrorEntries().firstOrNull { it.reminderId == reminder.id }
        val anchorDay = if (resetRecurrenceAnchor) {
            Instant.ofEpochMilli(triggerAt).atZone(timeProvider.zoneId()).dayOfMonth
        } else {
            existingEntry?.monthlyAnchorDay?.takeIf { it in 1..31 }
                ?: Instant.ofEpochMilli(triggerAt).atZone(timeProvider.zoneId()).dayOfMonth
        }
        val mirrorEntry = PendingAlarmMirrorEntry(
            reminderId = reminder.id,
            triggerAtMillis = triggerAt,
            priority = reminder.priority.name,
            recurrenceType = reminder.recurrence.name,
            monthlyAnchorDay = anchorDay
        )

        var exactScheduled = false
        var scheduled = false
        try {
            if (canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                exactScheduled = true
            } else {
                if (requireExactDelivery) return false
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            }
            scheduled = true
        } catch (_: SecurityException) {
            if (requireExactDelivery) return false
            // Exact-alarm permission can be revoked without the app being restarted. The fallback
            // MUST still update the mirror or this reminder disappears after the next reboot.
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                scheduled = true
            }
        }
        if (scheduled) upsertMirrorEntry(mirrorEntry)
        return exactScheduled
    }

    /** Returns the persisted monthly anchor, or null when this reminder has no valid mirror entry. */
    fun mirroredMonthlyAnchorDay(reminderId: String): Int? =
        readMirrorEntries().firstOrNull { it.reminderId == reminderId }
            ?.monthlyAnchorDay
            ?.takeIf { it in 1..31 }

    fun cancelReminder(reminderId: String) {
        removeMirrorEntries(setOf(reminderId))
        val am = alarmManager ?: return
        val pi = buildAlarmPendingIntent(reminderId, titleHint = null, priority = "MEDIUM")
        am.cancel(pi)
    }

    fun rescheduleFromMirrorOnBoot() {
        val now = timeProvider.nowMillis()
        val entries = readMirrorEntries()
        // A trigger older than the grace window has already been handled (or will be marked MISSED
        // by refreshMissedReminders once the vault is unlocked). Prune it even if AlarmManager is
        // unavailable, so the mirror file cannot grow forever.
        val staleIds = entries.filter { it.triggerAtMillis <= now - 60_000L }
            .mapTo(HashSet<String>()) { it.reminderId }
        removeMirrorEntries(staleIds)

        val am = alarmManager ?: return
        val exactAllowed = canScheduleExactAlarms()
        entries.filter { it.reminderId !in staleIds }.forEach { entry ->
            val pi = buildAlarmPendingIntent(entry.reminderId, titleHint = null, priority = entry.priority)
            runCatching {
                if (exactAllowed) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, entry.triggerAtMillis, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, entry.triggerAtMillis, pi)
                }
            }
        }
    }

    private fun buildAlarmPendingIntent(
        reminderId: String,
        titleHint: String?,
        priority: String
    ): PendingIntent {
        val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
            action = ReminderAlarmReceiver.ACTION_FIRE_REMINDER
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, reminderId)
            putExtra(ReminderAlarmReceiver.EXTRA_PRIORITY, priority)
            // Do not embed sensitive notes; title is only shown if vault is unlocked at fire time
            if (titleHint != null) {
                putExtra(ReminderAlarmReceiver.EXTRA_TITLE_FALLBACK, "Notex Reminder")
            }
        }
        return PendingIntent.getBroadcast(
            context,
            reminderId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun readMirrorEntries(): List<PendingAlarmMirrorEntry> {
        if (!mirrorFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<PendingAlarmMirrorEntry>>(mirrorFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun upsertMirrorEntry(entry: PendingAlarmMirrorEntry) {
        val updated = readMirrorEntries().filterNot { it.reminderId == entry.reminderId } + entry
        writeMirrorEntries(updated)
    }

    private fun removeMirrorEntries(reminderIds: Set<String>) {
        if (reminderIds.isEmpty() || !mirrorFile.exists()) return
        val updated = readMirrorEntries().filterNot { it.reminderId in reminderIds }
        writeMirrorEntries(updated)
    }

    private fun writeMirrorEntries(entries: List<PendingAlarmMirrorEntry>) {
        mirrorFile.parentFile?.mkdirs()
        // tmp + rename so a crash while writing cannot truncate every boot-time alarm entry.
        val tmp = File(mirrorFile.parentFile, "${mirrorFile.name}.tmp")
        tmp.writeText(json.encodeToString(entries), Charsets.UTF_8)
        if (!tmp.renameTo(mirrorFile)) {
            tmp.copyTo(mirrorFile, overwrite = true)
            tmp.delete()
        }
    }
}

/** Shared permission checks for the UI, scheduler and notification delivery. */
object ReminderDeliveryPermissions {
    fun hasRuntimeNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun canNotify(context: Context): Boolean {
        if (!hasRuntimeNotificationPermission(context) ||
            !NotificationManagerCompat.from(context).areNotificationsEnabled()
        ) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val channel = manager.getNotificationChannel(ReminderNotificationHelper.CHANNEL_ID)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun canScheduleExact(context: Context): Boolean {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()
    }
}

@Singleton
class ReminderNotificationHelper @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        const val CHANNEL_ID = "personal_space_reminders_v1"
        const val LIVE_CHANNEL_ID = "notex_live_reminder_v2"
        const val LIVE_ALERT_MILLIS = 12_000L
        private const val LIVE_TAG = "notex_live_reminder"
        private const val ANDROID_16 = 36
        // Public Android notification extras; keeping compileSdk 35 avoids an unrelated SDK/AGP migration.
        private const val EXTRA_PROMOTED = "android.requestPromotedOngoing"
        private const val EXTRA_SHORT_TEXT = "android.shortCriticalText"
    }

    fun ensureChannelCreated() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.reminder_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.reminder_channel_description)
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
        if (Build.VERSION.SDK_INT >= ANDROID_16 || supportsHyperIsland()) {
            manager.createNotificationChannel(
                NotificationChannel(LIVE_CHANNEL_ID, "Live reminder alerts", NotificationManager.IMPORTANCE_HIGH)
                    .apply {
                        description = "Brief, silent reminder display in the system Live Updates surface."
                        setSound(null, null)
                        enableVibration(false)
                        setShowBadge(false)
                        lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                    }
            )
        }
    }

    fun postReminderNotification(
        reminderId: String,
        displayTitle: String,
        subtitle: String,
        priority: ReminderPriority,
        /** Locked vault cannot mutate the encrypted DB, so do not offer a no-op Complete action. */
        showCompleteAction: Boolean = true
    ) {
        ensureChannelCreated()
        if (!ReminderDeliveryPermissions.canNotify(context)) return

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_reminder_id", reminderId)
        }
        val contentPi = PendingIntent.getActivity(
            context,
            reminderId.hashCode(),
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val completeIntent = Intent(context, ReminderActionReceiver::class.java).apply {
            action = ReminderActionReceiver.ACTION_COMPLETE
            putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, reminderId)
        }
        val completePi = PendingIntent.getBroadcast(
            context,
            (reminderId + "_complete").hashCode(),
            completeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val snoozeIntent = Intent(context, ReminderActionReceiver::class.java).apply {
            action = ReminderActionReceiver.ACTION_SNOOZE
            putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, reminderId)
        }
        val snoozePi = PendingIntent.getBroadcast(
            context,
            (reminderId + "_snooze").hashCode(),
            snoozeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notifPriority = when (priority) {
            ReminderPriority.HIGH -> NotificationCompat.PRIORITY_HIGH
            ReminderPriority.MEDIUM -> NotificationCompat.PRIORITY_DEFAULT
            ReminderPriority.LOW -> NotificationCompat.PRIORITY_LOW
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notex_notification)
            .setColor(0xFFE94528.toInt())
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setOnlyAlertOnce(true)
            .setContentTitle(displayTitle)
            .setContentText(subtitle)
            .setPriority(notifPriority)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .apply {
                if (showCompleteAction) {
                    addAction(0, context.getString(R.string.action_complete), completePi)
                } else {
                    // Tapping either the notification or this action opens the unlock flow.
                    addAction(0, context.getString(R.string.action_unlock), contentPi)
                }
                addAction(0, context.getString(R.string.action_snooze), snoozePi)
            }
            .build()

        // The durable reminder remains available independently of the short system island.
        // Prefer Xiaomi's documented local focus format only when the OS explicitly allows it.
        val useFocus = supportsHyperIsland()
        val useNativeLive = !useFocus && canPostNativeLiveAlerts()
        runCatching { NotificationManagerCompat.from(context).notify(reminderId.hashCode(), notification) }
            .onSuccess {
                if (useFocus || useNativeLive) {
                    postNativeLiveAlert(reminderId, displayTitle, contentPi, useFocus = useFocus)
                }
            }
            .onFailure { Log.w("NotexReminders", "Could not post reminder notification", it) }
    }

    /** Uses the public Android 16 API, without Xiaomi registration or special privileges. */
    fun canPostNativeLiveAlerts(): Boolean {
        if (Build.VERSION.SDK_INT < ANDROID_16 || !ReminderDeliveryPermissions.canNotify(context)) return false
        return runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: return@runCatching false
            // Public API introduced in 36. Reflection is only for compileSdk 35 compatibility.
            NotificationManager::class.java.getMethod("canPostPromotedNotifications").invoke(manager) == true
        }.getOrDefault(false)
    }

    internal fun buildNativeLiveAlert(
        displayTitle: String,
        contentIntent: PendingIntent,
        nowMillis: Long = System.currentTimeMillis()
    ): android.app.Notification {
        val extras = Bundle().apply {
            putBoolean(EXTRA_PROMOTED, true)
            putString(EXTRA_SHORT_TEXT, "Due")
        }
        // Use the framework builder so HyperOS sees the platform notification style.
        // Android owns expiry even if the app process is killed.
        val builder = Notification.Builder(context, LIVE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notex_notification)
            .setContentTitle(displayTitle.ifBlank { "Reminder" })
            .setContentText("Reminder due")
            .setContentIntent(contentIntent)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setWhen(nowMillis + LIVE_ALERT_MILLIS)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setTimeoutAfter(LIVE_ALERT_MILLIS)
            .setExtras(extras)
        if (Build.VERSION.SDK_INT >= ANDROID_16) {
            // Public API reflection preserves compatibility with our current compile SDK.
            runCatching {
                Notification.Builder::class.java.getMethod(
                    "setRequestPromotedOngoing", Boolean::class.javaPrimitiveType
                ).invoke(builder, true)
            }
            runCatching {
                Notification.Builder::class.java.getMethod(
                    "setShortCriticalText", String::class.java
                ).invoke(builder, "Due")
            }
            runCatching {
                val styleClass = Class.forName("android.app.Notification\$ProgressStyle")
                val style = styleClass.getConstructor().newInstance()
                styleClass.getMethod("setProgressIndeterminate", Boolean::class.javaPrimitiveType)
                    .invoke(style, true)
                builder.setStyle(style as Notification.Style)
            }.onFailure { Log.d("NotexReminders", "ProgressStyle unavailable; using standard style", it) }
        }
        return builder.build().apply {
            this.extras.putBoolean(EXTRA_PROMOTED, true)
            this.extras.putString(EXTRA_SHORT_TEXT, "Due")
        }
    }

    private fun postNativeLiveAlert(
        reminderId: String,
        displayTitle: String,
        contentIntent: PendingIntent,
        useFocus: Boolean = false
    ): Boolean = runCatching {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return@runCatching false
        val channel = manager.getNotificationChannel(LIVE_CHANNEL_ID) ?: return@runCatching false
        if (channel.importance <= NotificationManager.IMPORTANCE_MIN) return@runCatching false
        val live = if (useFocus) {
            Notification.Builder(context, LIVE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notex_notification)
                .setContentTitle(displayTitle.ifBlank { "Reminder" })
                .setContentText("Reminder due")
                .setContentIntent(contentIntent)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .setTimeoutAfter(LIVE_ALERT_MILLIS)
                .build().apply {
                    extras.putBundle("miui.focus.pics", Bundle().apply {
                        putParcelable("miui.focus.pic_notex", Icon.createWithResource(context, R.mipmap.ic_launcher))
                    })
                    extras.putString("miui.focus.param", hyperIslandPayload())
                }
        } else buildNativeLiveAlert(displayTitle, contentIntent)
        // Separate transient ID keeps the durable normal reminder available after the island expires.
        NotificationManagerCompat.from(context).notify(LIVE_TAG, reminderId.hashCode(), live)
        true
    }.getOrElse {
        Log.w("NotexReminders", "Could not display native Live Update", it)
        false
    }

    fun previewNativeLiveAlert(preferNative: Boolean = false, onResult: (String) -> Unit) {
        ensureChannelCreated()
        val focus = supportsHyperIsland()
        val native = canPostNativeLiveAlerts()
        val capability = "Android Live Updates: ${if (native) "allowed" else "not allowed"}; Xiaomi Focus: ${if (focus) "allowed" else "not allowed"}."
        if (preferNative && !native) {
            onResult("$capability Android Live Update request not allowed.")
            return
        }
        if (!focus && !native) {
            onResult("$capability No eligible system route.")
            return
        }
        val pi = PendingIntent.getActivity(
            context, 0x4E4F5445,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val id = "notex-live-preview"
        val useFocus = focus && !preferNative
        NotificationManagerCompat.from(context).cancel(LIVE_TAG, id.hashCode())
        if (!postNativeLiveAlert(id, "Notex test reminder", pi, useFocus = useFocus)) {
            onResult("$capability Notification could not be posted.")
            return
        }
        onResult("$capability Checking system result…")
        Handler(Looper.getMainLooper()).postDelayed({
            val manager = context.getSystemService(NotificationManager::class.java)
            val posted = runCatching {
                manager?.activeNotifications?.firstOrNull { it.tag == LIVE_TAG && it.id == id.hashCode() }
            }.getOrNull()
            val flag = runCatching { Notification::class.java.getField("FLAG_PROMOTED_ONGOING").getInt(null) }.getOrNull()
            val promotable = posted?.notification?.let { n ->
                runCatching { Notification::class.java.getMethod("hasPromotableCharacteristics").invoke(n) as Boolean }.getOrNull()
            }
            val result = when {
                posted == null -> "Notification missing from system."
                useFocus -> "Xiaomi Focus payload posted; island display is controlled by HyperOS."
                flag == null -> "Notification posted; system promotion status unavailable."
                posted.notification.flags and flag != 0 -> "Android promoted the notification. If no island appeared, HyperOS did not render it."
                else -> "Android did not promote the notification (eligible: ${promotable ?: "unknown"})."
            }
            onResult("$capability $result")
        }, 1_500L)
    }

    private fun supportsHyperIsland(): Boolean = runCatching {
        if (Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0) < 3) {
            return@runCatching false
        }
        val args = Bundle().apply { putString("package", context.packageName) }
        context.contentResolver.call(
            Uri.parse("content://miui.statusbar.notification.public"), "canShowFocus", null, args
        )?.getBoolean("canShowFocus", false) == true
    }.getOrDefault(false)

    private fun hyperIslandPayload(): String {
        val pic = JSONObject().put("type", 1).put("pic", "miui.focus.pic_notex")
        val big = JSONObject().put("imageTextInfoLeft", JSONObject()
            .put("type", 1).put("picInfo", pic)
            .put("textInfo", JSONObject().put("title", "Reminder").put("content", "Notex")))
        val island = JSONObject()
            .put("islandProperty", 1).put("islandTimeout", 12)
            .put("bigIslandArea", big).put("smallIslandArea", JSONObject().put("picInfo", pic))
        return JSONObject().put("param_v2", JSONObject()
            .put("protocol", 1).put("business", "reminder")
            .put("islandFirstFloat", true).put("enableFloat", true)
            .put("ticker", "Reminder").put("tickerPic", "miui.focus.pic_notex")
            .put("aodTitle", "Reminder").put("aodPic", "miui.focus.pic_notex")
            .put("updatable", false).put("filterWhenNoPermission", false)
            .put("param_island", island)
            .put("baseInfo", JSONObject().put("type", 1).put("title", "Notex").put("content", "Reminder"))
        ).toString()
    }

    fun dismissNotification(reminderId: String) {
        NotificationManagerCompat.from(context).cancel(reminderId.hashCode())
        NotificationManagerCompat.from(context).cancel(LIVE_TAG, reminderId.hashCode())
    }
}

@AndroidEntryPoint
class ReminderAlarmReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_FIRE_REMINDER = "app.notex.ACTION_FIRE_REMINDER"
        const val EXTRA_REMINDER_ID = "extra_reminder_id"
        const val EXTRA_PRIORITY = "extra_priority"
        const val EXTRA_TITLE_FALLBACK = "extra_title_fallback"
    }

    @Inject lateinit var sessionManager: VaultSessionManager
    @Inject lateinit var dbHolder: VaultDatabaseHolder
    @Inject lateinit var notificationHelper: ReminderNotificationHelper

    override fun onReceive(context: Context, intent: Intent?) {
        val reminderId = intent?.getStringExtra(EXTRA_REMINDER_ID) ?: return
        val priority = parseReminderPriority(intent.getStringExtra(EXTRA_PRIORITY))

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO + reminderReceiverErrorHandler).launch {
            try {
                if (sessionManager.lockState.value == VaultLockState.UNLOCKED) {
                    val entity = dbHolder.getDatabase().reminderDao().getReminderById(reminderId)
                    if (entity != null && !entity.isDeleted && entity.status != ReminderStatus.COMPLETED.name) {
                        notificationHelper.postReminderNotification(
                            reminderId = reminderId,
                            displayTitle = entity.title,
                            subtitle = "Reminder",
                            priority = priority
                        )
                    }
                } else {
                    // Vault is locked: protect private title, and DO NOT show a Complete action that
                    // would silently do nothing against the encrypted database.
                    notificationHelper.postReminderNotification(
                        reminderId = reminderId,
                        displayTitle = "Notex Reminder",
                        subtitle = "Open Notex",
                        priority = priority,
                        showCompleteAction = false
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

@AndroidEntryPoint
class ReminderActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_COMPLETE = "app.notex.ACTION_COMPLETE_REMINDER"
        const val ACTION_SNOOZE = "app.notex.ACTION_SNOOZE_REMINDER"
    }

    @Inject lateinit var sessionManager: VaultSessionManager
    @Inject lateinit var dbHolder: VaultDatabaseHolder
    @Inject lateinit var scheduler: AlarmReminderScheduler
    @Inject lateinit var notificationHelper: ReminderNotificationHelper
    @Inject lateinit var prefs: UserPreferencesDataSource
    @Inject lateinit var timeProvider: TimeProvider

    override fun onReceive(context: Context, intent: Intent?) {
        val reminderId = intent?.getStringExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID) ?: return
        val action = intent.action ?: return
        notificationHelper.dismissNotification(reminderId)
        val actionPriority = parseReminderPriority(intent.getStringExtra(ReminderAlarmReceiver.EXTRA_PRIORITY))

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO + reminderReceiverErrorHandler).launch {
            try {
                if (sessionManager.lockState.value != VaultLockState.UNLOCKED) {
                    // Snooze works without the encrypted DB; completion does not. Do not silently
                    // swallow Complete: restore an unlock-only notification with a clear hint.
                    if (action == ACTION_SNOOZE) {
                        val snoozeMin = prefs.settingsFlow.first().defaultSnoozeMinutes
                        val trigger = timeProvider.nowMillis() + snoozeMin * 60_000L
                        scheduler.scheduleReminder(
                            ReminderItem(
                                id = reminderId,
                                title = "Notex Reminder",
                                scheduledAtMillis = trigger,
                                status = ReminderStatus.SNOOZED,
                                snoozedUntilMillis = trigger,
                                createdAt = trigger,
                                modifiedAt = trigger
                            )
                        )
                    } else if (action == ACTION_COMPLETE) {
                        notificationHelper.postReminderNotification(
                            reminderId = reminderId,
                            displayTitle = "Notex Reminder",
                            subtitle = "Open Notex",
                            priority = actionPriority,
                            showCompleteAction = false
                        )
                    }
                    return@launch
                }

                val db = dbHolder.getDatabase()
                val dao = db.reminderDao()
                val entity = dao.getReminderById(reminderId) ?: return@launch
                val now = timeProvider.nowMillis()

                if (action == ACTION_COMPLETE) {
                    dao.insertOccurrence(
                        ReminderOccurrenceEntity(
                            id = IdGenerator.newUuid(),
                            reminderId = entity.id,
                            reminderTitle = entity.title,
                            occurrenceScheduledMillis = entity.scheduledAtMillis,
                            actualHandledMillis = now,
                            outcome = ReminderStatus.COMPLETED.name
                        )
                    )
                    val recurrence = parseRecurrenceType(entity.recurrenceType)
                    val anchorDay = resolveMonthlyAnchorDay(db, scheduler, entity, timeProvider.zoneId())
                    val nextMillis = ReminderRecurrenceCalculator.computeNextOccurrenceMillis(
                        currentScheduledMillis = entity.scheduledAtMillis,
                        recurrence = recurrence,
                        nowMillis = now,
                        zoneId = timeProvider.zoneId(),
                        monthlyAnchorDay = anchorDay
                    )
                    val updated = if (nextMillis != null) {
                        entity.copy(
                            scheduledAtMillis = nextMillis,
                            status = ReminderStatus.PENDING.name,
                            snoozedUntilMillis = null,
                            modifiedAt = now,
                            syncVersion = entity.syncVersion + 1
                        )
                    } else {
                        entity.copy(
                            status = ReminderStatus.COMPLETED.name,
                            snoozedUntilMillis = null,
                            modifiedAt = now,
                            syncVersion = entity.syncVersion + 1
                        )
                    }
                    dao.upsert(updated)
                    db.timelineDao().insert(
                        TimelineEventEntity(
                            id = IdGenerator.newUuid(),
                            eventType = TimelineEventType.REMINDER_COMPLETED.name,
                            entityType = "REMINDER",
                            entityId = entity.id,
                            displayTitle = entity.title,
                            accentColor = "BLUE",
                            timestampMillis = now
                        )
                    )
                    if (nextMillis != null) {
                        scheduler.scheduleReminder(
                            ReminderItem(
                                id = updated.id,
                                title = updated.title,
                                scheduledAtMillis = nextMillis,
                                recurrence = recurrence,
                                priority = parseReminderPriority(updated.priority),
                                status = ReminderStatus.PENDING,
                                createdAt = updated.createdAt,
                                modifiedAt = now
                            )
                        )
                    } else {
                        scheduler.cancelReminder(updated.id)
                    }
                } else if (action == ACTION_SNOOZE) {
                    val snoozeMin = prefs.settingsFlow.first().defaultSnoozeMinutes
                    val snoozeUntil = now + snoozeMin * 60_000L
                    val updated = entity.copy(
                        status = ReminderStatus.SNOOZED.name,
                        snoozedUntilMillis = snoozeUntil,
                        modifiedAt = now,
                        syncVersion = entity.syncVersion + 1
                    )
                    dao.upsert(updated)
                    dao.insertOccurrence(
                        ReminderOccurrenceEntity(
                            id = IdGenerator.newUuid(),
                            reminderId = entity.id,
                            reminderTitle = entity.title,
                            occurrenceScheduledMillis = entity.scheduledAtMillis,
                            actualHandledMillis = now,
                            outcome = ReminderStatus.SNOOZED.name
                        )
                    )
                    scheduler.scheduleReminder(
                        ReminderItem(
                            id = updated.id,
                            title = updated.title,
                            scheduledAtMillis = updated.scheduledAtMillis,
                            snoozedUntilMillis = snoozeUntil,
                            status = ReminderStatus.SNOOZED,
                            priority = parseReminderPriority(updated.priority),
                            createdAt = updated.createdAt,
                            modifiedAt = now
                        )
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

@AndroidEntryPoint
class BootAndTimeChangeReceiver : BroadcastReceiver() {
    @Inject lateinit var scheduler: AlarmReminderScheduler
    @Inject lateinit var sessionManager: VaultSessionManager
    @Inject lateinit var dbHolder: VaultDatabaseHolder

    override fun onReceive(context: Context, intent: Intent?) {
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO + reminderReceiverErrorHandler).launch {
            try {
                if (sessionManager.lockState.value == VaultLockState.UNLOCKED) {
                    val reminders = dbHolder.getDatabase().reminderDao().getAllActiveReminders()
                    reminders.filter {
                        it.status == ReminderStatus.PENDING.name || it.status == ReminderStatus.SNOOZED.name
                    }.forEach { entity ->
                        scheduler.scheduleReminder(
                            ReminderItem(
                                id = entity.id,
                                title = entity.title,
                                notes = entity.notes,
                                scheduledAtMillis = entity.scheduledAtMillis,
                                recurrence = RecurrenceType.entries.firstOrNull { it.name == entity.recurrenceType } ?: RecurrenceType.ONCE,
                                priority = ReminderPriority.entries.firstOrNull { it.name == entity.priority } ?: ReminderPriority.MEDIUM,
                                status = ReminderStatus.entries.firstOrNull { it.name == entity.status } ?: ReminderStatus.PENDING,
                                snoozedUntilMillis = entity.snoozedUntilMillis,
                                createdAt = entity.createdAt,
                                modifiedAt = entity.modifiedAt
                            )
                        )
                    }
                } else {
                    scheduler.rescheduleFromMirrorOnBoot()
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
