package com.azadlink.vpn.runtime

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.bepass.oblivion.vpn.AetherVpnService
import org.bepass.oblivion.vpn.TunnelBus
import org.bepass.oblivion.vpn.TunnelConfig
import org.bepass.oblivion.vpn.TunnelSnapshot
import org.bepass.oblivion.vpn.TunnelStage
import java.util.concurrent.atomic.AtomicInteger

/** Starts Psiphon directly or chains Psiphon over Aether/MASQUE. */
object PsiphonAutoConnector {
    internal const val MASQUE_CONNECT_SNI = "cloudflareaccess.com"

    internal fun nextChainTransport(transport: String, fallbackAttempt: Boolean): String? =
        if (transport == "h3" && !fallbackAttempt) "h2" else null

    internal fun chainScanModeFor(transport: String): String =
        if (transport == "h3") "turbo" else "balanced"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)
    private val lifecycleLock = Any()
    private var activeListener: ((TunnelSnapshot) -> Unit)? = null
    private var activeWatchdog: Runnable? = null

    private fun beginRun(): Int = synchronized(lifecycleLock) {
        val run = generation.incrementAndGet()
        activeWatchdog?.let(mainHandler::removeCallbacks)
        activeListener?.let(TunnelBus::removeStatusListener)
        activeWatchdog = null
        activeListener = null
        run
    }

    private fun clearAttempt(run: Int, listener: (TunnelSnapshot) -> Unit, watchdog: Runnable) {
        synchronized(lifecycleLock) {
            mainHandler.removeCallbacks(watchdog)
            TunnelBus.removeStatusListener(listener)
            if (generation.get() == run && activeListener === listener) {
                activeListener = null
                activeWatchdog = null
            }
        }
    }

    /**
     * Invalidates retries and timers without stopping the shared Aether service.
     * A replacement Aether/Psiphon config is started immediately afterwards.
     */
    fun cancelPending() {
        beginRun()
    }

    fun connect(
        context: Context,
        onStatus: (String) -> Unit,
        country: String = "",
        chainOverMasque: Boolean = false
    ) {
        val run = beginRun()
        // Aether and Psiphon share one VpnService. Prevent an old MASQUE fallback
        // callback from stopping the Psiphon session that is about to replace it.
        AetherAutoConnector.cancelPending()

        try {
            val app = context.applicationContext
            val routingPrefs = app.getSharedPreferences("azadlink_routing", Context.MODE_PRIVATE)
            val countryCode = country.trim().uppercase().takeIf {
                it.isEmpty() || it.matches(Regex("[A-Z]{2}"))
            } ?: ""
            val ipVersion = AetherAutoConnector.automaticIpVersion(app)
            val routingSettings = mapOf<String, Any?>(
                "psiphon" to if (chainOverMasque) "chain" else "only",
                "psiphonCountry" to countryCode,
                "psiphonMode" to "auto",
                "psiphonConduitPeers" to "auto",
                "psiphonRejectCensoredPeers" to true,
                "protocol" to "masque",
                "modeLabel" to if (chainOverMasque) "MASQUE → Psiphon" else "Psiphon",
                "ipVersion" to ipVersion,
                "obfuscation" to "firewall",
                "noizeProfile" to "firewall",
                "logLevel" to "info",
                "endpoint" to "",
                "socksPort" to 1819,
                "tunnelMtu" to 1500,
                "coreMtu" to 0,
                "fragment" to false,
                "allowLan" to false,
                "proxyOnly" to routingPrefs.getBoolean("proxy_only", false),
                "quickReconnect" to true,
                "dnsPrimary" to "1.1.1.1",
                "dnsSecondary" to "1.0.0.1",
                "splitTunnelMode" to (routingPrefs.getString("split_mode", "disabled") ?: "disabled"),
                "bypassedApps" to (routingPrefs.getStringSet("selected_apps", emptySet())?.toList() ?: emptyList<String>())
            )

            onStatusMain(onStatus, if (chainOverMasque) {
                "در حال راه‌اندازی زنجیرهٔ MASQUE → Psiphon…"
            } else {
                "در حال راه‌اندازی Psiphon با موقعیت ${countryCode.ifBlank { "سریع‌ترین/خودکار" }}…"
            })

            fun startAttempt(transport: String, fallbackAttempt: Boolean) {
                if (generation.get() != run) return

                val scanMode = if (chainOverMasque) chainScanModeFor(transport) else "balanced"
                val settings = routingSettings.toMutableMap().apply {
                    put("transport", transport)
                    put("scanMode", scanMode)
                }

                // Keep the MASQUE SNI aligned with the CONNECT-IP authority.
                // The old chain path sent www.cloudflare.com while CONNECT-IP used
                // cloudflareaccess.com, which can select a different Cloudflare vhost.
                val args = if (chainOverMasque) mutableListOf(
                    "--bind", "127.0.0.1:1829",
                    "--http-proxy", "127.0.0.1:1830",
                    "--scan", scanMode,
                    "--log-level", "info",
                    "--ip", ipVersion,
                    "--validate-secs", "10",
                    "--reconnect-secs", "2",
                    "--quick-reconnect",
                    "--noize", "firewall",
                    "--masque",
                    "--masque-sni", MASQUE_CONNECT_SNI
                ).apply {
                    if (transport == "h2") add("--h2")
                } else {
                    emptyList()
                }

                var sawConnecting = false
                val attemptFinished = AtomicInteger(0)
                lateinit var listener: (TunnelSnapshot) -> Unit
                lateinit var watchdog: Runnable

                fun finishFailure(message: String) {
                    if (generation.get() != run || !attemptFinished.compareAndSet(0, 1)) return
                    clearAttempt(run, listener, watchdog)
                    AetherVpnService.stop(app)

                    // Start with HTTP/3 and fall back to HTTP/2 for the chain. HTTP/2
                    // remains the compatibility path on networks that filter QUIC.
                    val nextTransport = if (chainOverMasque) nextChainTransport(transport, fallbackAttempt) else null
                    if (nextTransport != null) {
                        onStatusMain(onStatus, "$message؛ در حال تلاش جایگزین با ${nextTransport.uppercase()}…")
                        mainHandler.postDelayed({
                            if (generation.get() == run) startAttempt(nextTransport, true)
                        }, 1200L)
                    } else {
                        onStatusMain(
                            onStatus,
                            "اتصال ${if (chainOverMasque) "MASQUE → Psiphon" else "Psiphon"} ناموفق شد: $message"
                        )
                    }
                }

                listener = { snapshot ->
                    if (generation.get() != run) {
                        clearAttempt(run, listener, watchdog)
                    } else {
                        if (snapshot.stage == TunnelStage.CONNECTING || snapshot.stage == TunnelStage.VALIDATING) {
                            sawConnecting = true
                        }
                        if (sawConnecting) when (snapshot.stage) {
                            TunnelStage.CONNECTED -> {
                                if (attemptFinished.compareAndSet(0, 1)) {
                                    clearAttempt(run, listener, watchdog)
                                    onStatusMain(
                                        onStatus,
                                        if (chainOverMasque) {
                                            "متصل: MASQUE → Psiphon؛ تونل و ترافیک تأیید شدند."
                                        } else {
                                            "Psiphon متصل شد؛ رابط VPN برقرار شد."
                                        }
                                    )
                                }
                            }
                            TunnelStage.FAILED -> {
                                val detail = snapshot.message?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: "موتور نتوانست مسیر قابل‌استفاده‌ای بسازد"
                                finishFailure(detail)
                            }
                            else -> Unit
                        }
                    }
                }

                val timeoutMs = when {
                    !chainOverMasque -> 195_000L
                    transport == "h3" -> 300_000L // turbo scan (285s upstream budget) + headroom
                    else -> 375_000L // balanced scan (360s upstream budget) + headroom
                }
                watchdog = Runnable {
                    finishFailure(
                        "مهلت تلاش ${transport.uppercase()} پس از ${timeoutMs / 1000L} ثانیه تمام شد"
                    )
                }

                synchronized(lifecycleLock) {
                    if (generation.get() != run) return
                    activeListener = listener
                    activeWatchdog = watchdog
                    TunnelBus.addStatusListener(listener)
                }
                try {
                    AetherVpnService.start(app, TunnelConfig.fromMap(settings, args))
                    mainHandler.postDelayed(watchdog, timeoutMs)
                } catch (error: Throwable) {
                    finishFailure(error.message ?: error.javaClass.simpleName)
                }
            }

            startAttempt(if (chainOverMasque) "h3" else "h2", false)
        } catch (error: Throwable) {
            onStatusMain(onStatus, "خطای Psiphon: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    fun disconnect(context: Context) {
        cancelPending()
        AetherVpnService.stop(context.applicationContext)
    }

    private fun onStatusMain(callback: (String) -> Unit, message: String) {
        mainHandler.post { callback(message) }
    }
}
