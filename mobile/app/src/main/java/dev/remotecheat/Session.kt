package dev.remotecheat

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.MathContext
import java.util.concurrent.Executors

val types = listOf("i32", "f32", "i64", "f64", "i16", "u16", "u32", "u64", "i8", "u8")
const val PAGE_SIZE = 20

fun number(type: String, s: String): Number? = if (type.startsWith("f"))
    s.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
else s.trim().toBigIntegerOrNull()?.takeIf { it.bitLength() <= 64 }

fun match(type: String, s: String): JSONObject? {
    val p = JSONObject()
    for ((op, key) in listOf(".." to "min", "~" to "value")) {
        if (op !in s) continue
        val (a, b) = s.split(op, limit = 2)
        p.put(key, number(type, a) ?: return null)
        return if (op == "..") p.put("max", number(type, b) ?: return null)
        else p.put("tolerance", number("f64", b) ?: return null)
    }
    return p.put("value", number(type, s) ?: return null)
}

fun fmt(v: Any?): String = when (v) {
    null, JSONObject.NULL -> "—"
    is Double -> BigDecimal.valueOf(v).round(MathContext(7)).stripTrailingZeros().toString()
    else -> v.toString()
}

fun JSONObject.rows(key: String): List<JSONObject> {
    val array = getJSONArray(key)
    return List(array.length()) { array.getJSONObject(it) }
}

data class Step(val label: String, val count: Long, val first: Boolean)

/** Retained across activity recreation. Only the worker touches the connection. */
class Session {
    var ui: MainActivity? = null
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var client: DaemonClient? = null
    @Volatile private var closed = false
    @Volatile var cancelled = false
    var busy = ""
    var progress = -1
    private var polling = false
    var info: JSONObject? = null
    val connected get() = info != null
    val readOnly get() = info?.optBoolean("read_only") == true
    val extended get() = info?.optJSONArray("features")?.let { features ->
        (0 until features.length()).any { features.optString(it) == "steps" }
    } == true
    var processes = emptyList<JSONObject>()
    var target = ""
    var pid = -1
    val practice get() = pid == 0
    var board: JSONObject? = null
    var type = "i32"
    var count: Long? = null
    var offset = 0L
    var canUndo = false
    var results = emptyList<JSONObject>()
    var watches = emptyList<JSONObject>()
    var frozen = emptyList<JSONObject>()
    val samples = mutableMapOf<String, MutableList<Double>>()
    val history = mutableListOf<Step>()
    var attempts = 0
    var tab = 0
    var live = true

    fun close() {
        closed = true
        client?.close()
        io.shutdownNow()
    }

    private fun clearScan() {
        count = null
        results = emptyList()
        offset = 0
        canUndo = false
    }

    private fun clearTarget() {
        clearScan()
        target = ""
        pid = -1
        board = null
        watches = emptyList()
        frozen = emptyList()
        samples.clear()
        history.clear()
        attempts = 0
        type = "i32"
        tab = 0
        live = true
    }

    private fun <T> request(label: String, work: () -> T, done: (T) -> Unit) {
        val silent = label.isEmpty()
        if (closed || busy.isNotEmpty() || (silent && polling)) return
        if (silent) polling = true else {
            busy = label
            cancelled = false
            ui?.showBusy()
        }
        io.execute {
            val result = runCatching(work)
            if (closed) client?.close()
            main.post {
                if (closed) return@post
                if (silent) polling = false else {
                    busy = ""
                    progress = -1
                    ui?.showBusy()
                }
                result.onSuccess {
                    if (!silent || busy.isEmpty()) done(it)
                }.onFailure { e ->
                    if (e !is DaemonError) {
                        client?.close()
                        client = null
                        info = null
                        processes = emptyList()
                        clearTarget()
                        ui?.render()
                    }
                    ui?.error(e.message ?: "Connection lost")
                }
            }
        }
    }

    fun connect(host: String, port: Int, token: String) {
        request("Connecting", {
            val next = DaemonClient(host, port, token)
            client?.close()
            client = next
            next.info
        }) {
            clearTarget()
            processes = emptyList()
            info = it
            ui?.connected()
        }
    }

    private fun call(method: String, p: JSONObject = JSONObject()) =
        (client ?: throw IOException("Disconnected")).call(method, p)

