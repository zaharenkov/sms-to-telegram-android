package ru.smsforward.telegram

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit

internal class Forwarding private constructor(private val context: Application) {
    val store = ForwardStore(context)
    private val work get() = WorkManager.getInstance(context)
    private val connections = mutableMapOf<Any, HttpURLConnection>()
    private val webSessions = mutableMapOf<Any, WebBotSession>()
    private var needsReset = false
    private var cleaning = false

    fun hasSms() = context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun config(): Config {
        if (needsReset) throw KeyUnavailable()
        return try {
            val config = store.config()
            if (config.enabled && !hasSms()) {
                disable(config, Failure.PERMISSION)
                store.config()
            } else config
        } catch (_: KeyUnavailable) {
            keyLost()
            throw KeyUnavailable()
        }
    }

    @Synchronized
    fun keyLost() {
        if (!needsReset) {
            needsReset = true
            cancelDelivery()
            work.cancelUniqueWork(CLEANUP)
            store.clear()
            WebBotSession.deleteAfterClose(context)
            store.error(Failure.KEY)
            showNotification(false)
        }
    }

    @Synchronized
    fun apply(expected: Config, next: Config, filter: Boolean = false) {
        if (config() != expected) throw TelegramException(Failure.CANCELLED)
        val switchingRecipient = expected.changesDestination(next)
        val enabled = next.enabled && !switchingRecipient
        val clear = switchingRecipient || (expected.enabled && !next.enabled)
        val switchingProxy = expected.webProxy != next.webProxy || expected.useWebProxy != next.useWebProxy
        store.update(next, clear, filter)
        if (clear || filter || switchingProxy) cancelConnections()
        if (switchingRecipient || expected.webProxy != next.webProxy) {
            expected.webProxy?.let { WebBotSession.deleteAfterClose(context, it) }
        }
        if (!enabled) cancelDelivery()
        if (enabled) {
            scheduleMaintenance()
            if (store.status().pending > 0) enqueueDelivery()
        }
        scheduleCleanup()
        showNotification(enabled)
    }

