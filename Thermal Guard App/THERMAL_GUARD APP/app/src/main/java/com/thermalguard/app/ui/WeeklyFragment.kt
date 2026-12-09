package com.thermalguard.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.tabs.TabLayout
import com.google.firebase.database.ValueEventListener
import com.thermalguard.app.MainActivity
import com.thermalguard.app.R
import com.thermalguard.app.data.ServerClock
import com.thermalguard.app.data.ThermalRepository
import com.thermalguard.app.databinding.FragmentWeeklyBinding
import com.thermalguard.app.databinding.ItemWeeklyPeakBinding
import com.thermalguard.app.databinding.ItemWeeklyZoneHeaderBinding
import com.thermalguard.app.model.AlertItem
import com.thermalguard.app.model.DayPeak
import com.thermalguard.app.model.HistorySample
import com.thermalguard.app.model.TemperatureAlertLevel
import com.thermalguard.app.model.WeekPeaks
import com.thermalguard.app.model.WeeklyPeaksCalculator
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Weekly History: one section per zone (Entrance, Exit, Front), each with its
 * own Monday-to-Sunday log of the highest temperature logged while a WARNING
 * or CRITICAL threshold was active.
 */
class WeeklyFragment : Fragment() {
    private var _binding: FragmentWeeklyBinding? = null
    private val repo = ThermalRepository()

    private val zoneId: ZoneId = ZoneId.systemDefault()
    private var weekMonday: LocalDate = WeeklyPeaksCalculator.mondayOf(today())
    private var weekSamples: List<HistorySample>? = null
    private var weekLoading = false
    private var weekLoadSerial = 0
    private var weekError: String? = null
    private var alerts: List<AlertItem> = emptyList()
    private var warningC = 35.0
    private var criticalC = 38.0
    private var liveListener: ValueEventListener? = null
    /** Index into [ZONES] of the selected tab. */
    private var selectedZone = 0
    private var alertObserver: ThermalRepository.AlertObserverHandle? = null

