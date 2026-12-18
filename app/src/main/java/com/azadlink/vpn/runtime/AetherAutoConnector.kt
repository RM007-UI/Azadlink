package com.azadlink.vpn.runtime

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import org.bepass.oblivion.vpn.AetherVpnService
import org.bepass.oblivion.vpn.TunnelConfig
import org.bepass.oblivion.vpn.TunnelBus
import org.bepass.oblivion.vpn.TunnelStage
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Starts the pinned upstream Aether MASQUE runtime.
 *
 * Registration is done before the VPN service starts because Aether requires a
 * MASQUE identity file. The UI must still wait for TunnelBus.CONNECTED before
 * presenting a successful connection.
 */
object AetherAutoConnector {
    private const val SOCKS_PORT = 1819
    private const val HTTP_PORT = 1820
    private const val REGISTER_TIMEOUT_MINUTES = 4L
    private val mainHandler = Handler(Looper.getMainLooper())

    private val connectionGeneration = AtomicInteger(0)
    // Serialize generation changes with service starts/stops so a stale retry cannot
    // resurrect an older Aether session after a newer attempt has begun.
    private val lifecycleLock = Any()

    fun connect(context: Context, onStatus: (String) -> Unit) {
        val appContext = context.applicationContext
        val generation = synchronized(lifecycleLock) {
            val next = connectionGeneration.incrementAndGet()
            // The previous implementation invalidated old callbacks but left the old core
            // alive. Stop it before preparing the replacement attempt.
            AetherVpnService.stop(appContext)
            next
        }
        Thread({
            try {
                onStatusOnMain(onStatus, "در حال بررسی موتور Aether…")
                val binary = File(appContext.applicationInfo.nativeLibraryDir, "libaether.so")
                check(binary.isFile) {
                    "فایل موتور Aether در APK پیدا نشد؛ این ساخت هنوز موتور بومی را بسته‌بندی نکرده است."
                }

                val workDir = File(appContext.filesDir, "aether").apply { mkdirs() }
                val masqueIdentity = File(workDir, "aether-masque.toml")
                val envVars = mapOf(
                    "HOME" to workDir.absolutePath,
                    "TMPDIR" to appContext.cacheDir.absolutePath,
                    "SSL_CERT_DIR" to "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts",
                    "AETHER_CONFIG" to File(workDir, "aether.toml").absolutePath,
                    "AETHER_WG_CONFIG" to File(workDir, "aether-wg.toml").absolutePath,
                    "AETHER_MASQUE_CONFIG" to masqueIdentity.absolutePath,
                    "OBLIVION_CORE_OWNER" to Process.myPid().toString()
                )

                if (!hasIdentity(masqueIdentity)) {
                    onStatusOnMain(onStatus, "در حال آماده‌سازی هویت اتصال امن…")
                    val registrationLog = File(appContext.cacheDir, "aether-register.log")
                    val process = ProcessBuilder(
                        binary.absolutePath,
                        "--register", "masque",
                        "--log-level", "info",
                        "--ip", "both"
                    ).directory(workDir).redirectErrorStream(true).redirectOutput(registrationLog).apply {
                        environment().putAll(envVars)
                    }.start()

                    if (!process.waitFor(REGISTER_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                        process.destroyForcibly()
                        error("ثبت هویت Aether بیش از حد طول کشید.")
                    }
                    check(process.exitValue() == 0 && hasIdentity(masqueIdentity)) {
                        val detail = runCatching { registrationLog.readLines().takeLast(8).joinToString(" | ") }
                            .getOrDefault("")
                        "ثبت هویت MASQUE ناموفق بود. " + detail
                    }
                }

                if (connectionGeneration.get() != generation) return@Thread
                onStatusOnMain(onStatus, "هویت آماده است؛ در حال راه‌اندازی تونل MASQUE…")
                val masquePrefs = appContext.getSharedPreferences("azadlink_masque", Context.MODE_PRIVATE)
                val routingPrefs = appContext.getSharedPreferences("azadlink_routing", Context.MODE_PRIVATE)
                // Balanced ranks several verified gateways and chooses the fastest one.
                // --quick-reconnect lets Aether reuse its persisted last-working endpoint on later connects.
                // Automatic mode starts with HTTP/2 over TCP and falls back to HTTP/3; manual
                // choices are respected only when the user selected Manual mode.
                val connectionMode = masquePrefs.getString("connection_mode", "auto") ?: "auto"
                val automatic = connectionMode != "manual"
                val scanMode = if (automatic) "balanced" else
                    (masquePrefs.getString("scan_mode", "balanced") ?: "balanced")
                        .lowercase().let { if (it in setOf("turbo", "balanced", "thorough", "stealth", "ironclad")) it else "balanced" }
                val firstScanMode = if (scanMode in setOf("thorough", "stealth", "ironclad")) "turbo" else scanMode
                val fallbackScanMode = fallbackScanModeFor(scanMode, firstScanMode)
                val perfProfile = devicePerfProfile(appContext)
                // Automatic mode starts on HTTP/2 (TCP) because it works on networks that
                // drop QUIC; HTTP/3 stays as the fallback and the last working transport
                // is remembered so later connects are fast. IPv4 is scanned first too.
                val ipVersion = if (automatic) ConnectionPolicy.autoIpVersion(false)
                    else (masquePrefs.getString("ip_version", "both") ?: "both")
                val obfuscation = if (automatic) "firewall" else (masquePrefs.getString("obfuscation", "firewall") ?: "firewall")
                val transport = if (automatic)
                    ConnectionPolicy.preferredTransport(masquePrefs.getString("last_transport", null))
                else if ((masquePrefs.getString("transport", "h2") ?: "h2") == "h2") "h2" else "h3"
                val fragment = !automatic && masquePrefs.getBoolean("fragment", false) && transport == "h2"
                val autoFallback = connectionMode == "auto" || masquePrefs.getBoolean("auto_fallback", true)
                // The CONNECT authority is cloudflareaccess.com; matching SNI avoids routing the
                // automatic HTTP/2 CONNECT-IP request to the wrong Cloudflare virtual host.
                val masqueSni = if (automatic) "cloudflareaccess.com" else
                    (masquePrefs.getString("sni", "www.cloudflare.com")?.trim()?.takeIf { it.isNotEmpty() } ?: "www.cloudflare.com")
                val manualEndpoint = if (automatic) "" else masquePrefs.getString("endpoint", "")?.trim().orEmpty()

                fun startAttempt(
                    attemptScanMode: String,
                    fallbackAttempt: Boolean,
                    attemptTransport: String = transport,
                    transportFallbackAttempt: Boolean = false,
                    attemptIpVersion: String = ipVersion,
                ) {
                    if (connectionGeneration.get() != generation) return
                    val arguments = mutableListOf(
                        "--bind", "127.0.0.1:" + SOCKS_PORT,
                        "--http-proxy", "127.0.0.1:" + HTTP_PORT,
                        "--scan", attemptScanMode,
                        "--log-level", "info",
                        "--ip", attemptIpVersion,
                        "--validate-secs", "10",
                        "--reconnect-secs", "2",
                        "--quick-reconnect",
                        "--noize", obfuscation,
                        "--masque",
                        "--masque-sni", masqueSni
                    )
                    if (attemptTransport == "h2") arguments.add("--h2")
                    if (fragment) arguments.add("--fragment")

                    val settings = mapOf<String, Any?>(
                        "protocol" to "masque",
                        "modeLabel" to ("MASQUE " + attemptTransport.uppercase()),
                        "transport" to attemptTransport,
                        "scanMode" to attemptScanMode,
                        "obfuscation" to obfuscation,
                        "noizeProfile" to obfuscation,
                        "ipVersion" to attemptIpVersion,
                        "perfProfile" to perfProfile.orEmpty(),
                        "logLevel" to "info",
                        "endpoint" to if (fallbackAttempt) "" else manualEndpoint,
                        "socksPort" to SOCKS_PORT,
                        "tunnelMtu" to 1500,
                        "coreMtu" to 0,
                        "fragment" to fragment,
                        "allowLan" to false,
                        "proxyOnly" to routingPrefs.getBoolean("proxy_only", false),
                        "quickReconnect" to true,
                        "dnsPrimary" to "1.1.1.1",
                        "dnsSecondary" to "1.0.0.1",
                        "splitTunnelMode" to (routingPrefs.getString("split_mode", "disabled") ?: "disabled"),
                        "bypassedApps" to (routingPrefs.getStringSet("selected_apps", emptySet())?.toList() ?: emptyList<String>())
                    )

                    var sawConnecting = false
                    val attemptFinished = AtomicInteger(0)
                    lateinit var statusListener: (org.bepass.oblivion.vpn.TunnelSnapshot) -> Unit
                    lateinit var watchdog: Runnable

                    fun finishFailure(reason: String) {
                        if (!attemptFinished.compareAndSet(0, 1)) return
                        mainHandler.removeCallbacks(watchdog)
                        TunnelBus.removeStatusListener(statusListener)
                        // An old timeout must never stop a newer session that has already started.
                        val stoppedCurrentAttempt = synchronized(lifecycleLock) {
                            if (connectionGeneration.get() != generation) false
                            else {
                                AetherVpnService.stop(appContext)
                                true
                            }
                        }
                        if (!stoppedCurrentAttempt) return
                        if (!fallbackAttempt && autoFallback) {
                            // A balanced scan samples only part of each subnet. If it finds no
                            // gateway, widen the address search before changing transport.
                            val fallbackIp = if (automatic) ConnectionPolicy.autoIpVersion(true) else ipVersion
                            onStatusOnMain(
                                onStatus,
                                "$reason؛ در حال گسترش اسکن به «$fallbackScanMode» با ${attemptTransport.uppercase()}…"
                            )
                            mainHandler.postDelayed({
                                if (connectionGeneration.get() == generation) {
                                    startAttempt(fallbackScanMode, true, attemptTransport, false, fallbackIp)
                                }
                            }, ConnectionPolicy.RETRY_DELAY_MS)
                        } else if (autoFallback && !transportFallbackAttempt) {
                            // Only try the other transport after the wider scan failed; many networks filter QUIC.
                            val otherTransport = ConnectionPolicy.transportFallback(attemptTransport)
                            val fallbackIp = if (automatic) ConnectionPolicy.autoIpVersion(true) else ipVersion
                            onStatusOnMain(
                                onStatus,
                                "$reason؛ اسکن جایگزین هم ناموفق بود؛ در حال آزمون ${otherTransport.uppercase()}…"
                            )
                            AetherVpnService.stop(appContext)
                            mainHandler.postDelayed({
                                if (connectionGeneration.get() == generation) {
                                    startAttempt(attemptScanMode, fallbackAttempt, otherTransport, true, fallbackIp)
                                }
                            }, ConnectionPolicy.RETRY_DELAY_MS)
                        } else {
                            onStatusOnMain(
                                onStatus,
                                "$reason اتصال MASQUE برقرار نشد. حالت اسکن: $attemptScanMode؛ گزارش موتور را بررسی کن."
                            )
                        }
                    }

                    statusListener = { snapshot ->
                        if (connectionGeneration.get() != generation) {
                            mainHandler.removeCallbacks(watchdog)
                            TunnelBus.removeStatusListener(statusListener)
                        } else {
                            if (snapshot.stage == TunnelStage.CONNECTING || snapshot.stage == TunnelStage.VALIDATING) {
                                sawConnecting = true
                            }
                            if (sawConnecting) when (snapshot.stage) {
                                TunnelStage.CONNECTED -> {
                                    if (attemptFinished.compareAndSet(0, 1)) {
                                        mainHandler.removeCallbacks(watchdog)
                                        TunnelBus.removeStatusListener(statusListener)
                                        // Remember the transport that really carried traffic.
                                        masquePrefs.edit().putString("last_transport", attemptTransport).apply()
                                        val prefix = if (fallbackAttempt) "تونل MASQUE در تلاش جایگزین برقرار شد." else "تونل MASQUE برقرار شد."
                                        onStatusOnMain(onStatus, prefix + " انتقال " + attemptTransport.uppercase() + "؛ پراکسی موتور پاسخ داد و رابط VPN برقرار شد.")
                                    }
                                }
                                TunnelStage.FAILED -> {
                                    val detail = snapshot.message?.trim()?.takeIf { it.isNotEmpty() }
                                        ?: "هسته پس از اسکن $attemptScanMode اتصال قابل‌استفاده‌ای پیدا نکرد"
                                    finishFailure(detail)
                                }
                                else -> Unit
                            }
                        }
                    }
                    watchdog = Runnable {
                        val timeoutSeconds = attemptTimeoutMs(attemptScanMode, fallbackAttempt, automatic) / 1000L
                        finishFailure("مهلت تلاش اسکن $attemptScanMode پس از $timeoutSeconds ثانیه تمام شد")
                    }
                    TunnelBus.addStatusListener(statusListener)
                    try {
                        synchronized(lifecycleLock) {
                            if (connectionGeneration.get() != generation) {
                                mainHandler.removeCallbacks(watchdog)
                                TunnelBus.removeStatusListener(statusListener)
                                return
                            }
                            AetherVpnService.start(appContext, TunnelConfig.fromMap(settings, arguments))
                        }
                        mainHandler.postDelayed(watchdog, attemptTimeoutMs(attemptScanMode, fallbackAttempt, automatic))
                    } catch (error: Throwable) {
                        if (attemptFinished.compareAndSet(0, 1)) {
                            mainHandler.removeCallbacks(watchdog)
                            TunnelBus.removeStatusListener(statusListener)
                            onStatusOnMain(onStatus, "خطای اتصال: " + (error.message ?: error.javaClass.simpleName))
                        }
                    }
                }

                startAttempt(firstScanMode, false)
            } catch (error: Throwable) {
                onStatusOnMain(onStatus, "خطای اتصال: " + (error.message ?: error.javaClass.simpleName))
            }
        }, "azadlink-aether-connect").start()
    }

    fun disconnect(context: Context) {
        synchronized(lifecycleLock) {
            connectionGeneration.incrementAndGet()
            AetherVpnService.stop(context.applicationContext)
        }
    }

    /**
     * Balanced samples candidate addresses; thorough scans the full subnet.
     * Use the broader scan as the automatic fallback when balanced finds no gateway.
     */
    internal fun fallbackScanModeFor(scanMode: String, firstScanMode: String): String {
        if (firstScanMode != scanMode) return scanMode
        return when (scanMode.trim().lowercase()) {
            "balanced" -> "thorough"
            "turbo", "fast" -> "balanced"
            else -> "balanced"
        }
    }

    private fun attemptTimeoutMs(scanMode: String, fallbackAttempt: Boolean, automatic: Boolean): Long {
        // Balanced compares multiple verified endpoints; allow its ranking window to finish,
        // but stop a stuck attempt early so the wider fallback scan can start sooner.
        // Turbo fallback remains the short path if the first scan cannot connect.
        if (automatic && !fallbackAttempt && scanMode.equals("balanced", ignoreCase = true)) {
            return 150_000L
        }
        return when (scanMode.trim().lowercase()) {
            "turbo", "fast" -> 115_000L
            "thorough", "deep", "pro" -> 370_000L
            "stealth", "quiet", "ironclad", "real", "verify", "guaranteed" -> 250_000L
            else -> 150_000L
        }
    }

    /** Picks an Aether performance tier from real device resources (null = Aether auto-detect). */
    internal fun devicePerfProfile(context: Context): String? = runCatching {
        val cores = Runtime.getRuntime().availableProcessors()
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val info = android.app.ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(info)
        val totalRamMb = if (manager != null) info.totalMem / (1024L * 1024L) else 0L
        ConnectionPolicy.recommendedPerfProfile(cores, totalRamMb)
    }.getOrNull()

    private fun hasIdentity(file: File): Boolean = runCatching {
        file.isFile && Regex("^device_id\\s*=", RegexOption.MULTILINE).containsMatchIn(file.readText())
    }.getOrDefault(false)

    private fun onStatusOnMain(callback: (String) -> Unit, message: String) {
        mainHandler.post { callback(message) }
    }
}
