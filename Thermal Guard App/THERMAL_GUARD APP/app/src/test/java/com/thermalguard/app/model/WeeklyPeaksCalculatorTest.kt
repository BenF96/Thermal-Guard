package com.thermalguard.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class WeeklyPeaksCalculatorTest {
    private val zone = ZoneId.of("Asia/Manila")
    private val monday = LocalDate.of(2026, 12, 7)

    private fun at(day: Int, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(2026, 12, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun sample(t: Double, status: String, millis: Long, name: String = "Entrance") =
        HistorySample("entrance", name, t, status, millis)

    @Test
    fun mondayOfAnyDayIsThatWeeksMonday() {
        assertEquals(monday, WeeklyPeaksCalculator.mondayOf(LocalDate.of(2026, 12, 13)))
        assertEquals(monday, WeeklyPeaksCalculator.mondayOf(monday))
        assertEquals(monday, WeeklyPeaksCalculator.mondayOf(LocalDate.of(2026, 12, 9)))
    }

    @Test
    fun peakIsTheHighestThresholdReadingOfEachDay() {
        val samples = listOf(
            sample(36.0, "WARNING", at(7, 10)),
            sample(38.4, "CRITICAL", at(7, 11), "Exit"),
            sample(37.2, "WARNING", at(7, 12)),
            sample(30.0, "NORMAL", at(8, 9)),
            sample(35.5, "WARNING", at(13, 23, 59))
        )
        val week = WeeklyPeaksCalculator.calculate(monday, samples, emptyList(), 35.0, 38.0, zone)

        assertEquals(7, week.days.size)
        val mon = week.days[0]
        assertEquals(38.4, mon.thresholdPeakC!!, 0.001)
        assertEquals(TemperatureAlertLevel.CRITICAL, mon.thresholdPeakLevel)
        assertEquals("Exit", mon.thresholdPeakZone)
        assertEquals(2, mon.warningSamples)
        assertEquals(1, mon.criticalSamples)

        val tue = week.days[1]
        assertNull(tue.thresholdPeakC)
        assertEquals(30.0, tue.dayMaxC!!, 0.001)

        assertEquals(35.5, week.days[6].thresholdPeakC!!, 0.001)
        assertEquals(LocalDate.of(2026, 12, 7), week.weekPeak!!.date)
    }

    @Test
    fun eachZoneKeepsItsOwnLog() {
        val samples = listOf(
            HistorySample("entrance", "Entrance", 36.0, "WARNING", at(7, 10)),
            HistorySample("exit", "Exit", 39.0, "CRITICAL", at(7, 11)),
            HistorySample("front", "Front of ComLab 1", 31.0, "NORMAL", at(7, 12))
        )
        val exitAlert = AlertItem(
            key = "a1", sourcePath = "alerts", type = "CRITICAL_TEMP", severity = "CRITICAL",
            zone = "exit", name = "Exit", temperature = 40.2, timestampMillis = at(8, 9)
        )
        fun zone(id: String, name: String) = WeeklyPeaksCalculator.calculateForZone(
            id, name, monday, samples, listOf(exitAlert), 35.0, 38.0, zone
        )

        val entrance = zone("entrance", "Entrance")
        assertEquals(36.0, entrance.days[0].thresholdPeakC!!, 0.001)
        assertNull(entrance.days[1].thresholdPeakC)

        val exit = zone("exit", "Exit")
        assertEquals(39.0, exit.days[0].thresholdPeakC!!, 0.001)
        assertEquals(40.2, exit.days[1].thresholdPeakC!!, 0.001)

        val front = zone("front", "Front of ComLab 1")
        assertNull(front.weekPeak)
        assertEquals(31.0, front.days[0].dayMaxC!!, 0.001)
    }

    @Test
    fun combinedAverageIsSumOfZonesDividedByThree() {
        val samples = listOf(
            HistorySample("entrance", "Entrance", 34.0, "NORMAL", at(7, 10, 0) + 1_000),
            HistorySample("exit", "Exit", 36.0, "WARNING", at(7, 10, 0) + 2_000),
            HistorySample("front", "Front", 38.0, "CRITICAL", at(7, 10, 0) + 3_000),
            // Next minute: Front offline, so (30 + 32) / 2.
            HistorySample("entrance", "Entrance", 30.0, "NORMAL", at(7, 10, 1)),
            HistorySample("exit", "Exit", 32.0, "NORMAL", at(7, 10, 1))
        )
        val avg = WeeklyPeaksCalculator.combinedAverageSamples(samples)
        assertEquals(2, avg.size)
        assertEquals(36.0, avg[0].temperature, 0.001)
        assertEquals(31.0, avg[1].temperature, 0.001)

        val week = WeeklyPeaksCalculator.calculate(monday, avg, emptyList(), 35.0, 38.0, zone)
        val mon = week.days[0]
        assertEquals(36.0, mon.thresholdPeakC!!, 0.001)
        assertEquals(TemperatureAlertLevel.WARNING, mon.thresholdPeakLevel)
        assertEquals(33.5, mon.dayAverageC!!, 0.001)
    }

    @Test
    fun humidityIsAveragedAndPeaked() {
        val samples = listOf(
            HistorySample("entrance", "Entrance", 36.0, "WARNING", at(7, 10), humidity = 60.0),
            HistorySample("entrance", "Entrance", 37.0, "WARNING", at(7, 11), humidity = 70.0),
            HistorySample("entrance", "Entrance", 30.0, "NORMAL", at(7, 12), humidity = null)
        )
        val mon = WeeklyPeaksCalculator.calculate(monday, samples, emptyList(), 35.0, 38.0, zone).days[0]
        assertEquals(65.0, mon.dayAverageHumidity!!, 0.001)
        assertEquals(70.0, mon.dayMaxHumidity!!, 0.001)
        assertEquals(70.0, mon.thresholdPeakHumidity!!, 0.001)
        assertEquals(70.0, mon.dayMaxHumidityAtHigh!!, 0.001)

        val combined = WeeklyPeaksCalculator.combinedAverageSamples(
            listOf(
                HistorySample("entrance", "Entrance", 30.0, "", at(8, 9), humidity = 50.0),
                HistorySample("exit", "Exit", 32.0, "", at(8, 9), humidity = 60.0),
                HistorySample("front", "Front", 34.0, "", at(8, 9), humidity = null)
            )
        )
        assertEquals(55.0, combined.single().humidity!!, 0.001)
    }

    @Test
    fun samplesOutsideTheWeekAreIgnored() {
        val samples = listOf(
            sample(40.0, "CRITICAL", at(6, 23, 59)),
            sample(41.0, "CRITICAL", at(14, 0, 0))
        )
        val week = WeeklyPeaksCalculator.calculate(monday, samples, emptyList(), 35.0, 38.0, zone)
        assertNull(week.weekPeak)
        week.days.forEach { assertNull(it.dayMaxC) }
    }

    @Test
    fun missingStatusFallsBackToThresholds() {
        val week = WeeklyPeaksCalculator.calculate(
            monday, listOf(sample(36.5, "", at(9, 14))), emptyList(), 35.0, 38.0, zone
        )
        assertEquals(TemperatureAlertLevel.WARNING, week.days[2].thresholdPeakLevel)
    }

    @Test
    fun temperatureAlertsCatchSpikesBetweenSamples() {
        val alert = AlertItem(
            key = "a1", sourcePath = "alerts", type = "CRITICAL_TEMP", severity = "CRITICAL",
            name = "Front of ComLab 1", temperature = 39.1, timestampMillis = at(10, 15)
        )
        val recovery = alert.copy(key = "a2", type = "RECOVERED", severity = "INFO", temperature = 45.0)
        val week = WeeklyPeaksCalculator.calculate(
            monday, listOf(sample(37.0, "WARNING", at(10, 15, 1))), listOf(alert, recovery), 35.0, 38.0, zone
        )
        val thu = week.days[3]
        assertEquals(39.1, thu.thresholdPeakC!!, 0.001)
        assertEquals("Front of ComLab 1", thu.thresholdPeakZone)
        assertEquals(1, thu.warningSamples)
    }
}
