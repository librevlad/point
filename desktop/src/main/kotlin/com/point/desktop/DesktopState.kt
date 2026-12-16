package com.point.desktop

import com.point.core.flow.CapabilityRegistry
import com.point.core.flow.KnockReply
import com.point.core.flow.Resolver
import com.point.core.flow.knownBy
import com.point.core.model.ActionResult
import com.point.core.model.Bubble
import com.point.core.model.ObjectKind
import com.point.core.model.tr
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

data class Working(
    val title: String,
    val stage: String?,
    val startedAt: Long,

    /** Чей это шаг: из списка видно, куда вернуться к работе. */
    val objectId: String? = null,

    /** Уходит ли работа наружу: от этого зависит, что честно сказать про ожидание (#901). */
    val network: Boolean = false,

    /**
     * Сама идущая работа — ею же она и прекращается (#1319).
     *
     * Признак работы и её отменяемость — одно свойство одной работы, а не два независимых
     * поля. Пока признак ставился здесь, а «Отменить» гасило отдельное поле, заполненное
     * только на пути клика по этому экрану, кнопка над работой по просьбе телефона
     * обещала и не делала ничего: человек считал, что отменил, а просьба доводилась до
     * конца и уезжала исходом соседу.
     *
     * Показанной, но неотменяемой работы теперь не бывает: на экран её ставит тот самый
     * заход, который её и выполняет.
     */
    val job: kotlinx.coroutines.Job,
)

