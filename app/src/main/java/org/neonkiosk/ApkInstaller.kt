package org.neonkiosk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

/**
 * Installs a pinned APK set with no user action, which a device owner is
 * permitted to do. One installer serves two packages: Neon Companion
 * (`neon_apk`) and this app (`dpc_apk`).
 */
object ApkInstaller {
    private const val TAG = "ApkInstaller"
    const val EXTRA_KIOSK_PACKAGE = "org.neonkiosk.extra.PACKAGE"

    // The guard of a run stays until InstallResultReceiver gets the result. If
    // the result never arrives, the guard must not block the package forever.
    private const val RUN_TIMEOUT_MS = 15 * 60_000L

    // HomeActivity calls ensure() on each Home press. Without this pause, a bad
    // pin (for example a wrong SHA-256) would download the APK again each time.
    private const val FAILURE_BACKOFF_MS = 5 * 60_000L

    private const val BUFFER_BYTES = 64 * 1024
    private const val FAILED_MARK = "FAILED: "

    private class Failure(val spec: ApkSpec, val atElapsedMs: Long)
    private class InstallException(message: String) : Exception(message)

    /** Package name to the start time of its active run. This is the process-wide guard. */
    private val running = ConcurrentHashMap<String, Long>()
    private val failures = ConcurrentHashMap<String, Failure>()
    private val progress = ConcurrentHashMap<String, String>()

    fun isRunning(packageName: String): Boolean {
        val start = running[packageName] ?: return false
        return SystemClock.elapsedRealtime() - start < RUN_TIMEOUT_MS
    }

    /** Progress text of the active run of [packageName], for the kiosk screen. */
    fun progress(packageName: String): String = progress[packageName].orEmpty()

    /** The last result for [packageName], with its time, for the kiosk screen and the Status screen. */
    fun lastResult(ctx: Context, packageName: String): String? =
        ctx.kioskPrefs().getString(PrefKeys.INSTALL_RESULT_PREFIX + packageName, null)

    /** The last result, but only if it is a failure. */
    fun lastFailure(ctx: Context, packageName: String): String? =
        lastResult(ctx, packageName)?.takeIf { it.contains(FAILED_MARK) }

    fun installedVersion(ctx: Context, packageName: String): Long? = try {
        ctx.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).longVersionCode
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    /**
     * Makes sure that [packageName] is installed at [spec].version_code or
     * later. The work runs on a background thread. Returns true if a run
     * started.
     *
     * Only one run for each package is active at a time. More calls during a
     * run return immediately, so two fast Home presses start one download.
     *
     * [expectedCertSha256] is the SHA-256 of the signing certificate that the
     * APK must have. It is mandatory for all packages except this app: for a
     * self-update, the platform already rejects an APK that is not signed with
     * the key of the installed DPC.
     *
     * [allowUpgrade] permits the replacement of an installed package. An
     * install stops the running app, and for Neon Companion that ends a
     * recording. The default is thus false: only a package that is absent is
     * installed. [Maintenance] decides when true is safe.
     *
     * [force] ignores the pause after a failure ("Refresh config").
     * [onStatus] gets progress text. It runs on the background thread.
     */
    fun ensure(
        ctx: Context,
        packageName: String,
        spec: ApkSpec?,
        expectedCertSha256: String?,
        force: Boolean = false,
        allowUpgrade: Boolean = false,
        onStatus: (String) -> Unit = {},
    ): Boolean {
        if (spec == null) return false
        val app = ctx.applicationContext
        val installed = installedVersion(app, packageName)
        if (installed != null && installed >= spec.versionCode) {
            // Never downgrade. A downgrade needs an uninstall, which can delete recordings.
            if (installed > spec.versionCode) {
                Log.d(TAG, "$packageName: installed $installed is newer than the pin ${spec.versionCode}. No downgrade")
            }
            return false
        }
        if (installed != null && !allowUpgrade) {
            Log.d(TAG, "$packageName: the upgrade to ${spec.versionCode} waits for a reboot or for Refresh config")
            return false
        }
        val now = SystemClock.elapsedRealtime()
        if (!force) {
            val failure = failures[packageName]
            if (failure != null && failure.spec == spec && now - failure.atElapsedMs < FAILURE_BACKOFF_MS) return false
        }
        val activeSince = running.putIfAbsent(packageName, now)
        if (activeSince != null) {
            if (now - activeSince < RUN_TIMEOUT_MS) return false
            Log.w(TAG, "$packageName: the earlier run gave no result. Starting again")
            running[packageName] = now
        }
        Thread({ run(app, packageName, spec, installed, expectedCertSha256, onStatus) }, "apk-install").start()
        return true
    }

