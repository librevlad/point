package com.point.core.flow

import com.point.core.model.PointObject

fun continuesObject(before: PointObject, after: PointObject): Boolean = before.uri == after.uri

/**
 * Ключи-ссылки на пересчитываемые слои (OCR) и курсор чтения «Понять»: не прочтения,
 * всегда обновляются свежим значением. Общая конвенция знания — одна для всех поверхностей.
 */
val REFRESHABLE_KNOWLEDGE: Set<String> = setOf(
    META_OCR_TEXT_REF, META_OCR_ATOMS_REF, META_READ_CHARS, META_READ_TOTAL_CHARS,

    // Границы страниц принадлежат тому прочтению, рядом с которым легли (#1014): новый текст
    // приносит свои границы, а прежние, ушедшие в «или», указывали бы в чужой текст.
    META_OCR_TEXT_PAGES,

    // Пометка «доехало не целиком» — о том тексте, с которым приехала (#1014): новый обрезок
    // приносит свою длину, а прежняя в «или» оговаривала бы текст, которого здесь уже нет.
    META_OCR_TEXT_CUT,

    // Счёт просмотренных страниц — о том прочтении, рядом с которым лёг (карточка «Не отвечать
    // «Ничего не нашлось» по скану, прочитанному не целиком»): дочитанный документ приносит
    // счёт шире прежнего, и прежний в «или» спорил бы с текстом, которого уже нет.
    META_OCR_TEXT_COVERAGE,

    // Порядок страниц набора — расположение, заданное человеком, а не прочтение (#1207):
    // новая перестановка заменяет прежнюю, а не уходит с ней в спор.
    META_COLLECTION_ORDER,
)

/**
 * Сила прочтения (#1242).
 *
 * Прочтений у одного снимка бывает несколько, и они не равны: «Прочитать сильнее» — отдельный
 * дорогой путь, за который человек заплатил ожиданием и согласием отправить снимок наружу.
 * Ложится оно ключом-ссылкой ([REFRESHABLE_KNOWLEDGE]), а такой ключ всегда обновлялся свежим
 * значением — и офлайн-чтение, начатое раньше, а дошедшее позже, молча вставало поверх
 * сильного («Не уничтожать конфликтующие результаты молчаливой заменой»).
 *
 * Сравнить двух читателей по имени слияние не может (см. `Actor.kt`), поэтому силу называет
 * сам добывший — здесь, рядом со своим прочтением. У обычного прочтения такой пометки нет
 * вовсе: всё, что было раньше, работает по-прежнему.
 */
const val META_STRENGTH_SUFFIX = ".strength"

/** Прочтение, за которым человек пошёл отдельным действием. */
const val READING_STRONG = "strong"

fun readStrongly(metadata: Map<String, String>, key: String): Boolean =
    metadata[key + META_STRENGTH_SUFFIX] == READING_STRONG

/**
 * Знание без названных ключей — и без пометок при них (#1242).
 *
 * У прочтения есть пометки: сила, расхождение, кто читал. Уносить ключ, оставляя их, нельзя.
 * Осиротевшая `ocr.text.ref.strength` говорит слиянию «здесь прочитано сильнее», а текста
 * при ней нет: первое же прочтение объекта уходит в «или», и у страницы не остаётся текста
 * вовсе. Снять такую пометку потом нечем — аннотация при уже существующем значении не
 * переписывается ([mergeAnnotation]).
 *
 * Пользуются этим все, кто отдаёт знание дальше урезанным: кадр — родителю, журнал —
 * следующему запуску.
 */
fun withoutKnowledge(metadata: Map<String, String>, keys: Set<String>): Map<String, String> =
    metadata.filterKeys { key -> keys.none { it == key || key.startsWith("$it.") } }

