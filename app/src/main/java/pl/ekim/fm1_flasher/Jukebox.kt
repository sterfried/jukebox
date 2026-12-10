package pl.ekim.fm1_flasher

import android.app.*
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.*
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.view.*
import android.widget.*
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

class Jukebox : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val catalogReader = Executors.newSingleThreadExecutor()
    private val reader = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("jukebox", 0) }
    private val instrument by lazy { Instrument(applicationContext) }
    private lateinit var body: LinearLayout
    private var page = ""
    private var pageBack: (() -> Unit)? = null
    /** The SMK-37 download-mode session, kept open after a read: its RAM loader does not take a second connection. */
    private var smk37Session: UsbBootConnection? = null
    private var libraryPickerOpen = false
    private var preparingLibrary = false
    private var librarySetupDialog: AlertDialog? = null
    private var librarySetupError: String? = null
    private val needsLibrary get() = prefs.getString("root", null) == null
    private var pickerEpoch: Int? = null
    private var epoch = 0
    private var lastWaiting = ""
    private var failedAttachment: Int? = null
    private var recoveryUnit: RecoveryUnit? = null
    private var backupDialog: AlertDialog? = null
    private var installerPrompt: AlertDialog? = null
    private var shownManualMessage: String? = null
    private var progressPhase: RecoveryPhase? = null
    private var returningProfile: Profile? = null
    private var returningProduct: String? = null
    private var reconnectUntil = 0L
    private var bootloaderReconnect: BootloaderReconnect? = null
    private var probing = false
    private var lastProbe = 0L
    private var port: UsbMidi? = null
    private var identity: FirmwareIdentity? = null
    private var profile: Profile? = null
    private var shelf: Shelf? = null
    private var progressLabel: TextView? = null
    private val white = Color.rgb(255, 239, 209)
    private val grey = Color.rgb(234, 211, 180)
    private val ink = Color.rgb(63, 41, 31)
    private val walnut = Color.rgb(89, 58, 42)
    private val paper = Color.rgb(232, 205, 165)
    private val darkWood = Color.rgb(73, 48, 36)
    private val art by lazy { LibraryArt(this) }
    private var cabinet: CabinetView? = null
    private val ticker =
        object : Runnable {
            override fun run() {
                try {
                    poll()
                } catch (e: Exception) {
                    ErrorLog.record(this@Jukebox, "USB", "checking the connection", e)
                    waiting(e.message ?: "Connection unavailable.")
                }
                cabinet?.invalidate()
                handler.postDelayed(this, 650)
            }
        }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setDecorFitsSystemWindows(false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        libraryPickerOpen = state?.getBoolean("libraryPickerOpen") == true
        waiting(keepCabinet = Transfer.running || Transfer.result != null)
        prefs.getString("root", null)?.let { root ->
            if (art.hasLegacyChoices()) {
                reader.execute {
                    runCatching { art.migrate(Shelf(applicationContext, Uri.parse(root))) }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("libraryPickerOpen", libraryPickerOpen)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        bootloaderReconnect?.reset()
        super.onPause()
    }

    override fun onDestroy() {
        installerPrompt?.dismiss()
        backupDialog?.dismiss()
        librarySetupDialog?.dismiss()
        recoveryUnit?.close()
        // A write in progress keeps its connection: its worker closes it when the write is done.
        if (!smk37Writing) smk37Session?.close()
        catalogReader.shutdownNow()
        reader.shutdownNow()
        super.onDestroy()
    }

    private fun dp(v: Int) = (resources.displayMetrics.density * v).toInt()

    private fun text(s: String, size: Int = 16, tint: Int = white) =
        TextView(this).apply {
            text = s
            textSize = size.toFloat()
            setTextColor(tint)
            setPadding(0, dp(7), 0, dp(7))
        }

    private fun base(id: String, title: String, back: (() -> Unit)? = null) {
        pageBack = back
        page = id
        epoch++
        progressLabel = null
        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xff503428.toInt())
            }
        root.setPadding(0,0,0,0)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars =
                insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
            val ime = insets.getInsets(WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsets.CONSUMED
        }
        cabinet = null
        setContentView(root)
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageView(this).apply { setImageResource(R.drawable.record) },
            LinearLayout.LayoutParams(dp(33),dp(33)).apply { marginEnd = dp(7) })
        head.addView(
            text("jukebox", 24).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        if (back != null) head.addView(button("back", back))
        if (!needsLibrary && id !in listOf("settings", "progress", "busy"))
            head.addView(button("settings") { settings() })
        head.setBackgroundColor(0xff503428.toInt())
        head.setPadding(dp(16),dp(3),dp(16),dp(3))
        cabinet = CabinetView(this).also { root.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        root.addView(View(this).apply { setBackgroundColor(darkWood) }, LinearLayout.LayoutParams(-1, dp(6)))
        val scroll = ScrollView(this).apply {
            val radius = dp(34).toFloat()
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(walnut)
                cornerRadii = floatArrayOf(0f,0f,0f,0f,radius,radius,radius,radius)
            }
            clipToOutline = true
        }
        body =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(34))
            }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(head)
        scroll.addView(body)
        body.addView(text(title, 27))
    }

    private fun keyFace(color: Int, radius: Int) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun raisedFace(color: Int, radius: Int): android.graphics.drawable.LayerDrawable =
        android.graphics.drawable.LayerDrawable(arrayOf(keyFace(darkWood,radius), keyFace(color,radius))).apply {
            setLayerInset(1,0,0,0,dp(4))
        }

    private fun Button.keyBackground(color: Int) {
        backgroundTintList = null
        stateListAnimator = null
        background = android.graphics.drawable.InsetDrawable(
            android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x307e5432),
                raisedFace(color,7), null), dp(2),dp(3),dp(2),dp(3))
        setPadding(dp(10),dp(7),dp(10),dp(8))
    }

    private fun button(label: String, action: () -> Unit) =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 16f
            minHeight = dp(48)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minWidth = dp(48)
            minimumWidth = dp(48)
            setTextColor(android.content.res.ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(0xff856f60.toInt(), ink)))
            keyBackground(paper)
            setOnClickListener { guarded(action) }
        }

    private fun libraryCard(row: LinearLayout, detail: String? = null) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = raisedFace(paper,9)
            setPadding(0,0,0,dp(4))
            clipToOutline = true
        }
        for (i in 0 until row.childCount) {
            (row.getChildAt(i) as? Button)?.apply {
                backgroundTintList = null
                stateListAnimator = null
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x307e5432), null, null)
            }
        }
        card.addView(row)
        detail?.let {
            card.addView(text(it, 13, 0xff704f3a.toInt()).apply {
                setPadding(dp(14), 0, dp(12), dp(8))
            })
        }
        body.addView(card, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(6) })
    }

    private fun Button.withArt(res: Int, w: Int, h: Int): Button = apply {
        val drawable = getDrawable(res)!!.mutate()
        (drawable as? android.graphics.drawable.BitmapDrawable)?.setFilterBitmap(res in LibraryArt.sleeves)
        drawable.setBounds(0, 0, dp(w), dp(h))
        setCompoundDrawablesRelative(drawable, null, null, null)
        compoundDrawablePadding = dp(10)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(6), dp(8), dp(6))
        minHeight = dp(58)
    }

    private fun pickArt(title: String, names: List<String>, icons: IntArray, selected: Int, save: (Int) -> Unit) {
        val token = epoch
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(rows) }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(scroll)
            .setNegativeButton("cancel", null).create()
        val columns = if (icons.size > 8 && resources.configuration.screenWidthDp >= 350) 3 else 2
        names.indices.chunked(columns).forEach { chunk ->
            val row = LinearLayout(this)
            rows.addView(row)
            chunk.forEach { index ->
                val tile = button(names[index]) {
                    dialog.dismiss()
                    if (epoch == token) save(index)
                }
                val icon = getDrawable(icons[index])!!.mutate()
                (icon as? android.graphics.drawable.BitmapDrawable)?.setFilterBitmap(icons === LibraryArt.sleeves)
                icon.setBounds(0,0,dp(62),dp(if (icons.size > 8) 50 else 42))
                tile.setCompoundDrawables(null,icon,null,null)
                tile.contentDescription = names[index]
                tile.isSelected = index == selected
                if (tile.isSelected) tile.keyBackground(0xffdfad77.toInt())
                row.addView(tile, LinearLayout.LayoutParams(0,-2,1f))
            }
            repeat(columns - chunk.size) { row.addView(View(this), LinearLayout.LayoutParams(0,1,1f)) }
        }
        dialog.show()
    }

    private fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            notice(e.message ?: "Operation failed.")
        }
    }

    private fun action(label: String, run: () -> Unit) {
        body.addView(button(label, run))
    }

    private fun notice(message: String) {
        if (!isFinishing && !isDestroyed)
            AlertDialog.Builder(this).setMessage(message).setPositiveButton("ok", null).show()
    }

    private fun waiting(message: String = "Connect an FM-1 or SMK-37 with a USB data cable.", keepCabinet: Boolean = false) {
        if (!keepCabinet) {
            reconnectUntil = 0
            returningProfile = null
            returningProduct = null
            CabinetSession.disconnected()
        }
        if (page == "waiting" && message == lastWaiting && port == null) return
        recoveryUnit?.close()
        recoveryUnit = null
        lastWaiting = message
        port = null
        identity = null
        profile = null
        base("waiting", "waiting for connection")
        body.addView(text(message, 17, grey))
    }

    private fun showBackupDestination(wait: RecoveryWait) {
        val prompt = wait.backupPrompt ?: return
        val records = prompt.records
        if (records.isEmpty()) {
            showBackupName(wait, prompt, wait::cancel)
            return
        }
        val builder = AlertDialog.Builder(this)
        val rows = listOf("+ new record") + records.map { "${it.dir.name}\n${prompt.title}" }
        val list = ListView(builder.context).apply {
            id = android.R.id.list
            divider = null
            val message = TextView(context).apply {
                text = "Your FM-1 is running ${prompt.title}."
                textSize = 16f
                setPadding(dp(24), dp(8), dp(24), dp(12))
            }
            addHeaderView(message, null, false)
            adapter = ArrayAdapter(context, android.R.layout.select_dialog_item, rows)
        }
        val dialog = builder
            .setTitle("Choose a record for this backup")
            .setView(list)
            .setNegativeButton("cancel") { _, _ -> wait.cancel() }
            .setOnCancelListener { wait.cancel() }
            .create()
        list.setOnItemClickListener { _, _, position, _ ->
            val index = position - list.headerViewsCount
            if (index >= 0) {
                dialog.dismiss()
                if (index == 0) showBackupName(wait, prompt) { showBackupDestination(wait) }
                else wait.chooseBackup(BackupDestination(record = records[index - 1]))
            }
        }
        backupDialog = dialog
        dialog.show()
    }

    private fun showBackupName(wait: RecoveryWait, prompt: BackupPrompt, cancel: () -> Unit) {
        val input = EditText(this).apply {
            setSingleLine()
            setText(prompt.suggestedName)
            selectAll()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Name a new record for this backup")
            .setMessage("Your FM-1 is running ${prompt.title}.")
            .setView(input)
            .setNegativeButton("cancel") { _, _ -> cancel() }
            .setPositiveButton("proceed", null)
            .setOnCancelListener { cancel() }
            .create()
        backupDialog = dialog
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                val name = validName(input.text.toString())
                check(!name.equals(prompt.reservedName, true) &&
                    prompt.existingNames.none { it.equals(name, true) }) {
                    "A record with this name already exists."
                }
                wait.chooseBackup(BackupDestination(newName = name))
                dialog.dismiss()
            } catch (e: Exception) { input.error = e.message }
        }
    }

    private fun manualDownloadDialog(wait: RecoveryWait, message: String): AlertDialog {
        val dialog = AlertDialog.Builder(this)
            .setTitle("Enter download mode")
            .setMessage(message)
            .setNegativeButton("cancel") { _, _ -> wait.cancel() }
            .setOnCancelListener { wait.cancel() }
            .setPositiveButton("proceed", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { wait.proceed() }
        return dialog
    }

    private fun bootloaderOfferDialog(wait: RecoveryWait): AlertDialog {
        val choices = listOf(
            "install" to BootloaderChoice.INSTALL,
            "ignore" to BootloaderChoice.IGNORE,
            "ignore always" to BootloaderChoice.IGNORE_ALWAYS,
        )
        return AlertDialog.Builder(this)
            .setTitle("Install m-bootloader 2.4?")
            .setItems(choices.map { it.first }.toTypedArray()) { _, index ->
                wait.chooseBootloader(choices[index].second)
            }
            .setNegativeButton("cancel") { _, _ -> wait.cancel() }
            .setOnCancelListener { wait.cancel() }
            .show()
    }

    private fun poll() {
        val running = Transfer.running
        val wait = Transfer.recovery
        val phase = wait.phase
        if (!running || progressPhase != phase) {
            installerPrompt?.dismiss()
            installerPrompt = null
            shownManualMessage = null
        }
        if (!running || phase != RecoveryPhase.BACKUP_DESTINATION) {
            backupDialog?.dismiss()
            backupDialog = null
        }
        if (running) {
            if (page != "progress" || progressPhase != phase) {
                progressPhase = phase
                base("progress", Transfer.action.title)
                progressLabel = text("")
                body.addView(progressLabel)
                when (phase) {
                    RecoveryPhase.MANUAL -> {
                        val message = wait.manualMessage
                        shownManualMessage = message
                        installerPrompt = manualDownloadDialog(wait, message)
                    }
                    RecoveryPhase.BOOTLOADER -> installerPrompt = bootloaderOfferDialog(wait)
                    RecoveryPhase.BACKUP_DESTINATION -> showBackupDestination(wait)
                    RecoveryPhase.PAIR -> {
                        action("pair and continue") { wait.paired = true }
                        action("cancel") { wait.cancel() }
                    }
                    else -> Unit
                }
            }
            if (phase == RecoveryPhase.MANUAL) {
                val message = wait.manualMessage
                if (message != shownManualMessage) {
                    shownManualMessage = message
                    installerPrompt?.setMessage(message)
                }
            }
            progressLabel?.text = Transfer.message
            return
        }
        Transfer.result?.let { result ->
            Transfer.result = null
            val milestone = Transfer.milestone
            bootloaderReconnect = (milestone as? TransferMilestone.BootloaderOnlyVerified)
                ?.attachmentId?.let(::BootloaderReconnect)
            returningProfile = profile
            returningProduct = when (milestone) {
                is TransferMilestone.FlashVerified -> milestone.product
                is TransferMilestone.BackupVerified -> null
                is TransferMilestone.BackupOnlySaved -> milestone.product
                is TransferMilestone.BootloaderOnlyVerified -> milestone.product
                null -> identity?.toString()
            }
            val reconnectWindow = if ((milestone as? TransferMilestone.FlashVerified)?.usedMidi == true)
                PACKAGE_MIDI_RECONNECT_MS else 20_000L
            reconnectUntil = SystemClock.elapsedRealtime() + reconnectWindow
            lastProbe = 0
            val completed = when (milestone) {
                is TransferMilestone.FlashVerified -> "flash verified."
                is TransferMilestone.BackupOnlySaved -> "backup saved."
                is TransferMilestone.BootloaderOnlyVerified -> "m-bootloader verified."
                else -> null
            }
            if (completed == null) waiting(keepCabinet = true)
            else waiting("$completed\nwaiting for the FM-1 to reconnect…", keepCabinet = true)
            if (result != Transfer.action.completion) notice(result)
            return
        }
        if (needsLibrary) {
            waiting()
            showLibrarySetup()
            return
        }
        if (reconnectUntil != 0L && SystemClock.elapsedRealtime() >= reconnectUntil) {
            if (page == "waiting") waiting()
            else {
                reconnectUntil = 0
                returningProfile = null
                returningProduct = null
                CabinetSession.disconnected()
            }
        }
        if (recoveryUnit != null && instrument.recoveryDevice()?.deviceId != recoveryUnit?.attachment) {
            waiting()
        }
        smk37Session?.let { held ->
            if (instrument.recoveryDevice()?.deviceId != held.attachmentId) {
                held.close()
                smk37Session = null
                if (page == "smk37" || page == "smk37Done") waiting()
            }
        }
        val current = instrument.single()
        val midiReady = bootloaderReconnect?.let { pending ->
            pending.ready(current?.endpoint, instrument.recoveryStillAttached(pending.attachmentId),
                SystemClock.elapsedRealtime())
        } ?: true
        if (port != null && current?.endpoint != port?.endpoint) {
            port = null
            identity = null
            profile = null
            if (page != "settings") waiting()
            else CabinetSession.disconnected()
        }
        val recoveryDevice = instrument.recoveryDevice()
        if (page == "recoveryError" && recoveryDevice?.deviceId != failedAttachment) waiting()
        if (page == "waiting" && recoveryDevice != null && smk37Session == null &&
            (reconnectUntil == 0L || (returningProduct == null && bootloaderReconnect == null))) {
            openRecovery()
            return
        }
        if (page == "waiting" && instrument.midi.devices().size > 1) {
            returningProfile = null
            waiting("Connect one FM-1 at a time to choose its profile.")
            return
        }
        if (
            page != "waiting" ||
                probing ||
                !midiReady ||
                current == null ||
                SystemClock.elapsedRealtime() - lastProbe < 4000
        )
            return
        val token = epoch
        probing = true
        lastProbe = SystemClock.elapsedRealtime()
        if (reconnectUntil == 0L) CabinetSession.connecting()
        reader.execute {
            val reply = runCatching { instrument.midi.open(current).use(instrument::identify) }
            runOnUiThread {
                probing = false
                if (
                    !isDestroyed &&
                        epoch == token &&
                        instrument.single()?.endpoint == current.endpoint
                ) {
                    reply
                        .onSuccess {
                            port = current
                            identity = it
                            val returning = returningProfile?.takeIf { _ ->
                                SystemClock.elapsedRealtime() < reconnectUntil && it.matchesProduct(returningProduct)
                            }
                            returningProfile = null
                            returningProduct = null
                            reconnectUntil = 0
                            bootloaderReconnect = null
                            CabinetSession.connected()
                            guarded {
                                if (returning != null) {
                                    profile = returning
                                    records()
                                } else deviceList()
                            }
                        }
                        .onFailure {
                            if (returningProfile == null) ErrorLog.record(this, "USB MIDI", "identifying the FM-1", it,
                                "USB %04x:%04x".format(current.usb.vendorId, current.usb.productId))
                            waiting((it.message ?: "FM-1 identity unavailable.") +
                                "\n\nIf this is your FM-1 and it has m-bootloader, hold REC while powering on to open it in recovery mode. On an SMK-37, ${Smk37.DOWNLOAD_MODE_HINT}.",
                                keepCabinet = reconnectUntil != 0L)
                        }
                }
            }
        }
    }

    private fun openRecovery() {
        val device = instrument.recoveryDevice() ?: return waiting()
        if (loadShelf() == null) return waiting()
        base("busy", "choose device")
        CabinetSession.connecting()
        readPage({
            val flash = instrument.openRecovery(device) {}
            try {
                val info = requireNotNull(flash.diagnostics)
                require(info.capacity == FlashLayout.SIZE) { "Unexpected flash size ${info.capacity}" }
                if (Smk37.readOnlyByChip(info.flashId, info.chipKey)) return@readPage smk37Dump(flash, info)
                val image = Recovery.readAll(ReadOnlyFlash(flash)) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                }
                // SMK-37s also carry the FM-1's flash parts: what is on the flash decides. Anything that is
                // not an FM-1 gets the read-only dump and report, never the records.
                if (!FlashLayout.analyze(image, info.chipKey).fm1Evidence || Smk37.isSmk37Hardware(image))
                    return@readPage smk37Dump(flash, info, image)
                RecoveryUnit(flash, platformSha256(image))
            } catch (e: Exception) {
                flash.close()
                throw e
            }
        }, "Identifying the connected device…", discard = { (it as? RecoveryUnit)?.close(); (it as? Smk37Dump)?.connection?.close() }, failed = { failure ->
            if (instrument.recoveryDevice()?.deviceId != device.deviceId) {
                waiting()
                return@readPage
            }
            ErrorLog.record(this, "USB", "identifying the device in download mode", failure,
                "USB %04x:%04x".format(device.vendorId, device.productId))
            failedAttachment = device.deviceId
            CabinetSession.disconnected()
            base("recoveryError", "choose device")
            body.addView(text(failure.message ?: "Couldn’t identify the connected device.", 16, grey))
            action("retry") { openRecovery() }
        }) { loaded ->
            if (loaded is Smk37Dump) return@readPage smk37Page(loaded)
            val unit = loaded as RecoveryUnit
            if (instrument.recoveryDevice()?.deviceId != unit.attachment) {
                unit.close()
                waiting()
                return@readPage
            }
            recoveryUnit = unit
            returningProfile = null
            returningProduct = null
            reconnectUntil = 0
            bootloaderReconnect = null
            CabinetSession.connected(unit.info.uid?.let { OutgoingBackup(it, unit.imageHash) })
            deviceList()
        }
    }

    private class Smk37Dump(val report: Smk37.Report, val text: String, val saved: String, val connection: UsbBootConnection,
                            val image: ByteArray)

    /**
     * SMK-37 read-only spike: read the whole flash twice through [ReadOnlyFlash], keep it only if
     * both reads agree, save the image and its report under smk37/ in the library, close the
     * connection. Never reaches FlashWritePlan, records or profiles.
     */
    private fun smk37Dump(flash: UsbBootConnection, info: DeviceDiagnostics, first: ByteArray? = null): Smk37Dump {
        try {
            require(info.capacity == FlashLayout.SIZE) { "Unexpected flash size ${info.capacity}" }
            val readOnly = ReadOnlyFlash(flash)
            fun read() = Recovery.readAll(readOnly) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
            }
            val image = first ?: read()
            check(read().contentEquals(image)) { "Two reads of the flash differ. Reconnect and try again." }
            val report = Smk37.describe(image, info.chipKey, info.flashId)
            val text = Smk37.text(report) + "unit id     ${info.uid ?: "unknown"}\nloader      ${info.loader ?: "?"}\n"
            val store = requireNotNull(shelf) { "Choose a library folder first." }
            val dir = store.folder(store.root, "smk37")
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(Date())
            val name = "smk37-$stamp-${report.sha256.take(8)}"
            store.put(dir, "$name.bin", image)
            store.put(dir, "$name.txt", text.toByteArray())
            return Smk37Dump(report, text, "smk37/$name.bin", flash, image)
        } catch (e: Exception) {
            flash.close()
            throw e
        }
    }

    private fun smk37Page(dump: Smk37Dump) {
        dump.report.identity?.substringBeforeLast('_')?.let { smk37Model = it }
        if (smk37Session !== dump.connection) smk37Session?.close()
        smk37Session = dump.connection
        CabinetSession.disconnected()
        base("smk37", "SMK-37", back = { smk37Done() })
        body.addView(text(if (dump.report.looksLikeSmk37) "SMK-37 read (nothing was written)"
            else "Read a device that is not a recognised FM-1 or SMK-37 (nothing was written)", 18))
        body.addView(text("Saved ${dump.saved} and its report in your library.", 15, grey))
        body.addView(text(dump.text, 12, grey).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) })
        action("read again") { smk37ReadAgain() }
        if (dump.report.looksLikeSmk37 && dump.report.layout.bootValid) {
            smk37Current = dump
            action("records") { smk37RecordsPage(dump) }
            action("install firmware") { smk37InstallList(dump) }
            action("restore a dump") { smk37RestoreList(dump) }
        }
        action("SMK-37 firmware") { smk37Catalog(dump.report.identity?.substringBeforeLast('_')) }
    }

    /** The SMK-37 read last (its image is what a write plan starts from). */
    private var smk37Current: Smk37Dump? = null
    @Volatile private var smk37Writing = false

    private fun smk37Back() = smk37Current?.let { smk37Page(it) } ?: smk37Done()

    private fun smk37Records() = Smk37Records(requireNotNull(shelf ?: loadShelf()) { "Choose a library folder first." })

    /** This keyboard's profile and records; pairing first if it has none. */
    private fun smk37RecordsPage(dump: Smk37Dump) {
        val info = requireNotNull(dump.connection.diagnostics)
        smk37Current = dump
        base("smk37Records", "SMK-37 records", back = { smk37Page(dump) })
        readPage({ smk37Records().let { r -> r.profile(info)?.let { r.listing(it, info, dump.image) } } }, "Reading records…") { listing ->
            val records = smk37Records()
            val label = records.label(dump.image)
            if (listing == null) {
                body.addView(text("This SMK-37 (unit ${info.uid}) has no profile yet. Pairing it keeps its current setup " +
                    "($label) as the first record; later records switch between setups.", 16, grey))
                action("pair this SMK-37") {
                    nameDialog("profile name", "SMK-37 Elite", "next") { name ->
                        nameDialog("name of the current setup", label, "pair") { first ->
                            base("busy", "SMK-37 records")
                            readPage({ records.pair(name, info, dump.image, first) }, "Pairing and saving the current setup…",
                                failed = { smk37RecordsPage(dump); notice(it.message ?: "Pairing failed.") }) { smk37RecordsPage(dump) }
                        }
                    }
                }
                return@readPage
            }
            val current = listing.current
            body.addView(text("${listing.profile.dir.name} · on the keyboard: ${current?.dir?.name ?: "a setup not saved in a record"}", 16, grey))
            if (current == null) action("save the current setup as a record") {
                nameDialog("record name", label, "save") { name ->
                    readPage({ val r = requireNotNull(shelf).create(listing.profile, name); records.backup(listing.profile, r, dump.image, info) },
                        "Saving…", failed = { notice(it.message ?: "Saving failed.") }) { smk37RecordsPage(dump) }
                }
            } else action("back up ${current.dir.name}") {
                readPage({ records.backup(listing.profile, current, dump.image, info) }, "Saving…",
                    failed = { notice(it.message ?: "Saving failed.") }) { notice("Saved ${current.dir.name}."); smk37RecordsPage(dump) }
            }
            for ((r, save) in listing.records) {
                val here = r.id == current?.id
                val what = save?.let { "${it.info.optString("firmware").ifBlank { "?" }} · ${date(it.time)}" } ?: "no backups"
                action("${r.dir.name}${if (here) " · on keyboard" else ""}") { smk37RecordMenu(dump, listing, r, here) }
                body.addView(text(what, 13, grey))
            }
            action("+ new record") { smk37NewRecord(dump, listing) }
        }
    }

    private fun smk37RecordMenu(dump: Smk37Dump, listing: Smk37Records.Listing, r: Record, here: Boolean) {
        val opts = mutableListOf<String>()
        if (!here) opts += "switch to this record"
        opts += "earlier backups"
        if (!here) opts += "delete record"
        AlertDialog.Builder(this).setTitle(r.dir.name).setItems(opts.toTypedArray()) { _, i ->
            guarded {
                when (opts[i]) {
                    "switch to this record" -> {
                        val save = requireNotNull(shelf).history(r).firstOrNull() ?: error("This record has no backups.")
                        smk37Switch(dump, listing, r, save)
                    }
                    "earlier backups" -> {
                        val saves = requireNotNull(shelf).history(r)
                        if (saves.isEmpty()) notice("This record has no backups.")
                        else AlertDialog.Builder(this).setTitle("${r.dir.name}: restore which backup?")
                            .setItems(saves.map { "${date(it.time)} · ${it.info.optString("firmware")}" }.toTypedArray()) { _, j ->
                                guarded { smk37Switch(dump, listing, r, saves[j]) }
                            }.setNegativeButton("cancel", null).show()
                    }
                    "delete record" -> AlertDialog.Builder(this).setTitle("Delete “${r.dir.name}”?")
                        .setMessage("This deletes the record and all its backups from your phone. It leaves the SMK-37 untouched.")
                        .setNegativeButton("cancel", null).setPositiveButton("delete") { _, _ ->
                            guarded { check(r.dir.delete()) { "The folder could not be deleted." }; smk37RecordsPage(dump) }
                        }.show()
                }
            }
        }.setNegativeButton("close", null).show()
    }

    /** The record the current setup is saved into before a switch: its own, or a new one named after it. */
    private fun smk37From(listing: Smk37Records.Listing, label: String): () -> Record = {
        listing.current ?: run {
            val store = requireNotNull(shelf)
            var name = validName(label)
            var n = 2
            while (listing.profile.dir.findFile(name) != null) name = validName("$label $n").also { n++ }
            store.create(listing.profile, name)
        }
    }

    private fun smk37Switch(dump: Smk37Dump, listing: Smk37Records.Listing, r: Record, save: Save) {
        val info = requireNotNull(dump.connection.diagnostics)
        val records = smk37Records()
        base("busy", "SMK-37 records")
        readPage({ records.restorePlan(dump.image, info, r, save) }, "Checking ${r.dir.name}…",
            failed = { smk37RecordsPage(dump); notice(it.message ?: "This backup can't be restored.") }) { plan ->
            if (plan.changedSectors.isEmpty()) { smk37RecordsPage(dump); notice("The keyboard already holds this backup."); return@readPage }
            val from = smk37From(listing, records.label(dump.image))
            smk37Confirm(dump, plan, "Switch to ${r.dir.name}?",
                "Saves the current setup into ${listing.current?.dir?.name ?: "a new record"} first, then writes " +
                    "${plan.changedSectors.size} sectors: firmware, settings and presets as saved on ${date(save.time)}.",
                wrap = { write ->
                    var after: ByteArray? = null
                    records.switch(listing.profile, info, dump.image, from(), { r }) { write().also { after = it } }
                    requireNotNull(after)
                },
                done = { smk37RecordsPage(it) })
        }
    }

    private fun smk37NewRecord(dump: Smk37Dump, listing: Smk37Records.Listing) {
        val info = requireNotNull(dump.connection.diagnostics)
        val model = dump.report.identity?.substringBeforeLast('_')
            ?: return notice("This SMK-37's model is unknown: restore one of its records instead.")
        base("smk37Install", "new record", back = { smk37RecordsPage(dump) })
        body.addView(text("A new record starts from a package for the $model (from smk37/firmware). The current setup is saved first.", 15, grey))
        readPage({
            smk37FirmwareDir().listFiles().filter { it.name?.endsWith(".fwsc", true) == true }.sortedByDescending { it.lastModified() }
                .mapNotNull { f -> runCatching { FirmwarePackage.inspectSmk37(requireNotNull(shelf).bytes(f)).identity }.getOrNull()
                    ?.takeIf { it.model == model }?.let { f to it } }
        }, "Reading smk37/firmware…") { files ->
            if (files.isEmpty()) body.addView(text("None yet for the $model.", 15, grey))
            for ((f, id) in files) action("${f.name}  ($id)") {
                nameDialog("record name", f.name!!.removeSuffix(".fwsc").substringBeforeLast('-'), "next") { name ->
                    if (listing.profile.dir.findFile(name) != null) return@nameDialog notice("A record with this name already exists.")
                    val records = smk37Records()
                    base("busy", "new record")
                    readPage({ Smk37WritePlan.install(dump.image, info, requireNotNull(shelf).bytes(f)) }, "Checking ${f.name}…",
                        failed = { smk37RecordsPage(dump); notice(it.message ?: "This package can't be installed.") }) { plan ->
                        val from = smk37From(listing, records.label(dump.image))
                        smk37Confirm(dump, plan, "New record “$name” with ${plan.label}?",
                            "Saves the current setup into ${listing.current?.dir?.name ?: "a new record"} first, then writes " +
                                "${plan.changedSectors.size} sectors of the firmware area. Settings and presets carry over.",
                            wrap = { write ->
                                var after: ByteArray? = null
                                records.switch(listing.profile, info, dump.image, from(), { requireNotNull(shelf).create(listing.profile, name) }) {
                                    write().also { after = it }
                                }
                                requireNotNull(after)
                            },
                            done = { smk37RecordsPage(it) })
                    }
                }
            }
            action("SMK-37 firmware") { smk37Catalog(model) }
        }
    }

    /** Downloaded packages for this keyboard's model, newest first. */
    private fun smk37InstallList(dump: Smk37Dump) {
        val model = dump.report.identity?.substringBeforeLast('_')
        base("smk37Install", "install firmware", back = ::smk37Back)
        if (model == null) {
            body.addView(text("This SMK-37 has no SMK-37 firmware on it, so its model is unknown: restore one of its dumps instead.", 16, grey))
            return
        }
        body.addView(text("Packages for the $model in smk37/firmware. Download more from the SMK-37 firmware list.", 15, grey))
        readPage({
            smk37FirmwareDir().listFiles().filter { it.name?.endsWith(".fwsc", true) == true }
                .sortedByDescending { it.lastModified() }
                .mapNotNull { f ->
                    runCatching { FirmwarePackage.inspectSmk37(requireNotNull(shelf).bytes(f)).identity }.getOrNull()
                        ?.takeIf { it.model == model }?.let { f to it }
                }
        }, "Reading smk37/firmware…") { files ->
            if (files.isEmpty()) body.addView(text("None yet for the $model.", 15, grey))
            for ((f, id) in files) action("${f.name}  ($id)") { smk37PlanInstall(dump, f) }
            action("SMK-37 firmware") { smk37Catalog(model) }
        }
    }

    private fun smk37PlanInstall(dump: Smk37Dump, file: androidx.documentfile.provider.DocumentFile) {
        val info = requireNotNull(dump.connection.diagnostics)
        base("busy", "install firmware")
        readPage({ Smk37WritePlan.install(dump.image, info, requireNotNull(shelf).bytes(file)) }, "Checking ${file.name}…",
            failed = { smk37InstallList(dump); notice(it.message ?: "This package can't be installed.") }) { plan ->
            smk37Confirm(dump, plan, "Install ${plan.label} (${file.name})?",
                "Writes ${plan.changedSectors.size} sectors of the firmware area. Settings and presets stay as they are.")
        }
    }

    /** This keyboard's own dumps in smk37/: those whose report names its unit ID. */
    private fun smk37RestoreList(dump: Smk37Dump) {
        val info = requireNotNull(dump.connection.diagnostics)
        base("smk37Restore", "restore a dump", back = ::smk37Back)
        body.addView(text("This keyboard's dumps in smk37/ (matched by its unit ID ${info.uid}).", 15, grey))
        readPage({
            val store = requireNotNull(shelf)
            val dir = store.folder(store.root, "smk37")
            val files = dir.listFiles().toList()
            val reports = files.filter { it.name?.endsWith(".txt") == true }
                .associateBy({ it.name!!.removeSuffix(".txt").substringAfterLast('-') }, { String(store.bytes(it, 65536)) })
            files.filter { it.name?.endsWith(".bin") == true && it.length() == FlashLayout.SIZE.toLong() }
                .sortedByDescending { it.lastModified() }
                .mapNotNull { f ->
                    val text = reports[f.name!!.removeSuffix(".bin").substringAfterLast('-')] ?: return@mapNotNull null
                    fun field(name: String) = text.lineSequence().firstOrNull { it.startsWith(name) }?.substring(12)?.trim()
                    if (field("unit id") != info.uid) return@mapNotNull null
                    val part = field("flash part")?.substringBefore(' ')?.removePrefix("0x")?.toLongOrNull(16) ?: return@mapNotNull null
                    val key = field("chip key")?.removePrefix("0x")?.toIntOrNull(16) ?: return@mapNotNull null
                    Triple(f, DeviceDiagnostics(part, key, FlashLayout.SIZE, info.uid), field("identity"))
                }
        }, "Reading smk37/…") { dumps ->
            if (dumps.isEmpty()) body.addView(text("No dumps of this keyboard yet.", 15, grey))
            for ((f, backupInfo, identity) in dumps) action("${f.name}  (${identity ?: "?"})") {
                base("busy", "restore a dump")
                readPage({ Smk37WritePlan.restore(dump.image, info, requireNotNull(shelf).bytes(f, FlashLayout.SIZE), backupInfo, f.name!!) },
                    "Checking ${f.name}…", failed = { smk37RestoreList(dump); notice(it.message ?: "This dump can't be restored.") }) { plan ->
                    if (plan.changedSectors.isEmpty()) { smk37RestoreList(dump); notice("The keyboard already holds this dump."); return@readPage }
                    smk37Confirm(dump, plan, "Restore ${f.name}?",
                        "Writes ${plan.changedSectors.size} sectors: firmware, settings and presets as they were in this dump.")
                }
            }
        }
    }

    private fun smk37Confirm(dump: Smk37Dump, plan: Smk37WritePlan, title: String, what: String,
                             wrap: ((() -> ByteArray) -> ByteArray)? = null, done: ((Smk37Dump) -> Unit)? = null) {
        if (done == null) smk37Page(dump) else smk37RecordsPage(dump)
        AlertDialog.Builder(this).setTitle(title).setMessage(
            "$what\n\nNever written: the boot area (m-bootloader), key calibration, pairings, factory sounds, the calibration " +
                "copy and Bluetooth address.\n\njukebox checks the flash is unchanged since it was read (that read is saved as " +
                "${dump.saved}), writes, then reads back every sector. Keep the keyboard connected until it says done.\n\n" +
                "If a write ever fails: ${Smk37.DOWNLOAD_MODE_HINT} and restore a dump."
        ).setNegativeButton("cancel", null).setPositiveButton(if (plan.kind == Smk37WritePlan.Kind.INSTALL) "install" else "restore") { _, _ ->
            guarded { smk37Write(dump, plan, wrap, done) }
        }.show()
    }

    private fun smk37Write(dump: Smk37Dump, plan: Smk37WritePlan,
                           wrap: ((() -> ByteArray) -> ByteArray)? = null, done: ((Smk37Dump) -> Unit)? = null) {
        val flash = dump.connection
        check(smk37Session === flash) { "The SMK-37 session ended. Read it again." }
        smk37Writing = true
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        base("smk37Writing", "writing")
        val status = text("Writing ${plan.label}… keep the keyboard connected.", 17, grey)
        body.addView(status)
        reader.execute {
            val result = runCatching {
                val write = {
                    Smk37Writer.apply(flash, dump.image, plan) { pct -> runOnUiThread { status.text = "Writing ${plan.label}… $pct%" } }
                }
                wrap?.invoke(write) ?: write()
            }
            // The verified image as a new dump, so the next plan starts from it and the history keeps it.
            val saved = result.mapCatching { after ->
                val store = requireNotNull(shelf)
                val dir = store.folder(store.root, "smk37")
                val info = requireNotNull(flash.diagnostics)
                val report = Smk37.describe(after, info.chipKey, info.flashId)
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(Date())
                val name = "smk37-$stamp-${report.sha256.take(8)}"
                val text = Smk37.text(report) + "unit id     ${info.uid ?: "unknown"}\nloader      ${info.loader ?: "?"}\n" +
                    "written     ${plan.kind.name.lowercase()} ${plan.label}\n"
                store.put(dir, "$name.bin", after)
                store.put(dir, "$name.txt", text.toByteArray())
                Smk37Dump(report, text, "smk37/$name.bin", flash, after)
            }
            runOnUiThread {
                smk37Writing = false
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (isDestroyed) { flash.close(); return@runOnUiThread }
                saved.onSuccess { next ->
                    if (done != null) done(next) else smk37Page(next)
                    notice("Done: ${plan.label} written and every sector verified. Switch the SMK-37 off and on to start it.")
                }.onFailure { e ->
                    ErrorLog.record(this, "USB", "writing the SMK-37", e, plan.label)
                    base("smk37Done", "SMK-37", back = { smk37Done() })
                    body.addView(text("The write stopped: ${e.message}\n\nThe boot area was not touched. " +
                        "${Smk37.DOWNLOAD_MODE_HINT.replaceFirstChar { it.uppercase() }} to reach download mode again, then restore a dump " +
                        "(the read before this write is ${dump.saved}).", 16, grey))
                }
            }
        }
    }

    /** Reads again over the session that is still open: a new connection would find the loader silent. */
    private fun smk37ReadAgain() {
        val held = smk37Session ?: return waiting()
        val info = requireNotNull(held.diagnostics)
        smk37Session = null // the read owns it now: smk37Page takes it back, a failure closes it
        base("busy", "SMK-37")
        readPage({ smk37Dump(held, info) }, "Reading the SMK-37 again…",
            discard = { it.connection.close() },
            failed = { failure ->
                base("smk37Done", "SMK-37", back = { smk37Done() })
                body.addView(text((failure.message ?: "Reading failed.") +
                    "\n\nUnplug the SMK-37, then plug it back in download mode to read it again.", 16, grey))
            }) { smk37Page(it) }
    }

    private fun smk37Done() {
        base("smk37Done", "SMK-37")
        body.addView(text("Done. Unplug the SMK-37 (nothing was written to it).\n\nTo read it again, plug it back in download mode: ${Smk37.DOWNLOAD_MODE_HINT}.", 17, grey))
        action("SMK-37 firmware") { smk37Catalog(smk37Model) }
    }

    /** The model of the SMK-37 last read (its firmware's identity), for the firmware list. */
    private var smk37Model: String? = null

    /**
     * mutant.cloud's and genkigenki's lists, merged; each from the copy kept the last time it loaded when it can't
     * be fetched. The flag: at least one list is such a copy (or missing).
     */
    private fun smk37Releases(refresh: Boolean): Pair<List<Smk37Catalog.Release>, Boolean> {
        fun <T> load(file: String, url: String, parse: (String) -> List<T>): Pair<List<T>?, Boolean> {
            val cache = java.io.File(filesDir, file)
            val stale = refresh || !cache.exists() || System.currentTimeMillis() - cache.lastModified() > 6 * 3600_000L
            val online = if (stale) runCatching { String(Smk37Catalog.fetch(url), Charsets.UTF_8) }
                .getOrNull()?.takeIf { runCatching { parse(it) }.isSuccess }?.also { cache.writeText(it) } else null
            val text = online ?: cache.takeIf { it.exists() }?.readText()
            return text?.let { runCatching { parse(it) }.getOrNull() } to (stale && online == null)
        }
        val (mutant, mutantOld) = load("smk37-mutant.json", Smk37Catalog.MUTANT, Smk37Catalog::parseMutant)
        val (genki, genkiOld) = load("smk37-catalog.html", Smk37Catalog.SITE, Smk37Catalog::parse)
        if (mutant == null && genki == null) error("Couldn't load the SMK-37 firmware lists. Check the connection and try again.")
        return Smk37Catalog.merge(mutant.orEmpty(), genki.orEmpty()) to (mutantOld || genkiOld)
    }

    private fun smk37FirmwareDir(): androidx.documentfile.provider.DocumentFile {
        val store = requireNotNull(shelf ?: loadShelf()) { "Choose a library folder first." }
        return store.folder(store.folder(store.root, "smk37"), "firmware")
    }

    private fun smk37Catalog(model: String?, refresh: Boolean = false) {
        val chosen = model?.takeIf { it in Smk37Catalog.modelKeys } ?: "SMK-37 Elite"
        smk37Model = chosen
        base("smk37Catalog", "SMK-37 firmware", back = { if (smk37Session != null) smk37Done() else waiting() })
        body.addView(text("Packages for the $chosen. Installing on an SMK-37 isn't enabled yet: jukebox downloads, " +
            "checks and keeps them in smk37/firmware in your library.", 15, grey))
        val models = Smk37Catalog.modelKeys.keys.toList()
        action("show ${models[(models.indexOf(chosen) + 1) % models.size]} packages") {
            smk37Catalog(models[(models.indexOf(chosen) + 1) % models.size])
        }
        readPage({
            val (releases, offline) = smk37Releases(refresh)
            val dir = runCatching { smk37FirmwareDir() }.getOrNull()
            val have = dir?.listFiles()?.associate { it.name to it.length() }.orEmpty()
            Triple(releases, offline, have)
        }, "Reading the SMK-37 firmware list…") { (releases, offline, have) ->
            if (offline) body.addView(text("Offline: showing the lists from the last time they loaded.", 14, grey))
            for (r in releases) {
                val pkg = r.packages[chosen] ?: continue
                val saved = have[pkg.fileName] == pkg.size.toLong()
                action("${r.name} ${r.version}${if (r.prerelease) " (prerelease)" else ""}${if (saved) " ✓" else ""}") {
                    smk37Release(r, pkg, saved)
                }
                if (r.credit.isNotBlank()) body.addView(text(r.credit, 13, grey))
            }
            action("refresh list") { smk37Catalog(chosen, refresh = true) }
            body.addView(text(Smk37Catalog.CREDIT, 12, grey))
        }
    }

    private fun smk37Release(r: Smk37Catalog.Release, pkg: Smk37Catalog.Package, saved: Boolean) {
        val details = buildString {
            if (r.about.isNotBlank()) append(r.about).append("\n\n")
            if (r.credit.isNotBlank()) append(r.credit).append("\n")
            r.source?.let { append("source: ").append(it).append("\n") }
            append("listed on ${r.listedOn}${if (r.prerelease) " (a prerelease)" else ""}\n")
            append("package: ${pkg.fileName} (${pkg.product})\n")
            append("SHA-256: ${pkg.sha256.take(16)}…\n\n")
            append(if (saved) "Saved in smk37/firmware." else "Installing on an SMK-37 isn't enabled yet; download keeps it in smk37/firmware.")
        }
        val dialog = AlertDialog.Builder(this).setTitle("${r.name} ${r.version}").setMessage(details)
            .setNegativeButton("close", null)
        r.source?.takeIf { it.startsWith("https://") }?.let { url ->
            dialog.setNeutralButton("source") { _, _ -> guarded { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
        }
        if (!saved) dialog.setPositiveButton("download") { _, _ -> guarded { smk37Download(r, pkg) } }
        dialog.show()
    }

    private fun smk37Download(r: Smk37Catalog.Release, pkg: Smk37Catalog.Package) {
        base("busy", "SMK-37 firmware")
        readPage({
            val bytes = Smk37Catalog.fetch(pkg.url, FirmwarePackage.MAX_SIZE)
            Smk37Catalog.verify(pkg, bytes)
            val dir = smk37FirmwareDir()
            dir.findFile(pkg.fileName)?.delete()
            requireNotNull(shelf).put(dir, pkg.fileName, bytes)
        }, "Downloading ${r.name} ${r.version}…", failed = { failure ->
            smk37Catalog(pkg.model)
            notice(failure.message ?: "Download failed.")
        }) {
            smk37Catalog(pkg.model)
            notice("Saved ${pkg.fileName} in smk37/firmware (checked: size, SHA-256, ${pkg.product}).")
        }
    }

    private fun selectRecoveryProfile(p: Profile) {
        val unit = requireNotNull(recoveryUnit)
        AlertDialog.Builder(this).setTitle("Pair this unit with ${p.dir.name}?")
            .setMessage("Physical unit ID: ${unit.info.uid}")
            .setNegativeButton("cancel", null)
            .setPositiveButton("pair") { _, _ -> guarded {
                check(instrument.recoveryDevice()?.deviceId == unit.attachment) { "Device disconnected." }
                shelf!!.bind(p, unit.info)
                shelf!!.selectProfile(p)
                profile = p
                records()
            } }.show()
    }

    private fun loadShelf(): Shelf? {
        val uri = prefs.getString("root", null) ?: return null
        return Shelf(applicationContext, Uri.parse(uri)).also { shelf = it }
    }

    private fun showLibrarySetup() {
        if (libraryPickerOpen || preparingLibrary || librarySetupDialog?.isShowing == true) return
        val prepared = prefs.getString("libraryGuide", null) != null
        if (!prepared && librarySetupError == null) {
            preparingLibrary = true
            val context = applicationContext
            catalogReader.execute {
                val result = runCatching {
                    prepareLibrary(context.contentResolver).also {
                        prefs.edit().putString("libraryGuide", it.toString()).commit()
                    }
                }
                runOnUiThread {
                    preparingLibrary = false
                    librarySetupError = result.exceptionOrNull()?.let {
                        "Couldn't prepare $LIBRARY_PATH. Check that storage is available and try again."
                    }
                }
            }
            return
        }
        librarySetupDialog = AlertDialog.Builder(this)
            .setTitle("Set up your jukebox library")
            .setMessage(librarySetupError ?: (
                "Backups and firmware downloads are saved in $LIBRARY_PATH for safekeeping and restoring elsewhere. " +
                    "Setup leaves existing files untouched.\n\nTap Use this folder, then Allow."
            ))
            .setCancelable(false)
            .setPositiveButton(if (prepared) "proceed" else "retry") { _, _ ->
                librarySetupError = null
                if (prepared) {
                    try {
                        chooseFolder(setup = true)
                    } catch (e: Exception) {
                        librarySetupError = "Couldn't open the Android folder picker. Please try again."
                    }
                }
            }.show()
    }

    private fun chooseFolder(setup: Boolean = false) {
        val uri = prefs.getString("root", null)?.let(Uri::parse) ?: libraryStartUri
        val i =
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, uri)
        i.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
        startActivityForResult(i, if (setup) 53 else 51)
        libraryPickerOpen = setup
    }

    @Deprecated("Platform folder picker")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == 52) {
            val samePage = pickerEpoch == epoch
            pickerEpoch = null
            if (!samePage) return
            val uri = data?.data
            if (result != RESULT_OK || uri == null) catalog(null)
            else inspectFile(uri)
            return
        }
        val setup = request == 53
        if (setup) libraryPickerOpen = false
        if ((!setup && request != 51) || result != RESULT_OK) return
        val uri = data?.data ?: return
        val acceptFolder = {
            check(!setup || isDefaultLibrary(uri)) {
                "Open Downloads → jukebox, then tap Use this folder."
            }
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            val next = Shelf(applicationContext, uri)
            val guideFailure = runCatching { next.refreshGuide() }.exceptionOrNull()
            prefs.edit().putString("root", uri.toString()).remove("libraryGuide").commit()
            returningProfile = null
            shelf = next
            profile = null
            if (recoveryUnit != null) deviceList()
            else if (setup) {
                lastWaiting = ""
                waiting()
            }
            else if (port != null) deviceList() else settings()
            if (guideFailure != null) notice(guideFailure.message ?: "Could not refresh the library guide.")
        }
        if (setup) {
            runCatching(acceptFolder).onFailure {
                librarySetupError = it.message ?: "Couldn't open $LIBRARY_PATH. Please try again."
            }
        } else guarded(acceptFolder)
    }

    private fun settings() {
        base(
            "settings",
            "settings",
            { if (port == null && recoveryUnit == null) waiting() else if (profile != null) records() else deviceList() },
        )
        body.addView(text("jukebox v${BuildConfig.VERSION_NAME}", 14, grey))
        settingsSpace()
        val path = prefs.getString("root", null)?.let { libraryLocation(Uri.parse(it)) } ?: LIBRARY_PATH
        body.addView(text("library folder: $path", 15, grey).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        })
        action("choose folder") { chooseFolder() }
        settingsSpace()
        action("install m-bootloader", ::confirmBootloaderInstall)
        settingsSpace()
        action("error log") {
            val report = ErrorLog.latest(this)
            if (report == null) notice("No errors recorded yet.")
            else AlertDialog.Builder(this).setTitle("most recent error").setMessage(report)
                .setNegativeButton("close",null).setPositiveButton("copy"){ _,_ ->
                    getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(
                        android.content.ClipData.newPlainText("jukebox error log",report))
                }.show()
        }
        settingsSpace()
        action("jukebox GitHub") { link(JUKEBOX_GITHUB) }
        settingsSpace()
        body.addView(
            text(
                "Firmware list from The Firmware Hub (CC BY 4.0), filtered by chip. Packages belong to their makers.",
                14,
                grey,
            )
        )
        action("the firmware hub") { link("https://thefirmwarehub.com") }
        action("open-source notices") {
            notice(assets.open("notices.txt").bufferedReader().use { it.readText() })
        }
        settingsSpace()
        action("SMK-37 firmware") { smk37Catalog(smk37Model) }
        body.addView(text(Smk37Catalog.CREDIT, 14, grey))
    }

    private fun settingsSpace() {
        body.addView(Space(this), LinearLayout.LayoutParams(-1, dp(12)))
    }

    private fun confirmBootloaderInstall() {
        val selected = profile
        val connected = instrument.single() != null || instrument.recoveryDevice() != null
        when {
            !connected -> notice("Connect an FM-1 and select a device profile, then try again.")
            selected == null -> notice("Select a device profile, then try again.")
            else -> {
                val token = epoch
                AlertDialog.Builder(this)
                    .setTitle("Install m-bootloader 2.4 on ${selected.dir.name}?")
                    .setNegativeButton("cancel", null)
                    .setPositiveButton("proceed") { _, _ ->
                        guarded {
                            check(epoch == token && profile == selected) {
                                "The connection changed. Select a device profile, then try again."
                            }
                            launchTransfer(TransferAction.BOOTLOADER)
                        }
                    }
                    .show()
            }
        }
    }

    private fun link(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun deviceList() {
        profile = null
        base("devices", "choose device")
        val store = runCatching { loadShelf() }.getOrNull()
        if (store == null) {
            body.addView(
                text(
                    "Choose or create Downloads/jukebox to store your records and firmware.",
                    16,
                    grey,
                )
            )
            action("choose library folder") { chooseFolder() }
            return
        }
        profileRows(store, recoveryUnit?.info)
    }

    private fun profileRows(store: Shelf, info: DeviceDiagnostics?) {
        val known = info?.let(store::profileFor)
        val chip = info?.let { ChipDetector.classify(it.flashId).name.lowercase() }
        body.addView(button("+ new device") { newDevice(null) }.apply { isEnabled = known == null })
        // (SMK-37 profiles have their own list, from download mode)
        store.profiles().filter { it.board == "fm1" }.forEach { p ->
            val matched = known != null && known.dir.uri == p.dir.uri
            val selectable = info == null || matched ||
                (known == null && store.boundUid(p) == null && (p.chip == "unknown" || p.chip == chip))
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val label = (p.dir.name ?: "device") + if (matched) "  ·  connected" else ""
            row.addView(button(label) {
                when {
                    p.chip == "unknown" -> newDevice(p)
                    info != null && !matched -> selectRecoveryProfile(p)
                    else -> { store.selectProfile(p); profile = p; records() }
                }
            }.withArt(LibraryArt.devices[art.device(store, p)], 58, 39).apply {
                isEnabled = selectable
                if (!selectable) alpha = 0.45f
            }, LinearLayout.LayoutParams(0,-2,1f))
            row.addView(button("⋯") { deviceMenu(p) }.apply { contentDescription = "Device options for ${p.dir.name}" })
            libraryCard(row)
        }
    }

    private fun deviceMenu(p: Profile) {
        AlertDialog.Builder(this).setTitle(p.dir.name).setItems(arrayOf("edit","device icon","delete")) { _, option ->
            if (option == 0) newDevice(p)
            else if (option == 1) {
                val store = shelf!!
                pickArt("device icon", LibraryArt.deviceNames, LibraryArt.devices, art.device(store, p)) {
                    guarded {
                        store.saveDeviceArt(p, LibraryArt.deviceNames[it])
                        deviceList()
                    }
                }
            }
            else AlertDialog.Builder(this).setTitle("Delete ${p.dir.name}?")
                .setMessage("This permanently deletes this device profile, its records, and every backup and file in its folder. Offline firmware installers are kept.")
                .setNegativeButton("cancel",null).setPositiveButton("delete") { _,_ ->
                    guarded { val key = p.dir.uri.toString(); shelf!!.deleteProfile(p); art.removeDevice(key); deviceList() }
                }.show()
        }.show()
    }

    private fun newDevice(existing: Profile?) {
        base("newdevice", if (existing == null) "new device" else "edit device", ::deviceList)
        val name =
            EditText(this).apply {
                hint = "device name"
                setSingleLine()
                setText(existing?.dir?.name)
            }
        body.addView(name)
        body.addView(text("flash chip", 17))
        val choices = RadioGroup(this)
        for (label in listOf("old", "new")) choices.addView(
            RadioButton(this).apply {
                id = View.generateViewId()
                text = label
            }
        )
        for (i in 0 until choices.childCount) {
            val radio = choices.getChildAt(i) as RadioButton
            if (recoveryUnit != null && existing == null) radio.isEnabled = radio.text == ChipDetector.classify(recoveryUnit!!.info.flashId).name.lowercase()
            if (radio.text == (existing?.chip ?: recoveryUnit?.let { ChipDetector.classify(it.info.flashId).name.lowercase() })) choices.check(radio.id)
        }
        body.addView(choices)
        body.addView(text("device icon", 17))
        var selectedIcon = existing?.let { art.device(shelf!!, it) } ?: 0
        lateinit var iconPicker: Button
        fun updateIconPreview() {
            iconPicker.text = "${LibraryArt.deviceNames[selectedIcon]}  ·  change icon"
            iconPicker.withArt(LibraryArt.devices[selectedIcon], 58, 39)
        }
        iconPicker = button("") {
            pickArt("device icon", LibraryArt.deviceNames, LibraryArt.devices, selectedIcon) { index ->
                selectedIcon = index
                updateIconPreview()
            }
        }
        updateIconPreview()
        body.addView(iconPicker, LinearLayout.LayoutParams(-1, -2))
        action(if (existing != null) "save changes" else if (recoveryUnit == null) "create device" else "create and pair") {
            val chip =
                choices.findViewById<RadioButton>(choices.checkedRadioButtonId)?.text?.toString()
                    ?: error("Choose old or new.")
            if (existing == null) {
                val unit = recoveryUnit
                if (unit != null) check(instrument.recoveryDevice()?.deviceId == unit.attachment) { "Device disconnected." }
                val created = shelf!!.profile(name.text.toString(), chip, LibraryArt.deviceNames[selectedIcon])
                if (unit != null) shelf!!.bind(created, unit.info)
                shelf!!.selectProfile(created)
                profile = created
                records()
            } else {
                val oldKey = existing.dir.uri.toString()
                val edited = shelf!!.editProfile(existing, name.text.toString(), chip, LibraryArt.deviceNames[selectedIcon])
                art.moveDevice(oldKey, edited.dir.uri.toString())
                deviceList()
            }
        }
    }

    private fun records(revealId: String? = null) {
        val p = profile ?: return deviceList()
        base("records", p.dir.name ?: "records", ::deviceList)
        val store = shelf!!
        val inspected = recoveryUnit
        if (inspected != null) body.addView(text("recovery mode", 14, grey))
        action("+ new record") { catalog(null) }
        val connected = identity
        readPage({
            val listing = store.recordListing(p, connected, inspected?.imageHash)
            val current = listing.second.firstOrNull { it.first.id == listing.first }?.first
            Triple(listing, art.sleeves(store, listing.second.map { it.first }),
                current?.let { store.activeRecordDetail(p, it, inspected?.imageHash) })
        }) { (listing, sleeves, currentDetail) ->
            val (current, entries) = listing
            for ((r, latest) in entries) {
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                val shown = current == r.id
                val label = r.dir.name.orEmpty() + if (shown) "  ·  on device" else ""
                row.addView(
                    button(label) {
                        confirmRecordAction(r, shown) {
                            if (shown) start(Target(record = r), backupOnly = true)
                            else start(Target(record = r, save = latest ?: error("No complete backup in this record.")))
                        }
                    }.withArt(LibraryArt.sleeves[sleeves.getValue(r.id)], 55, 44),
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                row.addView(
                    button("⋯") { menu(r, shown) }
                        .apply { contentDescription = "Options for ${r.dir.name}" }
                )
                val detail = if (shown && currentDetail != null) currentDetail
                    else latest?.let { it.label to it.time }
                libraryCard(row, detail?.let { (title, time) -> time?.let { "$title   ·   ${date(it)}" } ?: title })
                if (r.id == revealId) {
                    row.post { row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height)) }
                }
            }
        }
    }

    private fun confirmRecordAction(record: Record, backupOnly: Boolean, proceed: () -> Unit) {
        val token = epoch
        val action = if (backupOnly) "Backup" else "Load"
        AlertDialog.Builder(this)
            .setTitle("$action ${record.dir.name}?")
            .setNegativeButton("cancel", null)
            .setPositiveButton("proceed") { _, _ ->
                guarded {
                    check(epoch == token) { "The connection changed. Choose a record again." }
                    proceed()
                }
            }
            .show()
    }

    private fun <T> readPage(
        load: () -> T,
        statusText: String = "Reading library…",
        discard: (T) -> Unit = {},
        failed: (Throwable) -> Unit = { notice(it.message ?: "Library unavailable.") },
        show: (T) -> Unit,
    ) {
        val token = epoch
        val progress = text(statusText, 15, grey)
        body.addView(progress)
        reader.execute {
            val result = runCatching(load)
            runOnUiThread {
                if (!isDestroyed && epoch == token) {
                    body.removeView(progress)
                    result
                        .onSuccess { guarded { show(it) } }
                        .onFailure(failed)
                } else result.onSuccess(discard)
            }
        }
    }

    private fun date(t: Long) =
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(t))

    private fun menu(r: Record, current: Boolean) {
        val opts = mutableListOf("rename", "duplicate", "backup history")
        if (current) opts += "update firmware"
        opts += "record art"
        opts += "delete record"
        AlertDialog.Builder(this)
            .setTitle(r.dir.name)
            .setItems(opts.toTypedArray()) { dialog, i ->
                guarded {
                    when (opts[i]) {
                        "rename" ->
                            nameDialog("rename record", r.dir.name.orEmpty(), "rename") { n ->
                                require(profile!!.dir.findFile(n) == null || n == r.dir.name) {
                                    "A record with this name exists."
                                }
                                if (n != r.dir.name) check(r.dir.renameTo(n)) { "Rename failed." }
                                records()
                            }
                        "duplicate" -> {
                            val store = requireNotNull(shelf)
                            val selected = requireNotNull(profile)
                            dialog.dismiss()
                            nameDialog(
                                "duplicate record", store.duplicateName(selected, r), "duplicate",
                                onDismissWithoutSubmit = { menu(r, current) },
                            ) { name ->
                                readPage({ store.duplicate(selected, r, name) }, "Duplicating record…") { copy ->
                                    records(revealId = copy.id)
                                }
                            }
                        }
                        "record art" -> pickArt("record art", LibraryArt.sleeveNames, LibraryArt.sleeves,
                            art.sleeves(shelf!!, listOf(r)).getValue(r.id)) {
                            guarded {
                                shelf!!.saveRecordArt(r, LibraryArt.sleeveNames[it])
                                records()
                            }
                        }
                        "backup history" -> history(r)
                        "update firmware" -> catalog(r)
                        else ->
                            AlertDialog.Builder(this)
                                .setTitle("Delete “${r.dir.name}”?")
                                .setMessage(
                                    "This deletes the record and all its backups from your phone. It leaves the firmware on your FM-1 and your offline firmware installers untouched."
                                )
                                .setNegativeButton("cancel", null)
                                .setPositiveButton("delete") { _, _ ->
                                    guarded {
                                        check(r.dir.delete()) { "The folder could not be deleted." }
                                        records()
                                    }
                                }
                                .show()
                    }
                }
            }
            .show()
    }

    private fun history(r: Record) {
        base("history", r.dir.name.orEmpty(), { records() })
        val store = shelf!!
        readPage({ store.history(r).map(store.PackageLabels()::recognize) }) { saves ->
            if (saves.isEmpty()) body.addView(text("No complete backups yet.", 16, grey))
            saves.forEach { save ->
                action("${save.label}\n${date(save.time)}") {
                    confirmRecordAction(r, backupOnly = false) { start(Target(r, save)) }
                }
            }
        }
    }

    private fun nameDialog(
        title: String,
        initial: String,
        positive: String,
        onDismissWithoutSubmit: (() -> Unit)? = null,
        done: (String) -> Unit,
    ) {
        val token = epoch
        var submitted = false
        val dialog = AlertDialog.Builder(this)
        val input =
            EditText(dialog.context).apply {
                setSingleLine()
                setText(initial)
                selectAll()
            }
        dialog.setTitle(title)
            .setView(input)
            .setNegativeButton("cancel", null)
            .setPositiveButton(positive) { _, _ ->
                submitted = true
                guarded {
                    check(epoch == token) { "Connection changed. Choose the device again." }
                    done(validName(input.text.toString()))
                }
            }
            .setOnDismissListener {
                if (!submitted && epoch == token && !isFinishing && !isDestroyed) {
                    onDismissWithoutSubmit?.invoke()
                }
            }
            .show()
    }

    private fun catalog(update: Record?, query: String = "", refreshing: Boolean = false) {
        val p = profile!!
        val store = shelf!!
        base("catalog", if (update == null) "new record" else "update firmware", { records() })
        if (update == null) action("from file", ::pickFile)
        body.addView(text(if (refreshing) "Refreshing firmware list…" else "Reading firmware library…", 16, grey))
        val token = epoch
        catalogReader.execute {
            val cat = Catalog(store)
            val entries = runCatching { cat.list(p.chip, refresh = refreshing) }
            runOnUiThread {
                if (!isDestroyed && epoch == token)
                    entries
                        .onSuccess { all ->
                            val family =
                                update?.let { r ->
                                    val uid =
                                        p.dir.findFile("unit.json")?.let {
                                            store.json(it).optString("unit id")
                                        }
                                    getSharedPreferences("sessions", 0).getString("$uid.family", "")
                                }
                            browse(
                                all.filter { family == null || it.name == family },
                                update,
                                listOfNotNull(
                                    if (refreshing && !cat.needsRetry) "Folder scanned. Hub catalog checked ${date(cat.hubCheckedAt)}." else null,
                                    cat.status.takeIf { it.isNotBlank() },
                                ).joinToString(" "),
                                query,
                                cat.needsRetry,
                            )
                        }
                        .onFailure {
                            body.addView(text(it.message ?: "Catalog unavailable", 15, grey))
                            action(if (update == null) "refresh list" else "refresh") { catalog(update, query, true) }
                        }
            }
        }
    }

    private fun browse(all: List<Release>, update: Record?, status: String, query: String, needsRetry: Boolean) {
        base("catalog", if (update == null) "new record" else "update firmware", { records() })
        if (update == null) action("from file", ::pickFile)
        val search =
            EditText(this).apply {
                hint = "search firmware"
                setSingleLine()
            }
        action(if (update == null) "refresh list" else "refresh") { catalog(update, search.text.toString(), true) }
        search.setText(query)
        body.addView(search)
        if (status.isNotBlank()) body.addView(text(status, 14, grey))
        val host = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(host)
        fun filter(query: String) {
            host.removeAllViews()
            val groups = all.filter { it.name.contains(query, true) }.groupBy { it.name }
            if (groups.isEmpty())
                host.addView(
                    text(
                        when {
                            query.isNotBlank() -> "No firmware matches your search."
                            needsRetry && update == null -> "For offline use, put an .fwsc file in jukebox/firmware."
                            else -> "No matching firmware for this selection."
                        },
                        15,
                        grey,
                    )
                )
            for ((name, versions) in groups) host.addView(
                button(name + if (versions.any { it.local != null }) "  ·  offline" else "") {
                    versions(name, versions, update)
                }
            )
        }
        search.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}

                override fun afterTextChanged(s: Editable?) {}

                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                    filter(s.toString())
                }
            }
        )
        filter(query)
    }

    private fun pickFile() {
        base("fileImport", "from file") { catalog(null) }
        action("choose file", ::pickFile)
        pickerEpoch = epoch
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }, 52)
    }

    private fun inspectFile(uri: Uri) {
        val store = requireNotNull(shelf)
        val chip = requireNotNull(profile).chip
        val file = requireNotNull(androidx.documentfile.provider.DocumentFile.fromSingleUri(this, uri))
        base("fileImport", "from file") { catalog(null) }
        action("choose another file", ::pickFile)
        readPage({
            val name = file.name.orEmpty()
            when (name.substringAfterLast('.').lowercase()) {
                "fwsc" -> Target(release = Catalog(store).pickedPackage(file, chip))
                "bin" -> Target(newName = name.substringBeforeLast('.'),
                    imported = ImportedImage.inspect(store, store.bytes(file, FlashLayout.SIZE)))
                else -> error("Choose an FM-1 .fwsc package or a full .bin backup.")
            }
        }, "Checking selected file…") { target ->
            if (target.release != null) chooseRelease(target.release, null)
            else {
                val image = requireNotNull(target.imported)
                newRecordName(target.newName, image.title) { name -> start(target.copy(newName = name)) }
            }
        }
    }

    private fun newRecordName(name: String, detail: String, done: (String) -> Unit) {
        val suggested = suggestRecordName(name) { profile!!.dir.findFile(it) != null }
        nameDialog("new record · $detail", suggested, "create and load", done = done)
    }

    private fun chooseRelease(v: Release, update: Record?) {
        fun choose() {
            if (update != null) start(Target(record = update, release = v, update = true))
            else {
                newRecordName(v.name, v.version) { n ->
                    start(Target(release = v, newName = n))
                }
            }
        }
        when {
            !v.canInstall ->
                notice(
                    "Get this build from its maker and place its .fwsc in the firmware folder."
                )
            v.chip !in listOf("old", "new", "any") ->
                AlertDialog.Builder(this)
                    .setTitle("Chip support unknown")
                    .setMessage("Use this package on your ${profile!!.chip}-chip FM-1?")
                    .setNegativeButton("cancel", null)
                    .setPositiveButton("use package") { _, _ -> guarded(::choose) }
                    .show()
            else -> choose()
        }
    }

    private fun versions(name: String, values: List<Release>, update: Record?) {
        base("versions", name) { catalog(update) }
        // The catalog puts its current release first, including when its package is cached offline.
        val selected = values.first()
        body.addView(text(selected.version + if (selected.local != null) "  ·  offline" else "  ·  online", 16, grey))
        action(if (update == null) "create record" else "update") { chooseRelease(selected, update) }
        values.firstOrNull { it.website.isNotBlank() }?.website?.let { website ->
            action("visit website") { link(website) }
        }
        action("previous versions") { previousVersions(name, values, update) }
    }

    private fun previousVersions(name: String, values: List<Release>, update: Record?) {
        base("previousVersions", "$name · previous versions") { versions(name, values, update) }
        val seen = mutableSetOf(values.first().hash)
        fun addRelease(v: Release) {
            if (seen.add(v.hash)) {
                action(v.version + if (v.local != null) "  ·  offline" else "  ·  online") {
                    chooseRelease(v, update)
                }
            }
        }
        values.drop(1).forEach(::addRelease)
        val source = values.firstOrNull { it.url.startsWith("https://api.github.com/repos/") }
        if (source == null) {
            if (seen.size == 1) body.addView(text("No previous versions available.", 16, grey))
            return
        }
        val token = epoch
        val cat = Catalog(requireNotNull(shelf))
        fun load(number: Int) {
            val loading = text("Checking previous versions…", 14, grey)
            body.addView(loading)
            reader.execute {
                val result = runCatching { cat.earlier(source, number) }
                runOnUiThread {
                    if (isDestroyed || epoch != token) return@runOnUiThread
                    body.removeView(loading)
                    result.onSuccess { (found, more) ->
                        found.filter { it.chip != "old" || profile?.chip == "old" }.forEach(::addRelease)
                        if (!more && seen.size == 1)
                            body.addView(text("No previous versions available.", 16, grey))
                        if (more) {
                            lateinit var next: Button
                            next = button("more versions") {
                                body.removeView(next)
                                load(number + 1)
                            }
                            body.addView(next)
                        }
                    }.onFailure {
                        body.addView(text("Couldn’t load online versions.", 16, grey))
                        val retry = button("retry") { previousVersions(name, values, update) }
                        body.addView(retry)
                    }
                }
            }
        }
        load(1)
    }

    private fun start(target: Target, backupOnly: Boolean = false) =
        launchTransfer(if (backupOnly) TransferAction.BACKUP else TransferAction.SWITCH, target)

    private fun launchTransfer(action: TransferAction, target: Target? = null) {
        val p = requireNotNull(profile)
        val unit = port
        val id = identity
        val recovery = recoveryUnit
        val store = requireNotNull(shelf)
        val attached = if (recovery != null) instrument.recoveryDevice()?.deviceId == recovery.attachment
            else unit != null && id != null && instrument.single()?.endpoint == unit.endpoint
        if (!attached) {
            val failure = IllegalStateException("FM-1 disconnected. Reconnect and choose a profile.")
            ErrorLog.record(this, "USB", "starting ${action.title}", failure)
            throw failure
        }
        val engine = instrument
        val detail = buildString {
            append("chip ${p.chip} · ${id ?: "download mode"}")
            target?.release?.let { append(" · ${it.title} · ${it.product} · sha256 ${it.hash.take(16)}") }
            if (target?.update == true) append(" · update")
        }
        Transfer.launch(applicationContext, action, detail) { report ->
            recovery.use {
                when (action) {
                    TransferAction.SWITCH ->
                        switchRecord(store, p, engine, unit, id, it, requireNotNull(target), report)
                    TransferAction.BACKUP ->
                        backupRecord(store, p, engine, unit, id, it, requireNotNull(target?.record), report)
                    TransferAction.BOOTLOADER ->
                        installBootloaderOnly(store, p, engine, unit, id, it, report)
                }
            }
        }
        // The foreground worker now owns cleanup, even if this Activity is destroyed.
        recoveryUnit = null
        poll()
    }

    @Deprecated("Navigation")
    override fun onBackPressed() {
        guarded {
            when (page) {
                "progress" -> moveTaskToBack(true)
                "catalog",
                "history" -> records()
                "versions", "previousVersions", "fileImport" -> pageBack?.invoke()
                "records",
                "newdevice" -> deviceList()
                "smk37" -> smk37Done()
                "smk37Catalog", "smk37Install", "smk37Restore", "smk37Records" -> pageBack?.invoke()
                "smk37Writing" -> notice("Writing to the SMK-37: keep it connected until it says done.")
                "settings" ->
                    if (port == null && recoveryUnit == null) waiting()
                    else if (profile != null) records() else deviceList()
                else -> super.onBackPressed()
            }
        }
    }
}
