package com.thermalguard.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.thermalguard.app.MainActivity
import com.thermalguard.app.data.ThermalRepository
import com.thermalguard.app.databinding.FragmentAlertsBinding
import com.google.firebase.database.ValueEventListener
import com.thermalguard.app.R
import com.thermalguard.app.data.ServerClock
import com.thermalguard.app.databinding.ItemWeeklyPeakBinding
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
 * Alert history (newest 50 temperature alerts + newest 50 system alerts).
 *
 * Alerts are kept. This screen used to hide every alert after 60 seconds and,
 * on an admin's phone, delete it from Firebase - wiping the alert history,
 * including CRITICAL events and the alerts the Raspberry Pi replays after an
 * internet outage (which are always older than a minute when they arrive).
 * Admins can still delete a single alert with a long press.
 */
class AlertsFragment : Fragment() {
    private var _binding: FragmentAlertsBinding? = null
    private val repo = ThermalRepository()

    /** Only admins may delete alerts (enforced by database.rules.json too). */
    private val isAdmin: Boolean
        get() = (activity as? MainActivity)?.profile?.role?.trim()?.equals("admin", ignoreCase = true) == true

    private val adapter by lazy { AlertAdapter(if (isAdmin) ::confirmDelete else null) }
    private var alertObserver: ThermalRepository.AlertObserverHandle? = null
    private var all = emptyList<AlertItem>()
    private var filter = "ALL"

    // WEEKLY tab: Monday-to-Sunday peak temperature at each threshold.
    private val zoneId: ZoneId = ZoneId.systemDefault()
    private var weekMonday: LocalDate = WeeklyPeaksCalculator.mondayOf(today())
    private var weekSamples: List<HistorySample>? = null
    private var weekLoading = false
    private var weekLoadSerial = 0
    private var weekError: String? = null
    private var warningC = 35.0
    private var criticalC = 38.0
    private var liveListener: ValueEventListener? = null

