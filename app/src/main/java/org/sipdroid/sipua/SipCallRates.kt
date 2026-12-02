package org.sipdroid.sipua

import java.util.Locale

/**
 * Outgoing call tariff lookup and BDT cost calculation using longest-prefix match.
 */
object SipCallRates {

    data class RateEntry(
        val prefix: String,
        val ratePerMin: Double,
        val description: String,
    )

    private val ENTRIES: List<RateEntry> = listOf(
        RateEntry("+8809649", 0.00, "Sarker_IPTSP+8809649"),
        RateEntry("+88096", 0.00, "BD-All IPTSP +096"),
        RateEntry("008801", 0.30, "BD-008801"),
        RateEntry("+8801", 0.30, "BD-+8801"),
        RateEntry("09649", 0.00, "Sarker_IPTSP"),
        RateEntry("88096", 0.50, "IPTSP_Check"),
        RateEntry("8801", 0.30, "BDAll_8801"),
        RateEntry("096", 0.00, "BD-All IPTSP 096"),
        RateEntry("100", 0.00, "Emergency Helpline BTRC"),
        RateEntry("123", 0.00, "Balance IVR"),
        RateEntry("131", 0.00, "Emergency Helpline"),
        RateEntry("01", 0.30, "BD"),
        RateEntry("16", 0.00, "BD-ALL Short Code"),
    ).sortedByDescending { it.prefix.length }

    fun normalizeForRate(raw: String): String {
        val clean = SipCallStatsDb.cleanSipNumber(raw)
        val sb = StringBuilder(clean.length)
        for (ch in clean) {
            if (ch in '0'..'9' || (ch == '+' && sb.isEmpty())) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun match(rawNumber: String): RateEntry? {
        val normalized = normalizeForRate(rawNumber)
        if (normalized.isEmpty()) return null
        return ENTRIES.firstOrNull { normalized.startsWith(it.prefix) }
    }

    fun ratePerMin(rawNumber: String): Double = match(rawNumber)?.ratePerMin ?: 0.0

    fun costFor(durationSec: Long, ratePerMin: Double): Double {
        if (durationSec <= 0L || ratePerMin <= 0.0) return 0.0
        return (durationSec / 60.0) * ratePerMin
    }

    fun formatCost(costBdt: Double): String =
        String.format(Locale.US, "\u09F3%.2f", costBdt.coerceAtLeast(0.0))

    fun formatRate(ratePerMin: Double): String =
        if (ratePerMin <= 0.0) "Free" else String.format(Locale.US, "\u09F3%.2f/min", ratePerMin)
}
