package ru.smsforward.telegram

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

class DeliveryWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    private val app = Forwarding.get(context)
    private val telegram = Telegram()

    override fun doWork(): Result {
        try {
            repeat(20) {
                if (isStopped) return Result.success()
                val (config, sms) = app.next() ?: return Result.success()
                val parts = SmsRules.split(sms.header, sms.body, sms.footer)
                try {
                    if (config.useWebProxy) {
                        val part = parts.getOrNull(sms.part) ?: throw TelegramException(Failure.MESSAGE)
                        val receipt = app.sendOverWeb(this, config, part, sms) { isStopped }
                        app.delivered(config, sms, sms.part == parts.lastIndex, receipt)
                    } else {
                        telegram.sendPart(config, parts, sms.part, { connection ->
                            if (isStopped) throw TelegramException(Failure.CANCELLED)
                            app.attach(this, connection, config, sms)
                            if (isStopped) throw TelegramException(Failure.CANCELLED)
                        }, { app.detach(this, it) }) { complete, receipt ->
                            app.delivered(config, sms, complete, receipt)
                        }
                    }
                } catch (error: TelegramException) {
                    if (isStopped) return Result.success()
                    app.failed(config, sms, error)
                    if (error.failure != Failure.MESSAGE && error.failure != Failure.RESPONSE) {
                        return Result.success()
                    }
                }
            }
            app.wake()
        } catch (_: KeyUnavailable) {
            app.keyLost()
        }
        return Result.success()
    }

    override fun onStopped() {
        app.cancel(this)
    }
}

class ChatCleanupWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    private val app = Forwarding.get(context)

    override fun doWork(): Result {
        try {
            app.cleanChat(this) { isStopped }
        } catch (_: KeyUnavailable) {
            app.keyLost()
        }
        return Result.success()
    }

    override fun onStopped() = app.cancel(this)
}

class QueueMaintenance(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val app = Forwarding.get(applicationContext)
        try {
            app.maintain()
        } catch (_: KeyUnavailable) {
            app.keyLost()
        }
        return Result.success()
    }
}

class QueueWake(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val app = Forwarding.get(applicationContext)
        try {
            app.wake()
        } catch (_: KeyUnavailable) {
            app.keyLost()
        }
        return Result.success()
    }
}

class QueueExpiry(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val app = Forwarding.get(applicationContext)
        try {
            app.expire()
        } catch (_: KeyUnavailable) {
            app.keyLost()
        }
        return Result.success()
    }
}
