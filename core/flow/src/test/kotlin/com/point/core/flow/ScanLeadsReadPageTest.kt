package com.point.core.flow

import com.point.core.model.Feature
import com.point.core.model.ObjectKind
import com.point.core.model.ObjectState
import com.point.core.model.ActionResult
import com.point.core.model.PointObject
import com.point.core.model.ScratchRef
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.point.core.model.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * У прочитанного снимка бумаги «Скан» — первое превращение (#1044, замер 23.10.2026): на
 * корпусе владельца он прятался за «Показать ещё», под «Улучшить фото» и «Убрать фон».
 */
class ScanLeadsReadPageTest {

    private val makes = listOf(EnhancePhotoCapability(), ScanCapability(), CleanMetadataCapability())

    private fun order(state: ObjectState) = makes.sortedWith(byIntentThenPriority(state, intent = null)).map { it.id }

    @Test
    fun `лист с найденным контуром — скан впереди улучшения`() {
        val read = order(ObjectState(ObjectKind.IMAGE, features = setOf(Feature.HAS_TEXT, Feature.HAS_PAGE_CONTOUR)))
        assertTrue(read.toString(), read.indexOf(ScanCapability.ID) < read.indexOf(EnhancePhotoCapability.ID))
    }

    @Test
    fun `скриншот с текстом без контура — скан на обычном месте`() {
        val read = order(ObjectState(ObjectKind.IMAGE, features = setOf(Feature.HAS_TEXT)))
        assertTrue(read.toString(), read.indexOf(ScanCapability.ID) > read.indexOf(EnhancePhotoCapability.ID))
        assertTrue(read.contains(ScanCapability.ID))
    }

    @Test
    fun `лист без распознанного текста — контур достаточен`() {
        val read = order(ObjectState(ObjectKind.IMAGE, features = setOf(Feature.HAS_PAGE_CONTOUR)))
        assertTrue(read.toString(), read.indexOf(ScanCapability.ID) < read.indexOf(EnhancePhotoCapability.ID))
    }

    @Test
    fun `снимок без текста — скан на своём обычном месте`() {
        val photo = order(ObjectState(ObjectKind.IMAGE))
        assertTrue(photo.toString(), photo.indexOf(ScanCapability.ID) > photo.indexOf(EnhancePhotoCapability.ID))
    }

    @Test
    fun `фоновое исследование передает только подтвержденный контур`() = runBlocking {
        val capability = PageContourCapability()
        val photo = PointObject("test-photo", "image/png", ScratchRef("synthetic.png"), ObjectState(ObjectKind.IMAGE))
        assertTrue(capability.meta.investigation)
        assertTrue(capability.meta.localOnly)
        assertTrue(capability.accepts(photo.state))
        assertFalse(capability.accepts(ObjectState(ObjectKind.TEXT)))
        assertFalse(capability.accepts(photo.state.with(Feature.HAS_PAGE_CONTOUR)))
        val positive = PageContourRealizer { path -> path == "synthetic.png" }.perform(photo, null) as ActionResult.Done
        val negative = PageContourRealizer { false }.perform(photo, null) as ActionResult.Done
        assertTrue(Feature.HAS_PAGE_CONTOUR in positive.findings!!.features)
        assertFalse(Feature.HAS_PAGE_CONTOUR in negative.findings!!.features)
        assertTrue(positive.findings!!.objects.isEmpty())
    }
    @Test
    fun `page contour reports its localized stage before detection`() = runBlocking {
        val photo = PointObject("fixture", "image/png", ScratchRef("synthetic.png"), ObjectState(ObjectKind.IMAGE))
        val stages = mutableListOf<String>()
        val result = withContext(ActionProgress { stages.add(it) }) {
            PageContourRealizer {
                assertEquals(listOf(tr("Ищу страницу на снимке")), stages)
                false
            }.perform(photo, null)
        }
        assertTrue(result is ActionResult.Done)
        assertEquals(1, stages.size)
    }
}