fun carryKnowledge(
    known: PointObject,
    produced: PointObject,
    region: String = PhoneNumbers.DEFAULT_REGION,
): PointObject = produced.copy(
    id = known.id,
    state = known.state.features.fold(produced.state) { state, feature -> state.with(feature) },
    metadata = mergeKnowledge(known.metadata, produced.metadata, region = region),
    provenance = maxOf(known.provenance, produced.provenance),
    sourceObjects = produced.sourceObjects.ifEmpty { known.sourceObjects },
    creatorAction = produced.creatorAction ?: known.creatorAction,
)

/**
 * Единственная семантика слияния знания: ей обязаны пользоваться все пути, приносящие знание
 * об объекте — исследование, действие, результат с другого устройства.
 *
 * Новое значение не выбрасывается и не побеждает молча: расхождение остаётся в `.alt`
 * (ADR-0001 §15, RFC §19). Provenance и Evidence не теряются.
 *
 * [refreshable] — ключи, которые не являются прочтениями и всегда обновляются свежим значением
 * (ссылки на пересчитанные слои вроде OCR).
 */
fun mergeKnowledge(
    known: Map<String, String>,
    fresh: Map<String, String>,
    refreshable: Set<String> = emptySet(),
    region: String = PhoneNumbers.DEFAULT_REGION,
): Map<String, String> {
    if (fresh.isEmpty()) return known

    // The text, boundaries and coverage form one reading. A late partial result from a
    // neighbour must not replace a complete local reading or its investigation state.
    val previousCoverage = pageCoverageOf(known)
    val nextCoverage = pageCoverageOf(fresh)
    val previousRef = textRefForTravel(known)
    val nextRef = textRefForTravel(fresh)
    if (previousCoverage?.complete == true && previousRef != null && known[META_OCR_TEXT_CUT] == null &&
        (fresh[META_OCR_TEXT_CUT] != null || (nextRef != null && nextCoverage == null) ||
            nextCoverage?.let { !it.complete || it.total != previousCoverage.total } == true)
    ) {
        val rest = withoutKnowledge(fresh, setOf(META_OCR_TEXT_REF, META_READ_TEXT, investigationKey(KnownCapabilities.IMAGE_TEXT)))
        val merged = mergeKnowledge(known, rest, refreshable, region)
        // A competing reading remains accessible as an alternative, not as the primary text.
        if (nextRef == null || nextRef == previousRef) return merged
        val alternatives = (alternativesOf(merged, META_OCR_TEXT_REF) + nextRef).distinct()
            .filter { it != previousRef }
        return merged + (META_OCR_TEXT_REF + META_ALT_SUFFIX to altValue(alternatives))
    }

    val readings = fresh.filterKeys { key ->
        key !in refreshable && !isAnnotationKey(key) && !isStateKey(key) && !repeatsKnown(known, key, fresh)
    }

    // Человек — высший источник (ADR-0001 §8), и его слово играет по другим правилам:
    // явное исправление РАЗРЕШАЕТ спор (RFC §19), а машинное чтение не смеет ни вытеснить,
    // ни «отремонтировать» подтверждённое человеком значение.
    val humanFresh = readings.filterKeys { humanSaid(fresh, it) }
    val ontoHuman = readings.filterKeys { it !in humanFresh && humanSaid(known, it) }

    // Спор, уже разрешённый самим патчем, заново не открывается (#1052).
    //
    // «Исправить сильнее» сверяет знание по просьбе человека и возвращает исправленное
    // значение вместе с прежним в «или» — то есть прежнее оно видело и решение приняло.
    // Слияние же считало это очередным чтением, оставляло главным прежнее и прятало
    // исправленное в «ещё»: Point отчитывался «Исправлено: 1», а на экране стояло старое.
    val decided = readings.filterKeys {
        it !in humanFresh && it !in ontoHuman && resolvesKnown(known, fresh, it)
    }
    val machine = readings - humanFresh.keys - ontoHuman.keys - decided.keys

    val merged = LinkedHashMap(mergeFacts(known, machine, region))

    // Машинное чтение поверх человеческого слова: остаётся историей, primary не трогается.
    ontoHuman.forEach { (key, value) ->
        val kept = (alternativesOf(merged, key) + value)
            .distinct()
            .filter { normConsensus(it) != normConsensus(merged[key].orEmpty()) }
        if (kept.isNotEmpty()) merged[key + META_ALT_SUFFIX] = altValue(kept)
    }

    // Разрешённый спор: исправленное становится primary, прежнее уходит в «или» тем же
    // путём, каким это делает слово человека.
    decided.forEach { (key, value) ->
        val kept = (alternativesOf(merged, key) + listOfNotNull(merged[key]))
            .distinct()
            .filter { normConsensus(it) != normConsensus(value) }
        if (kept.isEmpty()) merged.remove(key + META_ALT_SUFFIX) else merged[key + META_ALT_SUFFIX] = altValue(kept)
        merged[key] = value
    }

    // Человеческое слово: становится primary, прежнее значение — в историю, спора нет.
    humanFresh.forEach { (key, value) ->
        val was = merged[key]
        val kept = (alternativesOf(merged, key) + listOfNotNull(was))
            .distinct()
            .filter { normConsensus(it) != normConsensus(value) }
        if (kept.isEmpty()) merged.remove(key + META_ALT_SUFFIX) else merged[key + META_ALT_SUFFIX] = altValue(kept)
        merged[key] = value
    }

    // Слово человека и разрешённый спор меняют факт мимо слияния фактов — принадлежность
    // снимается и за ними (#1176): «Исправить значение» оставляло новый номер подписанным
    // прежним хозяином. Свежее «чьё», если его принесли, встанет ниже, среди аннотаций.
    staleBelongings(known, merged).forEach(merged::remove)

    fresh.forEach { (key, value) ->
        when {

            // Позднее слабое прочтение не замещает сильное (#1242). Оно и не пропадает:
            // расхождение остаётся «или» — тем же путём, каким слияние хранит всякое второе
            // прочтение, — а главным остаётся то, за которым человек пошёл сам.
            //
            // Защищать нечего, пока сильного прочтения нет: пометка силы, дошедшая до объекта
            // без своего текста, не смеет отправить в «или» первое же его прочтение и оставить
            // страницу вовсе без текста.
            key in refreshable && merged[key] != null && readStrongly(merged, key) && !readStrongly(fresh, key) -> {
                val kept = (alternativesOf(merged, key) + value)
                    .distinct()
                    .filter { it != merged[key] }
                if (kept.isNotEmpty()) merged[key + META_ALT_SUFFIX] = altValue(kept)
            }

            key in refreshable -> merged[key] = value

            isStateKey(key) -> merged[key] = keptState(merged[key], value)

            isAnnotationKey(key) -> mergeAnnotation(merged, key, value)
        }
    }
    // A new local reading has its own boundaries. A truncation marker belonged to the old
    // payload and must not keep a completed document permanently in "finish reading".
    if (META_OCR_TEXT_REF in refreshable && nextRef != null && nextCoverage != null &&
        merged[META_OCR_TEXT_REF] == nextRef && META_OCR_TEXT_CUT !in fresh
    ) {
        merged.remove(META_OCR_TEXT_CUT)
    }
    return withPhoneKnowledge(merged)
}

