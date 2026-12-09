package com.thermalguard.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import com.google.firebase.database.Query
import com.google.firebase.database.ValueEventListener
import com.thermalguard.app.MainActivity
import com.thermalguard.app.data.ThermalRepository
import com.thermalguard.app.databinding.FragmentThresholdLogBinding
import com.thermalguard.app.databinding.ItemThresholdChangeBinding
import com.thermalguard.app.model.ThresholdChange
import java.util.Locale

/**
 * Threshold Changes: who (admin or staff) changed the warning and critical
 * limits, from what to what, and when. Read from /thermal_guard/threshold_log,
 * which the database rules make append-only.
 */
class ThresholdLogFragment : Fragment() {
    private var _binding: FragmentThresholdLogBinding? = null
    private val repo = ThermalRepository()
    private var logObserver: Pair<Query, ValueEventListener>? = null
    private var liveListener: ValueEventListener? = null

    /** Opened from the Settings threshold card (else from the History page). */
    val openedFromSettings: Boolean
        get() = arguments?.getBoolean(ARG_FROM_SETTINGS, false) == true

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        FragmentThresholdLogBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, state: Bundle?) {
        val b = _binding ?: return
        val host = activity as? MainActivity
        b.btnBack.setOnClickListener { goBack() }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        liveListener = repo.observeLive({ system, _ ->
            val current = _binding ?: return@observeLive
            current.tvCurrentThresholds.text = String.format(
                Locale.US, "Now: warning %.1f °C • critical %.1f °C", system.warning_temp_c, system.critical_temp_c
            )
        })
        logObserver = repo.observeThresholdLog({ rows ->
            render(rows)
        }, { error ->
            if (_binding != null && isAdded) host?.toast(error)
        })
    }

    private fun goBack() {
        val host = activity as? MainActivity ?: return
        if (openedFromSettings) host.openSettings() else host.openHistory()
    }

    private fun render(rows: List<ThresholdChange>) {
        val b = _binding ?: return
        b.emptyText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        b.logScroll.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        b.logList.removeAllViews()
        val inflater = LayoutInflater.from(b.root.context)
        rows.forEach { change ->
            val item = ItemThresholdChangeBinding.inflate(inflater, b.logList, false)
            bind(item, change)
            b.logList.addView(item.root)
        }
    }

    private fun bind(item: ItemThresholdChangeBinding, change: ThresholdChange) {
        val ctx = item.root.context
        item.tvChangedBy.text = change.changedByName.ifBlank { change.changedByEmail.ifBlank { "Unknown user" } }
        item.tvChangedEmail.text = change.changedByEmail
        item.tvChangedEmail.visibility = if (change.changedByEmail.isBlank()) View.GONE else View.VISIBLE
        item.tvRole.text = change.changedByRole.ifBlank { "unknown" }.uppercase(Locale.US)

        val rows = mutableListOf(
            DetailRow(
                "Warning", fromTo(change.previousWarningC, change.warningC),
                UiUtils.statusColor(ctx, "WARNING")
            ),
            DetailRow(
                "Critical", fromTo(change.previousCriticalC, change.criticalC),
                UiUtils.statusColor(ctx, "CRITICAL")
            ),
            DetailRow("Changed", if (change.changedAtMillis > 0L) UiUtils.fullTime(change.changedAtMillis) else "--")
        )
        UiUtils.bindDetails(item.detailRows, rows)
    }

    private fun fromTo(previous: Double?, current: Double?): String {
        fun c(v: Double?) = v?.let { String.format(Locale.US, "%.1f °C", it) } ?: "--"
        return when {
            previous == null -> c(current)
            previous == current -> "${c(current)} (unchanged)"
            else -> "${c(previous)} → ${c(current)}"
        }
    }

    override fun onDestroyView() {
        logObserver?.let(repo::removeThresholdLogObserver)
        logObserver = null
        liveListener?.let(repo::removeLiveObserver)
        liveListener = null
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val ARG_FROM_SETTINGS = "from_settings"

        fun newInstance(fromSettings: Boolean) = ThresholdLogFragment().apply {
            arguments = Bundle().apply { putBoolean(ARG_FROM_SETTINGS, fromSettings) }
        }
    }
}
