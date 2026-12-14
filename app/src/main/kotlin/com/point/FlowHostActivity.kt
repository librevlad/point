package com.point

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.point.core.model.tr
import com.point.core.ui.theme.PointTheme

abstract class FlowHostActivity : ComponentActivity() {

    protected val viewModel: FlowViewModel by viewModels()

    protected abstract fun accept(intent: Intent)

    protected open val restoresJourney: Boolean get() = false

    /** Дверь ответила отказом: объекта она не приняла — заканчивать ей нечего (#1096). */
    private var refusedInput = false

    /**
     * Пустое выделение отвечает словом, а не молчанием (#1096, решение владельца 20.08.2026).
     *
     * Человек нажал пункт меню — ответ прошен, поэтому короткий тост уместен. Объект не
     * заводится, экран не поднимается и предыдущий объект молча не восстанавливается:
     * onCreate после отказа не идёт дальше.
     *
     * Отказ ничего не заводил, поэтому он ничего и не заканчивает: накопленное знание —
     * копия объекта, принятый текст, снимок разбора — остаётся на месте. А если объект уже
     * перед человеком (пустое приезжает в onNewIntent живого Point), экран не закрывается:
     * слово поверх объекта, а не вместо него.
     */
    protected fun refuseEmptySelection() {
        Toast.makeText(this, EMPTY_SELECTION_WORDS, Toast.LENGTH_SHORT).show()
        if (viewModel.hasFlow()) return

        refusedInput = true
        finish()
    }

    /**
     * Пропажа и возврат сети видны на открытом экране, без перезахода в объект (#758).
     *
     * Слушаем, пока экран перед человеком: за окном приложения состояние сети всё равно
     * спросят заново при следующей сборке списка.
     */
    private val networkWatch = object : ConnectivityManager.NetworkCallback() {

        override fun onAvailable(network: Network) = viewModel.networkChanged()

        override fun onLost(network: Network) = viewModel.networkChanged()

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            viewModel.networkChanged()
    }

    override fun onStart() {
        super.onStart()
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(networkWatch)
        }
    }

    override fun onStop() {
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkWatch) }
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android can recreate a recent task without an icicle after process death.
        // Its original SEND intent is not a new share: replaying it clears the saved
        // journey, including the interrupted question and the already read document.
        if (acceptInitialFlowIntent(savedInstanceState != null, restoresJourney, intent.flags)) accept(intent)
        if (isFinishing) return
        if (restoresJourney) viewModel.restoreJourney()

        onBackPressedDispatcher.addCallback(this) {
            if (!viewModel.onBack()) {
                isEnabled = false
                this@FlowHostActivity.onBackPressedDispatcher.onBackPressed()
            }
        }

        setContent {
            PointTheme {
                com.point.core.ui.PointScreen {
                    val state by viewModel.ui.collectAsStateWithLifecycle()

                    // Действия над объектом на экране — это и есть «открылся» (#539). Первый кадр
                    // системы — заставка, а не действия, и по нему скорость не судится.
                    if (state.frame?.bubbles?.isNotEmpty() == true) {
                        androidx.compose.runtime.LaunchedEffect(Unit) { reportFullyDrawn() }
                    }
                    PointFlow(
                        state = state,
                        viewModel = viewModel,

                        onLeave = { onBackPressedDispatcher.onBackPressed() },

                        leaveLabel = LEAVE_BACK,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.returnedToPoint()
        viewModel.resumeSignIn()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        accept(intent)
    }

    override fun onDestroy() {
        if (isFinishing && !refusedInput) viewModel.endFlow()
        super.onDestroy()
    }
}

/** Слово на пустое выделение (#1096): ответ прошен нажатием пункта меню. */
internal val EMPTY_SELECTION_WORDS: String get() = tr("Выделение пустое — выделите текст")

/** A new intent delivered to onNewIntent remains a new share, even in an existing task. */
internal fun acceptInitialFlowIntent(hasSavedState: Boolean, restoresJourney: Boolean, flags: Int): Boolean =
    !hasSavedState && !(restoresJourney && flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0)
