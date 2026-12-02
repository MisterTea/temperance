package org.temperance.app

import android.app.Activity
import android.app.AlertDialog
import android.widget.Toast

/** Shared update-check and install-prompt UI for both client and admin activities. */
internal class UpdateUi(
    private val activity: Activity,
    private val updater: () -> AppUpdater,
    private val onDialog: (AlertDialog?) -> Unit,
    private val requestPermissionCode: Int,
    private val requestInstallCode: Int,
) {
    fun check(manual: Boolean, startup: Boolean = false) {
        if (manual) {
            Toast.makeText(activity, R.string.update_checking, Toast.LENGTH_SHORT).show()
        }
        updater().check(manual = manual, startup = startup) { result ->
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                result.fold(
                    onSuccess = { release ->
                        if (release != null) {
                            if (manual || updater().shouldPromptAutomatically(release.version)) {
                                showUpdateDialog(release)
                            }
                        } else if (manual) {
                            val current = updater().installedVersionName()
                            val dlg = AlertDialog.Builder(activity)
                                .setTitle(R.string.menu_check_updates)
                                .setMessage(activity.getString(R.string.update_up_to_date, current))
                                .setPositiveButton(R.string.close, null)
                                .show()
                            onDialog(dlg)
                        }
                    },
                    onFailure = { error ->
                        if (manual) {
                            val msg = error.message ?: "unknown error"
                            val dlg = AlertDialog.Builder(activity)
                                .setTitle(R.string.menu_check_updates)
                                .setMessage(activity.getString(R.string.update_check_failed, msg))
                                .setPositiveButton(R.string.close, null)
                                .show()
                            onDialog(dlg)
                        }
                    },
                )
            }
        }
    }

    private fun showUpdateDialog(release: UpdateRelease) {
        val current = updater().installedVersionName()
        val header = activity.getString(R.string.update_available_message, release.version, current)
        val notes = release.body.trim().take(1200)
        val message = if (notes.isEmpty()) header else "$header\n\n$notes"
        val dlg = AlertDialog.Builder(activity)
            .setTitle(R.string.update_available_title)
            .setMessage(message)
            .setPositiveButton(R.string.update_now) { _, _ -> startInstall(release) }
            .setNegativeButton(R.string.update_later, null)
            .show()
        onDialog(dlg)
    }

    private fun startInstall(release: UpdateRelease) {
        Toast.makeText(activity, activity.getString(R.string.update_downloading, release.version), Toast.LENGTH_SHORT).show()
        updater().downloadAndVerify(release) { result ->
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                result.fold(
                    onSuccess = {
                        try {
                            updater().launchInstall(activity, requestPermissionCode, requestInstallCode)
                        } catch (e: Exception) {
                            updater().onInstallerFinished()
                            showInstallError(e.message ?: "unknown error")
                        }
                    },
                    onFailure = { error ->
                        showInstallError(error.message ?: "unknown error")
                    },
                )
            }
        }
    }

    fun handleActivityResult(requestCode: Int): Boolean {
        when (requestCode) {
            requestPermissionCode -> {
                val error = updater().onInstallPermissionResult(activity, requestInstallCode)
                if (error != null) showInstallError(error)
                return true
            }
            requestInstallCode -> {
                updater().onInstallerFinished()
                return true
            }
            else -> return false
        }
    }

    private fun showInstallError(message: String) {
        val dlg = AlertDialog.Builder(activity)
            .setTitle(R.string.update_available_title)
            .setMessage(activity.getString(R.string.update_install_failed, message))
            .setPositiveButton(R.string.close, null)
            .show()
        onDialog(dlg)
    }
}
