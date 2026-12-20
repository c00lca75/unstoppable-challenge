package io.frostun.wallet

import android.content.Context

/**
 * Tiny localization layer for the demo flow: Wallet, Invoice, Send/Receive,
 * History and Settings. English strings remain the fallback.
 */
object L {
    var lang: String = "en"

    fun load(context: Context) {
        val saved = context.getSharedPreferences("zkf_wallet", Context.MODE_PRIVATE)
            .getString("lang", null)
        lang = saved ?: java.util.Locale.getDefault().language
            .takeIf { it == "kk" || it == "ru" || it == "en" } ?: "en"
    }

    fun save(context: Context, code: String) {
        lang = code
        context.getSharedPreferences("zkf_wallet", Context.MODE_PRIVATE)
            .edit().putString("lang", code).apply()
    }

    fun t(key: String): String = table[key]?.get(lang) ?: table[key]?.get("en") ?: key

    private val table: Map<String, Map<String, String>> = mapOf(
        "wallet" to mapOf("en" to "Wallet", "kk" to "Әмиян", "ru" to "Кошелёк"),
        "balance" to mapOf("en" to "Balance", "kk" to "Баланс", "ru" to "Баланс"),
        "send" to mapOf("en" to "Send", "kk" to "Жіберу", "ru" to "Отправить"),
        "receive" to mapOf("en" to "Receive", "kk" to "Алу", "ru" to "Получить"),
        "history" to mapOf("en" to "History", "kk" to "Тарих", "ru" to "История"),
        "settings" to mapOf("en" to "Settings", "kk" to "Баптаулар", "ru" to "Настройки"),
        "address" to mapOf("en" to "Address", "kk" to "Мекенжай", "ru" to "Адрес"),
        "copy" to mapOf("en" to "Copy", "kk" to "Көшіру", "ru" to "Копировать"),
        "signers" to mapOf("en" to "Signers", "kk" to "Қол қоюшылар", "ru" to "Подписанты"),
        "participants" to mapOf("en" to "Participants", "kk" to "Қатысушылар", "ru" to "Участники"),
        "signing" to mapOf("en" to "Signing", "kk" to "Қол қою", "ru" to "Подписание"),
        "invoice" to mapOf("en" to "Invoice", "kk" to "Шот", "ru" to "Счёт"),
        "amount" to mapOf("en" to "Amount", "kk" to "Сома", "ru" to "Сумма"),
        "memo" to mapOf("en" to "Memo", "kk" to "Ескертпе", "ru" to "Примечание"),
        "create_invoice" to mapOf("en" to "Create invoice", "kk" to "Шот жасау", "ru" to "Создать счёт"),
        "share" to mapOf("en" to "Share", "kk" to "Бөлісу", "ru" to "Поделиться"),
        "available" to mapOf("en" to "Available", "kk" to "Қолжетімді", "ru" to "Доступно"),
        "confirming" to mapOf("en" to "confirming", "kk" to "расталуда", "ru" to "подтверждается"),
        "owner" to mapOf("en" to "Owner", "kk" to "Иесі", "ru" to "Владелец"),
        "accountant" to mapOf("en" to "Accountant", "kk" to "Бухгалтер", "ru" to "Бухгалтер"),
        "backup" to mapOf("en" to "Backup", "kk" to "Резерв", "ru" to "Резерв"),
        "role_director" to mapOf("en" to "Director", "kk" to "Директор", "ru" to "Директор"),
        "role_accountant" to mapOf("en" to "Accountant", "kk" to "Бухгалтер", "ru" to "Бухгалтер"),
        "role_backup" to mapOf("en" to "Backup", "kk" to "Резерв", "ru" to "Резерв"),
        "role_auditor" to mapOf("en" to "Auditor", "kk" to "Аудитор", "ru" to "Аудитор"),
        "local" to mapOf("en" to "local", "kk" to "жергілікті", "ru" to "локальный"),
        "remote" to mapOf("en" to "remote", "kk" to "қашықтағы", "ru" to "удалённый"),
        "tenge" to mapOf("en" to "Tenge", "kk" to "Теңге", "ru" to "Тенге"),
        "currency" to mapOf("en" to "Currency", "kk" to "Валюта", "ru" to "Валюта"),
        "show_tenge" to mapOf(
            "en" to "Show balance in tenge",
            "kk" to "Балансты теңгемен көрсету",
            "ru" to "Показывать баланс в тенге",
        ),
        "language" to mapOf("en" to "Language", "kk" to "Тіл", "ru" to "Язык"),
        "appearance" to mapOf("en" to "Appearance", "kk" to "Көрініс", "ru" to "Оформление"),
        "theme_dark" to mapOf("en" to "Dark", "kk" to "Қараңғы", "ru" to "Тёмное"),
        "theme_light" to mapOf("en" to "Light", "kk" to "Ашық", "ru" to "Светлое"),
        "theme_system" to mapOf("en" to "System", "kk" to "Жүйелік", "ru" to "Системное"),
        "network" to mapOf("en" to "Network", "kk" to "Желі", "ru" to "Сеть"),
        "about" to mapOf("en" to "About", "kk" to "Қосымша", "ru" to "О приложении"),
        "danger" to mapOf("en" to "Danger zone", "kk" to "Қауіпті аймақ", "ru" to "Опасная зона"),
        "delete" to mapOf("en" to "Delete wallet", "kk" to "Әмиянды жою", "ru" to "Удалить кошелёк"),
        "testnet" to mapOf("en" to "Testnet", "kk" to "Тесттік желі", "ru" to "Тестовая сеть"),
        "total" to mapOf("en" to "Total", "kk" to "Барлығы", "ru" to "Итого"),
        "fee" to mapOf("en" to "Fee", "kk" to "Комиссия", "ru" to "Комиссия"),
        "to" to mapOf("en" to "To", "kk" to "Алушы", "ru" to "Получатель"),
        "status" to mapOf("en" to "Status", "kk" to "Күйі", "ru" to "Статус"),
        "pending" to mapOf("en" to "Pending", "kk" to "Күтілуде", "ru" to "В ожидании"),
        "confirmed" to mapOf("en" to "Confirmed", "kk" to "Расталды", "ru" to "Подтверждено"),
        "recipient" to mapOf("en" to "Recipient", "kk" to "Алушы", "ru" to "Получатель"),
        "paste" to mapOf("en" to "Paste from clipboard", "kk" to "Алмасу буферінен қою", "ru" to "Вставить из буфера"),
        "review" to mapOf("en" to "Review transaction", "kk" to "Мәмілені тексеру", "ru" to "Проверить транзакцию"),
        "address_pending" to mapOf("en" to "No address yet", "kk" to "Мекенжай әлі жоқ", "ru" to "Адреса пока нет"),
        "address_pending_body" to mapOf(
            "en" to "The vault address is ready after the first sync with the server.",
            "kk" to "Қойма мекенжайы сервермен алғашқы синхрондаудан кейін дайын болады.",
            "ru" to "Адрес хранилища появится после первой синхронизации с сервером.",
        ),
        "sync_now" to mapOf("en" to "Sync now", "kk" to "Қазір синхрондау", "ru" to "Синхронизировать"),
        "testnet" to mapOf("en" to "Testnet", "kk" to "Тесттік желі", "ru" to "Тестнет"),
        "distributed" to mapOf("en" to "Distributed", "kk" to "Таратылған", "ru" to "Распределённый"),
        "on_device" to mapOf("en" to "on device", "kk" to "құрылғыда", "ru" to "на устройстве"),
        "watch_only" to mapOf("en" to "Watch-only", "kk" to "Тек қарау", "ru" to "Только просмотр"),
        "block" to mapOf("en" to "Block", "kk" to "Блок", "ru" to "Блок"),
        "syncing" to mapOf("en" to "Syncing", "kk" to "Синхрондалуда", "ru" to "Синхронизация"),
        "synced" to mapOf("en" to "Synced", "kk" to "Синхрондалды", "ru" to "Синхронизировано"),
        "scanning" to mapOf("en" to "Scanning", "kk" to "Сканерлеу", "ru" to "Сканирование"),
        "not_synced" to mapOf("en" to "Not synced", "kk" to "Синхрондалмаған", "ru" to "Не синхронизировано"),
        "sync_error" to mapOf("en" to "Sync error", "kk" to "Синхрондау қатесі", "ru" to "Ошибка синхронизации"),
        "threshold" to mapOf("en" to "Threshold", "kk" to "Шекті", "ru" to "Порог"),
        "of" to mapOf("en" to "of", "kk" to "/", "ru" to "из"),
        "tap_copy" to mapOf("en" to "Tap to copy", "kk" to "Көшіру үшін басыңыз", "ru" to "Нажмите, чтобы скопировать"),
        "received" to mapOf("en" to "Received", "kk" to "Алынды", "ru" to "Получено"),
        "sent" to mapOf("en" to "Sent", "kk" to "Жіберілді", "ru" to "Отправлено"),
        "sending" to mapOf("en" to "Sending…", "kk" to "Жіберілуде…", "ru" to "Отправка…"),
        "block_height" to mapOf("en" to "Block", "kk" to "Блок", "ru" to "Блок"),
        "just_now" to mapOf("en" to "just now", "kk" to "жаңа ғана", "ru" to "только что"),
        "min_ago" to mapOf("en" to "min ago", "kk" to "мин бұрын", "ru" to "мин назад"),
        "h_ago" to mapOf("en" to "h ago", "kk" to "сағ бұрын", "ru" to "ч назад"),
        "open" to mapOf("en" to "Open", "kk" to "Ашық", "ru" to "Открыт"),
        "invoices" to mapOf("en" to "Invoices", "kk" to "Шоттар", "ru" to "Счета"),
    )
}
