package dev.remotecheat

import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import org.json.JSONObject
import dev.remotecheat.Palette as P

class MainActivity : Activity() {
    private lateinit var s: Session
    private val prefs by lazy { getPreferences(MODE_PRIVATE) }
    private lateinit var drawer: LinearLayout
    private lateinit var scrim: View
    private lateinit var host: EditText
    private lateinit var port: EditText
    private lateinit var token: EditText
    private lateinit var filter: EditText
    private lateinit var status: TextView
    private lateinit var processList: LinearLayout
    private lateinit var subtitle: TextView
    private lateinit var tabs: LinearLayout
    private lateinit var track: FrameLayout
    private lateinit var selection: View
    private lateinit var tools: LinearLayout
    private lateinit var feed: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var composer: LinearLayout
    private lateinit var input: EditText
    private lateinit var typeChip: TextView
    private lateinit var filters: LinearLayout
    private lateinit var busyBar: LinearLayout
    private lateinit var busyLabel: TextView
    private lateinit var progress: ProgressBar
    private lateinit var cancel: TextView
    private val watchViews = mutableMapOf<String, Pair<TextView, Trace>>()
    private var stats: TextView? = null
    private var countAnimation: ValueAnimator? = null
    private var animateCount = false
    private var previousTab = 0
    private var notice: Toast? = null
    private val profileKey get() = "profile." + s.target

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        s = lastNonConfigurationInstance as? Session ?: Session()
        s.ui = this
        val root = FrameLayout(this)
        scrim = View(this).apply {
            setBackgroundColor(0xA6000000.toInt())
            visibility = View.GONE
            setOnClickListener { closeDrawer() }
        }
        val main = vbox()
        main.addView(header())
        track = tabBar()
        main.addView(track, lp(l = 16, r = 16, t = 4, b = 4))
        feed = vbox().apply { setPadding(dp(16), dp(12), dp(16), dp(16)) }
        scroll = ScrollView(this).apply { addView(feed) }
        main.addView(scroll, lp(h = 0, weight = 1f))
        busyBar = busyPanel()
        main.addView(busyBar, lp(l = 16, r = 16, b = 8))
        composer = searchBar()
        main.addView(composer)
        root.addView(main)
        root.addView(scrim)
        drawer = drawerPanel().apply { visibility = View.GONE }
        val width = minOf(dp(360), resources.displayMetrics.widthPixels * 9 / 10)
        root.addView(drawer, FrameLayout.LayoutParams(width, MATCH_PARENT))
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(root)
        input.setText(savedInstanceState?.getString("draft"))
        render(true)
        if (savedInstanceState?.getBoolean("drawer") == true) openDrawer()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("draft", input.text.toString())
        out.putBoolean("drawer", drawer.visibility == View.VISIBLE)
    }

    @Deprecated("Activity recreation")
    override fun onRetainNonConfigurationInstance(): Any = s

    override fun onDestroy() {
        s.ui = null
        countAnimation?.cancel()
        if (!isChangingConfigurations) s.close()
        super.onDestroy()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (s.pid >= 0 && drawer.visibility != View.VISIBLE &&
                ((s.tab == 1 && s.live && s.watches.isNotEmpty()) || s.frozen.isNotEmpty())) {
                s.refresh(silent = true)
            }
            feed.postDelayed(this, 1000)
        }
    }

    override fun onResume() {
        super.onResume()
        feed.postDelayed(tick, 1000)
    }

    override fun onPause() {
        feed.removeCallbacks(tick)
        super.onPause()
    }

    @Deprecated("Activity navigation")
    override fun onBackPressed() {
        when {
            drawer.visibility == View.VISIBLE -> closeDrawer()
            s.tab != 0 -> selectTab(0)
            else -> super.onBackPressed()
        }
    }

    private fun hideKeyboard() = getSystemService(InputMethodManager::class.java)
        .hideSoftInputFromWindow(window.decorView.windowToken, 0)

    private fun title(text: String) = label(text, 26f, P.TEXT, true).apply { letterSpacing = -0.035f }

    private fun caption(text: String, color: Int = P.ACCENT) =
        label(text.uppercase(), 11f, color, true).apply { letterSpacing = 0.13f }

    private fun strip(row: LinearLayout) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        addView(row)
    }

    private fun header() = hbox().apply {
        setPadding(dp(4), dp(8), dp(4), dp(4))
        addView(iconButton(R.drawable.ic_menu, P.TEXT, "Connection and processes") { openDrawer() })
        addView(vbox().apply {
            addView(label("Remote Cheat", 18f, P.TEXT, true))
            subtitle = label(size = 12f).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(subtitle)
            setOnClickListener { openDrawer() }
        }, lp(0, weight = 1f))
        tools = hbox()
        addView(tools)
    }

    private fun busyPanel() = hbox().apply {
        progress = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
            progressTintList = ColorStateList.valueOf(P.ACCENT)
            indeterminateTintList = progressTintList
        }
        busyLabel = label(size = 13f, color = P.MUTED)
        addView(vbox().apply {
            addView(busyLabel)
            addView(progress, lp(h = dp(8)))
        }, lp(0, weight = 1f))
        cancel = action("Cancel") { s.cancelled = true; showBusy() }
        addView(cancel, lpWrap(l = 12))
    }

    private val revealProgress = Runnable { busyBar.visibility = View.VISIBLE }

    fun showBusy() {
        busyBar.removeCallbacks(revealProgress)
        when {
            s.busy.isEmpty() -> busyBar.visibility = View.GONE
            s.progress >= 0 -> busyBar.visibility = View.VISIBLE
            else -> busyBar.postDelayed(revealProgress, 140)
        }
        cancel.visibility = if (s.busy == "Scanning" && s.extended) View.VISIBLE else View.GONE
        busyLabel.text = when {
            s.cancelled -> "Cancelling…"
            s.progress < 0 -> s.busy + "…"
            else -> "Scanning  ·  ${s.progress}%"
        }
        progress.isIndeterminate = s.progress < 0
        if (s.progress >= 0) progress.setProgress(s.progress, true)
        if (drawer.visibility == View.VISIBLE && s.busy.isNotEmpty()) status.text = busyLabel.text
    }

    private fun tabBar() = FrameLayout(this).apply {
        background = rounded(P.SURFACE, 18)
        setPadding(dp(3), dp(3), dp(3), dp(3))
        selection = View(this@MainActivity).apply { background = rounded(P.SURFACE2, 15) }
        addView(selection, FrameLayout.LayoutParams(0, 0))
        tabs = hbox()
        for ((i, text) in listOf("Search", "Watchlist", "History").withIndex()) {
            tabs.addView(label(text, 14f, P.MUTED, true).apply {
                gravity = Gravity.CENTER
                background = pressable(0, 15)
                minHeight = dp(48)
                setOnClickListener { selectTab(i) }
            }, lp(0, weight = 1f))
        }
        tabs.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val tab = tabs.getChildAt(s.tab)
            selection.layoutParams = FrameLayout.LayoutParams(tab.width, tabs.height)
            selection.translationX = tab.left.toFloat()
        }
        addView(tabs, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun searchBar() = vbox().apply {
        filters = hbox().apply { setPadding(dp(16), 0, dp(8), 0) }
        addView(strip(filters), lp(b = 8))
        val bar = hbox().apply {
            background = rounded(P.SURFACE, 24, P.BORDER)
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }
        typeChip = action("") { pickType() }
        bar.addView(typeChip)
        input = field("Value", null, NUMBER_INPUT).apply {
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, id, _ ->
                (id == EditorInfo.IME_ACTION_SEND).also { if (it) send() }
            }
        }
        bar.addView(input, lp(0, weight = 1f))
        bar.addView(iconButton(R.drawable.ic_arrow_up, P.BG, "Search") { send() }.apply {
            background = pressable(P.ACCENT, 18)
        })
        addView(bar, lp(l = 14, r = 14, b = 12))
    }

    fun render(top: Boolean = false) {
        val attached = s.pid >= 0
        subtitle.text = when {
            !s.connected -> "Offline"
            !attached -> "Connected  ·  Pick a game"
            s.practice -> "Practice  ·  Private board"
            else -> "${s.target}  ·  ${s.pid}" + if (s.readOnly) "  ·  Read only" else ""
        }
        subtitle.setTextColor(if (s.connected) P.ACCENT else P.MUTED)
        tools.removeAllViews()
        if (s.frozen.isNotEmpty()) tools.addView(chip("${s.frozen.size}", R.drawable.ic_lock) { freezes() }.apply {
            contentDescription = "${s.frozen.size} frozen values"
        })
        if (attached) tools.addView(iconButton(R.drawable.ic_add, P.TEXT, "New search") { newSearch() })
        track.visibility = if (attached) View.VISIBLE else View.GONE
        for (i in 0 until tabs.childCount) {
            val text = tabs.getChildAt(i) as TextView
            text.isSelected = i == s.tab
            text.setTextColor(if (text.isSelected) P.ACCENT else P.MUTED)
        }
        if (s.tab != previousTab) {
            selection.animate().translationX(tabs.getChildAt(s.tab).left.toFloat()).setDuration(230)
                .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)).start()
        }
        composer.visibility = if (attached && s.tab == 0 && s.count != 0L) View.VISIBLE else View.GONE
        if (attached && s.tab == 0) updateFilters()
        showBusy()
        countAnimation?.cancel()
        watchViews.clear()
        stats = null
        feed.removeAllViews()
        if (!attached) welcome() else {
            if (s.practice && s.tab != 2) practicePanel()
            when (s.tab) {
                0 -> search()
                1 -> watchlist()
                2 -> history()
            }
        }
        if (top || previousTab != s.tab) {
            scroll.scrollTo(0, 0)
            feed.enter((s.tab - previousTab).coerceIn(-1, 1) * 22, if (s.tab == previousTab) 10 else 0)
        }
        previousTab = s.tab
    }

    private fun selectTab(tab: Int) {
        if (s.tab == tab) return
        hideKeyboard()
        s.tab = tab
        render(true)
        if (tab == 1 && s.watches.isNotEmpty()) s.refresh(silent = true)
    }

    private fun welcome() {
        feed.addView(panel().apply {
            addView(hbox().apply {
                addView(icon(R.drawable.ic_chip, P.ACCENT))
                addView(caption(if (s.connected) "Ready to explore" else "Game memory"), lpWrap(l = 10))
            })
            addView(title(if (s.connected) "Choose your game" else "Find a value.\nSee it change."), lp(t = 18))
            addView(Trace(this@MainActivity).apply {
                points = listOf(2.0,2.0,3.0,2.5,3.0,6.0,2.0,1.5,2.0,2.0,4.0,4.0,7.0,6.5,7.0,8.0)
                scaleX = 0f
                pivotX = 0f
                animate().scaleX(1f).setDuration(520).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            }, lp(h = dp(88), t = 18, b = 12))
            if (!s.connected) {
                addView(label("Connect to the daemon on your PC to search, pin and follow live values.", 15f, P.MUTED))
                addView(action("Connect to PC", true) { openDrawer() }, lp(t = 18))
            } else if (s.info?.optBoolean("practice_only") != true) {
                addView(action("Browse processes", true) { openDrawer() })
            }
        })
        if (s.connected && s.extended) feed.addView(panel().apply {
            addView(caption("Practice", P.LILAC))
            addView(label("Find the real health counter", 19f, P.TEXT, true), lp(t = 8))
            addView(label("One decoy, three discoveries. Try the controls on a private board.", 14f, P.MUTED), lp(t = 6))
            addView(action("Start practice", s.info?.optBoolean("practice_only") == true) { s.attach(0) }, lp(t = 16))
        }, lp(t = 12))
        if (!s.connected) {
            feed.addView(caption("First time?", P.LILAC), lp(t = 26, l = 4))
            feed.addView(label("Start a practice session on your PC with", 14f, P.MUTED), lp(t = 8, l = 4))
            feed.addView(label("remote-cheat-daemon --practice-only", 13f, P.TEXT, mono = true)
                .apply { setTextIsSelectable(true) }, lp(t = 8, l = 4))
            feed.addView(label("For USB, run adb reverse tcp:7777 tcp:7777 and connect to 127.0.0.1.", 14f, P.MUTED), lp(t = 10, l = 4))
        }
    }

    private fun drawerPanel(): LinearLayout {
        val column = vbox().apply { setPadding(dp(18), dp(16), dp(18), dp(32)) }
        column.addView(title("Connection"))
        host = field("Host or IP", prefs.getString("host", "127.0.0.1"))
        port = field("Port", prefs.getString("port", "7777"), InputType.TYPE_CLASS_NUMBER)
        token = field("Session token", prefs.getString("token", ""),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        column.addView(host, lp(t = 16))
        column.addView(hbox().apply {
            addView(port, lp(0, weight = 1f, r = 8))
            addView(token, lp(0, weight = 2f))
        }, lp(t = 10))
        column.addView(action("Connect", true) {
            val h = host.text.toString().trim()
            val p = port.text.toString().toIntOrNull()
            val secret = token.text.toString().trim()
            if (h.isEmpty() || p == null || p !in 1..65535 || secret.isEmpty()) {
                error("Enter host, port (1–65535) and token")
            } else {
                hideKeyboard()
                s.connect(h, p, secret)
            }
        }, lp(t = 12))
        status = label(size = 14f, color = P.MUTED)
        column.addView(status, lp(t = 12, b = 10))
        filter = field("Filter processes", prefs.getString("filter", "")).apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, _, _ -> loadProcesses(); true }
        }
        column.addView(hbox().apply {
            addView(filter, lp(0, weight = 1f))
            addView(iconButton(R.drawable.ic_refresh, P.TEXT, "Refresh processes") { loadProcesses() })
        })
        processList = vbox()
        column.addView(processList, lp(t = 8))
        return vbox().apply {
            setBackgroundColor(P.SURFACE)
            isClickable = true
            addView(ScrollView(this@MainActivity).apply { addView(column) })
        }
    }

    private fun loadProcesses() {
        if (!s.connected) return error("Connect first")
        hideKeyboard()
        val f = filter.text.toString().trim()
        prefs.edit().putString("filter", f).apply()
        s.processes(f)
    }

    fun connected() {
        prefs.edit().putString("host", host.text.toString().trim()).putString("port", port.text.toString())
            .remove("token").apply()
        input.setText("")
        render(true)
        if (s.info?.optBoolean("practice_only") == true) closeDrawer() else loadProcesses()
    }

    fun showProcesses() {
        processList.removeAllViews()
        status.setTextColor(P.ACCENT)
        status.text = if (s.readOnly) "Connected  ·  Read only" else "Connected"
        if (s.pid >= 0) processList.addView(action("Detach from ${s.target}") { s.detach() }, lp(b = 8))
        if (s.extended) processList.addView(action(if (s.practice) "Reset practice" else "Start practice") {
            s.attach(0)
        }, lp(b = 8))
        if (s.processes.isEmpty() && s.info?.optBoolean("practice_only") != true)
            processList.addView(label("No matching processes", 14f, P.MUTED))
        for (p in s.processes) {
            val id = p.getInt("pid")
            processList.addView(vbox().apply {
                background = pressable(if (id == s.pid) P.SURFACE2 else 0, 12)
                setPadding(dp(10), dp(12), dp(10), dp(12))
                addView(label(p.getString("name"), 15f, P.TEXT, true))
                addView(label("$id  ·  ${p.getString("cmdline")}", 12f, P.MUTED).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                setOnClickListener { if (id == s.pid) closeDrawer() else s.attach(id) }
            })
        }
    }

    fun targetChanged() {
        input.setText("")
        closeDrawer()
        render(true)
    }

    private fun openDrawer() {
        hideKeyboard()
        scrim.visibility = View.VISIBLE
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(180).start()
        drawer.visibility = View.VISIBLE
        drawer.enter(-36, 0)
        if (s.connected) {
            showProcesses()
            if (s.info?.optBoolean("practice_only") != true) loadProcesses()
        } else {
            status.setText(R.string.transport_hint)
            processList.removeAllViews()
        }
    }

    private fun closeDrawer() {
        hideKeyboard()
        drawer.animate().translationX(-dp(36).toFloat()).alpha(0f).setDuration(160)
            .withEndAction { drawer.visibility = View.GONE }.start()
        scrim.animate().alpha(0f).setDuration(160).withEndAction { scrim.visibility = View.GONE }.start()
    }

    fun error(message: String) {
        if (drawer.visibility == View.VISIBLE) {
            status.text = message
            status.setTextColor(P.RED)
            if (!s.connected) processList.removeAllViews()
        } else {
            notice?.cancel()
            notice = Toast.makeText(this, message, Toast.LENGTH_SHORT).apply { show() }
        }
    }

    private fun practicePanel() {
        val board = s.board ?: return
        val goals = board.getJSONArray("found")
        val count = goals.length()
        val best = prefs.getInt("best", Int.MAX_VALUE)
        if (count == 3 && s.attempts < best) prefs.edit().putInt("best", s.attempts).apply()
        feed.addView(panel().apply {
            addView(hbox().apply {
                addView(caption("Practice   $count / 3", P.LILAC), lp(0, weight = 1f))
                addView(label(if (s.attempts == 1) "1 scan" else "${s.attempts} scans", 12f, P.MUTED))
            })
            stats = label(size = 15f, bold = true)
            addView(stats, lp(t = 8))
            addView(strip(hbox().apply {
                for ((text, action) in listOf("Hit" to "hit", "Heal" to "heal", "+5 coins" to "collect", "Boost" to "boost")) {
                    addView(chip(text) {
                        s.refresh("play", JSONObject().put("action", action))
                    }, lpWrap(r = 6))
                }
            }), lp(t = 10))
            val hint = when {
                count == 3 -> "All three found! Best run · ${minOf(best, s.attempts)} scans"
                "health" !in goals.toString() -> "Pin health. One of the two counters is a decoy."
                "coins" !in goals.toString() -> "Pin coins. Try collecting five between searches."
                else -> "Pin speed. Pick f32 for decimal values."
            }
            addView(label(hint, 13f, P.MUTED), lp(t = 8))
        }, lp(b = 14))
        updateValues()
    }

    private fun pickType() {
        if (s.busy.isNotEmpty()) return
        if (s.count != null) return error("Start a new search to change type")
        PopupMenu(this, typeChip).apply {
            types.forEach { menu.add(it) }
            setOnMenuItemClickListener { s.type = it.title.toString(); updateFilters(); true }
            show()
        }
    }

    private fun newSearch() {
        if (s.busy.isNotEmpty()) return
        input.setText("")
        s.reset()
    }

    private fun updateFilters() {
        val first = s.count == null
        typeChip.text = if (first) "${s.type} ▾" else s.type
        input.hint = if (first) "Value to find" else "New value"
        filters.removeAllViews()
        (filters.parent as HorizontalScrollView).scrollTo(0, 0)
        fun add(text: String, click: () -> Unit) = filters.addView(chip(text, onClick = click), lpWrap(r = 8))
        if (first) add("Unknown value") { submit("Unknown", JSONObject()) }
        else {
            for (op in listOf("Decreased", "Increased", "Unchanged", "Changed"))
                add(op) { submit(op, JSONObject().put("cmp", op.lowercase())) }
            if (s.extended) add("Changed by") { queryDialog("Changed by") }
        }
        add("Range") { queryDialog("Range") }
        add("Approximate") { queryDialog("Approximate") }
    }

    private fun queryDialog(mode: String) {
        val delta = mode == "Changed by"
        val a = field(when (mode) {
            "Range" -> "Minimum"
            "Changed by" -> "Signed change, e.g. -5"
            else -> "Value"
        }, null, NUMBER_INPUT)
        val b = field(if (mode == "Range") "Maximum" else "Tolerance", null, NUMBER_INPUT)
        val box = vbox().apply {
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(a)
            if (!delta) addView(b, lp(t = 8))
        }
        AlertDialog.Builder(this).setTitle("$mode · ${s.type}").setView(box)
            .setPositiveButton("Search") { _, _ ->
                if (delta) {
                    val value = number(s.type, a.text.toString()) ?: return@setPositiveButton error("Invalid change")
                    submit("Change $value", JSONObject().put("delta", value))
                } else {
                    val query = a.text.toString() + (if (mode == "Range") ".." else "~") + b.text.toString()
                    input.setText(query)
                    send()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun send() {
        val text = input.text.toString().trim()
        val params = match(s.type, text) ?: return error("Enter a ${s.type} value, range or tolerance")
        submit(text, params)
    }

    private fun submit(label: String, params: JSONObject) {
        if (s.busy.isNotEmpty()) return
        hideKeyboard()
        s.scan(label, params)
    }

    private fun undo() = s.scan("Undo filter", JSONObject(), undo = true)

    fun searchCompleted() {
        input.setText("")
        animateCount = true
        render(true)
    }

    private fun search() {
        val n = s.count
        if (n == null) {
            feed.addView(title("What can you see?"), lp(t = 6, b = 12))
            fun option(name: String, detail: String, click: () -> Unit) {
                feed.addView(vbox().apply {
                    background = pressable(P.SURFACE, 18, P.BORDER)
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    addView(label(name, 16f, P.TEXT, true))
                    addView(label(detail, 14f, P.MUTED), lp(t = 4))
                    setOnClickListener { click() }
                }, lp(b = 10))
            }
            option("An exact number", "Type a count like 100 or 25 below.") {
                input.requestFocus()
                getSystemService(InputMethodManager::class.java).showSoftInput(input, 0)
            }
            option("A bar or hidden value", "Take a snapshot, then filter by how it changes.") {
                submit("Unknown", JSONObject())
            }
            option("A decimal", "Search a range such as 1.4 to 1.6 using f32.") {
                if (s.busy.isNotEmpty()) return@option
                s.type = "f32"
                updateFilters()
                queryDialog("Range")
            }
            return
        }
        val last = s.history.last()
        val previous = s.history.getOrNull(s.history.lastIndex - 1)?.count
        val amount = label("%,d".format(n), 32f, if (n == 0L) P.RED else P.ACCENT, true)
        feed.addView(hbox().apply {
            addView(vbox().apply {
                addView(caption(if (n == 1L) "One candidate" else "Matches", P.MUTED))
                addView(amount)
            }, lp(0, weight = 1f))
            if (s.canUndo) addView(action("Undo") { undo() })
        })
        if (animateCount && !last.first && previous != null && previous != n) {
            countAnimation = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 340
                addUpdateListener {
                    val f = it.animatedValue as Float
                    amount.text = "%,d".format(n + ((previous - n) * (1.0 - f)).toLong())
                }
                start()
            }
        }
        animateCount = false
        val hint = when {
            n == 0L && s.canUndo -> "Try undoing the last filter to recover your candidates."
            n == 0L -> "No matches. Try a new search with a range or another type."
            n == 1L -> "Confirm the value in your game before editing."
            n <= PAGE_SIZE -> "Change something in the game and refresh to compare."
            else -> "Change the value, then type it below or pick a filter."
        }
        feed.addView(label("${last.label}   ·   $hint", 14f, P.MUTED), lp(t = 4, b = 12))
        if (n == 0L) {
            feed.addView(action("New search") { newSearch() })
            return
        }
        if (s.results.isEmpty()) {
            feed.addView(action("Show first ${minOf(n, PAGE_SIZE.toLong())}") { s.page(0) })
            return
        }
        feed.addView(hbox().apply {
            addView(caption("${s.offset + 1}–${s.offset + s.results.size} of ${"%,d".format(n)}", P.MUTED), lp(0, weight = 1f))
            addView(iconButton(R.drawable.ic_refresh, P.TEXT, "Refresh results") { s.page(s.offset) })
        })
        val rows = vbox().apply { background = rounded(P.SURFACE, 20, P.BORDER) }
        for (r in s.results) {
            if (rows.childCount > 0) rows.addView(divider())
            rows.addView(resultRow(r))
        }
        feed.addView(rows)
        val more = s.offset + s.results.size < n
        if (more || s.offset > 0) feed.addView(hbox().apply {
            if (s.offset > 0) addView(action("Previous") { changePage(s.offset - PAGE_SIZE) }, lp(0, weight = 1f, r = 4))
            if (more) addView(action("Next") { changePage(s.offset + PAGE_SIZE) }, lp(0, weight = 1f, l = 4))
        }, lp(t = 12))
    }

    private fun changePage(start: Long) {
        s.page(start)
        scroll.smoothScrollTo(0, 0)
    }

    private fun resultRow(r: JSONObject) = hbox().apply {
        val addr = r.getString("address")
        val value = r.opt("value")
        val prev = r.opt("previous")
        val pin = s.watches.find { it.getString("address") == addr }
        setPadding(dp(14), dp(8), dp(4), dp(8))
        val info = vbox().apply {
            addView(label(fmt(value), 18f, P.TEXT, mono = true))
            addView(label(addr, 12f, P.MUTED, mono = true))
            if (value is Number && prev is Number && value.toDouble() != prev.toDouble())
                addView(label("Was ${fmt(prev)}", 12f, P.LILAC))
            if (!s.readOnly) {
                background = pressable(0, 10)
                minimumHeight = dp(48)
                setOnClickListener { edit(r, s.type) }
            }
        }
        addView(info, lp(0, weight = 1f))
        if (s.extended) addView(pinButton(addr, s.type, pin))
        if (!s.readOnly) addView(lockButton(r, s.type))
    }

    private fun pinButton(addr: String, type: String, pin: JSONObject?) =
        iconButton(R.drawable.ic_pin, if (pin == null) P.MUTED else P.LILAC,
            if (pin == null) "Watch $addr" else "Manage ${pin.optString("name")}") {
            if (s.busy.isNotEmpty()) return@iconButton
            val name = field("Name, e.g. Health", pin?.getString("name"))
            val wrap = vbox().apply {
                setPadding(dp(20), dp(14), dp(20), 0)
                addView(name)
            }
            val params = JSONObject().put("address", addr)
            AlertDialog.Builder(this).setTitle("Watch value").setMessage("$addr  ·  $type").setView(wrap)
                .setPositiveButton("Save") { _, _ ->
                    s.refresh("watch", params.put("type", type).put("name", name.text.toString().trim()))
                }.apply {
                    if (pin != null) setNeutralButton("Remove") { _, _ -> s.refresh("unwatch", params) }
                }.setNegativeButton("Cancel", null).show()
        }

    fun bookmarked() {
        feed.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        selectTab(1)
    }

    private fun lockButton(r: JSONObject, type: String, watch: Boolean = false): View {
        val addr = r.getString("address")
        val frozen = r.getBoolean("frozen")
        return iconButton(if (frozen) R.drawable.ic_lock else R.drawable.ic_lock_open,
            if (frozen) P.ACCENT else P.MUTED, (if (frozen) "Unfreeze " else "Freeze ") + addr) {
            val current = if (watch) s.watches.find { it.getString("address") == addr } ?: return@iconButton else r
            if (frozen) s.refresh("unfreeze", JSONObject().put("address", addr))
            else if (current.isNull("value")) error("Value unavailable")
            else write(addr, type, current.getString("value"), true)
        }
    }

    private fun edit(r: JSONObject, type: String) {
        if (s.busy.isNotEmpty()) return
        val addr = r.getString("address")
        val frozen = r.getBoolean("frozen")
        val field = field("New value", if (r.isNull("value")) "" else r.getString("value"), NUMBER_INPUT)
        val wrap = vbox().apply {
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(field)
            field.selectAll()
        }
        AlertDialog.Builder(this).setTitle(if (frozen) "Update freeze" else "Edit value")
            .setMessage("$addr  ·  $type").setView(wrap)
            .setPositiveButton("Write") { _, _ -> write(addr, type, field.text.toString(), frozen) }
            .apply {
                if (!frozen) setNeutralButton("Write & freeze") { _, _ -> write(addr, type, field.text.toString(), true) }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun write(addr: String, type: String, text: String, freeze: Boolean) {
        val v = number(type, text) ?: return error("Invalid $type value")
        s.refresh(if (freeze) "freeze" else "write",
            JSONObject().put("address", addr).put("type", type).put("value", v))
    }

    private fun freezes() {
        val items = s.frozen
        AlertDialog.Builder(this).setTitle("Tap to unfreeze")
            .setItems(items.map { "${it.getString("address")}   ·   ${fmt(it.get("value"))}  ${it.getString("type")}" }
                .toTypedArray()) { _, i ->
                s.refresh("unfreeze", JSONObject().put("address", items[i].getString("address")))
            }.apply { if (s.extended) setNeutralButton("Unfreeze all") { _, _ -> s.refresh("unfreeze_all") } }
            .setPositiveButton("Done", null).show()
    }

    private fun watchlist() {
        feed.addView(hbox().apply {
            addView(title("Watchlist"), lp(0, weight = 1f))
            if (s.watches.isNotEmpty()) {
                addView(action(if (s.live) "Pause" else "Resume") {
                    s.live = !s.live
                    render()
                })
                addView(iconButton(R.drawable.ic_refresh, P.TEXT, "Refresh watchlist") { s.refresh() })
            }
        }, lp(b = 10))
        if (s.watches.isEmpty()) {
            feed.addView(panel().apply {
                addView(icon(R.drawable.ic_pin, P.LILAC, 30))
                addView(label(if (s.extended) "Pin a result to track it here." else "Update your daemon to pin results.",
                    17f, P.TEXT, true), lp(t = 12))
                addView(label("Pins belong to this session. Save their names and types in History before switching games.",
                    14f, P.MUTED), lp(t = 8))
                addView(action("Go to search") { selectTab(0) }, lp(t = 14))
            })
            return
        }
        feed.addView(caption(if (s.live) "Live  ·  1 second" else "Paused", P.MUTED), lp(b = 12))
        for (r in s.watches) {
            val addr = r.getString("address")
            val type = r.getString("type")
            val value = label(size = 22f, mono = true)
            val trace = Trace(this)
            watchViews[addr] = value to trace
            feed.addView(panel().apply {
                addView(hbox().apply {
                    addView(vbox().apply {
                        addView(label(r.getString("name"), 18f, P.TEXT, true))
                        addView(label("$addr  ·  $type", 12f, P.MUTED, mono = true))
                    }, lp(0, weight = 1f))
                    addView(pinButton(addr, type, r))
                    if (!s.readOnly) addView(lockButton(r, type, watch = true))
                })
                addView(value, lp(t = 6))
                addView(trace, lp(h = dp(56), t = 8))
                if (!s.readOnly) {
                    background = pressable(P.SURFACE, 22, P.BORDER)
                    setOnClickListener { s.watches.find { it.getString("address") == addr }?.let { edit(it, type) } }
                }
            }, lp(b = 12))
        }
        updateValues()
    }

    fun updateValues() {
        s.board?.let {
            stats?.text = getString(R.string.board, fmt(it.opt("health")), fmt(it.opt("coins")), fmt(it.opt("speed")))
        }
        for (r in s.watches) {
            val addr = r.getString("address")
            val (value, graph) = watchViews[addr] ?: continue
            val next = fmt(r.opt("value"))
            val points = s.samples[addr].orEmpty()
            graph.points = points
            if (value.text.toString() != next) {
                if (value.text.isNotEmpty() && points.size > 1) {
                    val up = points.last() > points[points.lastIndex - 1]
                    value.setTextColor(if (up) P.ACCENT else P.RED)
                    value.enter(dy = if (up) 5 else -5)
                    value.postDelayed({ value.setTextColor(P.TEXT) }, 680)
                }
                value.text = next
            }
        }
    }

    private fun history() {
        feed.addView(hbox().apply {
            addView(title("History"), lp(0, weight = 1f))
            addView(action("Save profile") { saveProfile() })
        }, lp(b = 14))
        prefs.getString(profileKey, null)?.let { saved ->
            val profile = JSONObject(saved)
            feed.addView(panel().apply {
                addView(caption("Saved  ·  ${s.target}", P.LILAC))
                addView(label(profile.getString("summary"), 14f, P.TEXT), lp(t = 10))
                addView(hbox().apply {
                    addView(action("Use ${profile.getString("type")}") {
                        if (s.count != null) error("Start a new search to change type")
                        else {
                            s.type = profile.getString("type")
                            selectTab(0)
                        }
                    })
                    addView(chip("Forget") {
                        prefs.edit().remove(profileKey).apply()
                        render()
                    }, lpWrap(l = 10))
                }, lp(t = 12))
            }, lp(b = 18))
        }
        feed.addView(caption("This session", P.MUTED))
        if (s.history.isEmpty()) feed.addView(label("Search steps will appear here.", 15f, P.MUTED), lp(t = 12))
        for ((index, step) in s.history.withIndex().toList().asReversed()) {
            feed.addView(hbox().apply {
                addView(label("${index + 1}", 13f, if (step.first) P.LILAC else P.MUTED, mono = true), lpWrap(r = 14))
                addView(label(step.label, 15f), lp(0, weight = 1f, r = 8))
                addView(label("%,d".format(step.count), 15f, if (step.count == 0L) P.RED else P.ACCENT, mono = true))
            }, lp(t = 14, b = 14))
            feed.addView(divider())
        }
    }

    private fun saveProfile() {
        val old = prefs.getString(profileKey, null)?.let { JSONObject(it) }
        val notes = field("Notes", old?.optString("notes"))
        val box = vbox().apply {
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(notes)
        }
        AlertDialog.Builder(this).setTitle("Save ${s.target}").setView(box)
            .setMessage("Replace this local profile with your notes, pin names, type and last ten search steps. Addresses are excluded.")
            .setPositiveButton("Save") { _, _ ->
                val text = notes.text.toString().trim()
                val pins = s.watches.joinToString("  ·  ") { "${it.getString("name")} (${it.getString("type")})" }
                val steps = s.history.takeLast(10).joinToString(" → ") { it.label }
                val summary = listOf(text, pins, steps).filter { it.isNotEmpty() }.joinToString("\n\n")
                val profile = JSONObject().put("notes", text).put("type", s.type).put("summary", summary)
                prefs.edit().putString(profileKey, profile.toString()).apply()
                render()
            }.setNegativeButton("Cancel", null).show()
    }
}
