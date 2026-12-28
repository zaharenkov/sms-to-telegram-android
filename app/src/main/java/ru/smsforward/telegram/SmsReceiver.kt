package ru.smsforward.telegram

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import android.telephony.SubscriptionManager
import java.util.concurrent.Executors

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val received = System.currentTimeMillis()
        val pending = goAsync()
        val app = Forwarding.get(context)
        receiverExecutor.execute {
            try {
                val parsed = try {
                    parse(intent)
                } catch (_: RuntimeException) {
                    null
                }
                app.accept(parsed?.sms, received, parsed?.slot, parsed?.subscription, parsed?.pdus.orEmpty())
            } catch (_: KeyUnavailable) {
                app.keyLost()
            } finally {
                pending.finish()
            }
        }
    }

    private fun parse(intent: Intent): Parsed? {
        val extras = intent.extras ?: return null
        @Suppress("DEPRECATION")
        val encoded = extras.get("pdus") as? Array<*> ?: return null
        val pdus = encoded.map { (it as? ByteArray)?.takeIf(ByteArray::isNotEmpty) ?: return null }
        if (pdus.isEmpty()) return null
        // The system dispatches multipart PDUs in concatenation sequence order.
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return null
        if (messages.size != pdus.size) return null
        val parts = messages.map {
            val part = it ?: return null
            SmsPart(part.originatingAddress, part.messageBody, part.timestampMillis)
        }
        val assembled = SmsRules.assemble(parts) ?: return null
        val slot = if (Build.VERSION.SDK_INT >= 30) extras.getInt(SubscriptionManager.EXTRA_SLOT_INDEX, -1) else -1
        val subscription = if (Build.VERSION.SDK_INT >= 29) {
            extras.getInt(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, extras.getInt("subscription", -1))
        } else extras.getInt("subscription", -1)
        val explicitSlot = slot.takeIf { it >= 0 } ?: extras.getInt("slot", -1).takeIf { it >= 0 }
        return Parsed(assembled, pdus, explicitSlot, subscription.takeIf { it >= 0 })
    }

    private data class Parsed(val sms: IncomingSms, val pdus: List<ByteArray>, val slot: Int?, val subscription: Int?)
}

class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = Forwarding.get(context)
        receiverExecutor.execute {
            try {
                app.setEnabled(false)
            } catch (_: KeyUnavailable) {
                app.keyLost()
            } finally {
                pending.finish()
            }
        }
    }
}

private val receiverExecutor = Executors.newSingleThreadExecutor()
