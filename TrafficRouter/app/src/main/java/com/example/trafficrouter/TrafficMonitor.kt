package com.example.trafficrouter

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Shared, thread-safe traffic counters + the state the dashboard observes. */
object TrafficMonitor {

    enum class Group(val label: String) { OPERA("Opera Mini"), MT5("MetaTrader 5"), OTHER("Other") }

    data class GroupStat(
        val sessionUp: Long = 0, val sessionDown: Long = 0,
        val totalUp: Long = 0, val totalDown: Long = 0,
        val activeFlows: Int = 0, val lastActive: Long = 0
    )

    data class Snapshot(
        val running: Boolean = false,
        val startedAt: Long = 0,
        val error: String? = null,
        val groups: Map<Group, GroupStat> = emptyMap(),
        val blocked: Long = 0,
        val dayBytes: Long = 0,
        val capBytes: Long = 0
    )

    private class Counter {
        val sUp = AtomicLong(); val sDown = AtomicLong()
        val bUp = AtomicLong(); val bDown = AtomicLong()
        val flows = AtomicInteger(); val lastActive = AtomicLong()
    }

    private val counters = Group.values().associateWith { Counter() }
    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    private val blocked = AtomicLong()
    private val dayBytes = AtomicLong()
    @Volatile private var dayKey = ""
    /** Daily limit in bytes; 0 = no limit. */
    @Volatile var capBytes = 0L

    fun overCap() = capBytes > 0 && dayBytes.get() >= capBytes
    private fun today() = java.time.LocalDate.now().toString()

    fun loadSettings(ctx: Context) {
        capBytes = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("cap_mb", 0) * 1024L * 1024L
    }
    fun blockedOne() { blocked.incrementAndGet() }

    @Volatile private var running = false
    @Volatile private var startedAt = 0L
    @Volatile private var error: String? = null

    fun record(group: Group, up: Long, down: Long) {
        val c = counters.getValue(group)
        if (up > 0) c.sUp.addAndGet(up)
        if (down > 0) c.sDown.addAndGet(down)
        dayBytes.addAndGet(maxOf(0L, up) + maxOf(0L, down))
        c.lastActive.set(System.currentTimeMillis())
    }

    fun flowOpened(group: Group) { counters.getValue(group).flows.incrementAndGet() }
    fun flowClosed(group: Group) { counters.getValue(group).flows.updateAndGet { maxOf(0, it - 1) } }

    fun setRunning(value: Boolean, err: String? = null) {
        running = value
        startedAt = if (value) System.currentTimeMillis() else 0L
        error = err
        if (!value) counters.values.forEach { it.flows.set(0) } else blocked.set(0)
        publish()
    }

    fun publish() {
        val t = today()
        if (t != dayKey) { dayKey = t; dayBytes.set(0) }   // new day -> fresh allowance
        _state.value = Snapshot(
            running, startedAt, error,
            counters.mapValues { (_, c) ->
                GroupStat(
                    c.sUp.get(), c.sDown.get(),
                    c.bUp.get() + c.sUp.get(), c.bDown.get() + c.sDown.get(),
                    c.flows.get(), c.lastActive.get()
                )
            },
            blocked.get(), dayBytes.get(), capBytes
        )
    }

    // ---- persistence of lifetime totals ----
    private const val PREFS = "usage"

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        counters.forEach { (g, c) ->
            c.bUp.set(p.getLong("${g.name}_up", 0)); c.bDown.set(p.getLong("${g.name}_down", 0))
        }
        dayKey = p.getString("day", "") ?: ""
        dayBytes.set(p.getLong("day_bytes", 0))
        loadSettings(ctx)
        publish()
    }

    /** Folds the current session into the lifetime totals and saves them. */
    fun commit(ctx: Context) {
        val e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        counters.forEach { (g, c) ->
            c.bUp.addAndGet(c.sUp.getAndSet(0)); c.bDown.addAndGet(c.sDown.getAndSet(0))
            e.putLong("${g.name}_up", c.bUp.get()).putLong("${g.name}_down", c.bDown.get())
        }
        e.putString("day", dayKey).putLong("day_bytes", dayBytes.get())
        e.apply()
    }

    fun reset(ctx: Context) {
        counters.values.forEach { it.sUp.set(0); it.sDown.set(0); it.bUp.set(0); it.bDown.set(0) }
        dayBytes.set(0)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        publish()
    }
}