    fun processes(filter: String) {
        request("Finding processes", {
            call("processes", JSONObject().put("filter", filter)).rows("processes")
        }) {
            processes = it
            ui?.showProcesses()
        }
    }

    fun attach(id: Int) {
        request("Opening session", {
            val target = if (id == 0) call("practice") else call("attach", JSONObject().put("pid", id))
            target to if (id == 0) call("play") else null
        }) { (r, game) ->
            clearTarget()
            pid = id
            target = r.getString("name")
            board = game
            ui?.targetChanged()
        }
    }

    fun detach() {
        request("Detaching", { call("detach") }) {
            clearTarget()
            ui?.targetChanged()
        }
    }

    fun reset() {
        request("Clearing search", { if (extended) call("reset_scan") }) {
            clearScan()
            tab = 0
            ui?.render(true)
        }
    }

    fun scan(label: String, params: JSONObject, undo: Boolean = false) {
        val first = count == null
        val method = if (undo) "undo" else if (first) "scan" else "next_scan"
        if (first) params.put("type", type)
        if (extended && !undo) params.put("incremental", true)
        request(if (undo) "Restoring" else "Scanning", {
            var r = call(method, params)
            while (r.has("progress")) {
                if (cancelled) {
                    call("cancel_scan")
                    return@request null
                }
                val percent = r.getInt("progress")
                main.post {
                    progress = percent
                    ui?.showBusy()
                }
                r = call("scan_step")
            }
            r
        }) { r ->
            if (r == null) {
                ui?.error("Cancelled. Previous results kept.")
                return@request
            }
            val n = r.getLong("count")
            count = n
            offset = 0
            results = emptyList()
            canUndo = r.optBoolean("can_undo")
            if (!undo) attempts++
            history.add(Step(if (first) "$label  ·  $type" else label, n, first))
            if (history.size > 100) history.removeAt(0)
            tab = 0
            if (n in 1..PAGE_SIZE.toLong()) page(0, afterScan = true)
            else ui?.searchCompleted()
        }
    }

    fun page(start: Long, afterScan: Boolean = false) {
        request("Reading values", {
            call("results", JSONObject().put("offset", start).put("limit", PAGE_SIZE)).rows("results")
        }) {
            offset = start
            results = it
            if (afterScan) ui?.searchCompleted() else ui?.render()
        }
    }

    private data class Snapshot(val watches: List<JSONObject>, val frozen: List<JSONObject>,
                                val board: JSONObject?, val results: List<JSONObject>?)

    fun refresh(method: String = "", params: JSONObject = JSONObject(), silent: Boolean = false) {
        if (pid < 0) return
        val readPage = results.isNotEmpty() && !silent
        val monitorLocks = silent && (!live || tab != 1)
        val label = when {
            silent -> ""
            method == "play" -> "Playing"
            method.isEmpty() -> "Refreshing"
            else -> "Updating"
        }
        request(label, {
            val reply = if (method.isNotEmpty()) call(method, params) else null
            Snapshot(
                if (monitorLocks) watches else if (extended) call("watches").rows("watches") else emptyList(),
                call("frozen").rows("frozen"),
                if (!practice) null else if (method == "play") reply else call("play"),
                if (readPage) call("results", JSONObject().put("offset", offset).put("limit", PAGE_SIZE))
                    .rows("results") else null
            )
        }) { data ->
            val dropped = frozen.any { old -> data.frozen.none { it.getString("address") == old.getString("address") } }
            val changed = dropped || data.frozen.size != frozen.size
            watches = data.watches
            frozen = data.frozen
            board = data.board
            data.results?.let { results = it }
            samples.keys.retainAll(watches.map { it.getString("address") }.toSet())
            if (dropped) {
                val locked = frozen.map { it.getString("address") }.toSet()
                for (row in results + watches) row.put("frozen", row.getString("address") in locked)
            }
            if (!monitorLocks) for (row in watches) {
                val value = row.opt("value") as? Number ?: continue
                val points = samples.getOrPut(row.getString("address")) { mutableListOf() }
                points.add(value.toDouble())
                if (points.size > 32) points.removeAt(0)
            }
            if (!changed && (silent || (method == "play" && tab == 1))) ui?.updateValues() else ui?.render()
            if (dropped && !method.startsWith("unfreeze")) ui?.error("A frozen value became unavailable.")
            if (method == "watch") ui?.bookmarked()
        }
    }
}
