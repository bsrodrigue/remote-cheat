package dev.remotecheat

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val types = listOf("i32", "i8", "u8", "i16", "u16", "u32", "i64", "u64", "f32", "f64")
    private val io = Executors.newSingleThreadExecutor() // one socket, one request at a time
    private var client: DaemonClient? = null

    private lateinit var host: EditText
    private lateinit var port: EditText
    private lateinit var token: EditText
    private lateinit var filter: EditText
    private lateinit var value: EditText
    private lateinit var type: Spinner
    private lateinit var status: TextView
    private lateinit var adapter: ArrayAdapter<String>

    // What the list currently shows: pids or addresses, parallel to the adapter rows.
    private var rowKeys = listOf<String>()
    private var listShowsProcesses = true
    private var scanType = "i32"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getPreferences(MODE_PRIVATE)

        host = edit("daemon host / IP", prefs.getString("host", "192.168.1.10"))
        port = edit("port", prefs.getString("port", "7777"), InputType.TYPE_CLASS_NUMBER)
        token = edit("token", prefs.getString("token", ""),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        filter = edit("process name filter", "")
        value = edit("value", "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or
            InputType.TYPE_NUMBER_FLAG_DECIMAL)
        type = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, types)
        }
        status = TextView(this).apply { text = "Not connected"; setPadding(0, 16, 0, 16) }
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        val list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> onRowClick(pos) }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setPadding(24, 24, 24, 24)
            addView(row(host to 3f, port to 1.2f))
            addView(row(token to 3f, button("Connect") {
                prefs.edit().putString("host", text(host)).putString("port", text(port))
                    .putString("token", text(token)).apply()
                connect()
            } to 1.2f))
            addView(row(filter to 3f, button("Processes") { listProcesses() } to 1.2f))
            addView(row(value to 2f, type to 1.5f))
            addView(row(
                button("First scan") { scan() } to 1f,
                button("Next scan") { nextScan() } to 1f,
                button("Refresh") { showResults() } to 1f,
            ))
            addView(status)
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
    }

    override fun onDestroy() {
        super.onDestroy()
        io.execute { client?.close() }
        io.shutdown()
    }

    // ---------- actions ----------

    private fun connect() {
        val h = text(host)
        val p = text(port).toIntOrNull() ?: return say("Bad port")
        val t = text(token)
        say("Connecting to $h:$p…")
        io.execute {
            client?.close()
            client = null
            try {
                client = DaemonClient(h, p, t)
                runOnUiThread { say("Connected to $h:$p") }
            } catch (e: Exception) {
                runOnUiThread { say("Connect failed: ${e.message}") }
            }
        }
    }

    private fun listProcesses() = rpc("processes", JSONObject().put("filter", text(filter))) { r ->
        val procs = r.getJSONArray("processes")
        val keys = mutableListOf<String>()
        val rows = mutableListOf<String>()
        for (i in 0 until procs.length()) {
            val p = procs.getJSONObject(i)
            keys += p.getInt("pid").toString()
            rows += "${p.getInt("pid")}  ${p.getString("name")}\n${p.getString("cmdline").take(80)}"
        }
        show(rows, keys, processes = true)
        say("${rows.size} processes, tap one to attach")
    }

    private fun scan() {
        val t = type.selectedItem as String
        val v = parseValue(t, text(value)) ?: return say("Bad value for $t")
        rpc("scan", JSONObject().put("type", t).put("value", v)) { r ->
            scanType = t
            say("${r.getInt("count")} matches")
            showResults()
        }
    }

    private fun nextScan() {
        val v = parseValue(scanType, text(value)) ?: return say("Bad value for $scanType")
        rpc("next_scan", JSONObject().put("value", v)) { r ->
            say("${r.getInt("count")} matches")
            showResults()
        }
    }

    private fun showResults() = rpc("results", JSONObject().put("limit", 200)) { r ->
        val res = r.getJSONArray("results")
        val keys = mutableListOf<String>()
        val rows = mutableListOf<String>()
        for (i in 0 until res.length()) {
            val row = res.getJSONObject(i)
            keys += row.getString("address")
            rows += "${row.getString("address")}   ${if (row.isNull("value")) "?" else row.get("value")}"
        }
        show(rows, keys, processes = false)
        say("${r.getInt("count")} matches (${r.getString("type")})" +
            if (rows.size < r.getInt("count")) ", showing ${rows.size}" else "")
    }

    private fun onRowClick(pos: Int) {
        val key = rowKeys.getOrNull(pos) ?: return
        if (listShowsProcesses) {
            rpc("attach", JSONObject().put("pid", key.toInt())) { r ->
                say("Attached to ${r.getInt("pid")} (${r.getString("name")})")
                show(emptyList(), emptyList(), processes = false)
            }
            return
        }
        val input = edit("new $scanType value", "", value.inputType)
        AlertDialog.Builder(this)
            .setTitle("Write $key")
            .setView(input)
            .setPositiveButton("Write") { _, _ ->
                val v = parseValue(scanType, text(input)) ?: return@setPositiveButton say("Bad value")
                rpc("write", JSONObject().put("address", key).put("type", scanType).put("value", v)) {
                    showResults()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- plumbing ----------

    private fun rpc(method: String, params: JSONObject, onOk: (JSONObject) -> Unit) {
        say("$method…")
        io.execute {
            val c = client ?: return@execute runOnUiThread { say("Not connected") }
            try {
                val r = c.call(method, params)
                runOnUiThread { onOk(r) }
            } catch (e: DaemonError) {
                runOnUiThread { say("Error: ${e.message}") }
            } catch (e: Exception) { // socket broken: drop the connection
                c.close()
                client = null
                runOnUiThread { say("Disconnected: ${e.message}") }
            }
        }
    }

    private fun parseValue(t: String, s: String): Any? =
        if (t.startsWith("f")) s.toDoubleOrNull() else s.toBigIntegerOrNull()

    private fun show(rows: List<String>, keys: List<String>, processes: Boolean) {
        rowKeys = keys
        listShowsProcesses = processes
        adapter.clear()
        adapter.addAll(rows)
    }

    private fun say(msg: String) {
        status.text = msg
    }

    private fun text(e: EditText) = e.text.toString().trim()

    private fun edit(hint: String, initial: String?, input: Int = InputType.TYPE_CLASS_TEXT) =
        EditText(this).apply {
            this.hint = hint
            setText(initial)
            inputType = input
            isSingleLine = true
        }

    private fun button(label: String, onClick: () -> Unit) =
        Button(this).apply { text = label; setOnClickListener { onClick() } }

    private fun row(vararg views: Pair<View, Float>) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        for ((v, w) in views) addView(v, LinearLayout.LayoutParams(0, WRAP_CONTENT, w))
    }
}
