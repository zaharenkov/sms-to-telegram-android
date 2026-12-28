package ru.smsforward.telegram

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import ru.smsforward.webproxy.CarrierView
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock

internal class WebBotSession(private val context: Context, private val profile: WebProxy, private val config: Config) {
    private val ui = Handler(Looper.getMainLooper())
    private val gate = Any()
    private val failed = CompletableFuture<Unit>()
    private val authorized = CompletableFuture<Unit>()
    private val loginState = CompletableFuture<TdApi.AuthorizationState>()
    private val closed = CompletableFuture<Unit>()
    private val incoming = CompletableFuture<Unit>()
    private val sends = ConcurrentHashMap<Long, CompletableFuture<TdApi.Object>>()
    private val input = profile.input()
    private var client: Client? = null
    @Volatile private var stopping = false
    private val carriers = mutableMapOf<Int, CarrierView>()

    fun <T> execute(action: WebBotSession.() -> T): T {
        val locked = try {
            profiles.tryLock(10, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw TelegramException(Failure.CANCELLED)
        }
        if (!locked) throw TelegramException(Failure.WEB_NETWORK)
        try {
            open()
            return action()
        } catch (_: LinkageError) {
            throw TelegramException(Failure.WEB_UNSUPPORTED)
        } finally {
            cancel()
            try {
                if (client != null) closed.get(5, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                // TDLib closes the database asynchronously. A later client may retry.
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                profiles.unlock()
            }
        }
    }

    private fun open() {
        if (!CarrierView.supported()) throw TelegramException(Failure.WEB_UNSUPPORTED)
        Client.setLogMessageHandler(0) { _, _ -> }
        Client.execute(TdApi.SetLogVerbosityLevel(0))
        val dir = directory(context, profile.directory)
        if (!dir.mkdirs() && !dir.isDirectory) throw TelegramException(Failure.RESPONSE)
        synchronized(gate) {
            if (stopping) throw TelegramException(Failure.CANCELLED)
            client = Client.create(::update, { fail(Failure.WEB_NETWORK) }, { fail(Failure.WEB_NETWORK) })
        }
        // Disable direct TDLib sessions during initialization. Enable networking only
        // once this same client has accepted the selected WEB proxy.
        val networkDisabled = request(TdApi.SetNetworkType(TdApi.NetworkTypeNone()))
        val initialized = request(TdApi.SetTdlibParameters(
            false, dir.absolutePath, dir.absolutePath, Base64.decode(profile.databaseKey, Base64.NO_WRAP),
            true, true, false, false, profile.apiId, profile.apiHash, "ru",
            "SMS Forward", Build.VERSION.RELEASE, "0.3.2"
        ))
        checked(await(initialized, 12), Failure.WEB_API)
        checked(await(networkDisabled, 12), Failure.WEB_NETWORK)
        val added = checked(call(TdApi.AddProxy(TdApi.Proxy(input.host, 443,
            TdApi.ProxyTypeWeb(input.path, input.secret)), true, "")), Failure.WEB_NETWORK) as? TdApi.AddedProxy
        if (added?.isEnabled != true) throw TelegramException(Failure.WEB_NETWORK)
        checked(call(TdApi.SetNetworkType(networkType())), Failure.WEB_NETWORK)
        if (await(loginState, 12) is TdApi.AuthorizationStateWaitPhoneNumber) {
            checked(call(TdApi.CheckAuthenticationBotToken(config.token), 24), Failure.AUTH)
        }
        await(authorized, 24)
        val bot = checked(call(TdApi.GetMe()), Failure.AUTH) as? TdApi.User
        if (bot?.type !is TdApi.UserTypeBot || bot?.id != config.token.substringBefore(':').toLongOrNull()) {
            throw TelegramException(Failure.AUTH)
        }
    }

    private fun networkType(): TdApi.NetworkType {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            ?: return TdApi.NetworkTypeNone()
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return TdApi.NetworkTypeOther()
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return TdApi.NetworkTypeWiFi()
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return TdApi.NetworkTypeMobile()
        return TdApi.NetworkTypeOther()
    }

    private fun privateChat(chatId: Long, waitForPeer: Boolean) {
        fun findChat(): TdApi.Chat? = call(TdApi.GetChat(chatId), 8) as? TdApi.Chat
        val chat = findChat() ?: (call(TdApi.CreatePrivateChat(chatId, false), 8) as? TdApi.Chat) ?: run {
            if (!waitForPeer) throw TelegramException(Failure.WEB_PEER)
            await(incoming, 35, Failure.WEB_PEER)
            findChat() ?: throw TelegramException(Failure.WEB_PEER)
        }
        if (chat.id != chatId || (chat.type as? TdApi.ChatTypePrivate)?.userId != chatId) {
            throw TelegramException(Failure.WRONG_CHAT)
        }
    }

    fun delete(chatId: Long, ids: List<Long>, beforeSend: () -> Unit) {
        privateChat(chatId, false)
        beforeSend()
        // The Bot API uses the server ID, while TDLib shifts this ID by 20 bits.
        val result = checked(call(TdApi.DeleteMessages(chatId, ids.map { it shl 20 }.toLongArray(), true)), Failure.DELETE_FAILED)
        if (result !is TdApi.Ok) throw TelegramException(Failure.RESPONSE)
    }

    fun send(chatId: Long, text: String, waitForPeer: Boolean, beforeSend: () -> Unit): SentReceipt {
        privateChat(chatId, waitForPeer)
        beforeSend()
        try {
            val payload = TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()),
                TdApi.LinkPreviewOptions(true, "", false, false, false), false)
            val response = checked(call(TdApi.SendMessage(chatId, null, null, null, null, payload), 20), Failure.MESSAGE)
            val message = response as? TdApi.Message ?: throw TelegramException(Failure.UNCERTAIN)
            if (message.chatId != chatId) throw TelegramException(Failure.WRONG_CHAT)
            val delivered = when (val state = message.sendingState) {
                is TdApi.MessageSendingStateFailed -> throw classify(state.error, Failure.MESSAGE)
                is TdApi.MessageSendingStatePending -> {
                    val outcome = await(sends.computeIfAbsent(message.id) { CompletableFuture() }, 20)
                    sends.remove(message.id)
                    if (outcome is TdApi.UpdateMessageSendFailed) throw classify(outcome.error, Failure.MESSAGE)
                    (outcome as? TdApi.UpdateMessageSendSucceeded)?.message
                        ?: throw TelegramException(Failure.UNCERTAIN)
                }
                null -> message
                else -> throw TelegramException(Failure.UNCERTAIN)
            }
            if (delivered.chatId != chatId) throw TelegramException(Failure.WRONG_CHAT)
            val serverId = delivered.id shr 20
            if (serverId !in 1..Int.MAX_VALUE.toLong() || serverId shl 20 != delivered.id) {
                throw TelegramException(Failure.UNCERTAIN)
            }
            return SentReceipt(serverId, delivered.date.toLong() * 1000)
        } catch (error: TelegramException) {
            if (error.failure == Failure.WEB_NETWORK) throw TelegramException(Failure.UNCERTAIN)
            throw error
        }
    }

