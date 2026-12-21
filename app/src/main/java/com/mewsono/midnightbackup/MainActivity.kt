package com.mewsono.midnightbackup

import android.Manifest
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.work.WorkManager
import androidx.documentfile.provider.DocumentFile
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.common.api.ApiException
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Single-screen UI: account, source folder, schedule/battery settings,
 * status and the run log. All heavy work happens in [BackupWorker];
 * this activity is only in the foreground when the user opens it.
 *
 * Everything reachable from a button or a picker result is defensive:
 * OEM file pickers, missing WorkManager initialization and similar
 * device quirks must never crash the app — problems are logged to the
 * in-app Run log (see [logError]) so they can be diagnosed.
 */
class MainActivity : AppCompatActivity() {

    private val backgroundExecutor = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs

    // Views
    private lateinit var accountEmail: TextView
    private lateinit var btnSignIn: MaterialButton
    private lateinit var btnSignOut: MaterialButton
    private lateinit var folderPath: TextView
    private lateinit var btnChooseFolder: MaterialButton
    private lateinit var switchWifiOnly: SwitchMaterial
    private lateinit var switchIdleOnly: SwitchMaterial
    private lateinit var switchChargingOnly: SwitchMaterial
    private lateinit var btnRunNow: MaterialButton
    private lateinit var statusNextRun: TextView
    private lateinit var statusLastBackup: TextView
    private lateinit var statusLastSize: TextView
    private lateinit var backupTimeValue: TextView
    private lateinit var btnChangeTime: MaterialButton
    private lateinit var statusDriveCount: TextView
    private lateinit var statusResult: TextView
    private lateinit var logText: TextView

    /** True while we set switch states programmatically (ignore the listener). */
    private var bindingControls = false

    /**
     * While a manual backup runs, refresh the screen every second so the
     * Run log and status update live in the foreground. (Previously the
     * job ran immediately but the UI only refreshed on resume, making it
     * look like the backup only happened after backgrounding the app.)
     */
    private val uiHandler = Handler(Looper.getMainLooper())
    private var manualPolling = false
    private val manualPollRunnable = object : Runnable {
        override fun run() {
            if (!manualPolling) return
            safeRefreshUi()
            checkManualRunFinished()
            uiHandler.postDelayed(this, 1000)
        }
    }