    private fun run(
        ctx: Context,
        packageName: String,
        spec: ApkSpec,
        installed: Long?,
        expectedCertSha256: String?,
        onStatus: (String) -> Unit,
    ) {
        val dir = File(ctx.cacheDir, "apk/$packageName")
        val report: (String) -> Unit = { text ->
            progress[packageName] = text
            onStatus(text)
        }
        try {
            val isSelf = packageName == ctx.packageName
            if (!isSelf && expectedCertSha256 == null) {
                throw InstallException("neon_cert_sha256 is not set in the QR config. No install without it")
            }
            dir.deleteRecursively()
            if (!dir.mkdirs()) throw InstallException("Cannot create ${dir.path}")

            val config = KioskConfig.load(ctx)
            val buffer = ByteArray(BUFFER_BYTES)
            val files = spec.files.mapIndexed { index, file ->
                report("Downloading file ${index + 1} of ${spec.files.size}")
                val token = Net.tokenFor(file.url, config.configUrl, config.configToken)
                download(ctx, dir, index, file, token, buffer)
            }

            val archive = ctx.packageManager.getPackageArchiveInfo(
                files[0].path,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            ) ?: throw InstallException("The system cannot read the base APK")
            if (archive.packageName != packageName) {
                throw InstallException("The APK is ${archive.packageName}, not $packageName")
            }
            // If the APK were older than the pin, the installed version would
            // stay below the pin, and each Home press would install it again.
            // Each install stops the app.
            if (archive.longVersionCode < spec.versionCode) {
                throw InstallException(
                    "The APK has version code ${archive.longVersionCode}, but the pin is ${spec.versionCode}",
                )
            }
            if (installed != null && archive.longVersionCode < installed) {
                throw InstallException("The APK is older than the installed version $installed. No downgrade")
            }
            if (!isSelf) checkCertificate(archive, expectedCertSha256!!)

            report("Installing")
            commit(ctx, packageName, files, buffer)
            Log.i(TAG, "$packageName: session committed for version ${archive.longVersionCode}")
        } catch (e: Exception) {
            val message = if (e is InstallException) e.message.orEmpty() else "${e.javaClass.simpleName}: ${e.message}"
            fail(ctx, packageName, spec, message)
        } finally {
            // After commit, the session has its own copy of the files.
            dir.deleteRecursively()
        }
    }

    private fun download(ctx: Context, dir: File, index: Int, file: ApkFile, token: String?, buffer: ByteArray): File {
        val target = File(dir, "$index.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = Net.open(ctx, file.url, token)
        try {
            connection.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        val actual = hex(digest.digest())
        if (actual != file.sha256) {
            throw InstallException("SHA-256 mismatch for file ${index + 1}: expected ${file.sha256}, got $actual")
        }
        return target
    }

    /**
     * The config server is not trusted to select what runs as Neon. Only the
     * QR code names the signing certificate, and the first install has no
     * installed package that the platform could compare the signature with.
     */
    private fun checkCertificate(archive: PackageInfo, expected: String) {
        val signers = archive.signingInfo?.apkContentsSigners
        if (signers.isNullOrEmpty()) throw InstallException("The system cannot read the signing certificate of the APK")
        val actual = signers.map { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }
        if (expected !in actual) {
            throw InstallException("Signing certificate mismatch: expected $expected, the APK has ${actual.joinToString()}")
        }
    }

    private fun commit(ctx: Context, packageName: String, files: List<File>, buffer: ByteArray) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        params.setSize(files.sumOf { it.length() })
        params.setInstallReason(PackageManager.INSTALL_REASON_POLICY)
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                files.forEachIndexed { index, file ->
                    session.openWrite("$index.apk", 0, file.length()).use { output ->
                        file.inputStream().use { input ->
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                output.write(buffer, 0, n)
                            }
                        }
                        session.fsync(output)
                    }
                }
                // Mutable: the system adds the status extras to this intent.
                val result = PendingIntent.getBroadcast(
                    ctx,
                    sessionId,
                    Intent(ctx, InstallResultReceiver::class.java).putExtra(EXTRA_KIOSK_PACKAGE, packageName),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                session.commit(result.intentSender)
            }
        } catch (e: Exception) {
            try {
                installer.abandonSession(sessionId)
            } catch (ignored: Exception) {
                // The session is already gone.
            }
            throw e
        }
    }

    /** Called by [InstallResultReceiver]. Ends the run of [packageName]. */
    internal fun onResult(ctx: Context, packageName: String, status: Int, message: String?, sessionId: Int) {
        val spec = specFor(ctx, packageName)
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                failures.remove(packageName)
                record(ctx, packageName, "OK: installed version ${installedVersion(ctx, packageName)}")
                progress.remove(packageName)
                running.remove(packageName)
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Only an app that is not device owner gets this. The kiosk
                // never shows the confirmation dialog.
                try {
                    ctx.packageManager.packageInstaller.abandonSession(sessionId)
                } catch (ignored: Exception) {
                    // The session is already gone.
                }
                fail(ctx, packageName, spec, "The system asked for a confirmation. Is this app the device owner?")
            }
            else -> fail(ctx, packageName, spec, "Install failed with status $status: ${message.orEmpty()}")
        }
    }

    private fun specFor(ctx: Context, packageName: String): ApkSpec? {
        val config = KioskConfig.load(ctx)
        return if (packageName == ctx.packageName) config.dpcApk else config.neonApk
    }

    private fun fail(ctx: Context, packageName: String, spec: ApkSpec?, message: String) {
        Log.e(TAG, "$packageName: $message")
        if (spec != null) failures[packageName] = Failure(spec, SystemClock.elapsedRealtime())
        record(ctx, packageName, "$FAILED_MARK$message")
        progress.remove(packageName)
        running.remove(packageName)
    }

    private fun record(ctx: Context, packageName: String, text: String) {
        // Wall-clock time, for display only.
        val time = DateFormat.getDateTimeInstance().format(Date())
        ctx.kioskPrefs().edit().putString(PrefKeys.INSTALL_RESULT_PREFIX + packageName, "$time: $text").commit()
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}

/** Receives the result of a PackageInstaller session. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val packageName = intent.getStringExtra(ApkInstaller.EXTRA_KIOSK_PACKAGE)
            ?: intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
            ?: return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        Log.i(TAG, "$packageName: status=$status message=$message")
        ApkInstaller.onResult(context, packageName, status, message, sessionId)
        // A new Neon install has no permission grants yet.
        Policy.applyAll(context)
    }

    private companion object {
        const val TAG = "InstallResultReceiver"
    }
}
