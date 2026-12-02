package com.point.core.flow

import com.point.core.model.ObjectKind
import com.point.core.model.PointObject
import com.point.core.model.tr

/** Shared model-first image reader for existing network Office actions. */
class VisionOfficeReader(
    private val providers:List<LlmClient>,
    private val rasterReader:DocumentRasterReader,
    private val cropper:EvidenceCropper,
    private val store:ObjectStore,
    private val known:CurrentKnowledge,
    private val privacy:CloudPrivacySettings?=null,
) {
    internal data class Read(val page:SpatialDocument,val result:VisionPageResult,val original:OriginalPage?)
    internal sealed interface Outcome {
        data class Ready(val read:Read):Outcome
        data class Refused(val reason:String):Outcome
        data object Unavailable:Outcome
    }
    internal suspend fun read(input:PointObject):Outcome {
        if(input.state.kind!=ObjectKind.IMAGE)return Outcome.Unavailable
        val level=privacy?.level()
        if(level==PrivacyLevel.DEVICE_ONLY)return Outcome.Refused(chainClosedBy(level))
        val raster=rasterReader.read(input.uri.value)?:return Outcome.Unavailable
        val raw=known.layerOf(input)?.takeIf{it.transform?.rotationDegrees in listOf(null,0)}
        reportStage(tr("Читаю документ по областям"))
        val result=VisionPageReader(providers,cropper,store,privacy).read(input,raster.rawWidth,raster.rawHeight,raw)
            ?:return if(level==PrivacyLevel.NO_TRAINING)Outcome.Refused(chainClosedBy(level))else Outcome.Unavailable
        if(result.layer.atoms.isEmpty())return Outcome.Refused(tr("Модель не смогла прочитать документ по областям"))
        val page=reconstructedSpatialDocument(result.layer,raster)
            ?:return Outcome.Refused(tr("Не удалось восстановить расположение текста"))
        return Outcome.Ready(Read(page.copy(graphics=result.graphics),result,originalPage(input.uri.value)))
    }
}
internal fun VisionOfficeReader.Read.metadata():Map<String,String> = mapOf(
    "document.reconstruction" to "draft",
    "document.reading" to "vision-regions",
    "document.original" to if(original!=null)"attached" else "unavailable",
    "document.vision.regions" to (result.read.toString()+"/"+result.total),
    "document.vision.corroborated" to result.corroborated.toString(),
    "document.vision.lines" to result.layer.atoms.size.toString(),
    "document.vision.review" to result.review.size.toString(),
    "document.vision.calls" to result.calls.toString(),
    "document.graphics.regions" to result.graphics.size.toString(),
    "document.graphics.reference" to if(original!=null&&result.graphics.isNotEmpty())"separate-source-layer" else "unavailable",
)
