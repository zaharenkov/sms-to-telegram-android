package ru.smsforward.telegram

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import ru.smsforward.webproxy.ProxyInput
import java.security.SecureRandom
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var app: Forwarding
    private val telegram = Telegram()
    private val network = Executors.newSingleThreadExecutor()
    private val random = SecureRandom()
    private lateinit var forwarding: Switch
    private lateinit var token: EditText
    private lateinit var all: CheckBox
    private lateinit var smsContent: RadioGroup
    private lateinit var feedback: TextView
    private var busy = false
    private var rendering = false
    private var openedLink = false
    private var proxyDialog: AlertDialog? = null
    private var saveProxyDraft: (() -> Unit)? = null
    @Volatile private var closed = false
    private val refresh = Runnable { if (!closed) render() }
    private val onStateChanged: () -> Unit = {
        val screen = view<View>(R.id.screen)
        screen.removeCallbacks(refresh)
        screen.post(refresh)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openedLink = savedInstanceState?.getBoolean(OPENED_LINK) == true
        setContentView(R.layout.activity_main)
        val screen = view<View>(R.id.screen)
        screen.setOnApplyWindowInsetsListener { target, insets ->
            val sides = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    .let { intArrayOf(it.left, it.top, it.right, it.bottom) }
            } else {
                @Suppress("DEPRECATION")
                intArrayOf(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            if (Build.VERSION.SDK_INT >= 35) target.setPadding(sides[0], sides[1], sides[2], sides[3])
            insets
        }
        app = Forwarding.get(this)
        forwarding = view(R.id.forwarding)
        token = view(R.id.token)
        all = view(R.id.all)
        smsContent = view(R.id.sms_content)
        feedback = view(R.id.feedback)
        val initial = current()
        all.isChecked = initial?.all == true
        smsContent.check(contentButton(initial?.smsContent ?: SmsContent.ORDINARY))
        setupActions()
    }

    override fun onResume() {
        super.onResume()
        val config = current()
        if (config != null) {
            runCatching { app.maintain() }
            if (config.enabled) app.scheduleMaintenance()
        }
        app.showNotification(config?.enabled == true)
        render()
        if (config?.confirmed == true && proxyDialog?.isShowing != true) {
            safeAction { app.store.webProxyDraft()?.let { showProxyEditor(config, it) } }
        }
        if (openedLink && config?.link != null && !busy) {
            openedLink = false
            safeAction(::checkLink)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(OPENED_LINK, openedLink)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        app.store.observers.add(onStateChanged)
    }

    override fun onStop() {
        saveProxyDraft?.let { safeAction(it) }
        app.store.observers.remove(onStateChanged)
        view<View>(R.id.screen).removeCallbacks(refresh)
        super.onStop()
    }

    override fun onDestroy() {
        closed = true
        proxyDialog?.setOnDismissListener(null)
        proxyDialog?.dismiss()
        app.cancel(this)
        network.shutdownNow()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == SMS_REQUEST && !app.hasSms()) {
            show("Android не выдал доступ к SMS. Проверьте разрешения приложения. Если доступ недоступен, проверьте способ установки по инструкции.")
        }
        app.showNotification(current()?.enabled == true)
        render()
    }

    private fun setupActions() {
        click(R.id.verify_bot, ::verifyBot)
        click(R.id.proxy_settings, ::configureWebProxy)
        click(R.id.proxy_check) { if (current()?.webProxy == null) configureWebProxy() else checkWebProxy() }
        click(R.id.direct_connection, ::useDirectConnection)
        click(R.id.intro, ::showHelp)
        click(R.id.recent_senders, ::showRecentSenders)
        click(R.id.allowed_senders) { editSenderList(blocked = false) }
        click(R.id.blocked_senders) { editSenderList(blocked = true) }
        click(R.id.cleanup_chat, ::confirmCleanupChat)
        view<CheckBox>(R.id.auto_delete).setOnCheckedChangeListener { _, checked ->
            if (!rendering) safeAction {
                val config = current() ?: return@safeAction
                app.apply(config, config.copy(autoDelete = checked))
                render()
            }
        }
        click(R.id.link, ::createLink)
        click(R.id.copy_link, ::copyLink)
        click(R.id.check_link, ::checkLink)
        click(R.id.test_phrase, ::testPhrase)
        click(R.id.confirm, ::confirm)
        click(R.id.ask_sms) {
            if (!app.hasSms()) requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), SMS_REQUEST)
            else show("Доступ к SMS выдан.")
        }
        click(R.id.ask_notifications) {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST)
            }
        }
        click(R.id.save_filter, ::saveFilter)
        click(R.id.check_filter) {
            val sender = view<EditText>(R.id.filter_sender).text.toString()
            val text = view<EditText>(R.id.filter_text).text.toString()
            val config = current() ?: return@click
            val passes = SmsRules.permits(sender, text, all.isChecked, config.allowed, enteredContent(), config.excluded)
            view<TextView>(R.id.filter_feedback).text =
                if (passes) "Пример проходит текущий фильтр в форме." else "Пример будет отброшен."
        }
        click(R.id.retry) {
            app.retry()
            show("Запрос на повтор поставлен в очередь. Ограничение Telegram по частоте сохраняется.")
            render()
        }
        click(R.id.clear) {
            confirmAction("Удалить все ожидающие SMS? Уже принятые Telegram запросы останутся.") {
                app.clear()
                render()
            }
        }
        click(R.id.unlink) {
            confirmAction("Удалить токен, привязку, журнал, фильтр и очередь с телефона? Копии в Telegram останутся.") {
                app.unlink()
                token.text.clear()
                all.isChecked = false
                smsContent.check(R.id.content_ordinary)
                show("Бот отвязан. Пересылка выключена.")
                render()
            }
        }
        forwarding.setOnCheckedChangeListener { _, checked ->
            if (rendering) return@setOnCheckedChangeListener
            if (checked) {
                enableForwarding()
            } else {
                render()
                confirmAction("Остановить пересылку и удалить очередь? Уже принятый Telegram запрос отозвать нельзя.") {
                    app.setEnabled(false)
                    show("Пересылка выключена. Очередь очищена.")
                    render()
                }
            }
        }
    }

    private fun enableForwarding() {
        if (busy) return
        busy = true
        show("Включаем пересылку…")
        render()
        network.execute {
            val result = runCatching { app.setEnabled(true) }
            runOnUiThread {
                if (closed) return@runOnUiThread
                busy = false
                val message = when (result.exceptionOrNull()) {
                    null -> "Пересылка включена."
                    is IllegalArgumentException -> "Подтвердите чат, сохраните фильтр и выдайте доступ к SMS."
                    is KeyUnavailable -> Failure.KEY.label
                    else -> "Не удалось запланировать фоновую работу. Попробуйте включить пересылку ещё раз."
                }
                show(message)
                render()
            }
        }
    }

    private fun verifyBot() {
        val config = current() ?: return
        val entered = token.text.toString().trim().ifBlank { config.token }
        if (config.useWebProxy && entered == config.token) {
            checkWebProxy()
            return
        }
        if (!Telegram.TOKEN.matches(entered)) {
            show("Введите токен из @BotFather.")
            return
        }
        val replacing = config.token.isNotEmpty() && config.token != entered
        val action = {
            if (replacing) {
                safeAction { app.apply(config, config.copy(token = "", bot = null, recipient = null,
                    confirmed = false, enabled = false)) }
            }
            val live = current()
            if (live != null) perform(live, {
                telegram.getMe(entered, { attach(it, live) }, ::detach)
            }, { bot ->
                app.apply(live, live.copy(token = entered, bot = bot))
                token.text.clear()
                show("Проверен бот ${bot.name} (@${bot.username}).")
            })
        }
        if (replacing) confirmAction("Заменить токен, выключить пересылку и удалить старую привязку и очередь?", action)
        else action()
    }

    private fun useDirectConnection() {
        val config = current() ?: return
        if (config.useWebProxy) {
            app.apply(config, config.copy(useWebProxy = false))
            show("Выбрано прямое подключение через Bot API.")
            render()
        }
    }

    private fun configureWebProxy() {
        val config = current() ?: return
        if (!config.confirmed || config.recipient == null) {
            show("Сначала привяжите личный чат и подтвердите проверочную фразу через Bot API.")
            return
        }
        showProxyEditor(config, app.store.webProxyDraft())
    }

    private fun showProxyEditor(config: Config, draft: WebProxyDraft?) {
        val form = layoutInflater.inflate(R.layout.web_proxy_settings, null)
        val address = form.findViewById<EditText>(R.id.proxy_address)
        val apiId = form.findViewById<EditText>(R.id.proxy_api_id)
        val apiHash = form.findViewById<EditText>(R.id.proxy_api_hash)
        val profile = config.webProxy
        address.setText(draft?.address ?: profile?.shareLink().orEmpty())
        apiId.setText(draft?.apiId ?: profile?.apiId?.toString().orEmpty())
        apiHash.setText(draft?.apiHash ?: profile?.apiHash.orEmpty())
        fun persistDraft() = app.store.saveWebProxyDraft(config, WebProxyDraft(
            address.text.toString(), apiId.text.toString(), apiHash.text.toString()
        ))
        fun currentEditorConfig(): Config {
            val latest = app.config()
            if (!latest.confirmed ||
                config.changesDestination(latest) || config.webProxy != latest.webProxy
            ) throw TelegramException(Failure.CANCELLED)
            return latest
        }
        fun clearDraft() {
            saveProxyDraft = null
            app.store.clearWebProxyDraft()
        }
        persistDraft()
        val dialog = AlertDialog.Builder(this).setTitle(R.string.proxy_settings).setView(form)
            .setNegativeButton(android.R.string.cancel) { _, _ -> safeAction(::clearDraft) }
            .setPositiveButton("Сохранить", null)
            .apply {
                if (config.webProxy != null && !config.useWebProxy) setNeutralButton("Удалить") { _, _ ->
                    safeAction {
                        val latest = currentEditorConfig()
                        app.apply(latest, latest.copy(webProxy = null))
                        clearDraft()
                        render()
                    }
                }
            }.create()
        proxyDialog = dialog
        saveProxyDraft = ::persistDraft
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnCancelListener { safeAction(::clearDraft) }
        dialog.setOnDismissListener {
            saveProxyDraft?.let { safeAction(it) }
            saveProxyDraft = null
            proxyDialog = null
        }
        dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val input = try {
                    ProxyInput.parseLink(address.text.toString())
                } catch (_: IllegalArgumentException) {
                    address.error = "Вставьте полную ссылку WEB-прокси из Telegram."
                    return@setOnClickListener
                }
                val id = apiId.text.toString().trim().toIntOrNull()
                if (id == null || id <= 0) {
                    apiId.error = "Введите api_id с my.telegram.org."
                    return@setOnClickListener
                }
                val hash = apiHash.text.toString().trim()
                if (!hash.matches(Regex("[a-fA-F0-9]{32}"))) {
                    apiHash.error = "Введите 32 символа api_hash с my.telegram.org."
                    return@setOnClickListener
                }
                safeAction {
                    val proxy = WebProxy.create(input, id, hash, config.webProxy)
                    val latest = currentEditorConfig()
                    app.apply(latest, latest.copy(webProxy = proxy))
                    clearDraft()
                    dialog.dismiss()
                    show(if (latest.useWebProxy) "WEB-прокси обновлён. Проверьте подключение."
                        else "WEB-прокси сохранён. Нажмите «Проверить и включить WEB-прокси».")
                    render()
                }
            }
        }
        dialog.show()
    }

    private fun checkWebProxy() {
        val config = current() ?: return
        if (config.webProxy == null || !config.confirmed || config.recipient == null || busy) return
        confirmAction("Отправить проверочное сообщение в подтверждённый чат через WEB-прокси? При первом подключении может понадобиться отправить /start этому боту, пока идёт проверка.") {
            perform(config, {
                app.sendOverWeb(this, config, "Проверка отправки SMS в Telegram через WEB-прокси.") { closed }
            }) { receipt ->
                app.recordTelegramMessage(config, receipt)
                if (!config.useWebProxy) app.apply(config, config.copy(useWebProxy = true))
                show("Проверочное сообщение принято Telegram. Для SMS выбран WEB-прокси.")
            }
            show("Проверяем WEB-прокси. Если бот ещё не видит чат, отправьте ему /start, пока идёт проверка.")
        }
    }

    private fun createLink() {
        val config = current() ?: return
        val bot = config.bot ?: return
        val action = {
            val now = System.currentTimeMillis()
            val nonce = android.util.Base64.encodeToString(ByteArray(24).also(random::nextBytes),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
            val link = LinkChallenge(nonce, now)
            app.apply(config, config.copy(
                recipient = null, confirmed = false, enabled = false, link = link, verificationPhrase = null
            ))
            show("Нажмите «Запустить» у бота в течение пяти минут. Можно скопировать ссылку и открыть её на другом устройстве.")
            render()
            try {
                openedLink = true
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link.url(bot))))
            } catch (_: android.content.ActivityNotFoundException) {
                openedLink = false
                show("Скопируйте ссылку и откройте её на устройстве с Telegram.")
            }
        }
        if (config.recipient != null) confirmAction("Создать новую привязку? Пересылка выключится, очередь будет удалена.", action)
        else safeAction(action)
    }

    private fun copyLink() {
        val config = current() ?: return
        val bot = config.bot ?: return
        val link = validChallenge(config) ?: return
        val clip = ClipData.newPlainText("Ссылка привязки Telegram", link.url(bot))
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        show("Ссылка скопирована. Откройте её на другом устройстве и нажмите «Запустить», затем проверьте результат здесь.")
    }

    private fun validChallenge(config: Config): LinkChallenge? {
        val value = config.link ?: return null
        if (value.isValid(System.currentTimeMillis())) return value
        app.apply(config, config.copy(link = null))
        show("Ссылка истекла. Создайте новую.")
        render()
        return null
    }

    private fun checkLink() {
        val config = current() ?: return
        val link = validChallenge(config) ?: return
        if (config.bot == null || config.recipient != null) return
        perform(config, {
            var offset: Long? = null
            val matches = mutableSetOf<Recipient>()
            for (page in 0 until 5) {
                val updates = telegram.getUpdates(config.token, offset, { attach(it, config) }, ::detach)
                for (i in 0 until updates.length()) {
                    val update = updates.optJSONObject(i) ?: continue
                    Telegram.matchStart(update, link.nonce, link.createdAt, link.expiresAt, System.currentTimeMillis())
                        ?.let(matches::add)
                    val updateId = update.optLong("update_id", -1)
                    if (updateId >= 0L && updateId < Long.MAX_VALUE) offset = maxOf(offset ?: 0L, updateId + 1)
                }
                if (updates.length() < 100 || offset == null) break
                if (page == 4) throw TelegramException(Failure.RESPONSE)
            }
            matches.distinctBy(Recipient::id).singleOrNull()
        }, { recipient ->
            if (recipient == null || !link.isValid(System.currentTimeMillis())) {
                show("Свежая команда для этой ссылки не найдена или получено несколько адресатов. При необходимости создайте новую ссылку.")
            } else {
                app.apply(config, config.copy(recipient = recipient, link = null))
                show("Чат найден. Отправьте проверочную фразу и введите её здесь.")
            }
        })
    }

    private fun testPhrase() {
        val config = current() ?: return
        val recipient = config.recipient ?: return
        val verification = "Сосна-${100_000 + random.nextInt(900_000)}"
        perform(config, {
            telegram.send(config.token, recipient.id,
                "Проверка приложения SMS в Telegram. Введите эту фразу на телефоне:\n$verification",
                { attach(it, config) }, ::detach)
        }, { receipt ->
            app.apply(config, config.copy(verificationPhrase = verification))
            app.recordTelegramMessage(config, receipt)
            show("Сообщение принято Telegram. Введите фразу из чата.")
        })
    }

    private fun confirm() {
        val config = current() ?: return
        val input = view<EditText>(R.id.phrase)
        if (config.verificationPhrase == null || input.text.toString().trim() != config.verificationPhrase) {
            show("Фраза не совпала. Введите её целиком из сообщения Telegram.")
            return
        }
        app.apply(config, config.copy(confirmed = true, verificationPhrase = null))
        input.text.clear()
        show("Чат подтверждён. Настройте фильтр и разрешение SMS, затем включите пересылку.")
        render()
    }

    private fun showHelp() {
        AlertDialog.Builder(this).setTitle(R.string.help).setMessage(
            getString(R.string.intro) + "\n\n" + getString(R.string.bot_setup) +
                "\n\nСоздайте ссылку привязки, откройте её в Telegram и запустите бота. " +
                "Проверьте результат привязки, отправьте проверочную фразу и введите её здесь. " +
                "Затем сохраните фильтр, разрешите приём SMS и включите пересылку." +
                "\n\nАвтоудаление действует на новые SMS. Закрепление в Telegram не исключает сообщение из удаления. " +
                "Удаление может задержаться до появления сети. Кнопка очистки удаляет известные приложению сообщения. " +
                "Полную историю можно очистить в Telegram."
        ).setPositiveButton(android.R.string.ok, null).show()
    }

    private fun showRecentSenders() {
        val config = current() ?: return
        val recent = app.store.recentSenders()
        val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        val dialog = AlertDialog.Builder(this).setTitle(R.string.recent_senders)
            .setPositiveButton(android.R.string.ok, null)
        if (recent.isEmpty()) {
            dialog.setMessage("Пока нет недавних отправителей. Они появятся после приёма SMS при включённой пересылке.")
        } else {
            val list = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(12), dp(8))
            }
            for (entry in recent) {
                val sender = SmsRules.normalizedSender(entry.name)
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                val label = TextView(this)
                val allow = senderAction(android.R.drawable.ic_input_add, "Разрешить ${entry.name}")
                val deny = senderAction(android.R.drawable.ic_menu_close_clear_cancel, "Запретить ${entry.name}")
                fun updateRow(state: Config) {
                    val status = when (sender) {
                        in state.excluded -> " · запрещён"
                        in state.allowed -> " · разрешён"
                        else -> ""
                    }
                    label.text = "${entry.name}\n${format.format(Date(entry.received))}$status"
                    allow.isEnabled = sender !in state.allowed || sender in state.excluded
                    deny.isEnabled = sender !in state.excluded
                }
                fun decide(blocked: Boolean) = safeAction {
                    val latest = current() ?: return@safeAction
                    val allowed = if (blocked) latest.allowed - sender else latest.allowed + sender
                    val excluded = if (blocked) latest.excluded + sender else latest.excluded - sender
                    applySenderLists(latest, allowed, excluded)
                    current()?.let(::updateRow)
                }
                allow.setOnClickListener { decide(blocked = false) }
                deny.setOnClickListener { decide(blocked = true) }
                updateRow(config)
                row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(allow)
                row.addView(deny)
                list.addView(row)
            }
            dialog.setView(ScrollView(this).apply { addView(list) })
        }
        dialog.show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun senderAction(icon: Int, description: String) = ImageButton(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        setImageResource(icon)
        contentDescription = description
    }

    private fun editSenderList(blocked: Boolean) {
        val config = current() ?: return
        val entries = if (blocked) config.excluded else config.allowed
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            hint = getString(R.string.allowlist)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setText(entries.sorted().joinToString("\n"))
            minLines = 3
            maxLines = 8
        }
        val form = LinearLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle(if (blocked) R.string.blocked_senders else R.string.allowed_senders)
            .setView(form)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Сохранить") { _, _ ->
                safeAction {
                    val latest = current() ?: return@safeAction
                    val edited = field.text.lineSequence().map(SmsRules::normalizedSender).filter(String::isNotEmpty).toSet()
                    if (blocked) applySenderLists(latest, latest.allowed - edited, edited)
                    else applySenderLists(latest, edited - latest.excluded, latest.excluded)
                }
            }.show()
    }

    private fun applySenderLists(config: Config, allowed: Set<String>, excluded: Set<String>) {
        val enabled = config.enabled && (config.all || allowed.isNotEmpty())
        app.apply(config, config.copy(allowed = allowed, excluded = excluded, enabled = enabled), filter = true)
        show(if (config.enabled && !enabled) "Списки обновлены. Разрешённых отправителей больше нет, пересылка выключена."
            else "Списки отправителей обновлены.")
        render()
    }

    private fun confirmCleanupChat() {
        val bot = current()?.bot ?: return
        AlertDialog.Builder(this).setTitle(R.string.cleanup_chat)
            .setMessage("Запланировать удаление известных пересыльщику сообщений за последние 48 часов, включая закреплённые? Для остальной истории откройте чат в Telegram.")
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton("Открыть чат") { _, _ -> openBotChat(bot) }
            .setPositiveButton("Удалить") { _, _ ->
                safeAction {
                    val count = app.requestChatCleanup()
                    show(if (count == 0) "Нет новых сообщений для очистки. Запланированное удаление продолжится."
                        else "Поставлено на удаление: $count. Действующая пауза Telegram сохраняется.")
                    render()
                }
            }.show()
    }

    private fun openBotChat(bot: Bot) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/${bot.username}")))
        } catch (_: android.content.ActivityNotFoundException) {
            show("Откройте чат с @${bot.username} в Telegram.")
        }
    }

    private fun enteredContent() = when (smsContent.checkedRadioButtonId) {
        R.id.content_codes -> SmsContent.CODES
        R.id.content_all -> SmsContent.ALL
        else -> SmsContent.ORDINARY
    }

    private fun contentButton(content: SmsContent): Int = when (content) {
        SmsContent.ORDINARY -> R.id.content_ordinary
        SmsContent.CODES -> R.id.content_codes
        SmsContent.ALL -> R.id.content_all
    }

    private fun saveFilter() {
        val config = current() ?: return
        val allSenders = all.isChecked
        val content = enteredContent()
        val enabled = config.enabled && (allSenders || config.allowed.isNotEmpty())
        val save = {
            app.apply(config, config.copy(all = allSenders, enabled = enabled, smsContent = content), filter = true)
            show("Фильтр сохранён.")
            render()
        }
        when {
            allSenders && !config.all -> confirmAction("Пересылать SMS выбранного типа от любых отправителей?", save)
            !enabled && config.enabled -> confirmAction("Пустой список выключит пересылку и очистит очередь. Сохранить?", save)
            else -> safeAction(save)
        }
    }

    private fun <T> perform(config: Config, action: () -> T, finished: (T) -> Unit) {
        if (busy) return
        busy = true
        show("Запрос в Telegram…")
        render()
        network.execute {
            val result = runCatching(action)
            runOnUiThread {
                if (closed) return@runOnUiThread
                busy = false
                safeAction {
                    if (app.config() != config) throw TelegramException(Failure.CANCELLED)
                    finished(result.getOrThrow())
                }
                render()
            }
        }
    }

    private fun attach(connection: java.net.HttpURLConnection, config: Config) {
        if (closed) throw TelegramException(Failure.CANCELLED)
        app.attach(this, connection, config)
        if (closed) throw TelegramException(Failure.CANCELLED)
    }

    private fun detach(connection: java.net.HttpURLConnection) = app.detach(this, connection)

    private fun current(): Config? = try {
        app.config()
    } catch (_: KeyUnavailable) {
        show(Failure.KEY.label)
        null
    }

    private fun render() {
        val config = current()
        val status = app.store.status()
        val active = config?.enabled == true
        val smsGranted = app.hasSms()
        val notifications = getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()
        rendering = true
        forwarding.isChecked = active
        forwarding.isEnabled = !busy && config != null
        view<CheckBox>(R.id.auto_delete).isChecked = config?.autoDelete == true
        rendering = false
        view<TextView>(R.id.status).setText(if (active) R.string.active else R.string.stopped)
        val lastSuccess = status.lastSuccess?.let { DateFormat.getDateTimeInstance().format(Date(it)) } ?: "—"
        view<TextView>(R.id.summary).text = buildString {
            appendLine("Бот: ${config?.bot?.username?.let { "@$it" } ?: "—"}")
            val recipient = config?.recipient
            appendLine(if (recipient == null) "Адресат: не привязан" else
                "Адресат: ${recipient.name}, ID ${recipient.id}" +
                    if (config.confirmed) " · подтверждён" else " · ожидает подтверждения")
            if (config?.link != null && recipient == null) {
                appendLine("Привязка: нажмите «Проверить результат привязки» после запуска бота.")
            }
            val filter = if (config?.all == true) "все отправители"
                else "разрешённых отправителей: ${config?.allowed?.size ?: 0}"
            val content = getString(when (config?.smsContent ?: SmsContent.ORDINARY) {
                SmsContent.ORDINARY -> R.string.content_ordinary
                SmsContent.CODES -> R.string.content_codes
                SmsContent.ALL -> R.string.content_all
            })
            appendLine("Фильтр: $content · $filter")
            if (!config?.excluded.isNullOrEmpty()) appendLine("Запрещённых отправителей: ${config?.excluded?.size}")
            appendLine("Доставка: ${if (config?.useWebProxy == true) "WEB-прокси Telegram" else "Bot API"}")
            appendLine("Доступ к SMS: ${if (smsGranted) "выдан" else "не выдан"}")
            appendLine("Уведомления: ${if (notifications) "разрешены" else "выключены"}")
            appendLine("Ожидают отправки: ${status.pending}")
            appendLine("Последняя доставка: $lastSuccess")
            append("Последняя ошибка: ${status.lastError?.label ?: "—"}")
            for ((failure, count) in status.losses) append("\n${failure.label}: $count")
        }
        visible(R.id.ask_sms, !smsGranted)
        visible(R.id.ask_notifications, Build.VERSION.SDK_INT >= 33 && !notifications)
        val confirmed = config?.confirmed == true
        visible(R.id.token, !confirmed)
        visible(R.id.verify_bot, !confirmed)
        visible(R.id.link, config?.bot != null && !confirmed && !config.useWebProxy)
        visible(R.id.proxy_settings, confirmed)
        visible(R.id.proxy_check, confirmed)
        visible(R.id.direct_connection, confirmed)
        visible(R.id.auto_delete, confirmed)
        visible(R.id.cleanup_chat, confirmed)
        view<View>(R.id.proxy_settings).isEnabled = !busy
        view<Button>(R.id.direct_connection).apply {
            isEnabled = !busy && config?.useWebProxy == true
            text = if (config?.useWebProxy == true) getString(R.string.direct_connection) else "Прямое подключение выбрано"
        }
        view<Button>(R.id.proxy_check).text =
            if (config?.useWebProxy == true) "WEB-прокси выбран · проверить" else getString(R.string.proxy_check)
        view<View>(R.id.proxy_check).isEnabled = !busy
        visible(R.id.copy_link, config?.link != null)
        visible(R.id.check_link, config?.link != null)
        visible(R.id.test_phrase, config?.recipient != null && !config.confirmed)
        visible(R.id.phrase, config?.verificationPhrase != null)
        visible(R.id.confirm, config?.verificationPhrase != null)
        for (id in listOf(R.id.verify_bot, R.id.link, R.id.check_link, R.id.test_phrase, R.id.confirm, R.id.save_filter)) {
            view<View>(id).isEnabled = !busy && config != null
        }
        view<View>(R.id.retry).isEnabled = active && status.pending > 0
        view<View>(R.id.clear).isEnabled = config != null && status.pending > 0
    }

    private fun safeAction(action: () -> Unit) {
        try {
            action()
        } catch (failure: TelegramException) {
            if (failure.failure != Failure.CANCELLED) app.store.error(failure.failure)
            show(failure.failure.label)
        } catch (_: KeyUnavailable) {
            app.keyLost()
            show(Failure.KEY.label)
        }
    }

    private fun confirmAction(message: String, action: () -> Unit) {
        AlertDialog.Builder(this).setMessage(message).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> safeAction(action) }.show()
    }

    private fun show(message: String) { feedback.text = message }
    private fun click(id: Int, action: () -> Unit) = view<View>(id).setOnClickListener { safeAction(action) }
    private fun visible(id: Int, show: Boolean) { view<View>(id).visibility = if (show) View.VISIBLE else View.GONE }
    private fun <T : View> view(id: Int): T = findViewById(id)

    private companion object {
        const val SMS_REQUEST = 11
        const val NOTIFICATION_REQUEST = 12
        const val OPENED_LINK = "openedLink"
    }
}