class DesktopState(
    private val registry: CapabilityRegistry,
    private val resolver: Resolver,
    private val clipboard: TextClipboard,
    private val outbox: Outbox? = null,
    private val persistPhoneCaps: (List<com.point.core.flow.PcRemoteAction>) -> Unit = {},

    private val journalStore: JournalStore? = null,

    private val clock: Clock = Clock { System.currentTimeMillis() },

    private val reopenPath: (String) -> InboxItem? = { null },

    internal val consent: com.point.core.flow.PrivacyConsent? = null,

    /**
     * Кто ответит на AI-действие, если это не ключ человека (#477): проба Point называется в
     * вопросе согласия, потому что объект пойдёт через сервер Point. `null` — не она.
     */
    private val aiService: () -> String? = { null },

    /** Выбранный человеком режим отправки: спрашивается у настроек, а не помнится копией. */
    private val privacyLevel: () -> com.point.core.flow.PrivacyLevel =
        { com.point.core.flow.PrivacyLevel.DEFAULT },

    /** Прибытие объявляется наружу (peek-плашка): и с телефона, и готовое здесь. */
    private val announce: (InboxItem, ObjectSource) -> Unit = { _, _ -> },

    /**
     * Исполняет ли телефон просьбы компьютера (#785, включено в #817).
     *
     * Причина, по которой это было выключено, оказалась неверной. Она говорила: просьба
     * поедет почтой и будет стёрта чисткой ящика. На деле просьба почтой не едет — она
     * ложится в папку `outbox` на диске самого компьютера, а телефон сам спрашивает «что у
     * тебя для меня». Спрашивает он, значит стирать некому.
     *
     * Телефон при этом давно умеет выполнять названное действие: объект приходит с
     * `pc.action`, и `FlowViewModel` делает его сразу после приёма. Работа была сделана и
     * просто выключена флагом.
     *
     * Чтобы просьба не ждала случайного открытия Point, компьютер просит сервер постучать
     * в телефон. Стук несёт одно слово «зайди»; чего именно от него хотят, телефон
     * спрашивает у компьютера напрямую.
     */
    internal val phoneRunsRequests: Boolean = true,

    /**
     * Постучать в телефон: «зайди, для тебя что-то есть» (#817).
     *
     * Молчание не ломает работу: без ключа, без разрешения на уведомления и без сети
     * просьба всё равно дождётся — просто человек узнает о ней, открыв Point сам.
     *
     * Отвечает по каждому телефону круга: взяла ли почта письмо для него (#1108). Больше
     * стук не знает ничего: согласие почты — весь его исход, а проснулся ли от письма
     * телефон, видно уже здесь, по тому, пришёл он за просьбой или нет.
     *
     * Пустой ответ — стука не было: на компьютере нет аккаунта или в круге нет телефона.
     * Это не провал стука, и говорить о нём нечего: телефона, про который тут можно было
     * бы что-то утверждать, у человека просто нет.
     */
    private val knockPhone: suspend () -> Map<String, KnockReply> = { emptyMap() },

    /**
     * Чем исполняется фоновая работа окна. В работе это общий пул, под тестом —
     * планировщик теста: тогда «исследование доведено до конца» проверяется как
     * состоявшееся событие, а не как истёкший срок в секундах: на занятой машине
     * срок кончается раньше работы, и тест краснеет на здоровом коде.
     */
    private val background: CoroutineDispatcher = Dispatchers.Default,

    /**
     * Чем исполняется работа с диском и сетью: очередь телефону, чтение и запись файлов,
     * стук в телефон. В работе это дисковый пул; под тестом сюда передают тот же
     * планировщик, что и в [background], и тогда «просьба легла в очередь» — состоявшееся
     * событие, которого дожидаются, а не срок, который истёк.
     */
    private val io: CoroutineDispatcher = Dispatchers.IO,

    /**
     * Связаны ли устройства: вошёл ли человек в аккаунт (решение владельца 20.10.2026).
     * Без входа работать можно, но телефона, на котором что-то исполнить, у компьютера нет —
     * и его действия, оставшиеся с прошлого входа, не предлагаются.
     */
    private val linked: () -> Boolean = { true },

    /**
     * Сделанное действием становится объектом ленты (#1407).
     *
     * Шов свой, а не [reopenPath]: тот открывает файл по пути, а результат действия бывает и
     * набором — папкой частей, у которой порядок частей лежит знанием в самом результате
     * (`collection.order`, #1207). Пока результат ложился через путь, папку «Страниц» и
     * «Слайдов» молча выбрасывало, а человеку говорилось «Готово» без единой страницы.
     * В работе здесь `Inbox.land`; без него результат открывается по пути, как прежде.
     */
    private val landResult: (com.point.core.model.ResultObject) -> InboxItem? = { made -> reopenPath(made.uri.value) },
) {
    private val scope = CoroutineScope(SupervisorJob() + background)

    private val _items = MutableStateFlow<List<InboxItem>>(emptyList())
    val items: StateFlow<List<InboxItem>> = _items.asStateFlow()

    private val _journal = MutableStateFlow(runCatching { journalStore?.load() }.getOrNull().orEmpty())

    val journal: StateFlow<List<JournalEntry>> = _journal.asStateFlow()

    private val _working = MutableStateFlow<Working?>(null)

    val working: StateFlow<Working?> get() = _working.asStateFlow()

    /**
     * Человек прекращает ту работу, которую видит (#1319), — кем бы она ни была начата:
     * рукой за этим компьютером или просьбой телефона. Отдельного поля «что отменять»
     * больше нет: отменяется работа, стоящая на экране.
     */
    fun cancelWork() {
        _working.value?.job?.cancel()
    }

    private val _messageFlow = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _messageFlow.asStateFlow()

    /**
     * О каком объекте сказано то, что стоит на плашке сейчас (#1337).
     *
     * Плашка одна на всё окно, а объектов в окне много. Пока слово не знало своего объекта,
     * поздний вердикт про отправленный первым вставал над только что отправленным вторым — и
     * человек читал слово про A как слово про B. В «ПУТИ» записи разведены по объектам и
     * верны; плашке для того же нужен адресат.
     *
     * `null` — слово не про объект вовсе: причина отказа настройки, «В буфере: …», отмена.
     */
    @Volatile
    private var messageAbout: String? = null

    /**
     * Слово на плашке — и о каком оно объекте (#1337).
     *
     * Обычная запись адресата не называет и потому его сбрасывает: слово, не назвавшее
     * объект, ни о каком. Иначе адресат пережил бы своё слово, и следующая поправка про
     * телефон встала бы поверх чужой строки, приняв её за свою.
     */
    private inner class Plaque {

        var value: String?
            get() = _messageFlow.value
            set(text) {
                messageAbout = null
                _messageFlow.value = text
            }

        /** Слово про названный объект. */
        fun about(objectId: String?, text: String) {
            messageAbout = objectId
            _messageFlow.value = text
        }
    }

    private val _message = Plaque()

    private val _clipboardText = MutableStateFlow<String?>(null)

    val clipboardText: StateFlow<String?> = _clipboardText.asStateFlow()

    private val _phoneCaps = MutableStateFlow<List<com.point.core.flow.PcRemoteAction>>(emptyList())

    val phoneCaps = _phoneCaps.asStateFlow()

    private val _lastContact = MutableStateFlow<Long?>(null)
    val lastContact: StateFlow<Long?> = _lastContact.asStateFlow()

    /**
     * Когда каждое устройство круга в последний раз говорило с этим компьютером (#1108).
     *
     * Отметки «кто-то отозвался» мало: в круге бывает второй компьютер и второй телефон, и
     * их кадр поднимал её не хуже телефонного. Досмотр стука по такой отметке замолкал ровно
     * там, где человек и оставался без ответа: постучали в телефон, отозвался не он — а
     * компьютер решил, что телефон проснулся, и промолчал.
     */
    private val _contacts = MutableStateFlow<Map<String, Long>>(emptyMap())

    /**
     * Телефоны, в которые этот компьютер стучал (#1108).
     *
     * Ими и меряется, чей поздний приход отменяет сказанное про сон телефона: в круге
     * бывает второй компьютер, и его кадр про телефон не говорит ничего. Кто из устройств
     * телефон, компьютер знает отсюда же, откуда и стучал, — второго списка не заводится.
     */
    private val knockedPhones = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Устройство круга отозвалось. Отсюда обе отметки и растут: своя у этого устройства и
     * общая [lastContact] — самая свежая из них, ею подписана строка «на связи».
     */
    fun heard(deviceId: String) {
        val at = clock.now()
        _contacts.update { it + (deviceId to at) }
        _lastContact.value = at

        // Телефон, в который стучали, заговорил. Успел компьютер назвать его спящим —
        // сказанное перестало быть правдой ровно в эту секунду; не успел — отменять нечего,
        // и [phoneSpokeLate] ничего не трогает (#1108).
        if (deviceId in knockedPhones.value) phoneSpokeLate()
    }

    /**
     * Сказанное про сон телефона стареет вместе с его приходом (#1108).
     *
     * Срок досмотра [PHONE_WAKES_WITHIN_MS] живым прогоном не мерен и ошибиться может в обе
     * стороны. Цена ошибки поэтому и ограничена здесь: срок решает, когда перестать молчать,
     * а не что останется в «ПУТЬ» навсегда. Иначе «телефон не проснулся» осталось бы там и
     * после того, как объект уже на телефоне, — в том самом месте, куда человек приходит с
     * вопросом «где мой файл» (Product Constitution PC3).
     *
     * Правится ровно то, что компьютер сам и написал про сон телефона, — и в «ПУТЬ», и на
     * плашке: шаг, всё ещё ждущий телефона и подписанный одним из двух исходов стука, и
     * плашка, на которой стоит один из этих исходов. Законченные шаги и чужие слова не
     * трогаются, а исход работы, вернувшийся с телефона, ляжет поверх обычным порядком.
     *
     * Телефон, пришедший внутри срока, отменять поэтому нечего: компьютер про его сон ещё
     * ничего не сказал, и оба места остаются как были. Строка «ждёт телефона» его приходом
     * не отменяется — она про то, что человеку сейчас делать, и остаётся правдой, пока
     * объект не забран.
     *
     * Сказано при этом только известное: телефон заговорил с компьютером. Забрал ли он
     * объект и выполнил ли просьбу, отсюда не видно и не обещается.
     */
    private fun phoneSpokeLate() {
        updateJournal { entries ->
            entries.filter { entry ->
                val last = entry.steps.lastOrNull()
                last != null && last.outcome == StepOutcome.AWAITING && last.note in KNOCK_VERDICT_NOTES
            }.fold(entries) { sofar, entry ->
                val waiting = entry.steps.last()
                recordStep(
                    sofar,
                    entry.path,
                    awaitingStep(waiting.capabilityId, waiting.title, clock.now(), PHONE_SPOKE_LATE_NOTE),
                )
            }
        }

        // Плашке правится то же самое, что и «ПУТЬ»: сказанный исход стука. Строка «ждёт
        // телефона» исходом не является — она правда и сейчас, и заменять её приходом
        // телефона значило бы отнять у человека единственное, что ему делать.
        sayAboutPhone(PHONE_SPOKE_LATE, about = null) { shown -> shown in KNOCK_VERDICTS }
    }

    /**
     * Слово про телефон встаёт на место того, что оно поправляет, — и ни на чьё другое
     * (#1108).
     *
     * Плашка одна на всё окно, и человек читает её сейчас: причину отказа другого действия,
     * «В буфере: …», имя только что принятого объекта. Затирать это словом про телефон
     * незачем — та же правда ложится в «ПУТЬ» и дожидается там вопроса «где мой файл»
     * (Product Constitution PC3), а плашка и так гаснет сама через [MESSAGE_LIVES_MS].
     *
     * [insteadOf] и называет поправляемое, потому что у слов оно разное: исход стука
     * уточняет ожидание («ждёт телефона»), а поздний приход телефона — сказанный исход.
     * Одно правило на оба слова было бы шире правды: тогда приход телефона объявлялся бы
     * опозданием и там, где компьютер ещё ничего про сон не говорил.
     *
     * [about] — объект, о котором слово. Поправляется только слово про тот же объект: два
     * объекта, отправленных подряд, ждут телефона одной и той же строкой, и поздний вердикт
     * про первый молча вставал над вторым (#1337). Чужую строку он не трогает — правда про
     * первый лежит в «ПУТИ» у первого и дожидается там вопроса «где мой файл» (PC3).
     *
     * `null` — слово не про один объект, а про всякий сказанный вердикт: телефон,
     * заговоривший позже срока, отменяет сказанное про свой сон везде, где оно стоит.
     *
     * Слово без адресата чужим не считается: причина отказа или «В буфере: …» ни о каком
     * объекте не говорит, и вставать над ней вердикт вправе, как и раньше. Молчит он ровно
     * там, где на плашке слово про другой объект.
     */
    private fun sayAboutPhone(text: String, about: String?, insteadOf: (shown: String) -> Boolean) {
        val shown = _message.value ?: return
        if (!insteadOf(shown)) return
        if (about != null && messageAbout != null && messageAbout != about) return
        _message.about(about ?: messageAbout, text)
    }

    fun bubblesFor(item: InboxItem): List<Bubble> {

        // Тот же вывод уместного смысла, что и на телефоне: из знания объекта (ADR-0001 §14).
        val graph = graphOf(item)
        return registry.bubblesFor(graph.copy(intent = com.point.core.flow.leadingIntent(graph)))
    }

    /**
     * Граф объекта для выбора и порядка дверей — один на реестр и на показанный список.
     *
     * Показанное мышью место — Focus (#1379): с ним рядом встают «Взять фрагмент» и
     * «Замазать», как на телефоне после выделения. Список действий прежде выводил смысл из
     * графа без Focus, а реестр — с ним, и одно и то же действие судилось двумя смыслами.
     */
    private fun graphOf(item: InboxItem) = com.point.core.flow.GraphState(
        item.obj,
        focus = com.point.core.flow.focusOf(item.obj.metadata, item.obj.id),
    )

    /**
     * Человек обвёл места на снимке (#1379). Focus едет к исполнителю тем же путём, что и на
     * телефоне, — частью состояния объекта; объект при этом остаётся тем же.
     *
     * [places] — в пикселях файла, как их читают исполнители. Одно место — область, несколько —
     * части, а область — их объединение.
     */
    fun showArea(item: InboxItem, places: List<com.point.core.flow.Box>) {
        if (places.isEmpty()) return clearArea(item)
        val focus = com.point.core.flow.Focus(
            item.obj.id,
            region = places.reduce(com.point.core.flow.Box::union),
            parts = if (places.size > 1) places else emptyList(),
        )
        changeFocus(item) { com.point.core.flow.withFocus(withoutFocus(it), focus) }
    }

    /** Показанные места забыты: действия над ними уходят вместе с ними. */
    fun clearArea(item: InboxItem) = changeFocus(item, ::withoutFocus)

    private fun withoutFocus(metadata: Map<String, String>): Map<String, String> = metadata -
        setOf(
            com.point.core.flow.META_FOCUS_REGION,
            com.point.core.flow.META_FOCUS_IDS,
            com.point.core.flow.META_FOCUS_PARTS,
        )

    private fun changeFocus(item: InboxItem, change: (Map<String, String>) -> Map<String, String>) {
        _items.update { list ->
            list.map { if (it.obj.id == item.obj.id) it.copy(obj = it.obj.copy(metadata = change(it.obj.metadata))) else it }
        }
    }

    fun say(text: String) { _message.value = text }

    /** Факт забирается в буфер одним кликом — на ПК буфер и есть главная валюта (P4). */
    fun copyFact(value: String) {
        runCatching { clipboard.copy(value) }
        _message.value = tr("В буфере: {0}", value)
    }

    /**
     * Прочитанный текст объекта — в буфер целиком (макет 19.10.2026), а не голова, показанная
     * на экране: копия, оборванная на пределе показа, обрывалась бы молча.
     */
    fun copyText(ref: String) {
        val text = runCatching { java.io.File(ref).readText() }.getOrNull()?.takeIf { it.isNotBlank() }
        _message.value = when {
            text == null -> tr("Текст не прочитался — скопировать нечего")
            runCatching { clipboard.copy(text) }.isFailure -> tr("Скопировать не вышло")
            else -> tr("Текст в буфере")
        }
    }

    /** Человеческое имя вопроса знания; вопросы без имени на экран не выходят (P2). */
    fun questionName(id: com.point.core.model.CapabilityId, state: com.point.core.model.ObjectState): String? =
        runCatching { registry.byId(id).label(state) }.getOrNull() ?: PHONE_QUESTIONS[id.value]

    fun runRemoteAction(id: String, item: InboxItem) {
        scope.launch { perform(id, item) }
    }

    /**
     * Бюджет здесь — про синхронный ответ телефону, не про работу (телефон ждёт
     * ответа считанные секунды). Долгое действие не обрывается: оно доводится в
     * scope компьютера, а готовый результат уезжает существующей очередью
     * ПК→телефон вместе со знанием (Product Constitution PC2/PC4). Телефону сразу
     * уходит честное «ещё работаю» вместо ложного «отправлено».
     *
     * Отменённая человеком просьба — такой же исход, как любой другой (#1319): телефону
     * она возвращается тем же путём (#1073), отказом с объявленным словом отмены. Работа,
     * прерванная на полпути, не родила ничего, и молчание про неё оставило бы телефону
     * обещание «компьютер ещё работает» навсегда.
     *
     * Отвечать при этом есть кому, только пока попросивший слушает (#1321). Терпение его
     * считается с того мига, как он отправил письмо, а не с того, когда компьютер взялся за
     * дело: просьбу, пролежавшую в ящике дольше, чем её ждали (компьютер был выключен),
     * никакая скорость не спасает — срочный ответ уедет кадром тому, кто уже не спрашивает, и
     * исход пропадёт совсем. Поэтому секундомер решает одно — успеть ли ответить сразу, — а
     * не стоит ли говорить вообще: исход, ответа на который никто не ждёт, едет той же
     * очередью, что и поздний (#1073).
     *
     * Само терпение — величина человека, и бюджет ответа в него не входит: слышат ли ещё
     * ответ, говорит возраст просьбы к тому мигу, когда он готов, и один названный порог
     * `PC_ANSWER_HEARD_MS`. Сложенный с бюджетом, порог переворачивался бы от правки чужого
     * числа, а живая просьба в последние секунды ожидания получала бы обещание работы вместо
     * готового исхода.
     */
    /**
     * Чем отмерять бюджет ответа телефону (#1299).
     *
     * Шов рядом с [background] и [io], и по той же причине: под тестом срок обязан наступать
     * событием, а не секундами на занятой машине. Механический перевод на планировщик теста
     * даёт здесь не зелёный тест, а тихо неправильный — работа идёт настоящими потоками, и
     * виртуальные секунды пролетают раньше настоящей.
     *
     * В бою — обычные часы: срок ответа телефону меряется реальным временем, потому что
     * реально его и ждёт человек с телефоном в руке.
     */
    internal var budgetTimer: suspend (Long) -> Unit = { ms -> kotlinx.coroutines.delay(ms) }

    fun runRemoteActionNow(
        id: String,
        item: InboxItem,
        budgetMs: Long = 10_000,

        /**
         * Как давно попросили: письмо могло пролежать в ящике, пока компьютера не было.
         *
         * `null` — сколько оно пролежало, неизвестно (ящик не ответил или ответил без своего
         * времени). Незнание — не нуль: нуль означал бы «попросивший ещё слушает», а из двух
         * заблуждений это дорогое. Поэтому срочный ответ уходит только тому, про кого
         * известно, что он ещё слушает.
         */
        askedAgoMs: Long? = 0,
    ): ActionResult? {
        val work = kotlinx.coroutines.CompletableDeferred<ActionResult?>()
        scope.launch {
            val outcome = try {
                perform(id, item)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {

                // Человек прекратил показанную работу — это отказ, а не пропавшая просьба.
                ActionResult.Failure(com.point.core.flow.PC_CANCELLED, recoverable = true)
            } catch (broken: Throwable) {

                // Прочее — беда операции: исход назовёт общий путь ниже, как и раньше.
                null
            }
            work.complete(outcome)
        }
        val startedAt = clock.now()
        val quick = kotlinx.coroutines.runBlocking {
            val timer = async { budgetTimer(budgetMs) }
            val outcome = kotlinx.coroutines.selects.select<ActionResult?> {
                work.onAwait { it }
                timer.onAwait { null }
            }
            timer.cancel()
            outcome
        }

        // Сколько просьбе лет к тому мигу, когда ответ готов: сколько письмо пролежало плюс
        // сколько шла работа. Второе — своя длительность, своими же часами и меряется. Не
        // зная первого, не знаем и всего возраста — и молчим о нём, а не зовём его нулём.
        val answerAgeMs = askedAgoMs?.plus((clock.now() - startedAt).coerceAtLeast(0))
        if (quick != null && answerAgeMs != null && answerAgeMs < com.point.core.flow.PC_ANSWER_HEARD_MS) {
            return quick
        }

        scope.launch {
            val late = runCatching { work.await() }.getOrNull()
            runCatching {
                if (late is ActionResult.Success) {
                    val made = com.point.core.model.PointObject(
                        id = java.util.UUID.randomUUID().toString(),
                        mime = late.result.mime,
                        uri = late.result.uri,
                        state = com.point.core.model.ObjectState(late.result.type),

                        // Долгая работа возвращается тем же объектом, что и быстрая
                        // (#1112): из чего сделан, чем сделан и каким путём. Прежде
                        // медленный результат приезжал на телефон сиротой с
                        // происхождением «дано» — как будто его прислал человек.
                        metadata = late.result.metadata + com.point.core.flow.lineageMeta(
                            sourceId = homeOf(item),
                            creator = id,
                            provenance = late.result.provenance,
                            executor = PC_EXECUTOR,
                        ) + resultHome(id, item),
                        sourceObjects = listOf(item.obj.id),
                        creatorAction = id,
                        provenance = late.result.provenance,
                    )
                    val queued = runCatching { outbox?.add(made) }

                    // Вещь не легла в очередь — телефону отказ словами (#1414): иначе он
                    // ждал бы готового, которого уже не будет, а сказано было бы одному
                    // компьютеру.
                    queued.onFailure { failed ->
                        val why = (failed as? TooBigForPhone)?.message ?: RESULT_NOT_QUEUED
                        outbox?.addOutcome(lateOutcomeMeta(id, item, ActionResult.Failure(why, recoverable = true)))
                    }.getOrThrow()

                    // Готовое ждёт телефона — и телефону об этом стучат (#1416). Сторож на
                    // телефоне живёт минуту, а работа на компьютере идёт дольше: без стука
                    // результат лежал, пока человек сам не откроет Point.
                    knockPhoneAndWatch(about = item.obj.id) { }
                } else {
                    // Исход без объекта — «Отменено» у диалога, «готово» словами, отказ —
                    // едет телефону той же очередью (#1073). Прежде ехал только файл, и
                    // обещание «ещё работает» висело на телефоне вечно: компьютер отмену
                    // записал в журнал, а сказать о ней соседу было нечем.
                    outbox?.addOutcome(lateOutcomeMeta(id, item, late))
                }
            }.onFailure { failed ->
                val why = (failed as? TooBigForPhone)?.message ?: RESULT_NOT_QUEUED
                _message.value = why
                note(item, id, titleOf(id, item) + tr(" · результат в очередь"), ActionResult.Failure(why, recoverable = true))
            }
        }
        return ActionResult.Done(com.point.core.flow.PC_STILL_WORKING)
    }

    /** Каким именем объект знает телефон: просьба приехала с ним, результат по нему найдёт дом. */
    private fun homeOf(item: InboxItem): String =
        item.obj.metadata[com.point.core.flow.META_ORIGIN_ID] ?: item.obj.id

    /**
     * Поздний исход просьбы телефона — словами домой (#1073): чей объект, как просьба
     * называлась и чем кончилась. Понятое компьютером едет теми же полями, что и в срочном
     * ответе (PC2).
     *
     * Название просьбы едет ради слов человеку: отказ у телефона говорит, к чему он
     * относится. Больше в записи нет ничего — того, чего никто не читает, здесь не кладут.
     *
     * Понятое отправляется тем же правилом, что и в срочном ответе (`packedForTravel`, #1097):
     * прочитанный текст лежит файлом здесь, и путь к нему на телефоне не открывается. Медленная
     * расшифровка попадает телефону именно отсюда — бюджет ответа 10 с, а сервис отвечает
     * дольше, — и без замены телефон получал неоткрываемый путь вместе с закрытым вопросом:
     * текста у человека нет, а повторно предложить расшифровку уже некому.
     */
    private fun lateOutcomeMeta(id: String, item: InboxItem, late: ActionResult?): Map<String, String> {
        val f = com.point.core.flow.PcResultFields
        val outcome = com.point.core.flow.pcActionOutcomeOf(late)
            // Работа кончилась ничем — ни исходом, ни объектом: телефону это срыв, а не тишина.
            ?: com.point.core.flow.PcActionOutcome.Failed(DID_NOT_RUN)
        val understood = packedForTravel((late as? ActionResult.Done)?.findings?.metadata.orEmpty())
            .mapKeys { (k, _) -> f.UNDERSTOOD + k }
        return resultHome(id, item) + f.of(outcome) + understood
    }

    /**
     * Чья это просьба — у исхода словами и у готовой вещи одинаково (#1416).
     *
     * Вещь прежде ехала одной родословной («из чего сделана»), а просьбу, к которой она
     * относится, телефон по ней не узнавал: файл ложился в общий список «с компьютера», а
     * объект говорил «пока не ответил». Теперь вещь несёт тот же дом и то же название
     * просьбы, что и исход словами, — и возвращается к своему объекту.
     */
    private fun resultHome(id: String, item: InboxItem): Map<String, String> = mapOf(
        com.point.core.flow.PcExecFields.HOME to homeOf(item),
        com.point.core.flow.PcExecFields.LABEL to phoneFacingLabel(id, titleOf(id, item)),
    )

    companion object {

        private val DID_NOT_RUN: String get() = tr("Действие не выполнилось — попробуйте ещё раз")

        private val RESULT_NOT_QUEUED: String get() = tr("Результат не лёг в очередь для телефона — проверьте, что на диске есть место")

        /** Как компьютер называет себя в происхождении знания (#1127). */
        const val PC_EXECUTOR = "pc"

        /** Имена вопросов, заданных другой поверхностью: её capability здесь не зарегистрированы. */
        private val PHONE_QUESTIONS = mapOf(
            "image-text" to tr("Текст на снимке"),
            "qr-content" to tr("QR-код"),
            "understand" to tr("Понимание"),
            "entities" to tr("Контакты и номера"),
        )
    }

    /**
     * Почему это действие сейчас наружу не пойдёт — словами выбранного режима (#893).
     *
     * Одно правило в одном месте — и для клика по экрану, и для просьбы соседа (#1269).
     *
     * Мерка здесь строже телефонной, и намеренно. Телефон спрашивает «пускает ли режим
     * наружу хоть кого-нибудь» (`anyoneAllowedAt`, #945) и ниже по цепочке отбирает
     * читателей по обещанию: до сервиса, не обещавшего не учиться на присланном, объект у
     * него не доедет. На компьютере такого отбора нет — цепочка здесь ничьих обещаний не
     * несёт, и её приватность ровно `AI_CHAIN_PRIVACY`. Спросить телефонную мерку значило
     * бы в режиме «Не учатся на моём» отправить объект туда, где этого никто не обещал:
     * приватность важнее удобства.
     */
    private fun wayOutClosed(id: com.point.core.model.CapabilityId): String? {
        if (!runCatching { resolver.leavesDevice(id) }.getOrDefault(false)) return null
        val level = privacyLevel()
        if (com.point.core.flow.allowedAt(level, com.point.core.flow.AI_CHAIN_PRIVACY)) return null
        return com.point.core.flow.chainClosedBy(level)
    }

    /**
     * Один путь исполнения на оба входа — рука человека и автоматическое исследование (#1272).
     *
     * [quiet] — тихий заход. От громкого он отличается только тем, чего человек не заказывал:
     * не показывает индикатор операции, не обнуляет сказанное до него и не пишет шаг в «ПУТЬ»
     * (телефон сорвавшиеся исследования в журнал тоже не пишет — знанием они не стали). Про
     * удачу тихий заход молчит: добытое говорит за себя фактами объекта.
     *
     * Не молчит он об одном — о беде. Отказ, съеденный тишиной, ничем не отличается от
     * исследования, которого не было (Конституция, инвариант 8), а то же исследование, нажатое
     * рукой, о своём отказе докладывает.
     */
    private suspend fun perform(
        id: String,
        item: InboxItem,
        stationTitle: String? = null,
        quiet: Boolean = false,

        /** Ответ человека на вопрос этого же действия ([answerInput]) — или `null` при первом заходе. */
        amendment: String? = null,
    ): ActionResult? {
        val title = stationTitle ?: titleOf(id, item)
        val step = if (stationTitle != null) title else tr("{0} · с телефона", title)

        // Новое действие, нажатое рукой, отменяет вопрос прежнего: ответ на него запустил бы
        // работу, о которой человек уже не думает.
        if (stationTitle != null && !quiet) dismissInput()

        // Одна воронка на все входы (#1269): режим проверяется здесь, а не только на пути
        // клика по экрану. Просьба телефона была единственным входом мимо него — человек
        // закрыл компьютеру дорогу наружу, а компьютер по просьбе соседа всё равно
        // отправлял страницы чужому сервису (Конституция §11).
        //
        // Тихий заход выходит отсюда так же, как из любого другого отказа (#1272): причина
        // человеку названа словами исследования, автошага в «ПУТЬ» нет.
        wayOutClosed(com.point.core.model.CapabilityId(id))?.let { why ->
            val closed = ActionResult.Failure(why, recoverable = false)
            _message.value = if (quiet) com.point.core.flow.investigationFailedNote(why) else why
            if (!quiet) note(item, id, step, closed)
            return closed
        }
        if (!quiet) {
            _message.value = null
            _working.value = Working(
                title,
                stage = null,
                startedAt = clock.now(),
                objectId = item.obj.id,
                network = runCatching {
                    resolver.leavesDevice(com.point.core.model.CapabilityId(id))
                }.getOrDefault(false),

                // Показанная работа несёт себя саму (#1319): «Отменить» гасит именно тот
                // заход, который человек сейчас видит, а не последний, начатый кликом.
                job = currentCoroutineContext().job,
            )
        }
        val result = try {
            runCatching {

                kotlinx.coroutines.withContext(
                    com.point.core.flow.ActionProgress { stage ->

                        // Тихий заход не трогает индикатор — в том числе чужой: рядом может
                        // идти нажатое человеком действие, и его стадия не его дело.
                        if (!quiet) _working.value = _working.value?.copy(stage = stage)
                    } +

                        com.point.core.flow.RequestOrigin(here = quiet || stationTitle != null),
                ) {
                    val realizer =
                        resolver.realizerFor(com.point.core.model.CapabilityId(id), item.obj.state)

                    // Кто добыл знание, знает только этот шов (#1273): исследование видит свой
                    // вопрос, а не того, кем он решён в этот раз. Тот же шов, что у телефона в
                    // `DefaultEnrichment`.
                    realizer.perform(item.obj, amendment).knownBy(item.obj, realizer.meta.actor)
                }
            }.getOrElse { e ->

                if (e is kotlinx.coroutines.CancellationException) throw e
                if (e is NoWayHere) {
                    ActionResult.Failure(e.why, recoverable = false)
                } else {
                    ActionResult.Failure(DID_NOT_RUN, recoverable = true)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (!quiet) {
                _working.value = null
                _message.value = tr("Отменено")
                note(item, id, title, ActionResult.Failure(tr("отменено"), recoverable = true))
            }
            throw e
        } finally {
            if (!quiet) _working.value = null
        }

        if (result is ActionResult.Success) {
            val born = runCatching { landResult(result.result) }.getOrNull()
            if (born != null) {
                val named = result.result.metadata["name"]
                val item2 = if (named.isNullOrBlank()) {
                    born
                } else {
                    born.copy(obj = born.obj.copy(metadata = born.obj.metadata + ("name" to named)))
                }
                onReceived(item2, ObjectSource.LOCAL)
            }
        }

        // Знание из шага ложится в сам объект — тем же mergeKnowledge, что и на телефоне
        // (Конституция §4: обогащение не создаёт версию объекта; аудит 2026-08-09, блок 1.1).
        val findings = (result as? ActionResult.Done)?.findings
        if (findings != null && !findings.isEmpty) landFindings(item, findings)
        _message.value = when {

            // Отказ не скрывается ни на одном заходе (#1272). Тихому нужны ещё и слова про то,
            // что это было: человек ничего не нажимал, и одна голая причина ему не адресована.
            result is ActionResult.Failure && quiet ->
                com.point.core.flow.investigationFailedNote(result.reason)

            result is ActionResult.Failure -> result.reason

            // Про удачу тихий заход молчит: знание видно фактами, а рождённый объект — сам
            // собой, своим появлением в списке.
            quiet -> _message.value

            result is ActionResult.Done -> result.message
            result is ActionResult.Success -> result.result.metadata["name"] ?: tr("Готово")
            else -> _message.value
        }

        // Действие, нажатое здесь рукой, спросило человека (ADR-0001 §18, #1014). Прежде вопрос
        // пропадал молча: «Найти в документе» на компьютере не могло спросить, что искать, и
        // нажатие не делало ничего. Просьба телефона сюда не попадает — спрашивать её надо там,
        // где человек, а не на экране компьютера.
        if (result is ActionResult.NeedsInput && stationTitle != null && !quiet) {
            _inputAsk.value = InputAsk(item, id, title, result.prompt, result.suggestions)
        }

        // Автоматический шаг в «ПУТЬ» не пишется (решение владельца 23.08.2026): журнал —
        // память о сделанном человеком, и телефон сорвавшиеся исследования тоже не помнит.
        //
        // Объект, положенный в очередь к телефону, ещё ничего не «сделал» (#1112, ADR-0001
        // §18): работа кончится, когда телефон придёт за ним. Галочка «получилось» ставила
        // бы её за телефон — и, что хуже, правда про непроснувшийся телефон вставала бы
        // в «ПУТЬ» ВТОРОЙ строкой того же имени, оставляя первой ровно то «ждёт телефона»,
        // которое она поправляет. Ждущий шаг заменяется, законченный — нет (#1269), и обе
        // дороги стука рассказывают одинаково только так.
        if (!quiet) {
            if (id == PC_TO_PHONE && result is ActionResult.Done) {
                noteAwaiting(item, id, step, WAITS_FOR_PHONE)
            } else {
                val recorded=if(result is ActionResult.NeedsInput && stationTitle==null)
                    ActionResult.Failure(tr("Нужен ответ на вопрос на устройстве, где запущено действие"),recoverable=true)
                else result
                note(item, id, step, recorded)
            }
        }
        return result
    }

    /**
     * Телефон исполнил просьбу и вернул результат домой (ADR-0001 §7, §20).
     *
     * Дом объекта не менялся: работа ушла к соседу, а результат материализуется здесь, у
     * исходного объекта — тем же путём, каким это делает шаг, исполненный на месте. Второй
     * машины состояний для этого не заводится: то же `landFindings`, тот же `onReceived`,
     * та же запись шага в журнале.
     */
    fun onExecutionResult(
        homeId: String,
        meta: Map<String, String>,

        /** Файл результата, уже принятый на диск, — или `null`, если работа его не родила. */
        born: InboxItem?,
    ): ActionResult {
        val item = _items.value.firstOrNull { it.obj.id == homeId }
            ?: return ActionResult.Failure(tr("объекта уже нет на компьютере"), recoverable = false)
        val f = com.point.core.flow.PcResultFields
        val action = meta[com.point.core.flow.PcExecFields.ACTION].orEmpty()
        val label = meta[com.point.core.flow.PcExecFields.LABEL]?.takeIf { it.isNotBlank() }
            ?: titleOf(action, item)

        val understood = meta
            .filterKeys { it.startsWith(f.UNDERSTOOD) }
            .mapKeys { (k, _) -> k.removePrefix(f.UNDERSTOOD) }
        val reading = if (understood.isNotEmpty()) {
            arrivedKnowledge(item, understood).also { landFindings(item, it.findings) }
        } else null

        if (meta[f.OUTCOME] == f.FAILED) {
            val why = meta[f.DETAIL]?.takeIf { it.isNotBlank() } ?: tr("телефон не смог выполнить «{0}»", label)
            _message.value = why
            note(item, action, tr("{0} · на телефоне", label), ActionResult.Failure(why, recoverable = true))
            return ActionResult.Failure(why, recoverable = true)
        }

        // «Ждёт» исходом не является (ADR-0001 §18): шаг не кончился и не сорвался — там
        // спрашивают человека. Прежде это приезжало как «не вышло», и на компьютере поверх
        // честного «ждёт телефона» ложился провал работы, которая ещё не начиналась (#1269).
        if (meta[f.OUTCOME] == f.AWAITING) {
            val why = meta[f.DETAIL]?.takeIf { it.isNotBlank() } ?: tr("«{0}» ждёт продолжения на телефоне", label)
            _message.value = why
            noteAwaiting(item, action, tr("{0} · на телефоне", label), why)
            return ActionResult.NeedsInput(why)
        }

        // Объект, рождённый работой соседа, ложится сюда как любой другой результат — со
        // своей родословной, а не новой вещью неизвестного происхождения.
        if (born != null) {
            val lineage = com.point.core.flow.withLineage(born.obj, meta).copy(
                sourceObjects = listOf(item.obj.id),
                creatorAction = action.takeIf { it.isNotBlank() },
            )
            onReceived(born.copy(obj = lineage), ObjectSource.PHONE_RELAY)
        }
        if (reading?.separateFailed == true) {
            val why = tr("Отдельное чтение с телефона не удалось сохранить. Полный текст сохранён.")
            _message.about(item.obj.id, why)
            val failure = ActionResult.Failure(why, recoverable = true)
            note(item, action, tr("{0} · на телефоне", label), failure)
            return failure
        }
        val detail = reading?.separateLabel?.let {
            tr("Сохранено отдельным чтением: {0}. Полный текст сохранён.", it)
        } ?: meta[f.DETAIL]?.takeIf { it.isNotBlank() } ?: tr("{0} — готово", label)
        _message.about(item.obj.id, detail)
        note(item, action, tr("{0} · на телефоне", label), ActionResult.Done(detail))
        return ActionResult.Done(detail)
    }

    /**
     * Прочитанное телефоном ложится здесь файлом рядом с объектом (#811, #995).
     *
     * Тот же приём, что и у объекта с телефона (`Inbox`): текст приезжает значением, потому
     * что ссылка на scratch телефона здесь мертва. Без этого просьба «прочитай у себя»
     * возвращалась пустой — компьютер снова считал свой документ непрочитанным.
     *
     * Место у знания одно и то же, кто бы его ни клал (#995): `keepTextBesideDocument`.
     */
    private data class ArrivedReading(
        val findings: com.point.core.model.Findings,
        val separateLabel: String? = null,
        val separateFailed: Boolean = false,
    )

    private fun arrivedKnowledge(
        item: InboxItem,
        understood: Map<String, String>,
    ): ArrivedReading {
        // Alternative refs are local paths, not portable knowledge.
        val meta = understood - (com.point.core.flow.META_OCR_TEXT_REF + com.point.core.flow.META_ALT_SUFFIX)
        val arrived = com.point.core.flow.textArrivedFromTravel(meta)
        val current = _items.value.firstOrNull { it.obj.id == item.obj.id } ?: item
        val previous = com.point.core.flow.pageCoverageOf(current.obj.metadata)
        val next = com.point.core.flow.pageCoverageOf(meta)
        val keepPrimary = previous?.complete == true &&
            com.point.core.flow.textRefForTravel(current.obj.metadata) != null &&
            current.obj.metadata[com.point.core.flow.META_OCR_TEXT_CUT] == null &&
            (next == null || !next.complete || next.total != previous.total ||
                meta[com.point.core.flow.META_OCR_TEXT_CUT] != null)
        val source = File(item.obj.uri.value)
        if (keepPrimary && arrived != null) {
            val coverage = next?.let { tr("{0} из {1} страниц", it.count, it.total) }
                ?: tr("число страниц неизвестно")
            val cut = if (meta[com.point.core.flow.META_OCR_TEXT_CUT] != null) {
                " · " + tr("передано не целиком")
            } else ""
            val label = tr("Чтение с телефона") + " (" + coverage + cut + ")"
            val kept = keepPhoneReadingBesideDocument(source, arrived, label)
            if (kept == null) {
                // A failed write must not downgrade the completed investigation.
                val remaining = com.point.core.flow.withoutKnowledge(meta, setOf(
                    com.point.core.flow.META_READ_TEXT,
                    com.point.core.flow.META_OCR_TEXT_REF,
                    com.point.core.flow.investigationKey(com.point.core.flow.KnownCapabilities.IMAGE_TEXT),
                ))
                return ArrivedReading(com.point.core.model.Findings(metadata = remaining), separateFailed = true)
            }
            return ArrivedReading(
                com.point.core.flow.knowledgeArrivedFromTravel(meta, kept.absolutePath),
                separateLabel = label,
            )
        }
        val kept = arrived?.let { keepTextBesideDocument(source, it)?.absolutePath }
        return ArrivedReading(com.point.core.flow.knowledgeArrivedFromTravel(meta, kept))
    }

    private fun landFindings(item: InboxItem, findings: com.point.core.model.Findings) {
        val current = _items.value.firstOrNull { it.obj.id == item.obj.id } ?: item
        val newState = findings.features.fold(current.obj.state) { state, feature -> state.with(feature) }
        val newMeta = com.point.core.flow.mergeKnowledge(
            current.obj.metadata,
            findings.metadata,
            com.point.core.flow.REFRESHABLE_KNOWLEDGE,
        )
        if (newState == current.obj.state && newMeta == current.obj.metadata) return
        val updated = current.copy(obj = current.obj.copy(state = newState, metadata = newMeta))
        _items.update { list -> list.map { if (it.obj.id == item.obj.id) updated else it } }

        // findings.objects (узлы-сущности) появятся на экране ПК в фазе B редизайна.
        updateJournal { recordKnowledge(it, updated.obj.uri.value, newMeta) }
    }

    fun setPhoneCaps(caps: List<com.point.core.flow.PcRemoteAction>, persist: Boolean = true) {

        // Загрузка кэша с диска не пишет его обратно: иначе метка времени файла
        // выглядит свежей, хотя телефон мог не объявляться неделю (#624).
        _phoneCaps.value = caps
        if (persist) runCatching { persistPhoneCaps(caps) }
    }

    fun phoneActionsFor(item: InboxItem): List<com.point.core.flow.PcRemoteAction> {

        // Своим считается не «умение с таким id есть», а «компьютер предложит его ЭТОМУ
        // объекту сам» (#1369): «В Excel» здесь читает одиночную страницу, но не набор —
        // и телефонная дверь для набора обязана остаться, иначе частичное умение
        // компьютера молча съедает целое умение соседа.
        if (!linked()) return emptyList()

        // «Предложит сам» — по тому же графу, по которому строится показанный список
        // ([bubblesFor]), а не по голому состоянию: дверь, которую открывает знание объекта,
        // иначе считалась бы чужой. «Дочитать документ» у недочитанного скана компьютер
        // предлагает сам, а по голому состоянию (текст есть) — нет, и рядом вставало ещё и
        // телефонное «Прочитать документ» — одна работа двумя дверями (карточка «Не отвечать
        // «Ничего не нашлось» по скану, прочитанному не целиком»).
        //
        // Но граф не заменяет голое состояние, а добавляется к нему. Показанный список знает и
        // негодность объекта: битому PDF двери чтения не предлагаются (#994, #1101). Своё
        // «Извлечь текст» компьютер прячет — и, будь «своими» только показанные двери,
        // телефонная дверь с тем же id встала бы на его место и повезла обломок на телефон.
        // Голое состояние негодности не видит (у пробы нет слов о ней), и дверь, которую
        // компьютер спрятал сам, остаётся своей — её телефонный двойник прячется вместе с ней.
        val mine = (registry.bubblesFor(item.obj.state) + bubblesFor(item)).map { it.capabilityId.value }.toSet()
        return _phoneCaps.value.filter { action ->

            // Одно правило применимости на обе стороны (#1092): вид × признаки.
            with(com.point.core.flow.PcActionFit) { action.fitsObject(item.obj.state) } && action.id !in mine &&
                !(action.id==com.point.core.flow.ReadDocumentCapability.ID.value &&
                    com.point.core.flow.pageCoverageOf(item.obj.metadata)?.complete==true &&
                    item.obj.metadata[com.point.core.flow.META_OCR_TEXT_CUT]==null)
        }
            // Одно умение может объявить несколько дверей (#1174) — на экране оно одно.
            .distinctBy { it.id }
    }

    /** Одно действие единого списка: здешнее или телефонное, порядок — по пользе (P10). */
    data class ActionChoice(
        val title: String,
        val onPhone: Boolean,
        val unavailable: String? = null,
        val bubble: Bubble? = null,
        val remote: com.point.core.flow.PcRemoteAction? = null,

        /**
         * Тот же значок, что у этого действия на телефоне. Одно действие с двумя разными
         * лицами на двух экранах — два продукта, а не один.
         */
        val icon: String = bubble?.icon.orEmpty().ifBlank { "ai" },
    )

    /**
     * Единый список действий: свои и телефонные ранжируются вместе — по смыслу и пользе,
     * а не по тому, чей реестр их родил (аудит, блок 2.3). Недоступное телефонное видно
     * с причиной, а не скрыто (PC5: возможности дорастают на глазах).
     *
     * Пересортировка нужна ровно для этого — вставить телефонные действия среди своих, — и
     * свои она обязана оставить в том порядке, в каком их поставил реестр (#840, #1411).
     * Прежде она судила своих заново по объявленному числу `meta.priority`, а реестр — по
     * знанию: `priority(state)` и «вопрос уже отвечен». Показанный список молча отменял оба
     * правила: «Скан» у прочитанного снимка не поднимался (#1044), расшифрованная запись
     * снова звала «Расшифровать» первым (#1411). Теперь ступени те же, что у реестра, плюс
     * одна своя — недоступное ниже доступного; последнего судьи нет, и равные остаются в
     * порядке реестра (сортировка устойчива).
     *
     * Телефонное действие отвеченным не считается: в объявлении телефона нет, на какой вопрос
     * отвечает его дверь, а угадывать по имени — значит топить чужое действие по совпадению.
     */
    fun actionsFor(item: InboxItem): List<ActionChoice> {
        val graph = graphOf(item)
        val intent = com.point.core.flow.leadingIntent(graph)
        val here = bubblesFor(item).map { bubble ->
            val capability = runCatching { registry.byId(bubble.capabilityId) }.getOrNull()
            Ranked(
                ActionChoice(bubble.title, onPhone = false, bubble = bubble, icon = bubble.icon),
                answered = capability != null && com.point.core.flow.alreadyAnswered(capability, graph),
                servesIntent = intent != null && capability != null && intent in capability.intents(item.obj.state),
                priority = capability?.priority(item.obj.state) ?: com.point.core.flow.PC_CAP_DEFAULT_PRIORITY,
            )
        }
        val phone = phoneActionsFor(item).map { action ->
            Ranked(
                ActionChoice(
                    action.label,
                    onPhone = true,

                    // Причина видна до нажатия, а не после (#785): человек не должен
                    // узнавать о границе связки, ткнув в действие и подождав напрасно.
                    unavailable = when {
                        !phoneRunsRequests -> PHONE_DOES_NOT_RUN_REQUESTS
                        else -> action.unavailable?.ifBlank { tr("телефон сейчас не может это сделать") }
                    },
                    remote = action,
                    icon = "phone",
                ),
                answered = false,
                servesIntent = false,
                priority = action.priority,
            )
        }
        return (here + phone)
            .sortedWith(
                compareBy(
                    { if (it.answered) 1 else 0 },
                    { if (it.servesIntent) 0 else 1 },
                    { if (it.choice.unavailable == null) 0 else 1 },
                    { it.priority },
                ),
            )
            .map { it.choice }
    }

    /** Действие единого списка и то, чем оно меряется рядом с остальными. */
    private class Ranked(
        val choice: ActionChoice,
        val answered: Boolean,
        val servesIntent: Boolean,
        val priority: Int,
    )

    /**
     * Вопрос до дела: телефон, который ответит через час, не может быть выбран за спиной
     * (срез 5 контракта связки, #611). Живой телефон выбирается молча — как любой свой
     * исполнитель; молчащий становится выбором человека: подождать или отказаться.
     */
    data class PhoneAsk(
        val item: InboxItem,
        val action: com.point.core.flow.PcRemoteAction,
        val title: String,
        val what: String,
    )

    /** Ожидание файла по ссылке — на компьютере оно тоже есть (#727). */
    private val _receiving = MutableStateFlow<ReceiveOnPc.Waiting?>(null)
    val receiving: StateFlow<ReceiveOnPc.Waiting?> = _receiving.asStateFlow()

    fun showReceiving(waiting: ReceiveOnPc.Waiting?) { _receiving.value = waiting }

    private val _phoneAsk = MutableStateFlow<PhoneAsk?>(null)
    val phoneAsk: StateFlow<PhoneAsk?> = _phoneAsk.asStateFlow()

    fun sendToPhone(item: InboxItem, action: com.point.core.flow.PcRemoteAction) {

        // Страховка на случай вызова мимо списка действий (#785).
        if (!phoneRunsRequests) {
            _message.value = PHONE_DOES_NOT_RUN_REQUESTS
            return
        }
        val link = com.point.core.flow.linkStateOf(_lastContact.value, clock.now())
        if (link !is com.point.core.flow.LinkState.Live) {
            _phoneAsk.value = PhoneAsk(
                item = item,
                action = action,
                title = tr("«{0}» делает телефон, а он сейчас не на связи", action.label),
                // Просьба лежит здесь, на этом компьютере, — не «в почте»: телефон сам
                // придёт за ней, когда человек его откроет (#817).
                what = tr("Просьба подождёт здесь и выполнится, когда вы откроете Point на телефоне " +
                    "и заберёте объект. Пока этого не случилось, здесь ничего не изменится."),
            )
            return
        }
        queueForPhone(item, action)
    }

    /** Согласился ждать — просьба ложится в почту телефона. */
    fun approvePhone() {
        val ask = _phoneAsk.value ?: return
        _phoneAsk.value = null
        queueForPhone(ask.item, ask.action, silent = true)
    }

    /** Отказ не наказывает: действие остаётся доступным на потом. */
    fun declinePhone() {
        _phoneAsk.value = null
        _message.value = tr("Ничего не отправлено — объект остался на компьютере. Действие доступно, если передумаете")
    }

    private fun queueForPhone(
        item: InboxItem,
        action: com.point.core.flow.PcRemoteAction,
        silent: Boolean = false,
    ) {
        val request = java.util.UUID.randomUUID().toString()
        scope.launch(io) {
            runCatching {
                outbox?.add(
                    item.obj.copy(
                        metadata = item.obj.metadata +
                            ("pc.action" to action.id) +
                            // Название работы человеческими словами кладёт компьютер: он его
                            // и показывал человеку. Телефону иначе неоткуда взять слова для
                            // уведомления, а звать реестр ради названия — лишний путь.
                            ("pc.action.label" to action.label) +

                            // Дом объекта здесь, телефон — исполнитель (ADR-0001 §7).
                            // Прежде просьба выглядела переездом- телефон открывал объект у
                            // себя, делал работу и там же её оставлял, а на компьютере шаг
                            // ждал вечно. Теперь по этим полям результат возвращается домой.
                            (com.point.core.flow.PcExecFields.ACTION to action.id) +
                            (com.point.core.flow.PcExecFields.LABEL to action.label) +
                            (com.point.core.flow.PcExecFields.REQUEST to request) +
                            (com.point.core.flow.PcExecFields.HOME to item.obj.id),
                    )
                )
            }.onSuccess { queued ->
                _message.about(
                    item.obj.id,
                    if (silent) {
                        tr("{0} — ждёт телефона: выполнится, когда вы его откроете", action.label)
                    } else {
                        tr("{0} — ждёт телефона: откройте на телефоне главный экран Point и заберите объект", action.label)
                    },
                )

                // Шаг поставлен в очередь, а не выполнен (#1112): исхода у него ещё нет, и
                // галочка «получилось» здесь была неправдой — на компьютере ничего не появилось.
                noteAwaiting(item, action.id, tr("{0} · ждёт телефона", action.label), WAITS_FOR_PHONE, queued)

                // Сказанное про сон телефона стареет и здесь: телефон, заговоривший позже
                // срока, отменяет его сам ([phoneSpokeLate]) — обеим дорогам одинаково.
                // Наперегонки правки не идут: строка у шага одна, и всякая следующая
                // заменяет предыдущую, пока та ждёт (#1269). Последним ляжет исход работы,
                // вернувшийся с телефона ([onExecutionResult]), — просьба тем и кончается.
                knockPhoneAndWatch(
                    about = item.obj.id,
                    told = { why ->
                        noteAwaiting(item, action.id, tr("{0} · ждёт телефона", action.label), why, queued)
                    },
                )
            }.onFailure {
                _message.value = tr("Не удалось положить в очередь")
                note(
                    item, action.id, tr("{0} · на телефон", action.label),
                    ActionResult.Failure(tr("Не удалось отправить — проверьте, что на диске есть место"), recoverable = true),
                )
            }
        }
    }

    /**
     * Постучать в телефон и досмотреть, проснулся ли он (#1108).
     *
     * Стук — письмо через почту Google, а не команда «проснись». Согласие почты сервер и
     * отдаёт компьютеру («письмо принято»), и принимает его почта даже для выключенного
     * телефона; остановленное человеком приложение Android не поднимает вовсе. Компьютер
     * же после стука говорил «ждёт телефона» и ждал молча до вечера — телефона, который
     * не проснулся.
     *
     * Пришёл телефон или нет, видно без всякой новой связи: проснувшийся Point сам идёт за
     * просьбой ([heard]). Считается при этом голос тех самых телефонов, в которые стучали, —
     * иначе один кадр второго компьютера внутри срока возвращал человека в ту же тишину.
     *
     * Молчание названо тем, что компьютер знает (Конституция, инвариант 8):
     *
     * - письмо взяли, а за просьбой никто не пришёл — телефон не проснулся;
     * - письма не взяли (нет ключа, нет адреса, адрес мёртв, нет сети) — про сам телефон
     *   компьютеру не известно ничего, и сказано именно это: постучать не вышло;
     * - стучать было не во что (нет аккаунта, в круге нет телефона) — стука не было, исхода
     *   у него нет, и компьютер молчит. Обе строки выше — про телефон человека; телефона
     *   здесь нет, и «не удалось постучать» было бы чужой причиной на этом месте.
     *
     * Срок один на оба названных исхода: телефон, открытый человеком в эти секунды,
     * приходит за просьбой и снимает вопрос сам. Просьба в любом исходе остаётся на месте
     * и дождётся, когда человек откроет Point руками.
     *
     * Сказанное здесь не вечно: телефон, заговоривший позже срока, сам его отменяет
     * ([phoneSpokeLate]). Досмотр поэтому и кончается сроком, а не висит ожиданием. Телефон,
     * пришедший внутри срока, отменять ничего не должен: до этих строк дело не дошло, и
     * человек так и читает «ждёт телефона» — то, что ему и делать.
     *
     * Плашку правит [sayAboutPhone] — одинаково для обеих дорог: исход встаёт на место
     * ожидания, которое он уточняет, и не поверх того, что человек читает сейчас. [told]
     * кладёт ту же правду в «ПУТЬ» той дороги, по которой шёл стук: она у каждой своя.
     */
    internal fun knockPhoneAndWatch(about: String?, told: (note: String) -> Unit) {
        scope.launch(io) {
            val knockedAt = clock.now()
            val knocked = runCatching { knockPhone() }.getOrDefault(emptyMap())
            if (knocked.isEmpty()) return@launch
            knockedPhones.update { it + knocked.keys }
            delay(PHONE_WAKES_WITHIN_MS)
            if (cameBack(knocked.keys, knockedAt)) return@launch
            val deaf = knocked.values.all { it == KnockReply.DEAF }
            val (say, note) = when {
                deaf -> PHONE_IS_DEAF to PHONE_IS_DEAF_NOTE
                knocked.values.none { it == KnockReply.TAKEN } -> COULD_NOT_KNOCK to COULD_NOT_KNOCK_NOTE
                else -> PHONE_DID_NOT_WAKE to PHONE_DID_NOT_WAKE_NOTE
            }

            // Исход уточняет ожидание — на его место и встаёт, а не поверх того, что человек
            // читает сейчас.
            sayAboutPhone(say, about) { shown -> shown.contains(WAITS_FOR_PHONE, ignoreCase = true) }
            told(note)

            // Второй стук (#1400, решение владельца «ещё раз через 2 минуты»): телефон в
            // глубоком сне или минуту без сети первый стук пропускает, а второй застаёт. Один,
            // а не серия: человека не засыпают уведомлениями. Глухой телефон второй стук не
            // услышит так же, как первый, — в него не стучат. Пришедший телефон отменяет
            // сказанное сам ([phoneSpokeLate]), поэтому нового вердикта здесь нет.
            if (deaf) return@launch
            delay(SECOND_KNOCK_AFTER_MS)
            if (cameBack(knocked.keys, knockedAt)) return@launch
            runCatching { knockPhone() }
        }
    }

    /**
     * Отозвался ли с тех пор хоть один телефон, в который стучали.
     *
     * Считаются все телефоны стука, а не только те, до которых дошло письмо: телефон,
     * которого письмо не догнало, человек мог открыть и руками — и он тоже пришёл.
     */
    private fun cameBack(phones: Set<String>, since: Long): Boolean =
        phones.any { id -> (_contacts.value[id] ?: 0L) >= since }

    /**
     * Стук вслед объекту, уехавшему на телефон (#1108).
     *
     * Дорога у объекта своя, а правда обязана быть та же, что у просьбы, — и там же, где
     * человек её ищет. Плашка на экране гаснет через [MESSAGE_LIVES_MS], а «где мой файл»
     * человек спрашивает и через час (Product Constitution PC3): без записи в «ПУТЬ» правда
     * исчезала вместе с плашкой, и в журнале навсегда оставалось «Ждёт телефона».
     *
     * Стареет эта правда там же, где и правда просьбы, — в [phoneSpokeLate]: телефон,
     * заговоривший позже срока, отменяет сказанное про свой сон сам. Просьбе её сменил бы
     * ещё и исход работы, вернувшийся с телефона ([onExecutionResult]); уехавшему объекту
     * сменить её больше нечем — телефон забирает его молча.
     */
    fun knockAfterSending(sent: com.point.core.model.PointObject) {
        knockPhoneAndWatch(about = sent.id) { why ->
            // Строка «ПУТЬ» у самого уехавшего объекта — если он ещё в ленте окна.
            _items.value.firstOrNull { it.obj.id == sent.id }
                ?.let { item -> noteAwaiting(item, PC_TO_PHONE, titleOf(PC_TO_PHONE, item), why) }
        }
    }

    /** Непросмотренные прибытия: след живёт, пока человек не открыл объект (PC3). */
    private val _fresh = MutableStateFlow<Set<String>>(emptySet())
    val fresh: StateFlow<Set<String>> = _fresh.asStateFlow()

    fun markSeen(objectId: String) {
        _fresh.update { it - objectId }
    }

    /**
     * Родить объект из принесённого файла — не останавливая окно (#995).
     *
     * Рождение объекта читает файл: у PDF — целиком, потому что признак «текст файлом не
     * достаётся» судит весь документ, как и исполнитель. Звали его прямо из обработчика
     * броска и из входа в ребёнка набора — то есть тем самым потоком, который рисует окно:
     * толстый PDF останавливал окно до конца чтения. Чтение уходит на дисковый шов, объект
     * приходит в ленту сам — тем же прогрессивным пониманием, что и на телефоне.
     */
    fun receive(source: ObjectSource, born: () -> InboxItem?) {
        scope.launch(io) {
            val item = runCatching { born() }.getOrNull() ?: return@launch
            onReceived(item, source)
        }
    }

    /** Открыть файл по пути — ребёнок набора становится объектом (#1099). */
    fun openPath(path: String) = receive(ObjectSource.LOCAL) { reopenPath(path) }

    fun onReceived(item: InboxItem, source: ObjectSource = ObjectSource.LOCAL) {

        // Тот же объект, присланный второй раз, — возврат к нему, а не вторая копия
        // (#1027, тем же правилом, что вход в открытый объект на телефоне — #1110).
        // Тождество даёт происхождение: письмо помнит, чей это объект. Знание прежнего
        // приезда не теряется — новое ложится поверх обычным merge.
        val origin = item.obj.metadata[com.point.core.flow.META_ORIGIN_ID]
        val twin = origin?.let { known ->
            _items.value.firstOrNull { it.obj.metadata[com.point.core.flow.META_ORIGIN_ID] == known }
        }
        val arrived = if (twin == null) {
            item
        } else {
            item.copy(
                obj = item.obj.copy(
                    metadata = com.point.core.flow.mergeKnowledge(twin.obj.metadata, item.obj.metadata),
                ),
            )
        }
        @Suppress("NAME_SHADOWING") val item = arrived
        _items.update { listOf(item) + it.filterNot { held -> held === twin } }
        _fresh.update { it + item.obj.id }
        rememberArrival(item, source)
        runCatching { announce(item, source) }

        // Буфер обмена компьютера — вещь человека, а не место для приходящего (#1093).
        // Прежде любой текст, приехавший с телефона, молча переписывал то, что человек
        // за компьютером только что скопировал себе. Текст держится наготове, а в буфер
        // попадает по просьбе: «В буфер компьютера» с телефона или кнопка здесь.
        if (item.obj.state.kind == ObjectKind.TEXT) {
            _clipboardText.value = runCatching { File(item.obj.uri.value).readText() }.getOrNull()
        }
        _message.value = tr("Получено: {0}", item.obj.metadata["name"])
        autoInvestigate(item)
    }

    /**
     * Прибывший объект сразу продолжает цикл понимания (Конституция §9, §11): дешёвое
     * локальное исследование — без клика и без индикации операции. Облачные исполнители
     * сюда не попадают: автоматизм не пересекает границу устройств.
     *
     * Единообразно, а не по одному жёстко зашитому id (владелец, 10.08.2026): любая
     * Capability компьютера с `investigation = true`, подходящая объекту, подключается
     * сама — новой способности обогащения на ПК не нужна отдельная правка здесь.
     *
     * Идёт оно общим путём [perform] тихим заходом (#1272). Своей укороченной дороги здесь
     * больше нет: она глотала и отказ исполнителя, и «нечем это сделать» от резолвера —
     * сорвавшееся исследование выглядело как не начатое.
     */
    private fun autoInvestigate(item: InboxItem) {
        val questions = registry.all()
            .filter { it.meta.investigation && it.accepts(item.obj.state) }
            .map { it.id }
        questions.forEach { question ->
            val asked = com.point.core.flow.investigationStateOf(item.obj.metadata, question)
            if (asked != com.point.core.flow.InvestigationState.NOT_INVESTIGATED) return@forEach
            scope.launch {

                // Внешний Realizer не выбирается молча (ADR-0001 §19). Спрашивается объявленный
                // уход наружу, а не вид исполнителя (#1088): среди своих устройств выбор может
                // быть автоматическим, за круг — только с согласия. Исполнителя здесь только
                // спрашивают о дороге: если его нет вовсе, молчать об этом нельзя — пусть общий
                // путь назовёт человеку причину.
                val outside = runCatching {
                    resolver.realizerFor(question, item.obj.state).meta.leavesCircle
                }.getOrDefault(false)
                if (outside) return@launch
                perform(question.value, item, quiet = true)
            }
        }
    }

    /** Вопрос согласия в момент выбора: объект уходит с устройств только после «да» (P11). */
    data class CloudAsk(
        val item: InboxItem,
        val bubble: Bubble,
        val scope: com.point.core.flow.CloudScope,
        val title: String,
        val destination: String,
        val confirm: String,
    )

    private val _cloudAsk = MutableStateFlow<CloudAsk?>(null)
    val cloudAsk: StateFlow<CloudAsk?> = _cloudAsk.asStateFlow()

    fun onBubble(item: InboxItem, bubble: Bubble) {
        scope.launch(io) {

            // Действие само знает, что сейчас не сработает (#1022): человек слышит причину
            // по тапу, а не после согласия на отправку, которая всё равно не состоится.
            // То же правило и теми же словами, что на телефоне.
            val stopper = runCatching {
                registry.byId(bubble.capabilityId).wontWorkNow(item.obj.state)
            }.getOrNull()
            if (stopper != null) {
                _message.value = stopper
                return@launch
            }
            val guard = consent
            if (guard != null && resolver.leavesDevice(bubble.capabilityId)) {
                // Выбранный человеком режим спрашивается ДО согласия: если он сказал
                // «только на этом устройстве», спрашивать «отправить?» уже поздно и
                // нечестно — объект туда не поедет в любом случае (#893).
                wayOutClosed(bubble.capabilityId)?.let { why ->
                    _message.value = why
                    return@launch
                }
                val needed = com.point.core.flow.cloudScopeOf(bubble.capabilityId)
                val ok = runCatching { guard.allowed(needed) }.getOrDefault(false)
                if (!ok) {
                    _cloudAsk.value = CloudAsk(
                        item, bubble, needed,
                        title = com.point.core.flow.cloudAskTitle(needed),
                        destination = com.point.core.flow.cloudDestination(
                            bubble.capabilityId,
                            runCatching { aiService() }.getOrNull(),
                        ),
                        confirm = com.point.core.flow.cloudAskConfirm(needed),
                    )
                    return@launch
                }
            }
            perform(bubble.capabilityId.value, item, bubble.title)
        }
    }

    fun approveCloud() {
        val ask = _cloudAsk.value ?: return
        _cloudAsk.value = null
        scope.launch(io) {
            runCatching { consent?.allow(ask.scope) }
            perform(ask.bubble.capabilityId.value, ask.item, ask.bubble.title)
        }
    }

    /**
     * Вопрос, на котором остановилось действие, нажатое на этом компьютере (ADR-0001 §18, #1014).
     *
     * Общий для всех действий, а не поиска: спрашивают и «Найти в документе», и «AI», и
     * «Исправить значение». Ожидание — не исход и не знание: оно живёт здесь, пока человек не
     * ответит ([answerInput]) или не передумает ([dismissInput]). [title] — каким действием
     * задан вопрос, [actionId] — его же и запускает ответ.
     */
    data class InputAsk(
        val item: InboxItem,
        val actionId: String,
        val title: String,
        val prompt: String,
        val suggestions: List<String> = emptyList(),
    )

    private val _inputAsk = MutableStateFlow<InputAsk?>(null)
    val inputAsk: StateFlow<InputAsk?> = _inputAsk.asStateFlow()

    /**
     * Ответ человека запускает то же действие ещё раз — с ответом (ADR-0001 §18), тем же путём,
     * каким оно было нажато, и над объектом, каким он стал к этой минуте: пока человек думал,
     * к объекту могло прийти знание. Пустой ответ ничего не запускает — вопрос остаётся.
     */
    fun answerInput(text: String) {
        val ask = _inputAsk.value ?: return
        if (text.isBlank()) return
        if(ask.actionId==com.point.core.flow.FindCapability.ID.value && !com.point.core.flow.isSearchable(text)) {
            _message.value=tr("В запросе нет букв или цифр")
            return
        }
        _inputAsk.value = null
        val current = _items.value.firstOrNull { it.obj.id == ask.item.obj.id } ?: ask.item
        scope.launch(io) { perform(ask.actionId, current, ask.title, amendment = text) }
    }

    /** Человек передумал отвечать: вопрос уходит, действие остаётся доступным, как было. */
    fun dismissInput() {
        val ask=_inputAsk.value?:return
        _inputAsk.value = null
        note(ask.item,ask.actionId,ask.title,ActionResult.Failure(tr("Вопрос отменён"),recoverable=true))
    }

    fun declineCloud() {
        _cloudAsk.value = null

        // Отказ не наказывает: действие остаётся доступным на потом (P11).
        _message.value = tr("Ничего не отправлено — объект остался на компьютере. Действие доступно, если передумаете")
    }

    /**
     * Клик по истории всегда отвечает: живым объектом ленты, переоткрытым файлом
     * или честным «файла больше нет». Молчание выглядело мёртвой кнопкой
     * (живой прогон 2026-08-09) — выбор возвращённого делает вызвавший экран, [onOpen].
     *
     * Переоткрытие читает файл — у PDF весь, потому что признак «текст файлом не достаётся»
     * судит весь документ. Звали его прямо из обработчика нажатия по строке «Недавнего», то
     * есть потоком, который рисует окно: толстый PDF останавливал окно до конца чтения
     * (Конституция: первый экран без I/O). Дверь рождения объекта здесь та же, что у броска
     * и у входа в ребёнка набора, — и шов у неё тот же дисковый. Живой объект ленты отвечает
     * сразу: он уже здесь, и диск для ответа не нужен.
     */
    fun openAgain(entry: JournalEntry, onOpen: (InboxItem) -> Unit) {
        val live = _items.value.firstOrNull { it.obj.uri.value == entry.path }
        if (live != null) {
            onOpen(live)
            return
        }
        scope.launch(io) {
            val reopened = runCatching { reopenPath(entry.path) }.getOrNull()
            if (reopened == null) {

                _message.value = tr("Файла больше нет: {0}", entry.name)
                return@launch
            }

            // Переоткрытый файл — тот же объект: журнальное знание и имя возвращаются к нему
            // (PC2/PC5). Признак «текст прочитан» в журнал не ложится — он свойство состояния;
            // его возвращает та же улика, что и хранится, — файл с текстом (#995). Заодно это
            // отвечает и на обратный случай: улику убрали из своей папки — знания больше нет,
            // и дверь «Извлечь текст» рисуется снова, а не молчит над пустотой.
            val known = reopened.obj.copy(metadata = reopened.obj.metadata + entry.meta)
            val item = reopened.copy(
                obj = com.point.core.flow.knowledgeOfReadText(known) { java.io.File(it).isFile },
            )
            _items.update { listOf(item) + it }
            onOpen(item)
        }
    }

    fun pathOf(item: InboxItem): JournalEntry? =
        _journal.value.firstOrNull { it.path == item.obj.uri.value }

    private fun rememberArrival(item: InboxItem, source: ObjectSource) {
        val file = java.io.File(item.obj.uri.value)
        updateJournal {
            recordArrival(
                it,
                JournalEntry(
                    path = item.obj.uri.value,
                    name = item.obj.metadata["name"] ?: file.name,
                    kind = item.obj.state.kind.name,
                    mime = item.obj.mime,
                    source = source,
                    at = item.receivedAt,
                    meta = item.obj.metadata,
                ),
            )
        }
    }

    private fun note(item: InboxItem, capabilityId: String, title: String, result: ActionResult) {
        updateJournal {
            recordStep(it, item.obj.uri.value, stepOf(capabilityId, title, clock.now(), result))
        }
    }

    /**
     * Шаг ушёл на телефон и ждёт его: исхода нет, и журнал говорит именно это (#1112).
     *
     * [awaiting] — номер записи очереди, которой шаг ждёт (#1336, #1344). По нему шаг и
     * узнаёт, чем всё кончилось: телефон забрал или очередь забыла по сроку.
     */
    private fun noteAwaiting(
        item: InboxItem,
        capabilityId: String,
        title: String,
        note: String,
        awaiting: Int? = null,
    ) {
        updateJournal {
            recordStep(
                it,
                item.obj.uri.value,
                awaitingStep(capabilityId, title, clock.now(), note, awaiting),
            )
        }
    }

    /**
     * Запись очереди ушла — и ждущий её шаг узнаёт, чем всё кончилось (#1336, #1344).
     *
     * Ждущий шаг «‹действие› · ждёт телефона» ложится на диск и переживает перезапуск, а
     * поправить его умела ровно одна дорога — правда про стук. Ни забор телефоном, ни уборка
     * очереди по сроку журнала не касались: через двое суток человек читал «ждёт телефона»,
     * шёл на телефон и находил пустоту, а почему — не сказано нигде (PC3).
     *
     * Шов один на обе дороги, потому что вопрос у человека один: «что стало с моей просьбой».
     * Отличается ответ: телефон забрал — просьба уехала; очередь забыла — она никуда не
     * уедет, и об этом честнее сказать, чем звать за тем, чего нет.
     *
     * Исход, вернувшийся с телефона, кладётся поверх обычным порядком ([onExecutionResult]):
     * забор — не конец работы, а её начало на той стороне.
     */
    fun outboxEntryGone(id: Int, taken: Boolean) {
        updateJournal { entries ->
            entries.fold(entries) { sofar, entry ->
                val last = entry.steps.lastOrNull()
                if (last == null || last.outcome != StepOutcome.AWAITING || last.awaiting != id) {
                    sofar
                } else {
                    recordStep(
                        sofar,
                        entry.path,
                        if (taken) {
                            awaitingStep(last.capabilityId, last.title, clock.now(), PHONE_TOOK_IT, id)
                        } else {
                            JournalStep(
                                last.capabilityId,
                                last.title,
                                clock.now(),
                                StepOutcome.FAILED,
                                QUEUE_FORGOT_IT,
                            )
                        },
                    )
                }
            }
        }
    }

    private fun titleOf(id: String, item: InboxItem): String =
        runCatching { registry.byId(com.point.core.model.CapabilityId(id)).label(item.obj.state) }
            .getOrDefault(id)

    /**
     * Журнал ложится на диск, только когда в нём что-то изменилось (#1108).
     *
     * Запись здесь недешёвая: [FileJournalStore] кодирует весь журнал целиком — сорок
     * объектов вместе со знанием каждого, — пишет рядом и переезжает на место. Звать её на
     * «ничего не изменилось» значит платить эту цену за пустоту, а пустота приходит часто:
     * телефон, ожидающий слова компьютера, сам заглядывает в его очередь раз в несколько
     * секунд, и каждый такой кадр доходит сюда через [heard] и [phoneSpokeLate].
     *
     * Проверяется здесь, а не у одного зовущего: диск не должен зависеть от того, какой
     * именно записи не нашлось.
     */
    @Synchronized
    private fun updateJournal(transform: (List<JournalEntry>) -> List<JournalEntry>) {
        val next = transform(_journal.value)
        if (next == _journal.value) return
        _journal.value = next
        runCatching { journalStore?.save(next) }
    }

    fun copyClipboardAgain() {
        _clipboardText.value?.let { runCatching { clipboard.copy(it) } }
    }

    fun forget(entry: JournalEntry) {
        val file = java.io.File(entry.path)
        if (entry.source != ObjectSource.DROPPED) runCatching { file.delete() }
        _items.update { list -> list.filterNot { it.obj.uri.value == entry.path } }
        updateJournal { it.filterNot { e -> e.path == entry.path } }
    }

    /**
     * Убрать всё, что Point помнит здесь, и сказать сколько (#1081).
     *
     * Прежде «Убрать прямо сейчас» трогало только файлы старше суток и молчало: человек
     * нажимал кнопку, на экране не менялось ничего, а на диске оставалось всё, что он
     * назвал бы памятью Point. Перетащенный мышью файл не трогается никогда — он не наш.
     */
    fun forgetEverything(wipeFiles: () -> Long): Int {
        val kept = _journal.value.size
        val freed = runCatching { wipeFiles() }.getOrDefault(0L)
        _items.value = emptyList()
        _clipboardText.value = null
        updateJournal { emptyList() }
        _message.value = com.point.core.flow.forgottenText(
            com.point.core.flow.HistoryFootprint(kept, freed),
        )
        return kept
    }

    fun clearClipboard() {
        _clipboardText.value = null
    }

    fun dismissMessage() {
        _message.value = null
    }
}

/**
 * Принесённые файлы становятся объектами: пачка — одним объектом-коллекцией с детьми, как на
 * телефоне (#1099), одиночный файл — собой.
 *
 * Правило живёт здесь, а не в обработчике броска: окно исполняет его тем же вызовом, каким
 * проверяет тест. Рождение объекта читает файл — у PDF весь — и потому идёт не потоком окна
 * (#995).
 */
fun DesktopState.receiveFiles(inbox: Inbox, paths: List<String>, source: ObjectSource) {
    if (paths.size > 1) {
        receive(source) { inbox.addFiles(paths) }
    } else {
        paths.forEach { path -> receive(source) { inbox.addFile(path) } }
    }
}

/**
 * Что компьютер честно говорит про работу, которую делает телефон (#785).
 *
 * Прежде здесь стояло обещание «просьба подождёт в его почте и выполнится, когда вы
 * откроете Point на телефоне». Не выполнялась никогда: телефон стирал её `Mailbox.drain`
 * при первом же своём обращении к серверу. Обещание было хуже отсутствия действия —
 * человек ждал результата, которого никто не собирался делать.
 */
val PHONE_DOES_NOT_RUN_REQUESTS: String get() = tr("телефон пока не выполняет просьбы с компьютера")

/**
 * Сколько живёт на экране плашка сообщения (#1108).
 *
 * Число названо здесь, рядом со сроком досмотра, а не набрано в окне: эти двое обязаны
 * знать друг о друге. Пока они не знали, строка «ждёт телефона» гасла за пять секунд до
 * того, как компьютер узнавал правду, и правда появлялась в пустоте — сама по себе, без
 * того, что она поправляет.
 */
const val MESSAGE_LIVES_MS = 15_000L

/**
 * Сколько компьютер ждёт телефона после стука, прежде чем сказать правду (#1108).
 *
 * Проснувшийся Point идёт за просьбой сразу, как услышал стук: письмо от почты, ответ
 * телефона и следующий заход компьютера в почтовый ящик — это секунды. Срок взят с
 * запасом на медленную сеть, но он конечный: «ждёт телефона» без конца — то самое молчание,
 * из-за которого человек считал, что просьба вот-вот случится. И он короче жизни плашки:
 * правда встаёт на место строки «ждёт телефона», пока та ещё на экране.
 *
 * Живым прогоном число не мерено, и ошибиться оно может в обе стороны. Цена ошибки здесь
 * поэтому и ограничена: срок решает, когда перестать молчать, а не что останется в «ПУТЬ».
 * Телефон, заговоривший позже, сам отменяет сказанное про свой сон — на обеих дорогах
 * одинаково (`DesktopState.phoneSpokeLate`).
 */
const val PHONE_WAKES_WITHIN_MS = 12_000L

/**
 * Чего ждёт шаг, ушедший к телефону, — одним словом на обе дороги (#1108).
 *
 * И просьба о работе, и уехавший объект пишут в «ПУТЬ» одно и то же ожидание, потому что
 * ждут они одного и того же. Дальше эту строку сменяет правда про стук — ту же самую,
 * одну, а не вторую рядом.
 */
val WAITS_FOR_PHONE: String get() = tr("ждёт телефона")

/**
 * Телефон пришёл и забрал просьбу (#1336).
 *
 * Шаг всё ещё ждёт — исхода работы у него нет, и он придёт с телефона ([onExecutionResult]).
 * Но ждёт он уже другого: не того, что человек откроет Point, а того, что телефон доделает.
 */
val PHONE_TOOK_IT: String get() = tr("телефон забрал")

/**
 * Очередь забыла просьбу по сроку (#1344, #1317).
 *
 * Это исход, а не ожидание: объекта в очереди больше нет, и звать за ним человека нельзя.
 * Сказать, что просьба не уехала, честнее, чем оставить «ждёт телефона» звать за пустотой.
 */
val QUEUE_FORGOT_IT: String get() = tr("не уехало — просьба пролежала сутки и убрана")

/** Через сколько компьютер стучит второй раз, если телефон так и не пришёл (#1400). */
const val SECOND_KNOCK_AFTER_MS = 120_000L

/**
 * Телефон стука не слышит вовсе (#1400): на нём нет сервисов Google, или Point с переустановки
 * не открывали. Ждать и стучать снова тут бесполезно — честнее сразу сказать, что просьба
 * дождётся, когда человек откроет Point сам.
 */
val PHONE_IS_DEAF: String get() = tr("Этот телефон не слышит стука — откройте Point на телефоне и заберите объект")

/** То же самое строкой журнала. */
val PHONE_IS_DEAF_NOTE: String get() = tr("телефон не слышит стука")

/** Телефон не проснулся: сказать это честно лучше, чем ждать за человека (#1108). */
val PHONE_DID_NOT_WAKE: String get() = tr("Телефон не проснулся — откройте Point на телефоне и заберите объект")

/** То же самое строкой журнала: шаг всё ещё ждёт, но названо, чего именно он ждёт. */
val PHONE_DID_NOT_WAKE_NOTE: String get() = tr("телефон не проснулся")

/**
 * Постучать не вышло: письма не взяли — и про сам телефон компьютер не знает ничего (#1108).
 *
 * Ни ключа у сервера, ни адреса у телефона, ни сети у компьютера — исход для человека один
 * и тот же, а вот причина другая, и называть её сном телефона нельзя: это утверждение о
 * телефоне, которого компьютер не делал.
 */
val COULD_NOT_KNOCK: String get() = tr("Не удалось постучать в телефон — откройте Point на телефоне и заберите объект")

/** То же самое строкой журнала. */
val COULD_NOT_KNOCK_NOTE: String get() = tr("не удалось постучать")

/**
 * Телефон заговорил позже, чем компьютер его ждал (#1108).
 *
 * Срок досмотра — не знание о телефоне, а решение, когда перестать молчать. Телефон,
 * пришедший на секунду позже него, делает сказанное про его сон неправдой — и на место
 * сказанного встаёт то, что случилось. Названо ровно известное: телефон заговорил с
 * компьютером. Забрал ли он объект и сделал ли просьбу, компьютер отсюда не видит и не
 * обещает — это скажет исход работы, когда вернётся с телефона.
 */
val PHONE_SPOKE_LATE: String get() = tr("Телефон отозвался — позже, чем компьютер его ждал")

/** То же самое строкой журнала. */
val PHONE_SPOKE_LATE_NOTE: String get() = tr("телефон отозвался позже")

/**
 * Исходы стука одним набором (#1108).
 *
 * По ним компьютер и находит сказанное, когда телефон приходит позже срока: правится ровно
 * то, что он сам написал, а чужие слова в «ПУТЬ» и на плашке не трогаются.
 */
private val KNOCK_VERDICT_NOTES = setOf(PHONE_DID_NOT_WAKE_NOTE, COULD_NOT_KNOCK_NOTE, PHONE_IS_DEAF_NOTE)

private val KNOCK_VERDICTS = setOf(PHONE_DID_NOT_WAKE, COULD_NOT_KNOCK, PHONE_IS_DEAF)
