package dev.remotecheat

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext
import java.util.concurrent.Executors
import dev.remotecheat.Palette as P

/**
 * A chat-style client: what you send (a value, a filter) appears as your message, the daemon's answer below it.
 * The side drawer holds the connection and the process list.
 */
class MainActivity : Activity() {
    private val types = listOf("i32", "f32", "i64", "f64", "i16", "u16", "u32", "u64", "i8", "u8")
    private val filters = listOf("changed", "unchanged", "increased", "decreased")
    private val shown = 50 // list results only when this few are left
    private val io = Executors.newSingleThreadExecutor() // one socket, one request at a time

    // Mirrors the daemon session. Touched on the UI thread only.
    private var client: DaemonClient? = null
    private var target: String? = null
    private var targetPid = -1
    private var scanType = "i32"
    private var hasResults = false
    private var frozenCount = 0
    private var pending = 0

    private lateinit var prefs: SharedPreferences
    private lateinit var feed: LinearLayout
    private lateinit var feedScroll: ScrollView
    private lateinit var empty: LinearLayout
    private lateinit var subtitle: TextView
    private lateinit var dot: View
    private lateinit var chips: LinearLayout
    private lateinit var typeChip: TextView
    private lateinit var input: EditText
    private lateinit var sendButton: ImageView
    private lateinit var drawer: LinearLayout
    private lateinit var scrim: View
    private lateinit var host: EditText
    private lateinit var port: EditText
    private lateinit var token: EditText
    private lateinit var filter: EditText
    private lateinit var connStatus: TextView
    private lateinit var procList: LinearLayout
    private var drawerWidth = 0
    private var thinking: View? = null
    private var liveCard: LinearLayout? = null // the newest results card: refresh, write and freeze update it

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getPreferences(MODE_PRIVATE)
        drawerWidth = minOf(dp(320), resources.displayMetrics.widthPixels * 85 / 100)
        scrim = View(this).apply {
            setBackgroundColor(0x99000000.toInt())
            visibility = View.GONE
            setOnClickListener { closeDrawer() }
        }
        drawer = drawerPanel().apply { visibility = View.GONE }
        val root = FrameLayout(this).apply {
            setBackgroundColor(P.BG)
            addView(mainColumn(), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(drawer, FrameLayout.LayoutParams(drawerWidth, MATCH_PARENT))
        }
        if (Build.VERSION.SDK_INT >= 30) { // edge to edge: pad for system bars and the keyboard ourselves
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(root)
        refreshUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        val c = client
        io.execute { c?.close() }
        io.shutdown()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (drawer.visibility == View.VISIBLE) closeDrawer() else super.onBackPressed()
    }

    // ---------- layout ----------

    private fun mainColumn(): LinearLayout {
        subtitle = label(size = 12f, color = P.MUTED)
        dot = View(this)
        val titleBox = vbox().apply {
            gravity = Gravity.CENTER
            addView(label("Remote Cheat", 16f, bold = true))
            addView(hbox().apply {
                addView(dot, lp(dp(7), dp(7), r = 6))
                addView(subtitle)
            })
        }
        val top = hbox().apply {
            setPadding(dp(6), dp(4), dp(6), dp(4))
            addView(iconButton(R.drawable.ic_menu, P.TEXT) { openDrawer() })
            addView(titleBox, lp(0, weight = 1f))
            addView(iconButton(R.drawable.ic_add, P.TEXT) { newScan() })
        }

        feed = vbox().apply { setPadding(dp(16), dp(4), dp(16), dp(16)) }
        feedScroll = ScrollView(this).apply { addView(feed) }
        empty = vbox().apply { gravity = Gravity.CENTER; setPadding(dp(24), 0, dp(24), 0) }
        val middle = FrameLayout(this).apply {
            addView(feedScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        chips = hbox().apply { setPadding(dp(12), 0, dp(4), 0) }
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }

        typeChip = label(size = 13f, mono = true).apply {
            background = pressable(P.SURFACE2, 16)
            setPadding(dp(12), dp(7), dp(10), dp(7))
            setOnClickListener { pickType(it) }
        }
        input = EditText(this).apply {
            background = null
            textSize = 16f
            setTextColor(P.TEXT)
            setHintTextColor(P.MUTED)
            isSingleLine = true
            inputType = NUMBER_INPUT
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(10), dp(10), dp(6), dp(10))
            setOnEditorActionListener { _, id, _ -> (id == EditorInfo.IME_ACTION_SEND).also { if (it) send() } }
        }
        sendButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_up)
            scaleType = ImageView.ScaleType.CENTER
            setOnClickListener { send() }
        }
        val composer = hbox().apply {
            background = rounded(P.SURFACE, 26, P.BORDER)
            setPadding(dp(8), dp(6), dp(6), dp(6))
            addView(typeChip)
            addView(input, lp(0, weight = 1f))
            addView(sendButton, lp(dp(38), dp(38)))
        }

