package com.thermalguard.app.model

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** One temperature reading the Raspberry Pi logged to /thermal_guard/history/{zone}. */
data class HistorySample(
    val zoneId: String,
    val zoneName: String,
    val temperature: Double,
    /** Pi alarm level when the reading was logged (NORMAL / WARNING / CRITICAL). */
    val status: String,
    val epochMillis: Long,
    /** Relative humidity (%) logged with the reading, when the sensor reported it. */
    val humidity: Double? = null
)

/** Highest reading of one day, and the threshold level that day reached. */
data class DayPeak(
    val date: LocalDate,
    /** Highest temperature logged while a WARNING or CRITICAL threshold was active. */
    val thresholdPeakC: Double? = null,
    val thresholdPeakLevel: TemperatureAlertLevel = TemperatureAlertLevel.NORMAL,
    val thresholdPeakZone: String = "",
    val thresholdPeakMillis: Long = 0L,
    /** Highest level reached that day. */
    val highestLevel: TemperatureAlertLevel = TemperatureAlertLevel.NORMAL,
    /** History samples (about one per minute per zone) at each threshold. */
    val warningSamples: Int = 0,
    val criticalSamples: Int = 0,
    /** Highest temperature of the day regardless of threshold (null = no data). */
    val dayMaxC: Double? = null,
    val dayMaxZone: String = "",
    /** Mean of the day's history samples (null = no data). */
    val dayAverageC: Double? = null,
    /** Humidity of the day's history samples, in % (null = not reported). */
    val dayAverageHumidity: Double? = null,
    val dayMaxHumidity: Double? = null,
    /** Humidity logged with the peak threshold reading (null for alert-only peaks). */
    val thresholdPeakHumidity: Double? = null,
    /** Humidity logged with the day's highest temperature. */
    val dayMaxHumidityAtHigh: Double? = null
) {
    val hasData: Boolean get() = dayMaxC != null || thresholdPeakC != null
}

data class WeekPeaks(
    val monday: LocalDate,
    val days: List<DayPeak>
) {
    val sunday: LocalDate get() = monday.plusDays(6)

    /** The week's highest threshold reading (null when no threshold was crossed). */
    val weekPeak: DayPeak?
        get() = days.filter { it.thresholdPeakC != null }.maxByOrNull { it.thresholdPeakC!! }
}

/**
 * Builds the Monday-to-Sunday threshold history.
 *
 * A reading counts toward a threshold when the Pi logged it with that alarm
 * level (it applies confirm counts and hysteresis), or, when no level was
 * logged, when the reading itself is at or above the threshold. WARNING and
 * CRITICAL alerts that carry a temperature are folded in too, so a short spike
 * between two one-minute history samples is not missed.
 */
object WeeklyPeaksCalculator {

    fun mondayOf(date: LocalDate): LocalDate =
        date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    fun weekStartMillis(monday: LocalDate, zone: ZoneId): Long =
        monday.atStartOfDay(zone).toInstant().toEpochMilli()

    fun weekEndMillis(monday: LocalDate, zone: ZoneId): Long =
        monday.plusDays(7).atStartOfDay(zone).toInstant().toEpochMilli()

    fun levelOf(status: String, temperature: Double, warningC: Double, criticalC: Double): TemperatureAlertLevel {
        val raw = status.trim().uppercase()
        return when {
            raw.contains("CRITICAL") -> TemperatureAlertLevel.CRITICAL
            raw.contains("WARNING") -> TemperatureAlertLevel.WARNING
            raw.isNotEmpty() && raw != "OFFLINE" -> TemperatureAlertLevel.NORMAL
            temperature >= criticalC -> TemperatureAlertLevel.CRITICAL
            temperature >= warningC -> TemperatureAlertLevel.WARNING
            else -> TemperatureAlertLevel.NORMAL
        }
    }

    private fun alertLevel(alert: AlertItem): TemperatureAlertLevel? {
        val text = "${alert.type} ${alert.severity}".uppercase()
        if (text.contains("RECOVER") || text.contains("OFFLINE")) return null
        return when {
            text.contains("CRITICAL") -> TemperatureAlertLevel.CRITICAL
            text.contains("WARNING") -> TemperatureAlertLevel.WARNING
            else -> null
        }
    }

    /**
     * One zone's own week: only that zone's history samples and the
     * temperature alerts raised for it (matched by zone id, else by name).
     */
    fun calculateForZone(
        zoneId: String,
        zoneName: String,
        monday: LocalDate,
        samples: List<HistorySample>,
        alerts: List<AlertItem>,
        warningC: Double,
        criticalC: Double,
        zone: ZoneId = ZoneId.systemDefault()
    ): WeekPeaks = calculate(
        monday,
        samples.filter { it.zoneId.equals(zoneId, ignoreCase = true) },
        alerts.filter { a ->
            if (a.zone.isNotBlank()) a.zone.equals(zoneId, ignoreCase = true)
            else a.name.equals(zoneName, ignoreCase = true)
        },
        warningC,
        criticalC,
        zone
    )