    @Synchronized
    fun setEnabled(enabled: Boolean) {
        val old = config()
        if (!enabled) {
            disable(old)
            return
        }
        require(old.recipient != null && old.confirmed && hasSms() && (old.all || old.allowed.isNotEmpty()))
        if (!old.enabled) {
            // Persist recovery before enabling intake, so a process death after the first insert
            // cannot leave the queue without a later reconciliation.
            try {
                scheduleMaintenance().result.get(10, TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                throw IllegalStateException("Queue maintenance scheduling timed out")
            } catch (_: java.util.concurrent.ExecutionException) {
                throw IllegalStateException("Queue maintenance scheduling failed")
            }
            apply(old, old.copy(enabled = true, enabledAt = System.currentTimeMillis()))
        }
        showNotification(true)
    }

    private fun disable(config: Config, failure: Failure? = null) {
        store.update(config.copy(enabled = false), clear = true)
        cancelDelivery()
        showNotification(false)
        if (failure != null) store.error(failure)
    }

    @Synchronized
    fun unlink() {
        cancelDelivery()
        work.cancelUniqueWork(CLEANUP)
        store.reset()
        WebBotSession.deleteAfterClose(context)
        needsReset = false
        showNotification(false)
    }

    @Synchronized
    fun clear() {
        val active = config().enabled
        if (active) {
            val config = config()
            store.update(config, clear = true)
        } else store.clear()
        cancelDelivery()
        if (active) scheduleMaintenance()
    }

    @Synchronized
    fun retry() {
        if (!config().enabled) return
        store.retry()
        if (store.status().pending > 0) enqueueDelivery()
    }

    @Synchronized
    fun accept(
        sms: IncomingSms?, received: Long, slot: Int?, subscription: Int?, pdus: List<ByteArray>
    ) {
        val config = config()
        if (!config.enabled || received < config.enabledAt) return
        if (sms == null || pdus.isEmpty()) {
            store.malformed()
            return
        }
        store.rememberSender(sms.sender, received)
        if (SmsRules.permits(sms.sender, sms.body, config.all, config.allowed, config.smsContent, config.excluded) &&
            store.enqueue(sms, received, slot, SmsRules.fingerprintInput(sms, subscription, slot, pdus))
        ) {
            enqueueDelivery()
            scheduleExpiry()
        }
    }

    @Synchronized
    fun maintain() {
        val now = System.currentTimeMillis()
        store.trimExpired(now)
        store.trimSent(now)
        scheduleCleanup(onlyIfIdle = true)
        val active = config().enabled
        if (active && store.status().pending > 0) enqueueDelivery(onlyIfIdle = true)
        if (active) scheduleExpiry()
        showNotification(active)
    }

    fun scheduleMaintenance(): Operation =
        work.enqueueUniquePeriodicWork(
            MAINTENANCE, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequest.Builder(QueueMaintenance::class.java, 6, TimeUnit.HOURS)
                .setInitialDelay(6, TimeUnit.HOURS).build()
        )

    private fun enqueueDelivery(onlyIfIdle: Boolean = false) {
        // Appending an arrival while a worker is finishing guarantees a successor.
        // Maintenance avoids extending a chain already waiting for connectivity.
        val policy = if (onlyIfIdle) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE
        work.enqueueUniqueWork(
            DELIVERY, policy,
            OneTimeWorkRequest.Builder(DeliveryWorker::class.java)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        )
    }

    private fun cancelDelivery() {
        cancelConnections()
        work.cancelUniqueWork(DELIVERY)
        work.cancelUniqueWork(WAKE)
        work.cancelUniqueWork(MAINTENANCE)
        work.cancelUniqueWork(EXPIRY)
    }

    private fun cancelConnections() {
        val active = connections.values.toList()
        connections.clear()
        active.forEach(HttpURLConnection::disconnect)
        val web = webSessions.values.toList()
        webSessions.clear()
        web.forEach(WebBotSession::cancel)
    }

    @Synchronized
    fun cancel(owner: Any) {
        connections.remove(owner)?.disconnect()
        webSessions.remove(owner)?.cancel()
    }

    @Synchronized
    fun detach(owner: Any, connection: HttpURLConnection) {
        if (connections[owner] === connection) connections.remove(owner)
    }

    @Synchronized
    fun attach(owner: Any, connection: HttpURLConnection, expected: Config, sms: QueuedSms? = null) {
        guardBeforeSend(expected, sms)
        connections[owner] = connection
    }

    private fun guardBeforeSend(expected: Config, sms: QueuedSms?) {
        val live = config()
        if (live != expected) throw TelegramException(Failure.CANCELLED)
        if (sms != null) {
            if (!live.enabled || SmsRules.expired(sms.received, System.currentTimeMillis())) {
                throw TelegramException(Failure.CANCELLED)
            }
            if (sms.uncertain) store.error(Failure.UNCERTAIN)
            store.markStarted(sms)
        }
    }

    fun sendOverWeb(
        owner: Any, expected: Config, text: String, sms: QueuedSms? = null, isCancelled: () -> Boolean
    ): SentReceipt {
        val chatId = expected.recipient?.id ?: throw TelegramException(Failure.CHAT)
        return withWebSession(owner, expected, isCancelled) {
            send(chatId, text, waitForPeer = sms == null) {
                synchronized(this@Forwarding) {
                    if (isCancelled() || config() != expected) throw TelegramException(Failure.CANCELLED)
                    guardBeforeSend(expected, sms)
                }
            }
        }
    }

    private fun <T> withWebSession(
        owner: Any, expected: Config, isCancelled: () -> Boolean, action: WebBotSession.() -> T
    ): T {
        val proxy = expected.webProxy ?: throw TelegramException(Failure.WEB_NETWORK)
        val session = WebBotSession(context, proxy, expected)
        synchronized(this) {
            if (isCancelled() || config() != expected || !expected.confirmed) throw TelegramException(Failure.CANCELLED)
            webSessions[owner] = session
        }
        try {
            return session.execute(action)
        } finally {
            synchronized(this) {
                if (webSessions[owner] === session) webSessions.remove(owner)
            }
        }
    }

    @Synchronized
    fun next(): Pair<Config, QueuedSms>? {
        val current = config()
        if (!current.enabled || current.recipient == null || !current.confirmed) return null
        val now = System.currentTimeMillis()
        store.trimExpired(now)
        val queued = store.first() ?: return null
        val due = maxOf(store.rateUntil(), queued.due)
        if (due > now) {
            scheduleWake(minOf(due, queued.received + SmsRules.RETENTION) - now)
            return null
        }
        return current to queued
    }

    private fun scheduleWake(delay: Long) {
        work.enqueueUniqueWork(
            WAKE, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequest.Builder(QueueWake::class.java)
                .setInitialDelay(delay.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .build()
        )
    }

    @Synchronized
    fun wake() {
        if (config().enabled) enqueueDelivery()
    }

    private fun scheduleExpiry() {
        val expires = store.earliestExpiry() ?: return
        val delay = (expires - System.currentTimeMillis()).coerceAtLeast(0)
        work.enqueueUniqueWork(
            EXPIRY, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequest.Builder(QueueExpiry::class.java).setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
        )
    }

    @Synchronized
    fun expire() {
        store.trimExpired(System.currentTimeMillis())
        scheduleExpiry()
    }

    @Synchronized
    fun delivered(config: Config, sms: QueuedSms, complete: Boolean, receipt: SentReceipt) {
        // A filter edit may invalidate future sends but a confirmed part of a retained row stays confirmed.
        val live = config()
        if (live.token == config.token && live.recipient?.id == config.recipient?.id) {
            store.delivered(sms, complete, receipt, live.autoDelete && config.autoDelete)
            scheduleCleanup(onlyIfIdle = true)
        }
    }

    @Synchronized
    fun recordTelegramMessage(expected: Config, receipt: SentReceipt) {
        if (!expected.changesDestination(config())) store.recordSent(receipt, autoDelete = false)
    }

    @Synchronized
    fun requestChatCleanup(): Int {
        if (!config().confirmed) return 0
        val count = store.requestCleanup(System.currentTimeMillis())
        scheduleCleanup(onlyIfIdle = count == 0)
        return count
    }

    private fun scheduleCleanup(onlyIfIdle: Boolean = false) {
        if (cleaning || !config().confirmed) return
        val due = store.nextCleanup() ?: return
        work.enqueueUniqueWork(
            CLEANUP, if (onlyIfIdle) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequest.Builder(ChatCleanupWorker::class.java)
                .setInitialDelay((due - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        )
    }

    fun cleanChat(owner: Any, isCancelled: () -> Boolean) {
        val current: Config
        val ids: List<Long>
        synchronized(this) {
            if (cleaning) return
            current = config()
            if (!current.confirmed || current.recipient == null) return
            val now = System.currentTimeMillis()
            store.trimSent(now)
            ids = store.dueCleanup(now)
            cleaning = true
        }
        val chatId = requireNotNull(current.recipient).id
        fun guard() {
            val now = System.currentTimeMillis()
            if (isCancelled() || config() != current ||
                !store.dueCleanup(now).containsAll(ids) || !store.reserveCleanup(now)
            ) throw TelegramException(Failure.CANCELLED)
        }
        try {
            if (ids.isNotEmpty()) {
                if (current.useWebProxy) {
                    withWebSession(owner, current, isCancelled) {
                        delete(chatId, ids) { synchronized(this@Forwarding) { guard() } }
                    }
                } else {
                    Telegram().deleteMessages(current.token, chatId, ids, { connection ->
                        synchronized(this) {
                            guard()
                            connections[owner] = connection
                        }
                    }, { detach(owner, it) })
                }
                synchronized(this) {
                    if (!current.changesDestination(config())) store.finishCleanup(ids)
                }
            }
        } catch (error: TelegramException) {
            synchronized(this) {
                if (!current.changesDestination(config()) && error.failure != Failure.CANCELLED) {
                    val now = System.currentTimeMillis()
                    val delay = if (error.failure == Failure.RATE) {
                        error.retrySeconds.coerceIn(1, (Long.MAX_VALUE - now) / 1000)
                    } else 900
                    store.finishCleanup(ids, now + delay * 1000, Failure.DELETE_FAILED)
                }
            }
        } finally {
            synchronized(this) {
                cleaning = false
                if (!isCancelled()) scheduleCleanup()
            }
        }
    }

    @Synchronized
    fun failed(config: Config, sms: QueuedSms, error: TelegramException) {
        if (config() != config) return
        when (error.failure) {
            Failure.AUTH, Failure.CHAT, Failure.WRONG_CHAT, Failure.WEB_UNSUPPORTED,
            Failure.WEB_API, Failure.WEB_PEER -> {
                val keepBinding = error.failure in setOf(Failure.WEB_UNSUPPORTED, Failure.WEB_API, Failure.WEB_PEER)
                store.update(config.copy(enabled = false, confirmed = keepBinding && config.confirmed))
                cancelDelivery()
                scheduleMaintenance()
                scheduleExpiry()
                showNotification(false)
                store.error(error.failure)
            }
            Failure.NETWORK, Failure.WEB_NETWORK, Failure.UNCERTAIN, Failure.RATE -> {
                val now = System.currentTimeMillis()
                val seconds = if (error.failure == Failure.RATE) error.retrySeconds.coerceAtMost((Long.MAX_VALUE - now) / 1000)
                    else minOf(3600L, 15L shl sms.attempts.coerceAtMost(8))
                val due = now + seconds * 1000
                store.defer(sms, due, error.failure)
                if (sms.attempts + 1 >= 12) store.drop(sms, Failure.ATTEMPTS)
                if (store.status().pending > 0) scheduleWake(minOf(due, sms.received + SmsRules.RETENTION) - now)
            }
            Failure.CANCELLED -> Unit
            else -> store.drop(sms, error.failure)
        }
    }

    @Synchronized
    fun showNotification(enabled: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!enabled || (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
        ) {
            manager.cancel(NOTIFICATION)
            return
        }
        val name = context.getString(R.string.active)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, name, NotificationManager.IMPORTANCE_LOW))
        val launch = PendingIntent.getActivity(
            context, 1, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getBroadcast(
            context, 2, Intent(context, StopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val action = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(context, R.drawable.ic_forward),
            context.getString(R.string.stop), stop
        ).build()
        manager.notify(NOTIFICATION, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_forward).setContentTitle(name).setOngoing(true)
            .setContentIntent(launch).addAction(action).setVisibility(Notification.VISIBILITY_SECRET)
            .build())
    }

    companion object {
        private const val DELIVERY = "delivery"
        private const val WAKE = "delivery_wake"
        private const val MAINTENANCE = "queue_maintenance"
        private const val CLEANUP = "chat_cleanup"
        private const val EXPIRY = "queue_expiry"
        private const val CHANNEL = "forwarding"
        private const val NOTIFICATION = 1
        @Volatile private var instance: Forwarding? = null

        fun get(context: Context): Forwarding = instance ?: synchronized(this) {
            instance ?: Forwarding(context.applicationContext as Application).also { instance = it }
        }
    }
}
