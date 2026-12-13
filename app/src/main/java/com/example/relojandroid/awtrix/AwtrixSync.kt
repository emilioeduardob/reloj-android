package com.example.relojandroid.awtrix

import android.util.Log
import com.example.relojandroid.data.ExchangeApi
import com.example.relojandroid.data.Settings
import com.example.relojandroid.data.WeatherApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import java.time.LocalDate

@Serializable
data class AwtrixStatus(
    val lastSuccessMillis: Long? = null,
    val lastError: String? = null
)

/**
 * Keeps the exchange rate, weather and kanji apps of an AWTRIX 3 clock up to date while
 * [Settings.awtrixEnabled] is on. The kanji app follows the "kanji" face toggle.
 */
class AwtrixSync(
    private val settings: Flow<Settings>,
    private val client: AwtrixClient = AwtrixClient(),
    private val exchangeApi: ExchangeApi = ExchangeApi(),
    private val weatherApi: WeatherApi = WeatherApi()
) {
    private val _status = MutableStateFlow(AwtrixStatus())
    val status: StateFlow<AwtrixStatus> = _status.asStateFlow()

    private data class Target(
        val host: String,
        val exchangeSource: String,
        val lat: Double,
        val lon: Double,
        val kanji: Boolean
    )

    suspend fun run() {
        var activeHost: String? = null
        settings
            .map { it.toTarget() }
            .distinctUntilChanged()
            .collectLatest { target ->
                val previous = activeHost
                if (previous != null && previous != target?.host) remove(previous)
                activeHost = target?.host
                _status.value = AwtrixStatus()
                if (target == null) return@collectLatest
                while (true) {
                    val ok = push(target)
                    delay(if (ok) REFRESH_MILLIS else RETRY_MILLIS)
                }
            }
    }

    private fun Settings.toTarget(): Target? {
        if (!awtrixEnabled || !AwtrixPayloads.isValidHost(awtrixHost)) return null
        return Target(awtrixHost, exchangeSource, weatherLat, weatherLon, "kanji" in enabledFaces)
    }

    private suspend fun push(target: Target): Boolean {
        // Each source is independent: one failing must not stop the other.
        val errors = listOfNotNull(
            attempt("exchange") {
                val rate = exchangeApi.fetchUsdPyg(target.exchangeSource)
                client.putApp(target.host, EXCHANGE_APP, AwtrixPayloads.exchange(rate).toString())
            },
            attempt("weather") {
                val weather = weatherApi.fetchCurrent(target.lat, target.lon)
                // Without the icon list the app's own static icon is drawn.
                var icons = emptySet<String>()
                attempt("icon list") { icons = client.icons(target.host) }
                client.putApp(target.host, WEATHER_APP, AwtrixPayloads.weather(weather, icons).toString())
            },
            attempt("kanji") {
                // An empty body removes the app when the face is turned off.
                val body = if (target.kanji) {
                    AwtrixPayloads.kanji(KanjiCard.forDay(LocalDate.now().toEpochDay())).toString()
                } else {
                    ""
                }
                client.putApp(target.host, KANJI_APP, body)
            }
        )
        _status.value = AwtrixStatus(
            lastSuccessMillis = if (errors.isEmpty()) System.currentTimeMillis() else _status.value.lastSuccessMillis,
            lastError = errors.joinToString("; ").ifEmpty { null }
        )
        return errors.isEmpty()
    }

    private suspend fun remove(host: String) {
        for (app in listOf(EXCHANGE_APP, WEATHER_APP, KANJI_APP)) {
            attempt("remove $app") { client.putApp(host, app, "") }
        }
    }

    /** Runs [block] and returns a description of its failure, or null on success. */
    private suspend fun attempt(label: String, block: suspend () -> Unit): String? {
        return try {
            block()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "AWTRIX $label failed", e)
            "$label: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private companion object {
        const val TAG = "AwtrixSync"
        const val EXCHANGE_APP = "dolar"
        const val WEATHER_APP = "clima"
        const val KANJI_APP = "kanji"
        const val REFRESH_MILLIS = 5 * 60 * 1000L
        const val RETRY_MILLIS = 60 * 1000L
    }
}