    private fun update(event: TdApi.Object) {
        when (event) {
            is TdApi.UpdateAuthorizationState -> when (val state = event.authorizationState) {
                is TdApi.AuthorizationStateClosed -> closed.complete(Unit)
                is TdApi.AuthorizationStateWaitPhoneNumber -> loginState.complete(state)
                is TdApi.AuthorizationStateReady -> {
                    loginState.complete(state)
                    authorized.complete(Unit)
                }
                else -> Unit
            }
            is TdApi.UpdateNewMessage -> {
                val recipient = config.recipient?.id
                val message = event.message
                if (!message.isOutgoing && message.chatId == recipient &&
                    (message.senderId as? TdApi.MessageSenderUser)?.userId == recipient
                ) incoming.complete(Unit)
            }
            is TdApi.UpdateMessageSendSucceeded -> if (event.message.chatId == config.recipient?.id) {
                sends.computeIfAbsent(event.oldMessageId) { CompletableFuture() }.complete(event)
            }
            is TdApi.UpdateMessageSendFailed -> if (event.message.chatId == config.recipient?.id) {
                sends.computeIfAbsent(event.oldMessageId) { CompletableFuture() }.complete(event)
            }
            is TdApi.UpdateWebProxyCarrierOpened -> ui.post { openCarrier(event.carrier) }
            is TdApi.UpdateWebProxyCarrierData -> ui.post {
                if (!stopping) carriers[event.carrierId]?.send(event.data)
            }
            is TdApi.UpdateWebProxyCarrierClosed -> ui.post {
                carriers.remove(event.carrierId)?.close()
            }
        }
    }

