package com.lagradost.cloudstream3.utils

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.services.PackageInstallerService
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

const val INSTALL_ACTION = "ApkInstaller.INSTALL_ACTION"

class ApkInstaller(private val service: PackageInstallerService) {

    companion object {
        /**
         * Used for postponed installations
         **/
        var delayedInstaller: DelayedInstaller? = null
        private const val TAG = "ApkInstaller"
    }

    private val isReceiverRegistered = AtomicBoolean(false)

    inner class DelayedInstaller(
        private val session: PackageInstaller.Session,
        private val intent: IntentSender
    ) {
        fun startInstallation(): Boolean {
            return try {
                session.commit(intent)
                true
            } catch (e: Exception) {
                logError(e)
                false
            }.also { delayedInstaller = null }
        }
    }

    private val packageInstaller = service.packageManager.packageInstaller

    enum class InstallProgressStatus {
        Preparing,
        Downloading,
        Installing,
        Failed,
    }

    private val installActionReceiver = object : BroadcastReceiver() {
        @SuppressLint("UnsafeIntentLaunch")
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != INSTALL_ACTION) return
            when (intent.getIntExtra(
                PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE
            )) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val userAction = intent.getSafeParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    userAction.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val act = com.lagradost.cloudstream3.CommonActivity.activity
                    if (act != null && !act.isFinishing && !act.isDestroyed) {
                        try {
                            act.startActivity(userAction)
                            return
                        } catch (t: Throwable) {
                            logError(t)
                        }
                    }
                    try {
                        context.startActivity(userAction)
                    } catch (t: Throwable) {
                        logError(t)
                    }
                }
                PackageInstaller.STATUS_FAILURE,
                PackageInstaller.STATUS_FAILURE_ABORTED,
                PackageInstaller.STATUS_FAILURE_BLOCKED,
                PackageInstaller.STATUS_FAILURE_CONFLICT,
                PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
                PackageInstaller.STATUS_FAILURE_INVALID,
                PackageInstaller.STATUS_FAILURE_STORAGE -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Unknown install error"
                    Log.e(TAG, "PackageInstaller install failed: $msg")
                }
            }
        }
    }

    fun installApk(
        context: Context,
        inputStream: InputStream,
        size: Long,
        installProgress: (bytesRead: Int) -> Unit,
        installProgressStatus: (InstallProgressStatus) -> Unit
    ) {
        installProgressStatus.invoke(InstallProgressStatus.Preparing)
        var activeSession: Int? = null

        try {
            val installParams =
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                installParams.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            installParams.setSize(size)

            activeSession = packageInstaller.createSession(installParams)

            val session = packageInstaller.openSession(activeSession)
            try {
                installProgressStatus.invoke(InstallProgressStatus.Downloading)

                session.openWrite(context.packageName, 0, size)
                    .use { outputStream ->
                        val buffer = ByteArray(4 * 1024)
                        var bytesRead = inputStream.read(buffer)

                        while (bytesRead >= 0) {
                            outputStream.write(buffer, 0, bytesRead)
                            bytesRead = inputStream.read(buffer)
                            installProgress.invoke(bytesRead)
                        }

                        session.fsync(outputStream)
                        inputStream.close()
                    }

                val installIntent = Intent(INSTALL_ACTION).apply {
                    setPackage(service.packageName)
                }

                val installFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }

                val intentSender = PendingIntent.getBroadcast(
                    service, activeSession, installIntent, installFlags
                ).intentSender

                installProgressStatus.invoke(InstallProgressStatus.Installing)
                session.commit(intentSender)
            } finally {
                try { session.close() } catch (_: Throwable) {}
            }
        } catch (e: Exception) {
            logError(e)

            unregisterInstallActionReceiver()
            installProgressStatus.invoke(InstallProgressStatus.Failed)

            activeSession?.let { sessionId ->
                packageInstaller.abandonSession(sessionId)
            }
        }
    }

    init {
        registerInstallActionReceiver()
    }

    private fun registerInstallActionReceiver() {
        if (isReceiverRegistered.compareAndSet(false, true)) {
            val intentFilter = IntentFilter().apply {
                addAction(INSTALL_ACTION)
            }
            Log.d(TAG, "Registering install action event receiver")
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    service.registerReceiver(
                        installActionReceiver,
                        intentFilter,
                        Context.RECEIVER_NOT_EXPORTED
                    )
                } else {
                    service.registerReceiver(installActionReceiver, intentFilter)
                }
            } catch (e: Exception) {
                isReceiverRegistered.set(false)
                logError(e)
            }
        }
    }

    fun unregisterInstallActionReceiver() {
        if (isReceiverRegistered.compareAndSet(true, false)) {
            Log.d(TAG, "Unregistering install action event receiver")
            try {
                service.unregisterReceiver(installActionReceiver)
            } catch (e: Exception) {
                logError(e)
            }
        }
    }
}
