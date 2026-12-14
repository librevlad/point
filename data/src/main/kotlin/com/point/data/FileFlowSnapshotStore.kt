package com.point.data

import com.point.core.flow.FlowSnapshotStore
import com.point.core.model.FlowSnapshotFrame
import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import com.point.core.model.PointObject
import com.point.core.model.Relation
import com.point.core.model.RelationType
import com.point.core.model.ScratchRef
import com.point.core.model.ValueRef
import com.point.core.model.isFileBacked
import com.point.core.model.provenanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton
import java.io.File

/**
 * Снимок разбора пишется целиком или не пишется вовсе (#1116).
 *
 * Прежде каждое сохранение писало прямо поверх прежнего файла. Два сохранения, попавшие друг
 * на друга, оставляли склейку двух версий — валидную запись и хвост старой, длиннее новой.
 * Такой файл не читается, и разбор человека терялся молча при следующем запуске.
 *
 * Две границы, обе на месте записи: очередь (одно сохранение за раз) и подмена целиком
 * (пишем рядом, переименовываем поверх). Второй машины состояний для этого не нужно.
 */
@Singleton
class FileFlowSnapshotStore @Inject constructor(
    @com.point.data.di.FlowSnapshotFile private val file: File,
) : FlowSnapshotStore {

    private val writing = kotlinx.coroutines.sync.Mutex()

    override suspend fun save(frames: List<FlowSnapshotFrame>): Unit = withContext(Dispatchers.IO) {
        writing.withLock { runCatching { writeWhole(json(frames)) } }
        Unit
    }

    private fun json(frames: List<FlowSnapshotFrame>): String {
        val array = JSONArray()
        frames.forEach { f ->
            array.put(
                JSONObject()
                    .put("id", f.id)
                    .put("kind", f.kind.name)
                    .put("mime", f.mime)
                    .put("ref", f.ref)
                    .put("metadata", JSONObject(f.metadata))
                    .put("via", f.viaCapabilityId ?: JSONObject.NULL)
                    .put("viaTitle", f.viaTitle ?: JSONObject.NULL)
                    .put("found", JSONArray().also { arr -> f.found.forEach { arr.put(foundJson(it)) } })
                    .put(
                        "relations",
                        JSONArray().also { arr ->
                            f.relations.forEach {
                                arr.put(
                                    JSONObject()
                                        .put("from", it.fromId)
                                        .put("type", it.type.name)
                                        .put("to", it.toId),
                                )
                            }
                        },
                    )
                    .put("focusRegion", f.focusRegion ?: JSONObject.NULL)
                    .put("focusIds", f.focusIds ?: JSONObject.NULL)
                    .put("interruptedQuestion", f.interruptedQuestion)
                    .put("features", JSONArray(f.features.map { it.name }.sorted())),
            )
        }
        return array.toString()
    }

    /**
     * Записать рядом и подменить целиком: недописанное остаётся черновиком и в дело не идёт.
     */
    private fun writeWhole(text: String) {
        file.parentFile?.mkdirs()
        val draft = File(file.parentFile, file.name + ".writing")
        draft.writeText(text)
        if (!draft.renameTo(file)) {
            // Не все файловые системы переименовывают поверх существующего.
            file.delete()
            if (!draft.renameTo(file)) {
                file.writeText(text)
                draft.delete()
            }
        }
    }

    override suspend fun load(): List<FlowSnapshotFrame> = withContext(Dispatchers.IO) {
        runCatching {
            if (!file.exists()) return@withContext emptyList()
            val array = JSONArray(file.readText())
            buildList {
                for (i in 0 until array.length()) {
                    val o = array.getJSONObject(i)
                    add(
                        FlowSnapshotFrame(
                            id = o.getString("id"),
                            kind = runCatching { ObjectKind.valueOf(o.getString("kind")) }
                                .getOrDefault(ObjectKind.UNKNOWN),
                            mime = o.getString("mime"),
                            ref = o.getString("ref"),
                            metadata = o.optJSONObject("metadata")?.let { m ->
                                m.keys().asSequence().associateWith { m.getString(it) }
                            } ?: emptyMap(),
                            viaCapabilityId = o.optionalText("via"),
                            viaTitle = o.optionalText("viaTitle"),

                            found = o.optJSONArray("found")?.let(::foundOf).orEmpty(),
                            relations = o.optJSONArray("relations")?.let(::relationsOf).orEmpty(),
                            focusRegion = o.optionalText("focusRegion"),
                            focusIds = o.optionalText("focusIds"),
                            interruptedQuestion = o.optBoolean("interruptedQuestion", false),
                            features = o.optJSONArray("features")?.let { a ->
                                (0 until a.length()).mapNotNull { i ->
                                    runCatching { com.point.core.model.Feature.valueOf(a.getString(i)) }.getOrNull()
                                }.toSet()
                            }.orEmpty(),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    override suspend fun clear(): Unit = withContext(Dispatchers.IO) {
        writing.withLock {
            runCatching { file.delete() }
            runCatching { File(file.parentFile, file.name + ".writing").delete() }
        }
    }

    private fun JSONObject.optionalText(key: String): String? =
        if (isNull(key)) null else optString(key).ifBlank { null }

    private fun foundJson(obj: PointObject) = JSONObject()
        .put("id", obj.id)
        .put("kind", obj.state.kind.name)
        .put("mime", obj.mime)
        .put("ref", obj.uri.value)
        .put("metadata", JSONObject(obj.metadata))
        .put("provenance", obj.provenance.wire)
        .put("sources", JSONArray(obj.sourceObjects))
        .put("creator", obj.creatorAction ?: JSONObject.NULL)

    /**
     * Найденный объект восстанавливается целиком: знание, происхождение, связь с источником.
     * File-backed объект с умершим payload остаётся value-backed — semantic knowledge
     * переживает удаление payload (ADR-0001 §20).
     */
    private fun foundOf(array: JSONArray): List<PointObject> = buildList {
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
            val kind = ObjectKind.valueOf(o.optString("kind").ifBlank { ObjectKind.UNKNOWN.name })
            val ref = o.optString("ref")
            add(
                PointObject(
                    id = id,
                    mime = o.optString("mime").ifBlank { "text/plain" },
                    uri = if (kind.isFileBacked && File(ref).isFile) ScratchRef(ref) else ValueRef(ref),
                    state = ObjectState(kind),
                    metadata = o.optJSONObject("metadata")?.let { m ->
                        m.keys().asSequence().associateWith { m.getString(it) }
                    } ?: emptyMap(),
                    provenance = provenanceOf(o.optString("provenance").ifBlank { null }),
                    sourceObjects = o.optJSONArray("sources")?.let { s ->
                        (0 until s.length()).map { s.getString(it) }
                    } ?: emptyList(),
                    creatorAction = o.optString("creator").ifBlank { null },
                ),
            )
        }
    }

    private fun relationsOf(array: JSONArray): List<Relation> = buildList {
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val from = o.optString("from").takeIf { it.isNotBlank() } ?: continue
            val to = o.optString("to").takeIf { it.isNotBlank() } ?: continue
            val type = o.optString("type").takeIf { it.isNotBlank() } ?: continue
            add(Relation(from, RelationType(type), to))
        }
    }
}
