package com.point.core.flow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntityPlausibilityTest {

    private fun phone(v: String) = Entity(EntityType.PHONE, v)
    private fun address(v: String) = Entity(EntityType.ADDRESS, v)
    private fun date(v: String) = Entity(EntityType.DATE_TIME, v)

    private val chatScreen = """
        20451491549395
        TTH
        Добрый день
        Ремкомплекты отправил
        вчера.
        10:00
        Один ремкомплект стоит 320
        грн
        Если вас не затруднит,
        сбросьте разницу на карту.
        4111 1111 1111 1111
        Паринкн Виктор
        300 грн
    """.trimIndent()

    @Test
    fun `обрезок длинного числа не телефон, даже когда длина совпала с телефонной`() {
        val entities = listOf(
            phone("4111 1111 1111"),
            phone("2045149154"),
            phone("+380 67 123 45 67"),
        )

        val kept = plausibleEntities(entities, chatScreen).map { it.value }

        assertEquals(listOf("+380 67 123 45 67"), kept)
    }

    @Test
    fun `отметка времени отличается от даты по форме`() {
        assertTrue(date("11:41").isBareClock())
        assertTrue(date("18:24").isBareClock())
        assertTrue(date("9:05").isBareClock())
        assertTrue(date("09:00").isBareClock())
        assertTrue(date("7:30 PM").isBareClock())

        assertFalse(date("30.03").isBareClock())
        assertFalse(date("01.04.2026").isBareClock())
        assertFalse(date("завтра о 09:00").isBareClock())
        assertFalse(date("вт, 21 июл.").isBareClock())
        assertFalse(phone("11:41").isBareClock())
    }

    @Test
    fun `голое время суток остаётся сущностью`() {
        val entities = listOf(date("11:41"), date("30.03"))

        assertEquals(listOf("11:41", "30.03"), plausibleEntities(entities, "").map { it.value })
    }

    @Test
    fun `real phones pass, waybill fragments and over-long digit runs are rejected`() {
        assertTrue(phone("+380 67 123 45 67").isPlausible())
        assertTrue(phone("0671234567").isPlausible())
        assertTrue(phone("+7 999 123-45-67").isPlausible())
        assertFalse(phone("4507 1234").isPlausible())
        assertFalse(phone("20450712345678").isPlausible())
    }

    @Test
    fun `real addresses pass, bare abbreviations are rejected`() {
        assertTrue(address("г. Киев, ул. Крещатик 12").isPlausible())
        assertTrue(address("Москва, Тверская 7").isPlausible())
        assertFalse(address("г.").isPlausible())
        assertFalse(address("ул.").isPlausible())
    }

    @Test
    fun `other entity types are never filtered`() {
        assertTrue(Entity(EntityType.EMAIL, "a@b.c").isPlausible())
        assertTrue(Entity(EntityType.DATE_TIME, "в пятницу").isPlausible())
        assertTrue(Entity(EntityType.PAYMENT_CARD, "4111111111111111").isPlausible())
    }

    @Test
    fun `OCR email requires a plausible public domain without discarding international domains`() {
        fun email(value: String) = Entity(EntityType.EMAIL, value)
        listOf("З@р.рец.страв", "a@b.invalid", "a@localhost", "a@-example.com",
            "a..b@example.com", "a@example.com.", "a @example.com").forEach {
            assertFalse(it, email(it).isPlausibleOcrEmail())
        }
        listOf("info+office@example.com", "name@example.com.ua", "info@пошта.укр").forEach {
            assertTrue(it, email(it).isPlausibleOcrEmail())
        }
        assertTrue(phone("+380671234567").isPlausibleOcrEmail())
    }

    @Test
    fun `OCR noise does not create email features or graph objects`() {
        val input = com.point.core.model.PointObject(
            "scan", "image/png", com.point.core.model.ValueRef("scan.png"),
            com.point.core.model.ObjectState(com.point.core.model.ObjectKind.IMAGE),
        )
        val falseEmail = Entity(EntityType.EMAIL, "З@р.рец.страв")
        val rejected = entityDelta(input, listOf(falseEmail), falseEmail.value, com.point.core.model.Provenance.OCR)
        assertFalse(com.point.core.model.Feature.HAS_EMAIL in rejected.features)
        assertFalse("entity.email" in rejected.metadata)
        assertTrue(rejected.objects.isEmpty())
        val valid = Entity(EntityType.EMAIL, "info@example.com")
        val accepted = entityDelta(input, listOf(falseEmail, valid), valid.value, com.point.core.model.Provenance.OCR)
        assertEquals(valid.value, accepted.metadata["entity.email"])
        assertTrue(com.point.core.model.Feature.HAS_EMAIL in accepted.features)
        assertEquals(1, accepted.objects.size)
    }

    @Test
    fun `OCR text sidecar rejects invalid email without atoms`() {
        val input = com.point.core.model.PointObject(
            "scan", "image/png", com.point.core.model.ValueRef("scan.png"),
            com.point.core.model.ObjectState(com.point.core.model.ObjectKind.IMAGE),
            metadata = mapOf(META_OCR_TEXT_REF to "fixture.txt"),
        )
        val bad = Entity(EntityType.EMAIL, "З@р.рец.страв")
        val rejected = entityDelta(input, listOf(bad), bad.value)
        assertFalse(com.point.core.model.Feature.HAS_EMAIL in rejected.features)
        assertFalse("entity.email" in rejected.metadata)
        assertTrue(rejected.objects.isEmpty())
    }

    @Test
    fun `stored OCR email is validated but manual address is preserved`() = kotlinx.coroutines.runBlocking {
        val bad = "З@р.рец.страв"
        val extractor = object : EntityExtractor {
            override suspend fun extract(text: String): List<Entity> = listOf(Entity(EntityType.EMAIL, bad))
        }
        val input = com.point.core.model.PointObject(
            "scan", "image/png", com.point.core.model.ValueRef("scan.png"),
            com.point.core.model.ObjectState(com.point.core.model.ObjectKind.IMAGE),
            metadata = mapOf(META_OCR_TEXT_REF to "missing-fixture.txt", "entity.email" to bad),
        )
        assertEquals(null, firstEntity(extractor, input, EntityType.EMAIL))
        assertEquals("info@example.com", firstEntity(extractor,
            input.copy(metadata = input.metadata + ("entity.email" to "info@example.com")), EntityType.EMAIL))
        assertEquals("a@localhost", firstEntity(extractor,
            input.copy(metadata = mapOf("entity.email" to "a@localhost")), EntityType.EMAIL))
    }

    @Test
    fun `plausibleEntities keeps the good and drops the noise`() {
        val filtered = plausibleEntities(
            listOf(phone("+380671234567"), phone("4507 1234"), address("г."), address("Львов, площадь Рынок 1")),
        )
        assertEquals(2, filtered.size)
        assertTrue(filtered.any { it.type == EntityType.PHONE })
        assertTrue(filtered.any { it.type == EntityType.ADDRESS })
    }
}
