package com.point.core.flow

import com.point.core.model.CapabilityId

import com.point.core.model.tr
fun cloudDestination(
    capabilityId: CapabilityId,

    aiService: String? = null,
): String = when (capabilityId.value) {
    "drop-link" ->
        tr("Файл уедет на сервер Point и сутки будет открыт любому, у кого есть ссылка. " +
            "Потом ссылка перестанет работать.")

    "ocr", "ocr-cloud" ->
        tr("Снимок уйдёт в допустимые сервисы распознавания и вернётся текстом. Согласие на облако запомнится.")

    // MODELS is a remembered permission for the permitted chain, not a grant to one provider.
    // Name the possible path and explicitly disclose fallback and persistence.
    else -> if (aiService == POINT_AI_SERVICE_ID) {
        tr("Объект уйдёт через Point или в другие допустимые сервисы, вернётся результатом. Согласие на облако запомнится.")
    } else if (aiService != null) {
        tr("Объект уйдёт к {0} или другим допустимым сервисам, вернётся результатом. Согласие на облако запомнится.", aiService)
    } else {
        tr("Объект уйдёт на чужой сервер или другие допустимые серверы, вернётся результатом. Согласие на облако запомнится.")
    }
}

fun cloudScopeOf(capabilityId: CapabilityId): CloudScope = when (capabilityId.value) {
    "drop-link" -> CloudScope.PUBLIC_LINK
    else -> CloudScope.MODELS
}

fun cloudAskTitle(scope: CloudScope): String = when (scope) {
    CloudScope.PUBLIC_LINK -> tr("Выложить файл по ссылке?")
    CloudScope.MODELS -> tr("Отправить в облако?")
}

fun cloudAskConfirm(scope: CloudScope): String = when (scope) {
    CloudScope.PUBLIC_LINK -> tr("Выложить")
    CloudScope.MODELS -> tr("Разрешить")
}