        return vbox().apply {
            addView(top)
            addView(middle, lp(h = 0, weight = 1f))
            addView(chipScroll, lp(b = 8))
            addView(composer, lp(l = 12, r = 12, b = 12))
        }
    }

    private fun drawerPanel(): LinearLayout {
        host = field("Host or IP", prefs.getString("host", "192.168.1.10"))
        port = field("Port", prefs.getString("port", "7777"), InputType.TYPE_CLASS_NUMBER)
        token = field("Token", prefs.getString("token", ""),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        filter = field("Filter by name", prefs.getString("filter", "")).apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, _, _ -> loadProcesses(); true }
        }
        connStatus = label("Not connected", 13f, P.MUTED)
        procList = vbox()
        val connect = label("Connect", 15f, P.BG, bold = true).apply {
            gravity = Gravity.CENTER
            background = pressable(P.ACCENT, 22)
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { connect() }
        }
        return vbox().apply {
            setBackgroundColor(P.SURFACE)
            isClickable = true // keep taps away from the scrim
            setPadding(dp(16), dp(16), dp(16), 0)
            addView(hbox().apply {
                addView(icon(R.drawable.ic_chip, P.ACCENT, 26))
                addView(label("Remote Cheat", 19f, bold = true), lpWrap(l = 10))
            }, lp(b = 8))
            addView(section("Daemon"))
            addView(host, lp(b = 8))
            addView(hbox().apply {
                addView(port, lp(0, weight = 1f, r = 8))
                addView(token, lp(0, weight = 2f))
            }, lp(b = 10))
            addView(connect)
            addView(connStatus, lp(t = 8))
            addView(hbox().apply {
                addView(section("Processes"), lp(0, weight = 1f))
                addView(iconButton(R.drawable.ic_refresh, P.MUTED, 36) { loadProcesses() }, lp(dp(36), dp(36), t = 10))
            })
            addView(filter, lp(b = 8))
            addView(ScrollView(this@MainActivity).apply { addView(procList) }, lp(h = 0, weight = 1f))
        }
    }

    private fun section(title: String) = label(title.uppercase(), 11f, P.MUTED, bold = true).apply {
        letterSpacing = 0.1f
        setPadding(dp(2), dp(18), 0, dp(8))
    }

    /** Everything that depends on state, redrawn in one place. */
    private fun refreshUi() {
        val connected = client != null
        dot.background = rounded(if (target != null) P.GREEN else if (connected) P.ACCENT else P.MUTED, 4)
        subtitle.text = target ?: if (connected) "Connected · pick a process" else "Not connected"
        typeChip.text = "$scanType ▾"
        typeChip.alpha = if (hasResults) 0.5f else 1f
        input.hint = if (hasResults) "New value, or a filter below" else "Value · 10..20 · 1.5~0.1"
        val idle = pending == 0
        sendButton.background = rounded(if (idle) P.ACCENT else P.SURFACE2, 19)
        sendButton.imageTintList = ColorStateList.valueOf(if (idle) P.BG else P.MUTED)

        chips.removeAllViews()
        if (hasResults) {
            for (f in filters) chips.addView(chip(f.replaceFirstChar { it.uppercase() }) { compare(f) }, lpWrap(r = 8))
            chips.addView(chip("New scan") { newScan() }, lpWrap(r = 8))
        } else if (target != null) {
            chips.addView(chip("Unknown value") { unknownScan() }, lpWrap(r = 8))
        }
        if (frozenCount > 0) chips.addView(chip("$frozenCount frozen", R.drawable.ic_lock) { showFrozen() }, lpWrap(r = 8))

        empty.visibility = if (feed.childCount == 0) View.VISIBLE else View.GONE
        if (feed.childCount == 0) buildEmpty(connected)
    }

    /** The starting screen: a greeting and the next useful step, like a new chat. */
    private fun buildEmpty(connected: Boolean) {
        empty.removeAllViews()
        empty.addView(icon(R.drawable.ic_chip, P.ACCENT, 40))
        val (title, sub) = when {
            !connected -> "Let's find some numbers" to "Start the daemon on your computer, then connect to it."
            target == null -> "Pick a game" to "Choose the process to look into."
            else -> "What are we looking for?" to "in $target"
        }
        empty.addView(label(title, 24f, bold = true).apply { gravity = Gravity.CENTER }, lp(t = 14, b = 6))
        empty.addView(label(sub, 14f, P.MUTED).apply { gravity = Gravity.CENTER }, lp(b = 22))
        fun card(head: String, body: String, onClick: () -> Unit) = empty.addView(vbox().apply {
            background = pressable(P.SURFACE, 16, P.BORDER)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            addView(label(head, 15f, bold = true))
            addView(label(body, 13f, P.MUTED), lp(t = 2))
            setOnClickListener { onClick() }
        }, lp(b = 10))
        when {
            !connected -> card("Connect to the daemon", "Host, port and the token it printed") { openDrawer() }
            target == null -> card("Choose a process", "Everything the daemon can see") { openDrawer() }
            else -> {
                card("A number you can see", "Gold, ammo, score: type it below") { focusInput() }
                card("A hidden value", "Health bars, timers: snapshot now, then filter by how it moves") { unknownScan() }
                card("A decimal value", "Speed, position: search a range like 1.4..1.6") {
                    if (!hasResults) scanType = "f32"
                    refreshUi()
                    focusInput()
                }
            }
        }
    }

    // ---------- feed ----------

    private fun add(v: View, params: LinearLayout.LayoutParams) {
        feed.addView(v, params)
        refreshUi()
        feedScroll.post { feedScroll.smoothScrollTo(0, feed.height) }
    }

    private fun userMsg(text: String) = add(label(text, 15f).apply {
        background = rounded(P.SURFACE2, 18)
        setPadding(dp(14), dp(9), dp(14), dp(9))
    }, lpWrap(Gravity.END, l = 56, t = 18))

    private fun reply(text: String, color: Int = P.TEXT): LinearLayout {
        val box = vbox()
        box.addView(hbox().apply {
            gravity = Gravity.TOP
            addView(icon(R.drawable.ic_chip, P.ACCENT), lp(dp(18), dp(18), t = 2, r = 10))
            addView(label(text, 15f, color), lp(0, weight = 1f))
        })
        add(box, lp(t = 14))
        return box
    }

    private fun showThinking(text: String) {
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            indeterminateTintList = ColorStateList.valueOf(P.ACCENT)
        }
        val row = hbox().apply {
            addView(bar, lp(dp(18), dp(18), r = 10))
            addView(label(text, 14f, P.MUTED))
        }
        thinking = row
        add(row, lp(t = 14))
    }

    private fun fail(msg: String) {
        if (drawer.visibility == View.VISIBLE) {
            connStatus.text = msg
            connStatus.setTextColor(P.RED)
        } else {
            reply(msg, P.RED)
        }
    }

    // ---------- actions ----------

    private fun connect() {
        val h = host.text.toString().trim()
        val p = port.text.toString().trim().toIntOrNull() ?: return fail("Bad port")
        val t = token.text.toString().trim()
        prefs.edit().putString("host", h).putString("port", p.toString()).putString("token", t).apply()
        hideKeyboard()
        connStatus.text = "Connecting to $h:$p…"
        connStatus.setTextColor(P.MUTED)
        val old = client
        io.execute {
            old?.close()
            val result = runCatching { DaemonClient(h, p, t) }
            runOnUiThread {
                client = null
                resetSession()
                result.onSuccess {
                    client = it
                    connStatus.text = "Connected to $h:$p"
                    connStatus.setTextColor(P.GREEN)
                    loadProcesses()
                }.onFailure { fail("Connect failed: ${it.message}") }
                refreshUi()
            }
        }
    }

    private fun resetSession() {
        target = null
        targetPid = -1
        hasResults = false
        frozenCount = 0
        liveCard = null
        thinking = null
        feed.removeAllViews()
    }

    private fun loadProcesses() {
        if (client == null) return fail("Connect first")
        val f = filter.text.toString().trim()
        prefs.edit().putString("filter", f).apply()
        rpc("processes", JSONObject().put("filter", f)) { r ->
            procList.removeAllViews()
            val ps = r.getJSONArray("processes")
            if (ps.length() == 0) procList.addView(label("No process matches “$f”", 13f, P.MUTED))
            for (i in 0 until ps.length()) {
                val p = ps.getJSONObject(i)
                val pid = p.getInt("pid")
                val name = p.getString("name")
                procList.addView(vbox().apply {
                    background = pressable(if (pid == targetPid) P.SURFACE2 else 0, 12)
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    addView(label(name, 15f, bold = true))
                    addView(label("$pid  ·  ${p.getString("cmdline")}", 12f, P.MUTED).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    setOnClickListener { attach(pid, name) }
                })
            }
        }
    }

    private fun attach(pid: Int, name: String) = rpc("attach", JSONObject().put("pid", pid)) {
        resetSession() // the daemon drops results and freezes on attach: start a fresh chat
        target = "$name · $pid"
        targetPid = pid
        closeDrawer()
        refreshUi()
    }

    private fun send() {
        val s = input.text.toString().trim()
        if (s.isEmpty() || pending > 0) return
        val m = parseMatch(scanType, s) ?: return fail("“$s” is not a valid $scanType. Try 100, 10..20 or 1.5~0.1")
        input.setText("")
        if (hasResults) scan("next_scan", m, s, "Filtering…")
        else scan("scan", m.put("type", scanType), "$s  ·  $scanType", "Scanning…")
    }

    private fun compare(cmp: String) =
        scan("next_scan", JSONObject().put("cmp", cmp), cmp.replaceFirstChar { it.uppercase() }, "Comparing…")

    private fun unknownScan() =
        scan("scan", JSONObject().put("type", scanType), "Unknown value  ·  $scanType", "Taking a snapshot…")

    private fun scan(method: String, params: JSONObject, said: String, doing: String) {
        if (pending > 0) return
        if (client == null || target == null) return fail("Pick a process first: open the menu")
        userMsg(said)
        rpc(method, params, doing) { r ->
            hasResults = true
            retireCard()
            val count = r.getInt("count")
            when {
                count == 0 -> reply("No matches left. Start a new scan.")
                count <= shown -> showResults(count)
                else -> reply("${"%,d".format(count)} matches. Change it in the game, then send the new value " +
                    "or tap a filter.")
            }
        }
    }

    private fun showResults(count: Int) = rpc("results", JSONObject().put("limit", shown), "Reading values…") { r ->
        val box = reply(if (count == 1) "Found it. Tap to edit, lock to freeze." else "$count matches.")
        val card = vbox()
        fillCard(card, r)
        box.addView(card, lp(t = 10))
        liveCard = card
    }

    private fun retireCard() {
        liveCard?.let { it.getChildAt(it.childCount - 1).visibility = View.GONE } // its refresh footer
        liveCard = null
    }

    private fun refreshCard() {
        val card = liveCard ?: return
        rpc("results", JSONObject().put("limit", shown)) { fillCard(card, it) }
    }

    private fun fillCard(card: LinearLayout, r: JSONObject) {
        card.removeAllViews()
        card.background = rounded(P.SURFACE, 16, P.BORDER)
        val rows = r.getJSONArray("results")
        for (i in 0 until rows.length()) {
            if (i > 0) card.addView(divider())
            card.addView(resultRow(rows.getJSONObject(i)))
        }
        card.addView(hbox().apply {
            setPadding(dp(14), dp(2), dp(4), dp(2))
            addView(label("Values as of now", 12f, P.MUTED), lp(0, weight = 1f))
            addView(label("Refresh", 13f, P.ACCENT, bold = true).apply {
                background = pressable(0, 14)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setOnClickListener { refreshCard() }
            })
        })
    }

    private fun resultRow(o: JSONObject): View {
        val addr = o.getString("address")
        val value = o.opt("value").takeUnless { it == JSONObject.NULL }
        val prev = o.opt("previous").takeUnless { it == JSONObject.NULL }
        val frozen = o.optBoolean("frozen")
        val delta = label(size = 12f)
        if (value is Number && prev is Number && value.toDouble() != prev.toDouble()) {
            val up = value.toDouble() > prev.toDouble()
            delta.text = "${if (up) "▲" else "▼"} from ${fmt(prev)}"
            delta.setTextColor(if (up) P.GREEN else P.RED)
        }
        return hbox().apply {
            background = pressable(0, 0)
            setPadding(dp(14), dp(8), dp(4), dp(8))
            addView(vbox().apply {
                addView(label(value?.let(::fmt) ?: "?", 17f, mono = true))
                addView(label(addr, 12f, P.MUTED, mono = true), lp(t = 2))
            }, lp(0, weight = 1f))
            addView(delta, lpWrap(r = 4))
            addView(iconButton(if (frozen) R.drawable.ic_lock else R.drawable.ic_lock_open,
                if (frozen) P.ACCENT else P.MUTED) { toggleFreeze(addr, value, frozen) })
            setOnClickListener { editValue(addr, value, frozen) }
        }
    }

    private fun editValue(addr: String, value: Any?, frozen: Boolean) {
        val f = field("New $scanType value", value?.toString() ?: "", NUMBER_INPUT).apply { selectAll() }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(f)
        }
        AlertDialog.Builder(this)
            .setTitle("Edit value")
            .setMessage("$addr · $scanType" + if (frozen) " · frozen" else "")
            .setView(wrap)
            .setPositiveButton("Write") { _, _ -> write(addr, f.text.toString().trim(), freeze = frozen) }
            .apply { if (!frozen) setNeutralButton("Write & freeze") { _, _ -> write(addr, f.text.toString().trim(), true) } }
            .setNegativeButton("Cancel", null)
            .show()
        f.requestFocus()
    }

    /** A frozen address is written by freezing it again: a plain write would be undone by the freezer. */
    private fun write(addr: String, s: String, freeze: Boolean) {
        val v = parseNumber(scanType, s) ?: return fail("“$s” is not a valid $scanType")
        userMsg(if (freeze) "Freeze ${short(addr)} at $s" else "Set ${short(addr)} to $s")
        val params = JSONObject().put("address", addr).put("type", scanType).put("value", v)
        rpc(if (freeze) "freeze" else "write", params, if (freeze) "Freezing…" else "Writing…") {
            reply(if (freeze) "Frozen. The daemon rewrites it every 50 ms." else "Written.")
            refreshFrozen()
            refreshCard()
        }
    }

    private fun toggleFreeze(addr: String, value: Any?, frozen: Boolean) {
        if (!frozen) return value?.let { write(addr, it.toString(), freeze = true) } ?: fail("Cannot read that address")
        unfreeze(addr)
    }

    private fun unfreeze(addr: String) {
        userMsg("Unfreeze ${short(addr)}")
        rpc("unfreeze", JSONObject().put("address", addr), "Unfreezing…") {
            reply("Unfrozen. The game controls it again.")
            refreshFrozen()
            refreshCard()
        }
    }

    private fun refreshFrozen() = rpc("frozen") { frozenCount = it.getJSONArray("frozen").length() }

    private fun showFrozen() = rpc("frozen") { r ->
        val list = r.getJSONArray("frozen")
        frozenCount = list.length()
        if (frozenCount == 0) return@rpc
        val items = (0 until list.length()).map { list.getJSONObject(it) }
        AlertDialog.Builder(this)
            .setTitle("Frozen · tap one to unfreeze")
            .setItems(items.map { "${it.getString("address")}  =  ${fmt(it.get("value"))}  (${it.getString("type")})" }
                .toTypedArray()) { _, i -> unfreeze(items[i].getString("address")) }
            .setPositiveButton("Done", null)
            .show()
    }

    private fun newScan() {
        if (pending > 0) return
        hasResults = false
        liveCard = null
        feed.removeAllViews()
        refreshUi()
    }

    private fun pickType(anchor: View) {
        if (hasResults) return Toast.makeText(this, "Start a new scan to change the type", Toast.LENGTH_SHORT).show()
        PopupMenu(this, anchor).apply {
            types.forEach { menu.add(it) }
            setOnMenuItemClickListener { scanType = it.title.toString(); refreshUi(); true }
            show()
        }
    }

    // ---------- plumbing ----------

    /** Runs one request on the io thread. With [doing], shows a progress line in the feed meanwhile. */
    private fun rpc(method: String, params: JSONObject = JSONObject(), doing: String? = null, onOk: (JSONObject) -> Unit) {
        val c = client ?: return fail("Not connected: open the menu")
        if (doing != null && thinking == null) showThinking(doing)
        pending++
        refreshUi()
        io.execute {
            val outcome: () -> Unit = try {
                val r = c.call(method, params)
                fun() { onOk(r) }
            } catch (e: DaemonError) {
                fun() { fail(e.message ?: e.code) }
            } catch (e: Exception) { // socket broken: drop the connection
                c.close()
                fun() {
                    if (client === c) {
                        client = null
                        resetSession()
                        connStatus.text = "Disconnected"
                        connStatus.setTextColor(P.RED)
                        fail("Disconnected: ${e.message}. Open the menu to reconnect.")
                    }
                }
            }
            runOnUiThread {
                if (--pending == 0) {
                    thinking?.let(feed::removeView)
                    thinking = null
                }
                outcome()
                refreshUi()
            }
        }
    }

    private fun openDrawer() {
        hideKeyboard()
        drawer.visibility = View.VISIBLE
        scrim.visibility = View.VISIBLE
        drawer.translationX = -drawerWidth.toFloat()
        drawer.animate().translationX(0f).setDuration(200).start()
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(200).start()
        if (client != null) loadProcesses()
    }

    private fun closeDrawer() {
        hideKeyboard()
        drawer.animate().translationX(-drawerWidth.toFloat()).setDuration(180)
            .withEndAction { drawer.visibility = View.GONE }.start()
        scrim.animate().alpha(0f).setDuration(180).withEndAction { scrim.visibility = View.GONE }.start()
    }

    private fun focusInput() {
        input.requestFocus()
        getSystemService(InputMethodManager::class.java).showSoftInput(input, 0)
    }

    private fun hideKeyboard() =
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(window.decorView.windowToken, 0)

    private fun parseNumber(t: String, s: String): Any? =
        if (t.startsWith("f")) s.trim().toDoubleOrNull() else s.trim().toBigIntegerOrNull()

    /** "100" exact, "10..20" range, "1.5~0.1" value ± tolerance, as in PROTOCOL.md. */
    private fun parseMatch(t: String, s: String): JSONObject? {
        if (".." in s) {
            val (a, b) = s.split("..", limit = 2)
            return JSONObject().put("min", parseNumber(t, a) ?: return null).put("max", parseNumber(t, b) ?: return null)
        }
        if ("~" in s) {
            val (a, b) = s.split("~", limit = 2)
            return JSONObject().put("value", parseNumber(t, a) ?: return null)
                .put("tolerance", b.trim().toDoubleOrNull() ?: return null)
        }
        return JSONObject().put("value", parseNumber(t, s) ?: return null)
    }

    private fun fmt(v: Any): String =
        if (v is Double) BigDecimal(v).round(MathContext(7)).stripTrailingZeros().toPlainString() else v.toString()

    private fun short(addr: String) = if (addr.length > 10) "…" + addr.takeLast(6) else addr
}
