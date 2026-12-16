package com.point.desktop

import com.point.core.flow.AccountClient
import com.point.core.flow.AccountStore
import com.point.core.flow.BrowserOpener
import com.point.core.flow.CircleAnswer
import com.point.core.flow.CircleDevice
import com.point.core.flow.DeviceKind
import com.point.core.flow.PointAccount
import com.point.core.flow.SignIn
import com.point.core.flow.SignInDriver
import com.point.core.model.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class DesktopAccount(
    private val scope: CoroutineScope,
    private val store: AccountStore,
    private val client: AccountClient,
    browser: BrowserOpener,
    private val deviceName: String,

    private val keys: com.point.core.flow.DeviceKeyStore,

    /** Настройки этого компьютера в общем виде — то, что уедет за человеком (#610). */
    private val mySettings: () -> com.point.core.flow.AccountSettings = {
        com.point.core.flow.AccountSettings()
    },

    /** Что приехало общего — сюда. */
    private val onSettings: (com.point.core.flow.AccountSettings) -> Unit = {},

    /**
     * Память о пробе AI без своего ключа (#477) — та же, что читает исполнитель пробы: он
     * берётся за действие, только когда здесь сказано, что проба есть и не кончилась.
     */
    private val aiQuota: com.point.core.flow.PointAiQuota = com.point.core.flow.MemoryPointAiQuota(),
) {

    private val settingsSync = com.point.core.flow.AccountSettingsSync(client)

    private val driver = SignInDriver(client, store, browser)

    /**
     * Идущий вход — то, что показывает экран входа, — или `null`, когда входа никто не начинал.
     *
     * Вход нужен только чтобы связать устройства (решение владельца 20.10.2026): работать на
     * одном компьютере можно без него. Прежде окно без аккаунта открывалось экраном входа и
     * дальше не пускало, хотя тот же экран говорил «для работы на одном устройстве вход не
     * нужен». Теперь вход начинает человек — из «Моих устройств».
     */
    private val _signIn = MutableStateFlow<SignIn?>(null)

    val signIn: StateFlow<SignIn?> = _signIn

    /** Аккаунт этого компьютера; `null` — человек не входил, устройства не связаны. */
    private val _account = MutableStateFlow(store.current())
    val account: StateFlow<PointAccount?> = _account

    private val _circle = MutableStateFlow<List<CircleDevice>>(emptyList())
    val circle: StateFlow<List<CircleDevice>> = _circle

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private var job: Job? = null

    private val _aiTrial = MutableStateFlow<com.point.core.flow.AiTrialOffer?>(null)

    /**
     * Что сказать о пробе на экране ключей (#477): вошедшему — сколько осталось, тому, кто не
     * вошёл, — предложить проверить доступность. `null` — сервер о пробе не сказал.
     */
    val aiTrial: StateFlow<com.point.core.flow.AiTrialOffer?> = _aiTrial

    /** Предложение пробы для того, кто не вошёл: освежается при обращении к серверу. */
    @Volatile private var aiOffer: com.point.core.flow.PointAiTrial? = null

    fun current(): PointAccount? = store.current()

    /**
     * Освежить пробу: вошедшему — остаток с сервера, тому, кто не вошёл, — есть ли проба вообще.
     * Молча: сервер не ответил — экран ключей просто не говорит о пробе.
     */
    fun refreshAiTrial() {
        val account = store.current()
        scope.launch {
            if (account != null) {
                val reply = runCatching { client.aiTrial(account) }.getOrNull()
                if (store.current()?.deviceToken != account.deviceToken) return@launch
                if (reply != null) aiQuota.remember(reply)
                else aiQuota.current()?.takeIf { it.dayAvailable == true }?.let {
                    aiQuota.remember(it.copy(dayAvailable = null))
                }
            } else {
                val reply = runCatching { client.aiOffer() }.getOrNull()
                if (store.current() != null) return@launch
                aiOffer = reply
            }
            publishAiTrial()
        }
    }

    /** Остаток мог измениться действием — экран ключей показывает свежий, без похода на сервер. */
    fun publishAiTrial() {
        _aiTrial.value = com.point.core.flow.aiTrialOfferOf(store.current() != null, aiQuota.current(), aiOffer)
    }

    fun peers(): List<com.point.core.flow.LinkedPc> =
        _circle.value.filterNot { it.self }.map { com.point.core.flow.LinkedPc(it.id, it.name, it.key) }

    /**
     * Постучать в телефоны круга: «зайдите, для вас что-то есть» (#817).
     *
     * Стучим во все телефоны, а не в один: у человека их может быть два, и угадывать, за
     * каким он сейчас сидит, неоткуда. Молчание сервера не ошибка — просьба дождётся.
     *
     * Отвечаем по каждому телефону круга: взяла ли почта письмо для него (#1108). Прежде
     * исход стука здесь пропадал, и компьютер называл человеку причину, которой не знал:
     * «телефон не проснулся» звучало и тогда, когда письмо вообще никуда не ушло.
     *
     * Пустой ответ — не провал, а «стучать было не во что»: на компьютере нет аккаунта
     * или в круге нет ни одного телефона. Тогда стука не было вовсе, и исхода у него нет:
     * «не удалось постучать» тут было бы утверждением о телефоне, которого не существует.
     */
    suspend fun knockPhones(): Map<String, com.point.core.flow.KnockReply> {
        val account = store.current() ?: return emptyMap()
        return _circle.value
            .filterNot { it.self }
            .filter { it.kind == DeviceKind.PHONE }
            .associate {
                it.id to runCatching { client.knock(account, it.id) }.getOrDefault(com.point.core.flow.KnockReply.NOT_TAKEN)
            }
    }

    fun signIn() {
        job?.cancel()
        job = scope.launch {
            driver.signIn(deviceName, DeviceKind.PC) { state -> _signIn.value = state }
            _account.value = store.current()
            store.current()?.let { account ->
                _error.value = null

                runCatching { client.enroll(account, keys.keys().publicKey) }
                refreshCircle()
            }
        }
    }

    /** Человек передумал входить: он возвращается туда, откуда начал, а не на экран входа. */
    fun cancel() {
        job?.cancel()
        job = null
        _signIn.value = null
    }

    fun dismissGate() {
        _signIn.value = null
    }

    fun refreshCircleNow() {
        val account = store.current() ?: return
        kotlinx.coroutines.runBlocking {
            val answer = runCatching { client.circle(account) }.getOrDefault(CircleAnswer.Unreachable)
            if (answer is CircleAnswer.Circle) _circle.value = answer.devices
        }
    }

    fun refreshCircle() {
        val account = store.current() ?: return

        scope.launch { runCatching { client.enroll(account, keys.keys().publicKey) } }
        // Настройки — за аккаунтом, а не за кругом (владелец 26.11.2026): сводятся сами по
        // себе, что бы сервер ни ответил о круге.
        syncSettings()
        // Проба тоже за аккаунтом: одна на все устройства человека.
        refreshAiTrial()
        scope.launch {
            val answer = runCatching { client.circle(account) }.getOrDefault(CircleAnswer.Unreachable)
            when (answer) {
                is CircleAnswer.Circle -> {
                    _error.value = null
                    _circle.value = answer.devices
                }
                CircleAnswer.Unreachable -> _error.value = tr("Не удалось спросить сервер о ваших устройствах")

                CircleAnswer.Revoked -> forget(com.point.core.flow.PC_DEVICE_REVOKED)
            }
        }
    }

    /**
     * Свести настройки с теми, что лежат за аккаунтом (#610). Молча: обмен предпочтениями —
     * не событие для человека, а его отсутствие не повод для сообщения об ошибке.
     */
    fun syncSettings() {
        val account = store.current() ?: return
        scope.launch {
            val merged = runCatching { settingsSync.sync(account, mySettings()) }.getOrNull()
            merged?.let(onSettings)
        }
    }

    fun revoke(deviceId: String) {
        val account = store.current() ?: return
        _busy.value = true
        scope.launch {
            val ok = runCatching { client.revoke(account, deviceId) }.getOrDefault(false)
            _busy.value = false
            if (!ok) {
                _error.value = tr("Сервер не отключил устройство — попробуйте ещё раз")
                return@launch
            }
            if (deviceId == account.deviceId) forget() else refreshCircle()
        }
    }

    fun signOut() {
        val account = store.current() ?: return
        _busy.value = true
        scope.launch {
            runCatching { client.signOut(account) }
            _busy.value = false
            forget()
        }
    }

    /**
     * Забыть аккаунт: человек вышел или этот компьютер отключили. Point остаётся работать на
     * этом компьютере — без связанных устройств, а не на экране входа. [why] — почему, если
     * человек этого не просил: отключение с другого устройства обязано быть сказано.
     */
    private suspend fun forget(why: String? = null) {
        runCatching { store.clear() }
        _circle.value = emptyList()
        _account.value = null
        _signIn.value = null
        _error.value = why
        // Без аккаунта остатка нет — есть предложение войти ради пробы.
        refreshAiTrial()
    }
}