    const val AVERAGE_ZONE_ID = "average"

    /**
     * The combined temperature over time, as on the Dashboard: for each minute,
     * (Entrance + Exit + Front) / 3. A zone with no reading that minute is left
     * out (sum / zones present) instead of being counted as 0 °C.
     */
    fun combinedAverageSamples(samples: List<HistorySample>, name: String = "Average"): List<HistorySample> =
        samples
            .filter { it.temperature.isFinite() }
            .groupBy { it.epochMillis / 60_000L }
            .map { (minute, bucket) ->
                val byZone = bucket.groupBy { it.zoneId }.values
                val perZone = byZone.map { readings -> readings.map { it.temperature }.average() }
                // Humidity averaged the same way, over the zones that reported it.
                val perZoneHumidity = byZone.mapNotNull { readings ->
                    readings.mapNotNull { r -> r.humidity?.takeIf { it.isFinite() } }.takeIf { it.isNotEmpty() }?.average()
                }
                HistorySample(
                    zoneId = AVERAGE_ZONE_ID,
                    zoneName = name,
                    temperature = perZone.average(),
                    // No logged alarm level: the average is compared with the thresholds.
                    status = "",
                    epochMillis = bucket.minOf { it.epochMillis }.coerceAtLeast(minute * 60_000L),
                    humidity = perZoneHumidity.takeIf { it.isNotEmpty() }?.average()
                )
            }
            .sortedBy { it.epochMillis }

    fun calculate(
        monday: LocalDate,
        samples: List<HistorySample>,
        alerts: List<AlertItem>,
        warningC: Double,
        criticalC: Double,
        zone: ZoneId = ZoneId.systemDefault()
    ): WeekPeaks {
        val start = weekStartMillis(monday, zone)
        val end = weekEndMillis(monday, zone)

        data class Point(
            val zoneName: String,
            val temperature: Double,
            val level: TemperatureAlertLevel,
            val millis: Long,
            val isSample: Boolean,
            val humidity: Double? = null
        )

        val points = buildList {
            samples.forEach { s ->
                if (s.epochMillis in start until end && s.temperature.isFinite()) {
                    add(Point(s.zoneName, s.temperature, levelOf(s.status, s.temperature, warningC, criticalC), s.epochMillis, true, s.humidity?.takeIf { it.isFinite() }))
                }
            }
            alerts.forEach { a ->
                val t = a.temperature ?: return@forEach
                val level = alertLevel(a) ?: return@forEach
                if (a.sourcePath == "alerts" && a.timestampMillis in start until end && t.isFinite()) {
                    add(Point(a.name.ifBlank { a.zone }, t, level, a.timestampMillis, false))
                }
            }
        }

        val byDay = points.groupBy { Instant.ofEpochMilli(it.millis).atZone(zone).toLocalDate() }
        val days = (0L until 7L).map { offset ->
            val date = monday.plusDays(offset)
            val dayPoints = byDay[date].orEmpty()
            val max = dayPoints.maxByOrNull { it.temperature }
            val threshold = dayPoints.filter { it.level != TemperatureAlertLevel.NORMAL }
            val peak = threshold.maxWithOrNull(compareBy<Point> { it.temperature }.thenBy { it.level.rank })
            DayPeak(
                date = date,
                thresholdPeakC = peak?.temperature,
                thresholdPeakLevel = peak?.level ?: TemperatureAlertLevel.NORMAL,
                thresholdPeakZone = peak?.zoneName.orEmpty(),
                thresholdPeakMillis = peak?.millis ?: 0L,
                highestLevel = threshold.maxByOrNull { it.level.rank }?.level ?: TemperatureAlertLevel.NORMAL,
                warningSamples = dayPoints.count { it.isSample && it.level == TemperatureAlertLevel.WARNING },
                criticalSamples = dayPoints.count { it.isSample && it.level == TemperatureAlertLevel.CRITICAL },
                dayMaxC = max?.temperature,
                dayMaxZone = max?.zoneName.orEmpty(),
                dayAverageC = dayPoints.filter { it.isSample }.map { it.temperature }.takeIf { it.isNotEmpty() }?.average(),
                dayAverageHumidity = dayPoints.mapNotNull { it.humidity }.takeIf { it.isNotEmpty() }?.average(),
                dayMaxHumidity = dayPoints.mapNotNull { it.humidity }.maxOrNull(),
                thresholdPeakHumidity = peak?.humidity,
                dayMaxHumidityAtHigh = max?.humidity
            )
        }
        return WeekPeaks(monday, days)
    }
}
