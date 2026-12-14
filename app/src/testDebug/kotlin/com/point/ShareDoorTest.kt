package com.point

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.io.File

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
class ShareDoorTest {

    @get:Rule val compose = createEmptyComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun shared(): Intent =
        Intent(context, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")

    @Test fun `recent task without saved instance restores the journey rather than replaying SEND`() {
        val initial = shared().putExtra(Intent.EXTRA_TEXT, "Original synthetic share")
        val first = Robolectric.buildActivity(ShareActivity::class.java, initial).setup()
        compose.waitUntilAtLeastOneExists(hasText("Original synthetic share"), TIMEOUT_MS)
        settle()
        val snapshot = File(context.filesDir, SNAPSHOT)
        val saved = org.json.JSONArray(snapshot.readText()).getJSONObject(0)
        val originalId = saved.getString("id")
        saved.put("interruptedQuestion", true)
        first.pause().stop().destroy()
        settle()
        snapshot.writeText(org.json.JSONArray().put(saved).toString())

        // Android recents may replay the original SEND intent with no Bundle/icicle.
        val history = Intent(initial).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        val reopened = Robolectric.buildActivity(ShareActivity::class.java, history).setup()
        try {
            compose.waitUntilAtLeastOneExists(hasText("Original synthetic share"), TIMEOUT_MS)
            compose.waitUntilAtLeastOneExists(
                hasText(com.point.core.model.tr("Вопрос прерван — выберите действие ещё раз")), TIMEOUT_MS,
            )
            settle()
            val after = org.json.JSONArray(snapshot.readText())
            assertEquals(1, after.length())
            assertEquals(originalId, after.getJSONObject(0).getString("id"))
            assertFalse(after.getJSONObject(0).getBoolean("interruptedQuestion"))

            // A genuine new share must still be accepted by the running activity.
            reopened.newIntent(shared().putExtra(Intent.EXTRA_TEXT, "New synthetic share"))
            compose.waitUntilAtLeastOneExists(hasText("New synthetic share"), TIMEOUT_MS)
        } finally {
            reopened.destroy()
        }
    }

    @Test fun `initial intent policy only skips history for a restoring door`() {
        val history = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
        assertFalse(acceptInitialFlowIntent(false, true, history))
        assertFalse(acceptInitialFlowIntent(true, true, 0))
        assertTrue(acceptInitialFlowIntent(false, true, Intent.FLAG_ACTIVITY_NEW_TASK))
        assertTrue(acceptInitialFlowIntent(false, false, history))
    }

    @Test fun `расшаренный текст доезжает до экрана объекта`() {
        val intent = shared().putExtra(Intent.EXTRA_TEXT, "Пришлите договор до пятницы")

        ActivityScenario.launch<ShareActivity>(intent).use {
            compose.waitUntilAtLeastOneExists(hasText("Пришлите договор до пятницы"), TIMEOUT_MS)
        }
    }

    @Test fun `на экране расшаренного объекта есть его действия`() {
        val intent = shared().putExtra(Intent.EXTRA_TEXT, "Пришлите договор до пятницы")

        ActivityScenario.launch<ShareActivity>(intent).use {
            compose.waitUntilAtLeastOneExists(hasText("Поделиться"), TIMEOUT_MS)
        }
    }

    /**
     * Текст шарится не только строкой (#1096): отправитель вправе положить размеченный
     * CharSequence — выделение с жирным словом, ссылкой, цитатой. Это настоящий текст, и
     * пустым входом он не является.
     */
    @Test fun `размеченный текст доезжает до экрана объекта, а не считается пустым`() {
        val marked: CharSequence = SpannableString("Пришлите договор до пятницы").apply {
            setSpan(StyleSpan(Typeface.BOLD), 0, 8, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        ActivityScenario.launch<ShareActivity>(shared().putExtra(Intent.EXTRA_TEXT, marked)).use {
            compose.waitUntilAtLeastOneExists(hasText("Пришлите договор до пятницы"), TIMEOUT_MS)
        }
    }

    @Test fun `расшаренный файл доезжает до экрана объекта своим именем`() {
        val file = File(context.cacheDir, "nakladnaya.txt").apply { writeText("№ 4512 · до пятницы") }
        val intent = shared().putExtra(Intent.EXTRA_STREAM, Uri.parse(file.toURI().toString()))

        ActivityScenario.launch<ShareActivity>(intent).use {
            compose.waitUntilAtLeastOneExists(hasText("nakladnaya.txt"), TIMEOUT_MS)
        }
    }

    @Test fun `Share без содержимого объясняет отказ словами`() {
        val intent = Intent(context, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("image/*")

        ActivityScenario.launch<ShareActivity>(intent).use {
            compose.waitUntilAtLeastOneExists(hasText("Point не понял", substring = true), TIMEOUT_MS)
        }
    }

    // Пустой текстовый вход отвечает словом, без объекта и экрана (#1096,
    // решение владельца 20.08.2026) — тем же, что и пустое выделение в меню текста.

    @Test fun `Share текста без текста отвечает словом — объекта нет, экран не поднимается`() {
        val activity = Robolectric.buildActivity(ShareActivity::class.java, shared()).create().get()

        assertEquals(EMPTY_SELECTION_WORDS, ShadowToast.getTextOfLatestToast())
        assertTrue("экран не должен подниматься", activity.isFinishing)
        assertTrue("объект из пустоты: появились байты", sharedTextLeftovers().isEmpty())
    }

    @Test fun `Share пробелов не рождает объект из пробелов`() {
        val intent = shared().putExtra(Intent.EXTRA_TEXT, "   ")
        val activity = Robolectric.buildActivity(ShareActivity::class.java, intent).create().get()

        assertEquals(EMPTY_SELECTION_WORDS, ShadowToast.getTextOfLatestToast())
        assertTrue("экран не должен подниматься", activity.isFinishing)
        assertTrue("объект из пробелов: появились байты", sharedTextLeftovers().isEmpty())
    }

    /**
     * Пустой вход в живой Point — слово поверх открытого объекта, а не закрытая дверь (#1096).
     *
     * Дверь singleTop: пустой шаринг приезжает в onNewIntent уже открытого экрана. Отказ там не
     * имеет права ни закрыть экран, ни увести человека от объекта — человек ничего не заканчивал.
     */
    @Test fun `пустой вход в живой Point не закрывает открытый объект`() {
        val first = shared().putExtra(Intent.EXTRA_TEXT, "Пришлите договор до пятницы")
        val controller = Robolectric.buildActivity(ShareActivity::class.java, first).setup()
        compose.waitUntilAtLeastOneExists(hasText("Пришлите договор до пятницы"), TIMEOUT_MS)

        controller.newIntent(shared())

        assertEquals(EMPTY_SELECTION_WORDS, ShadowToast.getTextOfLatestToast())
        assertFalse("пустой вход закрыл экран с открытым объектом", controller.get().isFinishing)
        compose.onAllNodesWithText("Пришлите договор до пятницы").onFirst().assertExists()
        controller.destroy()
    }

    /**
     * Пустой вход не уносит байты уже принятого объекта (#1096).
     *
     * Копия живёт до следующего запуска именно ради возврата (#1012). Отказ на пустой вход
     * ничего не заводил — значит, и заканчивать ему нечего: диск он не трогает.
     */
    @Test fun `пустой вход не уносит с диска принятый объект`() {
        val first = shared().putExtra(Intent.EXTRA_TEXT, "Пришлите договор до пятницы")
        val open = Robolectric.buildActivity(ShareActivity::class.java, first).setup()
        compose.waitUntilAtLeastOneExists(hasText("Пришлите договор до пятницы"), TIMEOUT_MS)
        settle()

        val kept = objectBytes(context)
        val snapshot = File(context.filesDir, SNAPSHOT)
        assertTrue("объект открылся, но на диске его нет — проверять нечего", kept.isNotEmpty())
        assertTrue("снимок разбора не записался — проверять нечего", snapshot.isFile)

        // Человек ушёл в другое приложение и поделился оттуда пустым текстом.
        open.pause().stop()
        Robolectric.buildActivity(ShareActivity::class.java, shared()).create().destroy()
        settle()

        assertTrue(
            "пустой вход унёс с диска: ${(kept - objectBytes(context).toSet()).map(File::getName)}",
            objectBytes(context).containsAll(kept),
        )
        assertTrue("пустой вход унёс снимок разбора", snapshot.isFile)
        open.destroy()
    }

    private fun sharedTextLeftovers(): List<File> =
        File(context.cacheDir, "shared-text").walkTopDown().filter(File::isFile).toList()

    @Test fun `второй объект в живое приложение открывает второй объект`() {
        val first = shared().putExtra(Intent.EXTRA_TEXT, "Первый объект")
        val controller = Robolectric.buildActivity(ShareActivity::class.java, first).setup()

        compose.waitUntilAtLeastOneExists(hasText("Первый объект"), TIMEOUT_MS)
        controller.newIntent(shared().putExtra(Intent.EXTRA_TEXT, "Второй объект"))

        compose.waitUntilAtLeastOneExists(hasText("Второй объект"), TIMEOUT_MS)
        compose.onNodeWithText("Первый объект").assertDoesNotExist()
        controller.destroy()
    }
}

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
class ScratchWipedTest {

    @get:Rule val compose = createEmptyComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun leftovers(): List<File> = objectBytes(context)

    @Test fun `конец разбора уносит байты объекта с диска`() {
        val intent = Intent(context, ShareActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Пароль от почты — 4512")

        ActivityScenario.launch<ShareActivity>(intent).use { scenario ->
            compose.waitUntilAtLeastOneExists(hasText("Пароль от почты", substring = true), TIMEOUT_MS)

            assertTrue("объект открылся, но на диске его нет — проверять нечего", leftovers().isNotEmpty())
            scenario.onActivity { it.finish() }
        }

        // Очистка уходит на фоновый поток уже закрытого экрана: compose-часы здесь мертвы,
        // поэтому ждём сами — прокачивая главный looper до дедлайна, без гонки с диском.
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (leftovers().isNotEmpty() && System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }

        assertTrue(
            "разбор кончился, а байты объекта остались на диске: ${leftovers().map(File::getName)}",
            leftovers().isEmpty(),
        )
    }
}

/** Байты объекта на диске: копия в scratch и текст, принятый шарингом. */
private fun objectBytes(context: Context): List<File> =
    listOf(File(context.filesDir, "scratch"), File(context.cacheDir, "shared-text"))
        .flatMap { it.walkTopDown().filter(File::isFile) }

/**
 * Диск живёт вне compose-часов: и запись снимка, и уборка уходят в фон. Даём фону окно,
 * прокачивая главный looper: за него запись успевает случиться, а уборка, начнись она,
 * успела бы стать видимой.
 */
private fun settle() {
    val deadline = System.currentTimeMillis() + SETTLE_MS
    while (System.currentTimeMillis() < deadline) {
        ShadowLooper.idleMainLooper()
        Thread.sleep(20)
    }
}

private const val TIMEOUT_MS = 10_000L

private const val SETTLE_MS = 500L

/** Снимок разбора — то самое знание, к которому Point возвращает человека (#812, #1096). */
private const val SNAPSHOT = "flow-snapshot.json"