    private fun today(): LocalDate = Instant.ofEpochMilli(ServerClock.now()).atZone(zoneId).toLocalDate()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        FragmentWeeklyBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, state: Bundle?) {
        val b = _binding ?: return
        ZONES.forEach { (_, name) -> b.zoneTabs.addTab(b.zoneTabs.newTab().setText(name.uppercase(Locale.US))) }
        b.zoneTabs.getTabAt(selectedZone)?.select()
        b.zoneTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                selectedZone = tab.position
                renderWeek()
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        b.btnPrevWeek.setOnClickListener {
            weekMonday = weekMonday.minusWeeks(1)
            loadWeek()
        }
        b.btnNextWeek.setOnClickListener {
            if (weekMonday < WeeklyPeaksCalculator.mondayOf(today())) {
                weekMonday = weekMonday.plusWeeks(1)
                loadWeek()
            }
        }
        b.btnRefreshWeek.setOnClickListener { loadWeek() }
        b.btnThresholdLog.setOnClickListener { (activity as? MainActivity)?.openThresholdLog(fromSettings = false) }

        // Thresholds label each history sample that has no logged alarm level.
        liveListener = repo.observeLive({ system, _ ->
            if (_binding == null) return@observeLive
            val changed = system.warning_temp_c != warningC || system.critical_temp_c != criticalC
            warningC = system.warning_temp_c
            criticalC = system.critical_temp_c
            if (changed) renderWeek()
        })
        // Temperature alerts catch spikes between the one-minute history samples.
        alertObserver = repo.observeAlerts({ rows ->
            if (_binding == null) return@observeAlerts
            alerts = rows
            renderWeek()
        }, { error ->
            if (_binding != null && isAdded) (activity as? MainActivity)?.toast(error)
        })

        loadWeek()
    }

    private fun loadWeek() {
        if (_binding == null) return
        val monday = weekMonday
        val serial = ++weekLoadSerial
        weekLoading = true
        weekError = null
        weekSamples = null
        renderWeek()
        repo.loadHistory(
            WeeklyPeaksCalculator.weekStartMillis(monday, zoneId),
            WeeklyPeaksCalculator.weekEndMillis(monday, zoneId)
        ) { samples, error ->
            if (_binding == null || serial != weekLoadSerial) return@loadHistory
            weekLoading = false
            weekSamples = samples ?: emptyList()
            weekError = error
            renderWeek()
        }
    }

    private fun renderWeek() {
        val b = _binding ?: return
        val currentMonday = WeeklyPeaksCalculator.mondayOf(today())
        val rangeFormat = DateTimeFormatter.ofPattern("MMM d", Locale.US)
        val sunday = weekMonday.plusDays(6)
        b.tvWeekRange.text = "${weekMonday.format(rangeFormat)} – ${sunday.format(rangeFormat)}, ${sunday.year}"
        b.tvWeekLabel.text = when (weekMonday) {
            currentMonday -> "This week (Mon – Sun)"
            currentMonday.minusWeeks(1) -> "Last week (Mon – Sun)"
            else -> "Mon – Sun"
        }
        b.btnNextWeek.isEnabled = weekMonday < currentMonday
        b.btnNextWeek.alpha = if (b.btnNextWeek.isEnabled) 1f else 0.35f

        b.weeklyProgress.visibility = if (weekLoading) View.VISIBLE else View.GONE
        b.weeklyDays.removeAllViews()
        if (weekLoading) {
            b.tvWeekSummary.text = "Loading temperature history…"
            return
        }

        val error = weekError
        b.tvWeekSummary.text = if (weekSamples.isNullOrEmpty() && error != null) {
            "Unable to load history: $error"
        } else {
            String.format(Locale.US, "Thresholds: warning %.1f °C • critical %.1f °C", warningC, criticalC)
        }
        val today = today()
        val inflater = LayoutInflater.from(b.root.context)
        // Only the selected tab: each zone keeps its own log; AVERAGE is all 3 zones ÷ 3.
        val (id, name) = ZONES[selectedZone.coerceIn(ZONES.indices)]
        val week = if (id == WeeklyPeaksCalculator.AVERAGE_ZONE_ID) {
            WeeklyPeaksCalculator.calculate(
                weekMonday, WeeklyPeaksCalculator.combinedAverageSamples(weekSamples.orEmpty(), name),
                emptyList(), warningC, criticalC, zoneId
            )
        } else {
            WeeklyPeaksCalculator.calculateForZone(
                id, name, weekMonday, weekSamples.orEmpty(), alerts, warningC, criticalC, zoneId
            )
        }
        val header = ItemWeeklyZoneHeaderBinding.inflate(inflater, b.weeklyDays, false)
        bindZoneHeader(header, name, week)
        b.weeklyDays.addView(header.root)
        week.days.forEach { day ->
            val row = ItemWeeklyPeakBinding.inflate(inflater, b.weeklyDays, false)
            bindDay(row, day, isFuture = day.date > today, isToday = day.date == today)
            b.weeklyDays.addView(row.root)
        }
    }

    /** Zone header: name, its week peak badge and a one-line summary. */
    private fun bindZoneHeader(header: ItemWeeklyZoneHeaderBinding, name: String, week: WeekPeaks) {
        val ctx = header.root.context
        header.tvZoneName.text = if (name == "Average") "Average • all 3 zones" else name
        val peak = week.weekPeak
        val dayFormat = DateTimeFormatter.ofPattern("EEEE", Locale.US)
        when {
            peak != null -> {
                val critical = peak.thresholdPeakLevel == TemperatureAlertLevel.CRITICAL
                header.tvZonePeak.visibility = View.VISIBLE
                header.tvZonePeak.text = String.format(Locale.US, "%.1f °C", peak.thresholdPeakC)
                header.tvZonePeak.setTextColor(ContextCompat.getColor(ctx, if (critical) R.color.tg_red else R.color.tg_amber))
                header.tvZonePeak.setBackgroundResource(if (critical) R.drawable.bg_pill_red else R.drawable.bg_pill_amber)
                val thresholdDays = week.days.count { it.thresholdPeakC != null }
                header.tvZoneSummary.text = "Week peak ${peak.thresholdPeakLevel.name} on ${peak.date.format(dayFormat)} • " +
                    "$thresholdDays ${if (thresholdDays == 1) "day" else "days"} over threshold"
            }
            week.days.any { it.hasData } -> {
                header.tvZonePeak.visibility = View.VISIBLE
                header.tvZonePeak.text = "NORMAL"
                header.tvZonePeak.setTextColor(ContextCompat.getColor(ctx, R.color.tg_green))
                header.tvZonePeak.setBackgroundResource(R.drawable.bg_pill_green)
                header.tvZoneSummary.text = "No threshold reached this week"
            }
            else -> {
                header.tvZonePeak.visibility = View.GONE
                header.tvZoneSummary.text = "No readings logged this week"
            }
        }
    }

    private fun bindDay(row: ItemWeeklyPeakBinding, day: DayPeak, isFuture: Boolean, isToday: Boolean) {
        val ctx = row.root.context
        val timeFormat = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
        row.tvDayName.text = day.date.format(DateTimeFormatter.ofPattern("EEE", Locale.US)) + if (isToday) " •" else ""
        row.tvDayDate.text = day.date.format(DateTimeFormatter.ofPattern("MMM d", Locale.US))
        row.root.strokeColor = ContextCompat.getColor(ctx, if (isToday) R.color.tg_blue_2 else R.color.tg_border)

        val peak = day.thresholdPeakC
        when {
            peak != null -> {
                val critical = day.thresholdPeakLevel == TemperatureAlertLevel.CRITICAL
                val color = ContextCompat.getColor(ctx, if (critical) R.color.tg_red else R.color.tg_amber)
                row.tvPeakTemp.text = String.format(Locale.US, "%.1f °C", peak)
                row.tvPeakTemp.setTextColor(color)
                row.tvPeakLevel.visibility = View.VISIBLE
                row.tvPeakLevel.text = day.thresholdPeakLevel.name
                row.tvPeakLevel.setTextColor(color)
                row.tvPeakLevel.setBackgroundResource(if (critical) R.drawable.bg_pill_red else R.drawable.bg_pill_amber)
                val time = Instant.ofEpochMilli(day.thresholdPeakMillis).atZone(zoneId).format(timeFormat)
                row.tvPeakDetail.text = "Peak at $time"
                val parts = mutableListOf<String>()
                if (day.criticalSamples > 0) parts += "Critical ~${day.criticalSamples} min"
                if (day.warningSamples > 0) parts += "Warning ~${day.warningSamples} min"
                day.dayAverageC?.let { parts += String.format(Locale.US, "Avg %.1f °C", it) }
                row.tvPeakSub.text = parts.joinToString(" • ").ifBlank { "Threshold alert logged" }
            }
            day.dayMaxC != null -> {
                val green = ContextCompat.getColor(ctx, R.color.tg_green)
                row.tvPeakTemp.text = String.format(Locale.US, "%.1f °C", day.dayMaxC)
                row.tvPeakTemp.setTextColor(green)
                row.tvPeakLevel.visibility = View.VISIBLE
                row.tvPeakLevel.text = "NORMAL"
                row.tvPeakLevel.setTextColor(green)
                row.tvPeakLevel.setBackgroundResource(R.drawable.bg_pill_green)
                row.tvPeakDetail.text = "No threshold reached"
                row.tvPeakSub.text = day.dayAverageC
                    ?.let { String.format(Locale.US, "Day high • avg %.1f °C", it) } ?: "Day high"
            }
            else -> {
                row.tvPeakTemp.text = "--"
                row.tvPeakTemp.setTextColor(ContextCompat.getColor(ctx, R.color.tg_muted))
                row.tvPeakLevel.visibility = View.GONE
                row.tvPeakDetail.text = if (isFuture) "Upcoming" else "No data"
                row.tvPeakSub.text = if (isFuture) "" else "No readings logged"
            }
        }
        row.tvPeakSub.visibility = if (row.tvPeakSub.text.isNullOrBlank()) View.GONE else View.VISIBLE
        // Humidity beside the temperature: logged with that reading, else the day's average.
        val shownHumidity = (if (peak != null) day.thresholdPeakHumidity else day.dayMaxHumidityAtHigh)
            ?: day.dayAverageHumidity
        row.tvPeakHumidity.text = shownHumidity?.let { String.format(Locale.US, "%.0f%% RH", it) } ?: ""
        row.tvPeakHumidity.visibility = if (shownHumidity == null) View.GONE else View.VISIBLE
        row.tvHumidity.text = humidityText(day)
        row.tvHumidity.visibility = if (row.tvHumidity.text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    /** "Humidity avg 62% • max 71% • 65% at peak" (empty when not reported). */
    private fun humidityText(day: DayPeak): String {
        val avg = day.dayAverageHumidity ?: return ""
        val parts = mutableListOf(String.format(Locale.US, "Humidity avg %.0f%%", avg))
        day.dayMaxHumidity?.let { parts += String.format(Locale.US, "max %.0f%%", it) }
        day.thresholdPeakHumidity?.let { parts += String.format(Locale.US, "%.0f%% at peak", it) }
        return parts.joinToString(" • ")
    }

    override fun onDestroyView() {
        liveListener?.let(repo::removeLiveObserver)
        liveListener = null
        alertObserver?.let(repo::removeAlertsObserver)
        alertObserver = null
        weekLoadSerial++
        _binding = null
        super.onDestroyView()
    }

    private companion object {
        /** Zone id in Firebase to the header shown on this page. */
        val ZONES = listOf(
            "entrance" to "Entrance",
            "exit" to "Exit",
            "front" to "Front",
            WeeklyPeaksCalculator.AVERAGE_ZONE_ID to "Average"
        )
    }
}