/**
 * Что библиотека знает о номере сверх самого номера (#801).
 *
 * Раньше Point не знал про телефон ничего, кроме цифр. Теперь у номера видно страну и вид —
 * мобильный он или городской. Это знание, а не украшение: по нему видно, что «+48 22…» с
 * украинского документа — польский городской, а не опечатка.
 *
 * Оператор и город библиотека тоже умеет, но их метаданные тяжёлые и после переноса номера
 * между операторами расходятся с правдой. Их здесь нет намеренно.
 *
 * Страну спрашивают у документа, а не у устройства (#1029), поэтому подсказки здесь и нет:
 * знание о номере на всех устройствах одно и то же.
 */
internal fun withPhoneKnowledge(metadata: Map<String, String>): Map<String, String> {
    val key = META_ENTITY_PHONE
    val value = metadata[key]?.takeIf { it.isNotBlank() } ?: return metadata
    val country = PhoneNumbers.country(value) ?: return metadata
    val out = LinkedHashMap(metadata)
    out["$key.country"] = country
    PhoneNumbers.kind(value)?.let { out["$key.kind"] = it }
    return out
}

/**
 * Ответ «нашли» не отменяется чужим «не нашли» (ADR-0001 §9, §20).
 *
 * У другого устройства другой набор способностей: компьютер разбирает текст своими
 * правилами и адреса не находит вовсе. Его «смотрели — не нашлось» приезжало поверх
 * найденного телефоном и стирало ответ на вопрос, который давно отвечен. «Не смотрели» и
 * «не нашли» — разные вещи, и ни одна из них не сильнее находки.
 */
