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
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)

    fun connect(
        context: Context,
        onStatus: (String) -> Unit,
        country: String = "",
        chainOverMasque: Boolean = false
    ) {
        val run = generation.incrementAndGet()
        try {
            val app = context.applicationContext
            onStatusMain(onStatus, "در حال آزمایش مسیر اینترنت و خانوادهٔ IP…")
            val networkProfile = NetworkPreflight.inspect(app)
            val routingPrefs = app.getSharedPreferences("azadlink_routing", Context.MODE_PRIVATE)
            val countryCode = country.trim().uppercase().takeIf {
                it.isEmpty() || it.matches(Regex("[A-Z]{2}"))
            } ?: ""
            val settings = mapOf<String, Any?>(
                "psiphon" to if (chainOverMasque) "chain" else "only",
                "psiphonCountry" to countryCode,
                "psiphonMode" to "auto",
                "psiphonConduitPeers" to "auto",
                "psiphonRejectCensoredPeers" to true,
                "protocol" to "masque",
                "modeLabel" to if (chainOverMasque) "MASQUE → Psiphon" else "Psiphon",
                "transport" to "h2",
                "scanMode" to "balanced",
                "obfuscation" to "firewall",
                "noizeProfile" to "firewall",
                "ipVersion" to networkProfile.ipArgument,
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
            // Chain mode reserves 1829/1830 for the inner Aether SOCKS/HTTP proxy;
            // Psiphon remains exposed on the final local SOCKS port 1819.
            val args = if (chainOverMasque) listOf(
                "--bind", "127.0.0.1:1829",
                "--http-proxy", "127.0.0.1:1830",
                "--scan", "balanced",
                "--log-level", "info",
                "--ip", networkProfile.ipArgument,
                "--validate-secs", "10",
                "--reconnect-secs", "2",
                "--noize", "firewall",
                "--masque",
                "--masque-sni", "cloudflareaccess.com"
            ) else emptyList()

            onStatusMain(onStatus, if (chainOverMasque)
                "آزمون شبکه کامل شد: ${networkProfile.summary()}؛ در حال راه‌اندازی MASQUE → Psiphon…"
            else "در حال راه‌اندازی Psiphon با موقعیت ${countryCode.ifBlank { "سریع‌ترین/خودکار" }}…")

            val attemptFinished = AtomicInteger(0)
            var h2FallbackUsed = false
            var sawConnecting = false
            lateinit var listener: (TunnelSnapshot) -> Unit
            lateinit var watchdog: Runnable

            fun finishFailure(message: String) {
                if (generation.get() != run || !attemptFinished.compareAndSet(0, 1)) return
                mainHandler.removeCallbacks(watchdog)
                TunnelBus.removeStatusListener(listener)
                AetherVpnService.stop(app)
                if (chainOverMasque && !h2FallbackUsed) {
                    h2FallbackUsed = true
                    onStatusMain(onStatus, "$message؛ تلاش H3 ناموفق بود، در حال پاک‌سازی و امتحان HTTP/2…")
                    mainHandler.postDelayed({
                        if (generation.get() == run) {
                            try {
                                sawConnecting = false
                                attemptFinished.set(0)
                                TunnelBus.addStatusListener(listener)
                                AetherVpnService.start(app, TunnelConfig.fromMap(settings, args + "--h2"))
                                mainHandler.postDelayed(watchdog, 315_000L)
                            } catch (error: Throwable) {
                                TunnelBus.removeStatusListener(listener)
                                onStatusMain(onStatus, "تلاش جایگزین HTTP/2 هم شروع نشد: ${error.message ?: error.javaClass.simpleName}")
                            }
                        }
                    }, 1400L)
                } else {
                    onStatusMain(onStatus, message)
                }
            }

            listener = { snapshot ->
                if (generation.get() != run) {
                    mainHandler.removeCallbacks(watchdog)
                    TunnelBus.removeStatusListener(listener)
                } else {
                    if (snapshot.stage == TunnelStage.CONNECTING || snapshot.stage == TunnelStage.VALIDATING) {
                        sawConnecting = true
                    }
                    if (sawConnecting) when (snapshot.stage) {
                        TunnelStage.CONNECTED -> {
                            if (attemptFinished.compareAndSet(0, 1)) {
                                mainHandler.removeCallbacks(watchdog)
                                TunnelBus.removeStatusListener(listener)
                                onStatusMain(onStatus, if (chainOverMasque)
                                    "متصل: MASQUE → Psiphon؛ رابط VPN برقرار شد."
                                else "Psiphon متصل شد؛ رابط VPN برقرار شد.")
                            }
                        }
                        TunnelStage.FAILED -> {
                            val detail = snapshot.message?.trim()?.takeIf { it.isNotEmpty() }
                                ?.let { ": $it" }.orEmpty()
                            finishFailure("اتصال ${if (chainOverMasque) "MASQUE → Psiphon" else "Psiphon"} ناموفق شد$detail")
                        }
                        else -> Unit
                    }
                }
            }
            watchdog = Runnable {
                val timeoutSeconds = if (chainOverMasque) 315 else 195
                finishFailure(
                    "${if (chainOverMasque) "MASQUE → Psiphon" else "Psiphon"} در $timeoutSeconds ثانیه آماده نشد؛ گزارش موتور را بررسی کن. ممکن است مسیر سرور در شبکهٔ فعلی در دسترس نباشد."
                )
            }
            TunnelBus.addStatusListener(listener)
            try {
                AetherVpnService.start(app, TunnelConfig.fromMap(settings, args))
                mainHandler.postDelayed(watchdog, if (chainOverMasque) 315_000L else 195_000L)
            } catch (error: Throwable) {
                if (attemptFinished.compareAndSet(0, 1)) {
                    mainHandler.removeCallbacks(watchdog)
                    TunnelBus.removeStatusListener(listener)
                }
                throw error
            }
        } catch (error: Throwable) {
            onStatusMain(onStatus, "خطای Psiphon: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    fun disconnect(context: Context) {
        generation.incrementAndGet()
        AetherVpnService.stop(context.applicationContext)
    }

    private fun onStatusMain(callback: (String) -> Unit, message: String) {
        mainHandler.post { callback(message) }
    }
}
