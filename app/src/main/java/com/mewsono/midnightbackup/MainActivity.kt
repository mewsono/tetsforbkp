package com.mewsono.midnightbackup

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.documentfile.provider.DocumentFile
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.common.api.ApiException
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Single-screen UI: account, source folder, schedule/battery settings,
 * status and the run log. All heavy work happens in [BackupWorker];
 * this activity is only in the foreground when the user opens it.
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
    private lateinit var statusDriveCount: TextView
    private lateinit var statusResult: TextView
    private lateinit var logText: TextView

    /** True while we set switch states programmatically (ignore the listener). */
    private var bindingControls = false

    private val folderPicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val uri = result.data?.data
                if (uri != null) {
                    try {
                        contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (e: Exception) {
                        toast("Could not keep permanent access to that folder")
                    }
                    prefs.sourceTreeUri = uri.toString()
                    // New folder => new baseline; force a fresh backup state.
                    prefs.lastFingerprint = null
                    prefs.clearPending()
                    Scheduler.scheduleNextMidnight(this)
                    toast("Folder saved — nightly 00:00 backup scheduled")
                }
            }
            refreshUi()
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
                    toast("Sign-in failed (${e.statusCode}) — see README's SHA-1 / OAuth setup steps")
                }
            }
            refreshUi()
            fetchDriveInfo()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        statusDriveCount = findViewById(R.id.statusDriveCount)
        statusResult = findViewById(R.id.statusResult)
        logText = findViewById(R.id.logText)

        btnSignIn.setOnClickListener {
            signInLauncher.launch(Auth.signInClient(this).signInIntent)
        }

        btnSignOut.setOnClickListener {
            Auth.signInClient(this).signOut().addOnCompleteListener {
                prefs.accountName = null
                prefs.uploadSessionUri = null
                refreshUi()
                fetchDriveInfo()
            }
        }

        btnChooseFolder.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                )
            }
            folderPicker.launch(intent)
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
                    BackupLog.log(this, "Manual backup queued from the app.")
                    toast("Backup queued — it will run as soon as the phone is online")
                    refreshUi()
                }
            }
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 42)
        }

        refreshUi()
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
            refreshUi()
            fetchDriveInfo()
        }
    }

    override fun onDestroy() {
        backgroundExecutor.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI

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

        val next = Scheduler.nextMidnightLabel()
        statusNextRun.text = if (prefs.idleOnly) {
            "Next run: $next (window opens at midnight, then waits for an idle moment)"
        } else {
            "Next run: $next (window opens at midnight)"
        }

        statusLastBackup.text = if (prefs.lastBackupAt > 0) {
            "Last backup: " + DateFormat.getDateTimeInstance(
                DateFormat.MEDIUM, DateFormat.SHORT
            ).format(Date(prefs.lastBackupAt))
        } else {
            "Last backup: Never"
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
        Toast.makeText(this, "Settings saved — tonight's 00:00 run updated", Toast.LENGTH_SHORT).show()
    }
}
