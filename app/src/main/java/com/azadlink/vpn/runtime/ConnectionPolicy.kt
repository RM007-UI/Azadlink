package com.azadlink.vpn.runtime

/**
 * Pure connection tuning rules shared by the Aether/MASQUE and Psiphon connectors.
 * Kept free of Android imports so the policy is covered by JVM unit tests.
 */
object ConnectionPolicy {
    const val TRANSPORT_H2 = "h2"
    const val TRANSPORT_H3 = "h3"
    const val RETRY_DELAY_MS = 300L
    const val AUTO_IPV4 = "v4"
    const val AUTO_IP_DUAL = "both"

    private val transports = setOf(TRANSPORT_H2, TRANSPORT_H3)

    fun normalizeTransport(value: String?): String? =
        value?.trim()?.lowercase()?.takeIf { it in transports }

    /** Reuse the last transport that really connected; otherwise start with HTTP/2 (TCP). */
    fun preferredTransport(lastSuccessful: String?): String =
        normalizeTransport(lastSuccessful) ?: TRANSPORT_H2

    fun transportFallback(primary: String): String =
        if (normalizeTransport(primary) == TRANSPORT_H3) TRANSPORT_H2 else TRANSPORT_H3

    /** Automatic mode scans IPv4 first; a fallback attempt widens to IPv4 + IPv6. */
    fun autoIpVersion(fallbackAttempt: Boolean): String =
        if (fallbackAttempt) AUTO_IP_DUAL else AUTO_IPV4

    /** Aether auto-detects a conservative tier; capable phones get more buffers and scan workers. */
    fun recommendedPerfProfile(cores: Int, totalRamMb: Long): String? = when {
        cores >= 4 && totalRamMb >= 2048L -> "high"
        cores >= 3 && totalRamMb >= 1024L -> "medium"
        else -> null
    }

    /** Fast SOCKS readiness polling: quick at first, then slower to avoid busy loops. */
    fun socksPollDelayMillis(elapsedMs: Long): Long = when {
        elapsedMs < 3_000L -> 200L
        elapsedMs < 10_000L -> 500L
        else -> 1_000L
    }
}
