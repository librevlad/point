package com.point.core.flow

import com.point.core.model.ActionYield
import com.point.core.model.ActionResult
import com.point.core.model.Findings
import com.point.core.model.PointObject
import com.point.core.model.CapabilityId
import com.point.core.model.Feature
import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import com.point.core.model.tr

/*
 * «Скан», «Скан с цветом» и «Сканировать в PDF» — одни на телефон и компьютер (#1379). Как
 * выпрямить страницу, решает общее зрение страницы (`PageVision`, OpenCV); как прочитать
 * снимок и сохранить ответ — органы каждого устройства.
 */

class ScanCapability : Capability {
    override val id = ID
    override val icon = "scan"
    override val meta = CapabilityMeta(latency = Latency.FAST)

    // Текст бывает и на экране. Только уверенный контур листа поднимает «Скан»;
    // без него действие остаётся доступным на обычном месте.
    override fun priority(state: ObjectState) = if (state.has(Feature.HAS_PAGE_CONTOUR)) READ_PAGE_PRIORITY else meta.priority
    override fun label(state: ObjectState) = tr("Скан")
    override fun accepts(state: ObjectState) = state.kind == ObjectKind.IMAGE
    override fun produces(state: ObjectState) = ObjectState(ObjectKind.IMAGE)

    override fun yields(state: ObjectState) =
        ActionYield.New(ObjectKind.IMAGE, tr("чёрно-белую страницу"))

    companion object {
        val ID = CapabilityId("scan")
        private const val READ_PAGE_PRIORITY = 14
    }
}

/** Local, background-only evidence for ranking; it never creates a new object. */
class PageContourCapability : Capability {
    override val id = ID
    override val icon = ""
    // A ranking-only finding opens no new bubbles, so do not declare mayYield: the
    // slow-wave discovery filter would otherwise skip this question entirely.
    override val meta = CapabilityMeta(investigation = true, latency = Latency.SLOW, localOnly = true)
    override fun label(state: ObjectState) = ""
    override fun accepts(state: ObjectState) =
        state.kind == ObjectKind.IMAGE && !state.has(Feature.HAS_PAGE_CONTOUR)
    override fun produces(state: ObjectState) = state
    companion object { val ID = CapabilityId("page-contour") }
}

class PageContourRealizer(private val detect: suspend (String) -> Boolean) : Realizer {
    override val capabilityId = PageContourCapability.ID
    override fun accepts(state: ObjectState) = PageContourCapability().accepts(state)
    override suspend fun perform(input: PointObject, amendment: String?): ActionResult =
        investigated {
            reportStage(tr("Ищу страницу на снимке"))
            Findings(features = if (detect(input.uri.value)) setOf(Feature.HAS_PAGE_CONTOUR) else emptySet())
        }
}

class ScanPlusCapability : Capability {
    override val id = ID
    override val icon = "scan"
    override val meta = CapabilityMeta(latency = Latency.SLOW)

    override fun label(state: ObjectState) = tr("Скан с цветом")
    override fun accepts(state: ObjectState) = state.kind == ObjectKind.IMAGE
    override fun produces(state: ObjectState) = ObjectState(ObjectKind.IMAGE)

    override fun yields(state: ObjectState) =
        ActionYield.New(ObjectKind.IMAGE, tr("картинку · дольше, зато на устройстве"))

    companion object { val ID = CapabilityId("scan-plus") }
}

class ScanPdfCapability : Capability {
    override val id = ID
    override val icon = "scan"

    override val meta = CapabilityMeta(latency = Latency.FAST)
    override fun label(state: ObjectState) = tr("Сканировать в PDF")
    override fun accepts(state: ObjectState) = state.kind == ObjectKind.COLLECTION
    override fun produces(state: ObjectState) = ObjectState(ObjectKind.PDF)

    companion object { val ID = CapabilityId("scan-pdf") }
}
