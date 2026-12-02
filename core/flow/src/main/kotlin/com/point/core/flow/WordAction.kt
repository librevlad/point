package com.point.core.flow

import com.point.core.model.ActionResult
import com.point.core.model.ActionYield
import com.point.core.model.CapabilityId
import com.point.core.model.Intent
import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import com.point.core.model.PointObject
import com.point.core.model.ResultObject
import com.point.core.model.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun toParagraphs(text: String): List<String> =
    text.replace("\r\n", "\n").replace("\r", "\n").split("\n")

class WordCapability() : Capability {
    override val id = ID
    override val icon = "office"

    override val meta = CapabilityMeta(latency = Latency.SLOW)
    override fun label(state: ObjectState) = tr("В Word")
    override fun accepts(state: ObjectState) =
        state.kind == ObjectKind.PDF || state.kind == ObjectKind.TEXT || state.kind == ObjectKind.IMAGE
    override fun produces(state: ObjectState) = ObjectState(ObjectKind.OFFICE)

    override fun yields(state: ObjectState) = ActionYield.New(ObjectKind.OFFICE, tr("документ Word"))
    override fun intents(state: ObjectState) = setOf(Intent.PREPARE)

    companion object { val ID = CapabilityId("word") }
}

class WordRealizer(
    private val known: CurrentKnowledge,
    private val docx: DocxWriter,
    private val recognizer: TextRecognizer,
) : Realizer {
    override val capabilityId = WordCapability.ID

    override suspend fun perform(input: PointObject, amendment: String?): ActionResult =
        withContext(Dispatchers.IO) {
            runCatching {

                // Документ собирается из того, что Point уже знает (#1031, #1138): прежде
                // кадр читался заново, и в документ уезжало прочтение хуже того, которое
                // лежало в графе, — с искажёнными цифрами.
                val photo = input.state.kind == ObjectKind.IMAGE
                var layer = if (photo) known.layerOf(input) else null
                val text = known.textOf(input) ?: layer?.text?.takeIf { it.isNotBlank() } ?: when (input.state.kind) {
                    ObjectKind.IMAGE -> {
                        reportStage(tr("Распознаю текст на фото"))
                        layer = (recognizer as? AtomRecognizer)?.read(input)
                        layer?.text ?: recognizer.recognize(input)
                    }
                    else -> ""
                }
                // Негодный файл называет свою причину, а не гадает про скан (#994, #1101): у
                // обломка PDF текста нет не потому, что это снимок страниц, и совет «сначала
                // распознайте» звал к двери, которой у него уже нет. Слова — те же, что у метки
                // на экране; сорвавшаяся попытка (`saidFailureIsFatal` — «нет») их не даёт.
                val unfit = GraphState(input).unusableReason()?.takeIf(::saidFailureIsFatal)
                when {
                    text.isNotBlank() -> {
                        reportStage(tr("Собираю документ"))
                        val layout = layer?.let(::reconstructPhotoLayout).orEmpty()
                        // A better known reading must not be replaced by a weaker positional layer.
                        val sameReading = layer?.text?.filterNot(Char::isWhitespace) == text.filterNot(Char::isWhitespace)
                        val original = if (photo) originalPage(input.uri.value) else null
                        val blocks = if (layout.isNotEmpty() && sameReading) layout
                            else toParagraphs(text).map { ReplicaBlock(listOf(ReplicaLine(it))) }
                        val ref = if (photo) docx.writeReplica(blocks, original) else docx.write(toParagraphs(text))
                        ActionResult.Success(
                            ResultObject(ObjectKind.OFFICE, DOCX_MIME, ref, buildMap {
                                put("op", "to-word")
                                if (photo) {
                                    put("document.reconstruction", "draft")
                                    put("document.geometry", if (layout.isNotEmpty() && sameReading) "observed" else "text-only")
                                    put("document.original", if (original != null) "attached" else "unavailable")
                                }
                            }),
                        )
                    }

                    unfit != null -> ActionResult.Failure(unfit, recoverable = false)

                    else ->
                        ActionResult.Failure(tr("Нет текста (возможно, это скан — сначала распознайте текст)"), recoverable = true)
                }
            }.getOrElse {
                if (it is CancellationException) throw it
                ActionResult.Failure(it.message ?: tr("Не удалось создать документ"), recoverable = true)
            }
        }

    private companion object {
        const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    }
}