    private val folderPicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            try {
                if (result.resultCode == RESULT_OK) {
                    val uri = result.data?.data
                    if (uri != null) {
                        // Take exactly the permission flags the picker granted us.
                        val takeFlags = readTakeFlags(result.data?.flags ?: 0)
                        try {
                            contentResolver.takePersistableUriPermission(uri, takeFlags)
                        } catch (e: Exception) {
                            logError(this, "taking permanent folder access", e)
                            toast("Could not keep permanent access to that folder — nightly backups may need the picker again")
                        }
                        prefs.sourceTreeUri = uri.toString()
                        // New folder => new baseline; force a fresh backup state.
                        prefs.lastFingerprint = null
                        prefs.clearPending()
                        Scheduler.scheduleNextMidnight(this)
                        toast("Folder saved — backup scheduled")
                    }
                }
            } catch (e: Exception) {
                logError(this, "handling the chosen folder", e)
                toast("Something went wrong with that folder (${e.javaClass.simpleName}). Please try again — details are in the Run log below.")
            } finally {
                safeRefreshUi()
            }
        }

    private val signInLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
                try {
                    val account = task.getResult(ApiException::class.java)
                    val name = account.account?.name ?: account.email
                    if (name != null) {
                        prefs.accountName = name
                        Scheduler.scheduleNextMidnight(this)
                        toast("Signed in as $name")
                    }
                } catch (e: ApiException) {
                    logError(this, "signing in (status ${e.statusCode})", e)
                    toast(
                        when (e.statusCode) {
                            10 -> "Sign-in failed (10): SHA-1 mismatch — register this build's SHA-1 in Google Cloud (see README Setup). The SHA-1 is printed on the APK's GitHub Actions run page."
                            12501 -> "Sign-in cancelled"
                            7 -> "Sign-in failed: network error — check your connection and try again"
                            8 -> "Sign-in failed (8): internal Google Play services error — update Google Play services and retry"
                            12500 -> "Sign-in failed (12500): your Google account may not be listed as a test user on the OAuth consent screen (see README Setup)"
                            else -> "Sign-in failed (${e.statusCode}) — see README's SHA-1 / OAuth setup steps"
                        }
                    )
                } catch (e: Exception) {
                    logError(this, "signing in", e)
                    toast("Sign-in failed (${e.javaClass.simpleName}) — see the Run log below")
                }
            }
            safeRefreshUi()
            fetchDriveInfo()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLogging()
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        accountEmail = findViewById(R.id.accountEmail)
        btnSignIn = findViewById(R.id.btnSignIn)
        btnSignOut = findViewById(R.id.btnSignOut)
        folderPath = findViewById(R.id.folderPath)
        btnChooseFolder = findViewById(R.id.btnChooseFolder)
        switchWifiOnly = findViewById(R.id.switchWifiOnly)
        switchIdleOnly = findViewById(R.id.switchIdleOnly)
        switchChargingOnly = findViewById(R.id.switchChargingOnly)
        btnRunNow = findViewById(R.id.btnRunNow)
        statusNextRun = findViewById(R.id.statusNextRun)
        statusLastBackup = findViewById(R.id.statusLastBackup)
        statusLastSize = findViewById(R.id.statusLastSize)
        backupTimeValue = findViewById(R.id.backupTimeValue)
        btnChangeTime = findViewById(R.id.btnChangeTime)
        statusDriveCount = findViewById(R.id.statusDriveCount)
        statusResult = findViewById(R.id.statusResult)
        logText = findViewById(R.id.logText)

        btnSignIn.setOnClickListener {
            try {
                signInLauncher.launch(Auth.signInClient(this).signInIntent)
            } catch (e: Exception) {
                logError(this, "opening Google sign-in", e)
                toast("Couldn't open Google sign-in (${e.javaClass.simpleName}) — see the Run log below")
            }
        }

        btnSignOut.setOnClickListener {
            Auth.signInClient(this).signOut().addOnCompleteListener {
                prefs.accountName = null
                prefs.uploadSessionUri = null
                safeRefreshUi()
                fetchDriveInfo()
            }
        }

        btnChooseFolder.setOnClickListener { launchFolderPicker() }

        btnChangeTime.setOnClickListener {
            val dialog = TimePickerDialog(
                this,
                { _, hourOfDay, minute ->
                    // Cancel with the OLD time first (the pending work's unique
                    // name contains it), then save the new time and re-schedule.
                    Scheduler.cancelPendingNext(this)
                    prefs.backupHour = hourOfDay
                    prefs.backupMinute = minute
                    Scheduler.scheduleNextMidnight(this)
                    toast(
                        "Backup time set to " +
                            String.format(Locale.US, "%02d:%02d", hourOfDay, minute)
                    )
                    safeRefreshUi()
                },
                prefs.backupHour,
                prefs.backupMinute,
                true
            )
            dialog.setTitle("Backup time")
            dialog.show()
        }

        switchWifiOnly.setOnCheckedChangeListener { _, isChecked ->
            if (!bindingControls) {
                prefs.wifiOnly = isChecked
                Scheduler.rescheduleMidnight(this)
                toastSettings()
            }
        }
        switchIdleOnly.setOnCheckedChangeListener { _, isChecked ->
            if (!bindingControls) {
                prefs.idleOnly = isChecked
                Scheduler.rescheduleMidnight(this)
                toastSettings()
            }
        }
        switchChargingOnly.setOnCheckedChangeListener { _, isChecked ->
            if (!bindingControls) {
                prefs.chargingOnly = isChecked
                Scheduler.rescheduleMidnight(this)
                toastSettings()
            }
        }

        btnRunNow.setOnClickListener {
            when {
                prefs.sourceTreeUri == null ->
                    toast("Choose a folder first")
                prefs.accountName == null ->
                    toast("Sign in with Google first")
                else -> {
                    Scheduler.runNow(this)
                    startManualPolling()
                    BackupLog.log(this, "Manual backup queued from the app.")
                    toast("Backup queued — it will run as soon as the phone is online")
                    safeRefreshUi()
                }
            }
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 42)
        }

        safeRefreshUi()
    }

    override fun onResume() {
        super.onResume()
        if (::prefs.isInitialized) {
            // Repair the nightly chain if it ever goes missing (e.g. after the
            // app was force-stopped/cleared). KEEP makes this a no-op in the
            // normal case where tomorrow's run is already pending.
            if (prefs.sourceTreeUri != null && prefs.accountName != null) {
                Scheduler.scheduleNextMidnight(this)
            }
            safeRefreshUi()
            fetchDriveInfo()
        }
    }

    private fun startManualPolling() {
        manualPolling = true
        uiHandler.removeCallbacks(manualPollRunnable)
        uiHandler.post(manualPollRunnable)
    }

    private fun stopManualPolling() {
        manualPolling = false
        uiHandler.removeCallbacks(manualPollRunnable)
    }

    /** Off-thread check: has the tagged manual work finished? */
    private fun checkManualRunFinished() {
        backgroundExecutor.execute {
            try {
                val infos = WorkManager.getInstance(this)
                    .getWorkInfosByTag(Scheduler.MANUAL_TAG).get()
                val stillRunning = infos.any { !it.state.isFinished }
                if (infos.isNotEmpty() && !stillRunning) {
                    runOnUiThread {
                        stopManualPolling()
                        safeRefreshUi()
                    }
                }
            } catch (e: Exception) {
                // Keep polling; the next tick retries the check.
            }
        }
    }

    override fun onDestroy() {
        stopManualPolling()
        backgroundExecutor.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ folder ops

    /**
     * Opens the system folder picker. Some phones (especially with OEM file
     * managers, or a disabled DocumentsUI) cannot handle the picker intent
     * with grant flags, or have no handler at all — that used to crash the
     * app with the picker. We retry with a plain intent, and if that also
     * fails we explain instead of dying.
     */
    private fun launchFolderPicker() {
        val withFlags = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
        val plain = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        var lastError: Exception? = null
        for (intent in listOf(withFlags, plain)) {
            try {
                folderPicker.launch(intent)
                return
            } catch (e: ActivityNotFoundException) {
                lastError = e
            } catch (e: Exception) {
                lastError = e
                break
            }
        }
        logError(this, "opening the folder picker", lastError)
        toast("No folder picker available on this phone (${lastError?.javaClass?.simpleName ?: "unknown error"}). Please enable/reinstall your Files app, then try again.")
    }

    /** Persistable flags actually granted by the picker (subset of result flags). */
    private fun readTakeFlags(resultFlags: Int): Int {
        var flags = 0
        if (resultFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
            flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        if (resultFlags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0) {
            flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
        return if (flags == 0) Intent.FLAG_GRANT_READ_URI_PERMISSION else flags
    }

    // ------------------------------------------------------------------ UI

    private fun safeRefreshUi() {
        try {
            refreshUi()
        } catch (e: Exception) {
            logError(this, "refreshing the screen", e)
        }
    }

    private fun refreshUi() {
        // Recover the account email if Play services still has us signed in.
        var account = prefs.accountName
        if (account == null) {
            account = Auth.signedInAccountName(this)
            if (account != null) prefs.accountName = account
        }

        accountEmail.text = if (account != null) "Signed in as $account" else "Not signed in"
        btnSignIn.isVisible = account == null
        btnSignOut.isVisible = account != null

        folderPath.text = folderDisplay()

        bindingControls = true
        try {
            switchWifiOnly.isChecked = prefs.wifiOnly
            switchIdleOnly.isChecked = prefs.idleOnly
            switchChargingOnly.isChecked = prefs.chargingOnly
        } finally {
            bindingControls = false
        }

        val next = Scheduler.nextRunLabel(this)
        statusNextRun.text = if (prefs.idleOnly) {
            "Next run: $next (starts at your backup time, then waits for an idle moment)"
        } else {
            "Next run: $next"
        }

        backupTimeValue.text = "Backup time: " +
            String.format(Locale.US, "%02d:%02d", prefs.backupHour, prefs.backupMinute)

        statusLastBackup.text = if (prefs.lastBackupAt > 0) {
            "Last backup: " + DateFormat.getDateTimeInstance(
                DateFormat.MEDIUM, DateFormat.SHORT
            ).format(Date(prefs.lastBackupAt))
        } else {
            "Last backup: Never"
        }

        statusLastSize.text = if (prefs.lastBackupSize > 0) {
            "Last backup size: " + formatBytes(prefs.lastBackupSize)
        } else {
            "Last backup size: —"
        }

        statusResult.text = "Last result: " + (prefs.lastResult ?: "No runs yet.")
        logText.text = BackupLog.read(this)
    }

    private fun folderDisplay(): String {
        val uriString = prefs.sourceTreeUri ?: return "No folder chosen yet"
        return try {
            val name = DocumentFile.fromTreeUri(this, Uri.parse(uriString))?.name
            if (name != null) "Folder: $name" else "Saved folder"
        } catch (e: Exception) {
            "Saved folder (open the picker again if backups fail)"
        }
    }

    /** Best-effort Drive backup count/size, fetched off the main thread. */
    private fun fetchDriveInfo() {
        val account = prefs.accountName
        if (account == null) {
            statusDriveCount.text = "On Google Drive: sign in to see your backups"
            return
        }
        statusDriveCount.text = "On Google Drive: checking…"
        backgroundExecutor.execute {
            try {
                val token = Auth.accessToken(this, account)
                val folderId = DriveClient(token).findFolderId()
                if (folderId == null) {
                    runOnUiThread {
                        statusDriveCount.text =
                            "On Google Drive: 0 backups (the '${DriveClient.FOLDER_NAME}' folder will be created at the first backup)"
                    }
                } else {
                    val backups = DriveClient(token).listBackups(folderId)
                    val total = backups.sumOf { it.sizeBytes }
                    val label = "On Google Drive: ${backups.size} backup(s), " +
                        "${formatBytes(total)} used (keeps newest ${Prefs.KEEP_COUNT})"
                    runOnUiThread { statusDriveCount.text = label }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusDriveCount.text =
                        "On Google Drive: couldn't check right now (the midnight run will retry)"
                }
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun toastSettings() {
        Toast.makeText(this, "Settings saved — scheduled run updated", Toast.LENGTH_SHORT).show()
    }

    // --------------------------------------------------------- diagnostics

    /**
     * Last-resort crash recorder: writes the stack trace to the in-app Run
     * log (which survives the crash) before handing over to the previous
     * handler, so any future crash leaves a diagnosable trace on the
     * main screen instead of vanishing.
     */
    private fun installCrashLogging() {
        if (crashLoggingInstalled) return
        crashLoggingInstalled = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                logError(applicationContext, "CRASH", throwable)
            } catch (ignored: Exception) {
                // Never let logging prevent the crash from being reported.
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                System.exit(1)
            }
        }
    }

    companion object {
        private var crashLoggingInstalled = false

        /** Writes an error + short stack trace to the in-app Run log. */
        fun logError(context: Context, where: String, throwable: Throwable?) {
            val error = throwable ?: return
            BackupLog.log(
                context,
                "Error in $where (${error.javaClass.simpleName}): ${error.message}"
            )
            error.stackTrace.take(12).forEach { frame ->
                BackupLog.log(context, "    at $frame")
            }
        }
    }
}