    private fun openCarrier(details: TdApi.WebProxyCarrier) {
        if (stopping) return
        carriers.remove(details.id)?.close()
        try {
            val carrier = CarrierView(context, ui, details, input,
                { message -> sendIfOpen(TdApi.ProcessWebProxyCarrierMessage(details.id, message)) },
                { error, _ ->
                    sendIfOpen(TdApi.ReportWebProxyCarrierError(details.id, error))
                    fail(Failure.WEB_NETWORK)
                }, {})
            carriers[details.id] = carrier
            carrier.start()
        } catch (_: RuntimeException) {
            fail(Failure.WEB_UNSUPPORTED)
        }
    }

    private fun sendIfOpen(function: TdApi.Function<*>) = synchronized(gate) {
        if (!stopping) client?.send(function, null)
    }

    private fun request(function: TdApi.Function<*>): CompletableFuture<TdApi.Object> {
        val future = CompletableFuture<TdApi.Object>()
        synchronized(gate) {
            if (stopping) throw TelegramException(Failure.CANCELLED)
            val active = client ?: throw TelegramException(Failure.WEB_NETWORK)
            active.send(function) { future.complete(it) }
        }
        return future
    }

    private fun call(function: TdApi.Function<*>, seconds: Long = 12): TdApi.Object = await(request(function), seconds)

    private fun checked(response: TdApi.Object, fallback: Failure): TdApi.Object {
        if (response is TdApi.Error) throw classify(response, fallback)
        return response
    }

    private fun <T> await(
        future: CompletableFuture<T>, seconds: Long, timeoutFailure: Failure = Failure.WEB_NETWORK
    ): T {
        try {
            CompletableFuture.anyOf(future, failed).get(seconds, TimeUnit.SECONDS)
            return future.get()
        } catch (_: TimeoutException) {
            throw TelegramException(timeoutFailure)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw TelegramException(Failure.CANCELLED)
        } catch (error: ExecutionException) {
            throw error.cause as? TelegramException ?: TelegramException(Failure.WEB_NETWORK)
        }
    }

    private fun fail(failure: Failure) {
        failed.completeExceptionally(TelegramException(failure))
    }

    fun cancel() = synchronized(gate) {
        if (!stopping) {
            stopping = true
            fail(Failure.CANCELLED)
            client?.send(TdApi.Close(), null)
            ui.post {
                carriers.values.forEach(CarrierView::close)
                carriers.clear()
            }
        }
    }

    companion object {
        private val profiles = ReentrantLock()

        private fun directory(context: Context, id: String): File =
            File(File(context.noBackupFilesDir, "tdlib-web"), UUID.fromString(id).toString())

        fun deleteAfterClose(context: Context, profile: WebProxy? = null) {
            val directories = if (profile != null) listOf(directory(context, profile.directory))
                else File(context.noBackupFilesDir, "tdlib-web").listFiles()?.toList().orEmpty()
            Thread {
                profiles.lock()
                try {
                    directories.forEach { it.deleteRecursively() }
                } finally {
                    profiles.unlock()
                }
            }.start()
        }

        private fun classify(error: TdApi.Error, fallback: Failure): TelegramException {
            val reason = error.message.uppercase(java.util.Locale.ROOT)
            val delay = Regex("(?:FLOOD_WAIT_|RETRY AFTER )([0-9]+)").find(reason)?.groupValues?.get(1)?.toLongOrNull()
            return when {
                error.code == 429 || delay != null -> TelegramException(Failure.RATE, delay ?: 60)
                error.code == 401 || reason.contains("ACCESS_TOKEN_INVALID") -> TelegramException(Failure.AUTH)
                reason.contains("API_ID") || reason.contains("API_HASH") -> TelegramException(Failure.WEB_API)
                reason.contains("USER_IS_BLOCKED") || reason.contains("CHAT_NOT_FOUND") -> TelegramException(Failure.CHAT)
                error.code >= 500 || error.code == 0 -> TelegramException(Failure.WEB_NETWORK)
                else -> TelegramException(fallback)
            }
        }
    }
}