private fun keptState(known: String?, fresh: String): String {
    val was = InvestigationState.entries.firstOrNull { it.wire == known }
    val now = InvestigationState.entries.firstOrNull { it.wire == fresh }
    val forgets = now == InvestigationState.NOT_FOUND || now == InvestigationState.NOT_INVESTIGATED
    return if (was == InvestigationState.FOUND && forgets) known!! else fresh
}

private fun humanSaid(metadata: Map<String, String>, key: String): Boolean =
    com.point.core.model.provenanceOf(metadata[key + META_SOURCE_SUFFIX]) ==
        com.point.core.model.Provenance.HUMAN

private fun repeatsKnown(known: Map<String, String>, key: String, fresh: Map<String, String>): Boolean {
    val was = known[key] ?: return false
    return normConsensus(was) == normConsensus(fresh.getValue(key))
}

private fun mergeAnnotation(target: MutableMap<String, String>, key: String, value: String) {
    val existing = target[key]
    if (existing == null) {
        target[key] = value
        return
    }
    when {

        key.endsWith(META_ALT_SUFFIX) || key.endsWith(META_MORE_SUFFIX) || key.endsWith(META_BLOCKED_SUFFIX) ->
            target[key] = altValue((altLines(existing) + altLines(value)).distinct())

        key.endsWith(META_SOURCE_SUFFIX) ->
            target[key] = maxOf(
                com.point.core.model.provenanceOf(existing),
                com.point.core.model.provenanceOf(value),
            ).wire

        // Одно значение, два исполнителя — не спор, а два пути к одному знанию (#1127).
        // Имена складываются: по ним видно, что вопрос смотрели дважды и ответ сошёлся.
        key.endsWith(META_ACTOR_SUFFIX) ->
            target[key] = actorValue(actorList(existing) + actorList(value))

        // Принадлежность — не прочтение факта, а наблюдение о том, чьё оно сейчас (#1176):
        // свежее наблюдение заменяет прежнее, спора двух принадлежностей не бывает.
        isBelongingKey(key) -> target[key] = value

        key.endsWith(META_EVIDENCE_SUFFIX) -> {
            val was = evidenceClasses(existing)
            val now = evidenceClasses(value)
            if (now.size > was.size) target[key] = value
        }
    }
}

private fun evidenceClasses(value: String): List<String> =
    value.split(',').map(String::trim).filter { it.isNotBlank() }

/**
 * Назвал ли патч прежнее значение своим расхождением (#1052).
 *
 * Это признак решения, а не происхождения: тот, кто кладёт знание, уже видел известное и
 * положил его рядом как «или». Спорить с ним второй раз незачем.
 */
private fun resolvesKnown(known: Map<String, String>, fresh: Map<String, String>, key: String): Boolean {
    val was = known[key]?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val declared = alternativesOf(fresh, key)
    if (declared.isEmpty()) return false
    return declared.any { normConsensus(it) == normConsensus(was) }
}