    private fun today(): LocalDate = Instant.ofEpochMilli(ServerClock.now()).atZone(zoneId).toLocalDate()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        state: Bundle?
    ): View = FragmentAlertsBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, state: Bundle?) {
        val b = _binding ?: return
        b.alertList.layoutManager = LinearLayoutManager(view.context)
        b.alertList.adapter = adapter
        b.tvAlertsHint.text = if (isAdmin) {
            "Newest 100 alerts are kept • Hold an alert to delete it"
        } else {
            "Newest 100 alerts are kept"
        }
        listOf("ALL", "CRITICAL", "WARNING", "SYSTEM", WEEKLY).forEach {
            b.tabs.addTab(b.tabs.newTab().setText(it))
        }
        b.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                filter = tab.text?.toString().orEmpty()
                render()
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) {
                // Tap WEEKLY again to refresh it.
                if (filter == WEEKLY) loadWeek()
            }
        })
        b.tabs.tabMode = TabLayout.MODE_SCROLLABLE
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

        // Thresholds label each history sample that has no logged alarm level.
        liveListener = repo.observeLive({ system, _ ->
            if (_binding == null) return@observeLive
            val changed = system.warning_temp_c != warningC || system.critical_temp_c != criticalC
            warningC = system.warning_temp_c
            criticalC = system.critical_temp_c
            if (changed && filter == WEEKLY) renderWeek()
        })

        alertObserver = repo.observeAlerts({ rows ->
            if (_binding == null) return@observeAlerts
            all = rows
            render()
            if (filter == WEEKLY) renderWeek()
        }, { error ->
            if (_binding != null && isAdded) (activity as? MainActivity)?.toast(error)
        })
    }

    private fun confirmDelete(alert: AlertItem) {
        val context = context ?: return
        if (_binding == null || !isAdmin) return
        val title = alert.type.ifBlank { "Alert" }.replace("_", " ")
        MaterialAlertDialogBuilder(context)
            .setTitle("Delete alert?")
            .setMessage("$title will be permanently removed from the alert history for everyone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                if (_binding == null) return@setPositiveButton
                all = all.filterNot { it.key == alert.key && it.sourcePath == alert.sourcePath }
                render()
                repo.deleteAlert(alert) { ok, error ->
                    if (!ok && _binding != null && isAdded) {
                        (activity as? MainActivity)?.toast(error ?: "Unable to delete alert")
                    }
                }
            }
            .show()
    }

    private fun render() {
        val b = _binding ?: return
        val weekly = filter == WEEKLY
        b.weeklyPanel.visibility = if (weekly) View.VISIBLE else View.GONE
        b.tvAlertsHint.text = when {
            weekly -> "Highest temperature logged at each threshold, Monday to Sunday"
            isAdmin -> "Newest 100 alerts are kept • Hold an alert to delete it"
            else -> "Newest 100 alerts are kept"
        }
        if (weekly) {
            b.emptyText.visibility = View.GONE
            b.alertList.visibility = View.GONE
            if (weekSamples == null && !weekLoading) loadWeek() else renderWeek()
            return
        }
        val fresh = all
        val rows = when (filter) {
            "CRITICAL" -> fresh.filter {
                it.severity.equals("CRITICAL", true) ||
                    it.type.contains("CRITICAL", true) ||
                    it.type.contains("OFFLINE", true)
            }
            "WARNING" -> fresh.filter {
                it.severity.equals("WARNING", true) || it.type.contains("WARNING", true)
            }
            "SYSTEM" -> fresh.filter {
                !it.type.contains("CRITICAL", true) &&
                    !it.type.contains("WARNING", true) &&
                    !it.type.contains("OFFLINE", true)
            }
            else -> fresh
        }
        adapter.submitList(rows)
        b.emptyText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        b.alertList.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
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
        val ctx = b.root.context
        val currentMonday = WeeklyPeaksCalculator.mondayOf(today())
        val rangeFormat = DateTimeFormatter.ofPattern("MMM d", Locale.US)
        b.tvWeekRange.text = "${weekMonday.format(rangeFormat)} – ${weekMonday.plusDays(6).format(rangeFormat)}, ${weekMonday.plusDays(6).year}"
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

        val week = WeeklyPeaksCalculator.calculate(weekMonday, weekSamples.orEmpty(), all, warningC, criticalC, zoneId)
        b.tvWeekSummary.text = summaryText(week)
        val today = today()
        val inflater = LayoutInflater.from(ctx)
        week.days.forEach { day ->
            val row = ItemWeeklyPeakBinding.inflate(inflater, b.weeklyDays, false)
            bindDay(row, day, isFuture = day.date > today, isToday = day.date == today)
            b.weeklyDays.addView(row.root)
        }
    }

    private fun summaryText(week: WeekPeaks): String {
        val error = weekError
        val peak = week.weekPeak
        val base = when {
            weekSamples.isNullOrEmpty() && error != null -> "Unable to load history: $error"
            peak != null -> String.format(
                Locale.US, "Week peak: %.1f °C %s at %s, %s",
                peak.thresholdPeakC, peak.thresholdPeakLevel.name, peak.thresholdPeakZone.ifBlank { "--" },
                peak.date.format(DateTimeFormatter.ofPattern("EEEE", Locale.US))
            )
            week.days.any { it.hasData } -> String.format(
                Locale.US, "No threshold reached this week (warning %.1f °C, critical %.1f °C)", warningC, criticalC
            )
            else -> "No temperature history recorded for this week"
        }
        return base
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
                row.tvPeakDetail.text = "${day.thresholdPeakZone.ifBlank { "--" }} • $time"
                val parts = mutableListOf<String>()
                if (day.criticalSamples > 0) parts += "Critical ~${day.criticalSamples} min"
                if (day.warningSamples > 0) parts += "Warning ~${day.warningSamples} min"
                row.tvPeakSub.text = parts.joinToString(" • ").ifBlank { "Threshold alert logged" }
            }
            day.dayMaxC != null -> {
                row.tvPeakTemp.text = String.format(Locale.US, "%.1f °C", day.dayMaxC)
                row.tvPeakTemp.setTextColor(ContextCompat.getColor(ctx, R.color.tg_green))
                row.tvPeakLevel.visibility = View.VISIBLE
                row.tvPeakLevel.text = "NORMAL"
                row.tvPeakLevel.setTextColor(ContextCompat.getColor(ctx, R.color.tg_green))
                row.tvPeakLevel.setBackgroundResource(R.drawable.bg_pill_green)
                row.tvPeakDetail.text = "No threshold reached"
                row.tvPeakSub.text = "Day high at ${day.dayMaxZone.ifBlank { "--" }}"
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
    }

    override fun onDestroyView() {
        alertObserver?.let(repo::removeAlertsObserver)
        alertObserver = null
        liveListener?.let(repo::removeLiveObserver)
        liveListener = null
        weekLoadSerial++
        _binding?.alertList?.adapter = null
        _binding = null
        super.onDestroyView()
    }

    private companion object {
        const val WEEKLY = "WEEKLY"
    }
}
