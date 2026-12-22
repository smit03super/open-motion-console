package dev.openmotion.console

import android.icu.util.TimeZone

/**
 * Whether lamps flicker with 50 Hz mains. Cameras guess this from the picture and get it wrong, so in countries
 * that only have 60 Hz the guess is overruled. The country comes from the time zone, not from the language.
 */
object Mains {
    private val ONLY_60_HZ = setOf(
        "US", "CA", "MX", "PR", "VI", "GU", "AS", "MP", "BS", "BZ", "BM", "KY", "CR", "CU", "DO", "SV", "GT", "HT", "HN",
        "NI", "PA", "TT", "CO", "EC", "VE", "GY", "BR", "PE", "KR", "TW", "PH", "SA",
    )

    fun is50Hz(cameraSays50: Boolean, country: String?): Boolean = cameraSays50 && country !in ONLY_60_HZ

    /** The time zone's country code, or null if it has none (UTC, for example). */
    fun country(): String? = runCatching { TimeZone.getRegion(TimeZone.getDefault().id) }.getOrNull()
}
