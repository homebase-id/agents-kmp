package id.homebase.agent

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

// today's operator-brain spend (USD, from each run's total_cost_usd) per lane, in one line "<date>\t<chat>\t<scheduled>\t<notified>";
// the day is local to `timezone`, so it resets at local midnight and survives restarts
class SpendLedger(private val file: File?, private val zone: ZoneId, val cap: Double?, private val now: () -> Long = System::currentTimeMillis) {
    private var day = ""
    private var chat = 0.0
    private var scheduled = 0.0
    private var notified = false

    init {
        file?.takeIf { it.exists() }?.readText()?.trim()?.split('\t')?.takeIf { it.size >= 3 }?.let {
            day = it[0]; chat = it[1].toDoubleOrNull() ?: 0.0; scheduled = it[2].toDoubleOrNull() ?: 0.0; notified = it.getOrNull(3) == "notified"
        }
    }

    private fun roll() {
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(now()), zone).toString()
        if (today != day) { day = today; chat = 0.0; scheduled = 0.0; notified = false }
    }

    @Synchronized fun add(scheduled: Boolean, cost: Double) {
        roll()
        if (scheduled) this.scheduled += cost else chat += cost
        save()
    }

    @Synchronized fun capped(): Boolean { roll(); return cap != null && chat + scheduled >= cap }

    // true once per day: the first scheduled job the cap skips tells the owner
    @Synchronized fun notifyOnce(): Boolean {
        roll()
        if (notified) return false
        notified = true
        save()
        return true
    }

    @Synchronized fun summary(): String {
        roll()
        return "spend today: chat ${usd(chat)}, scheduled ${usd(scheduled)}" + cap?.let { " (cap ${usd(it)})" }.orEmpty()
    }

    private fun save() { file?.let { atomicWrite(it, "$day\t$chat\t$scheduled\t${if (notified) "notified" else ""}\n") } }
}

fun usd(v: Double) = String.format(Locale.ROOT, "$%.2f", v)
