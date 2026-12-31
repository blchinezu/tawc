package me.phie.tawc.pages

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.launcher.OpenApps
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.session.DistroClose
import me.phie.tawc.session.SessionService
import me.phie.tawc.sync.SyncEngine
import me.phie.tawc.ui.dot
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.look
import me.phie.tawc.ui.symbolView
import me.phie.tawc.zerotier.ZeroTier
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/** What is worth knowing about a distro at a glance: whether it runs, its network, its sync. */
internal object DistroFacts {
    /** Counts whatever of it can change. */
    fun changes(): Flow<Unit> = combine(
        listOf(SessionService.running, OpenApps.all, ZeroTier.state, SyncEngine.status, DistroClose.closing),
    ) { }

    fun isRunning(id: String): Boolean = id in SessionService.running.value

    /** The name of the network it is connected through now, or null. */
    fun network(id: String): String? {
        val state = ZeroTier.state.value
        return ZeroTier.networksFor(id).filter { it.id in state.inTunnel }.sortedByDescending { it.routeAll }.firstOrNull()?.label
    }

    /** Null: sync is off. */
    fun sync(context: Context, id: String): String? {
        val s = SyncEngine.status.value[id] ?: return null
        val waits = s.paused != null || s.question != null || s.tooNew || s.passphrase == me.phie.tawc.sync.SyncStatus.Shared.NO
        return context.getString(if (waits) R.string.distro_sync_waits else if (s.jobs.isNotEmpty()) R.string.distro_sync_works else R.string.distro_synced)
    }

    /** Small pieces beside each other; [cards]: with what the card of a distro says more. */
    fun views(context: Context, inst: Installation, cards: Boolean = false): List<View> {
        val id = inst.id
        val windows = OpenApps.all.value.count { it.installId == id }
        val runs = isRunning(id)
        return listOfNotNull(
            fact(
                context,
                when {
                    inst.id in DistroClose.closing.value -> context.getString(R.string.distro_closing)
                    !runs -> context.getString(R.string.distro_not_running)
                    cards && windows > 0 -> context.resources.getQuantityString(R.plurals.distro_windows, windows, windows)
                    else -> context.getString(R.string.distro_running)
                },
                if (runs) context.dot() else null, 8,
            ),
            network(id)?.let { fact(context, it, context.symbolView(R.drawable.sym_vpn_lock)) },
            sync(context, id)?.let { fact(context, it, context.symbolView(R.drawable.sym_sync)) },
            if (cards && inst.locked && !DistroLock.isOpenNow(id)) fact(context, context.getString(R.string.distro_locked), context.symbolView(R.drawable.sym_lock)) else null,
        )
    }

    fun fact(context: Context, text: CharSequence, lead: View? = null, size: Int = 16): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        if (lead != null) addView(lead, LinearLayout.LayoutParams(dp(size), dp(size)).also { it.marginEnd = dp(6) })
        addView(TextView(context).apply {
            this.text = text
            look(14f, look.muted)
            maxLines = 1
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    /** `09:30`, or with the day when that was another one. */
    fun since(at: Long): String {
        val today = SimpleDateFormat("yyyyMMdd", Locale.ROOT)
        val day = if (today.format(Date(at)) == today.format(Date())) "HH:mm" else "d MMM, HH:mm"
        return SimpleDateFormat(day, Locale.getDefault()).format(Date(at))
    }
}
