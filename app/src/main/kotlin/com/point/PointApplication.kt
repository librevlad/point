package com.point

import android.app.Application
import com.point.core.flow.COPY_LIFETIME_MS
import com.point.core.flow.CrashLog
import com.point.core.flow.formatCrashReport
import com.point.data.RemovedUsageJournal
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.launch

@HiltAndroidApp
class PointApplication : Application() {

    @Inject lateinit var crashLog: CrashLog

    @Inject lateinit var removedUsageJournal: RemovedUsageJournal

    @Inject lateinit var accounts: com.point.core.flow.AccountStore

    @Inject lateinit var accountClient: com.point.core.flow.AccountClient

    @Inject lateinit var objects: com.point.core.flow.ObjectStore

    @Inject lateinit var knockTrace: com.point.core.flow.KnockTrace

    override fun onCreate() {
        super.onCreate()
        val started = android.os.SystemClock.uptimeMillis()

        // На главном потоке остаётся только то, без чего не нарисовать первый экран (#944).
        // Живая охота 13.08.2026 поймала `ANR in com.point · failed to complete startup`:
        // в `onCreate` копилось всё, что кому-то однажды понадобилось на старте, и стоимость
        // этого никто не считал. Конституция требует первый экран за 300 мс и без I/O.
        warmUpScanPack()
        eraseRemovedUsageJournal()
        forgetAbandonedCopies()
        offMainThread { tellWhereToKnock() }
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val version = runCatching {
                    packageManager.getPackageInfo(packageName, 0).versionName
                }.getOrNull() ?: "?"
                crashLog.record(formatCrashReport(version, thread.name, error))
            }
            system?.uncaughtException(thread, error)
        }
        tellHowLongStartupTook(started)
    }

    /**
     * Сказать серверу, куда стучать в этот телефон (#817).
     *
     * Адрес выдаёт Google и меняет, когда захочет, — помнить его нельзя, надо спрашивать.
     * Без настроек Firebase спрашивать не у кого: тогда стука просто нет, и просьба
     * компьютера разбирается, когда человек откроет Point сам.
     *
     * Зовётся и при запуске, и сразу после того, как человек разрешил уведомления (#1118):
     * прежде включённая настройка начинала работать только со следующего запуска, и человек
     * решал, что она не работает вовсе.
     *
     * И когда в круге появился компьютер (#1449): адрес, выданный до входа в аккаунт, иначе
     * ждал бы следующего холодного запуска, а сервер всё это время стучал бы по старому.
     * Каждый выход оставляет строку в `knock-log.txt` — так живой прогон видит, ушёл ли
     * свежий адрес на сервер, а не гадает.
     */
    fun tellWhereToKnock() {
        val account = accounts.current() ?: return
        val app = runCatching { com.google.firebase.FirebaseApp.getApps(this) }.getOrNull()
        if (app.isNullOrEmpty()) {
            knockTrace.note("Firebase в этой сборке не поднят — адрес не спрошен")
            return
        }

        runCatching {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                .addOnSuccessListener { address ->
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        val sent = runCatching { accountClient.tellPushAddress(account, address) }
                        knockTrace.note(
                            when {
                                sent.getOrDefault(false) -> "адрес отправлен серверу"
                                sent.isSuccess -> "адрес сервер не принял"
                                else -> "адрес не отправлен: " + (sent.exceptionOrNull()?.message ?: "без причины")
                            },
                        )
                    }
                }
                .addOnFailureListener { error -> knockTrace.note("Google не выдал адрес: " + (error.message ?: "без причины")) }
        }.onFailure { error -> knockTrace.note("адрес не спрошен: " + (error.message ?: "без причины")) }
    }

    /**
     * Брошенная копия объекта не живёт вечно (#1012, решение владельца 15.08.2026).
     *
     * Копия временная, но не мгновенная: после смерти процесса Point намеренно возвращает
     * человека к его последнему объекту, и пустой scratch на старте оставил бы граф без
     * байтов. Поэтому у копии есть срок — до следующего запуска, но не дольше суток. Всё,
     * что старше, к этому моменту брошено и просто лежит на диске.
     */
    private fun forgetAbandonedCopies() {
        offMainThread {
            kotlinx.coroutines.runBlocking {
                runCatching { objects.forgetOlderThan(System.currentTimeMillis() - COPY_LIFETIME_MS) }
            }
        }
    }

    /** Журнал убранной «Приватной статистики» стирается при обновлении (#579). */
    private fun eraseRemovedUsageJournal() {
        offMainThread { removedUsageJournal.erase() }
    }

    private fun warmUpScanPack() {
        offMainThread { com.point.executors.OpenCvScan.available }
    }

    private fun offMainThread(work: () -> Unit) {
        Thread {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            runCatching { work() }
        }.apply { isDaemon = true }.start()
    }

    /**
     * Сколько занял запуск.
     *
     * У нормы «первый экран за 300 мс без I/O» не было числа, и её нечем было проверить:
     * работа в `onCreate` копилась, пока система не сказала «failed to complete startup».
     * Теперь у неё есть число, и оно видно в журнале устройства.
     */
    private fun tellHowLongStartupTook(startedAt: Long) {
        val took = android.os.SystemClock.uptimeMillis() - startedAt
        val how = if (took > SLOW_STARTUP_MS) android.util.Log.WARN else android.util.Log.INFO
        android.util.Log.println(how, "PointStart", "запуск занял $took мс")
    }

    private companion object {
        /** Дольше этого запуск уже мешает человеку, и это стоит увидеть в журнале. */
        const val SLOW_STARTUP_MS = 300
    }
}
