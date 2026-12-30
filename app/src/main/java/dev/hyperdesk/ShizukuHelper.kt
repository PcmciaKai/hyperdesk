package dev.hyperdesk

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import dev.hyperdesk.shell.IShellService
import dev.hyperdesk.shell.ShellClient
import dev.hyperdesk.shell.ShellUserService
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

/**
 * Manages the privileged shell helper via Shizuku's [Shizuku.bindUserService] daemon.
 * No Wi-Fi connection or Wireless debugging pairing inside HyperDesk is required.
 */
@SuppressLint("StaticFieldLeak")
object ShizukuHelper {
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private const val SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
    private const val REQ_CODE = 4201

    var status by mutableStateOf("")
        private set
    var working by mutableStateOf(false)
        private set
    var binderAlive by mutableStateOf(false)
        private set
    var permissionGranted by mutableStateOf(false)
        private set

    /** One line of the "finishing up" checklist. state: 0 waiting, 1 working, 2 done, 3 failed. */
    class Step(val label: String, val state: Int)

    var steps by mutableStateOf(listOf<Step>())
        private set

    /** Set when granting WRITE_SECURE_SETTINGS was refused (on Xiaomi: "USB debugging (Security settings)" is off). */
    var needsSecurityToggle by mutableStateOf(false)
        private set

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    @Volatile private var initialized = false
    @Volatile private var appCtx: Context? = null
    @Volatile private var boundService: IShellService? = null
    @Volatile private var binding = false
    @Volatile private var bindingSince = 0L
    @Volatile private var provisioning = false
    @Volatile private var pendingProvision = false
    @Volatile private var lastAttempt = 0L

    private fun serviceArgs() = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, ShellUserService::class.java.name),
    )
        .daemon(true)
        .processNameSuffix("shell")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE * 100 + dev.hyperdesk.shell.ShellServer.VERSION)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            binding = false
            if (binder != null && binder.pingBinder()) {
                val svc = IShellService.Stub.asInterface(binder)
                boundService = svc
                ShellClient.attachShizuku(svc)
                main.post {
                    if (!provisioning) {
                        working = false
                        status = ""
                    }
                }
            } else {
                main.post {
                    if (!provisioning) {
                        working = false
                        status = "Shizuku returned an invalid helper binder."
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binding = false
            val prev = boundService
            boundService = null
            ShellClient.detachShizuku(prev)
        }
    }

    private val onBinderReceived = Shizuku.OnBinderReceivedListener {
        val alive = isRunning()
        val granted = hasPermission()
        main.post {
            binderAlive = alive
            permissionGranted = granted
        }
        val ctx = appCtx
        if (ctx != null && alive && granted && Prefs.enabled && !ShellClient.connected) {
            start(ctx, quiet = true)
        }
    }

    private val onBinderDead = Shizuku.OnBinderDeadListener {
        binding = false
        val prev = boundService
        boundService = null
        ShellClient.detachShizuku(prev)
        main.post {
            binderAlive = false
            permissionGranted = false
            if (!provisioning) working = false
        }
    }

    private val onPermissionResult = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != REQ_CODE) return@OnRequestPermissionResultListener
        val granted = grantResult == PackageManager.PERMISSION_GRANTED
        val shouldProvision = pendingProvision
        pendingProvision = false
        main.post {
            permissionGranted = granted
            if (!granted) {
                status = "Shizuku permission denied. Open Shizuku and authorize HyperDesk."
            } else {
                status = ""
            }
        }
        val ctx = appCtx ?: return@OnRequestPermissionResultListener
        if (granted) {
            if (shouldProvision) provision(ctx) else start(ctx)
        }
    }

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        Prefs.init(app)
        if (initialized) {
            refreshState()
            return
        }
        synchronized(this) {
            if (initialized) {
                refreshState()
                return
            }
            initialized = true
            try {
                Shizuku.addBinderReceivedListenerSticky(onBinderReceived)
                Shizuku.addBinderDeadListener(onBinderDead)
                Shizuku.addRequestPermissionResultListener(onPermissionResult)
            } catch (_: Throwable) {
            }
        }
        refreshState()
    }

    fun refreshState() {
        val alive = isRunning()
        val granted = alive && hasPermission()
        onMain {
            binderAlive = alive
            permissionGranted = granted
        }
    }

    fun isInstalled(ctx: Context): Boolean {
        if (isRunning()) return true
        return try {
            ctx.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun isRunning(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun isSupportedVersion(): Boolean = try {
        isRunning() && !Shizuku.isPreV11() && Shizuku.getVersion() >= 10
    } catch (_: Throwable) {
        false
    }

    fun hasPermission(): Boolean = try {
        isSupportedVersion() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    /** 0 = root, 2000 = ADB shell, -1 = not running. */
    fun serverUid(): Int = try {
        if (isRunning()) Shizuku.getUid() else -1
    } catch (_: Throwable) {
        -1
    }

    fun openShizuku(ctx: Context) {
        val launch = ctx.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
        if (launch != null) {
            try {
                ctx.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: Exception) {
            }
        }
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, SHIZUKU_DOWNLOAD_URL.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }

    fun requestPermission(ctx: Context, thenProvision: Boolean = false) {
        init(ctx)
        if (!isRunning()) {
            onMain { status = "Shizuku is not running. Open Shizuku and start its service first." }
            return
        }
        if (!isSupportedVersion()) {
            onMain { status = "Shizuku v11 or newer is required." }
            return
        }
        if (hasPermission()) {
            onMain { permissionGranted = true }
            if (thenProvision) provision(ctx) else start(ctx)
            return
        }
        pendingProvision = thenProvision
        onMain { status = "" }
        try {
            Shizuku.requestPermission(REQ_CODE)
        } catch (t: Throwable) {
            pendingProvision = false
            onMain { status = "Could not request Shizuku permission: ${(t.message ?: t.toString()).take(140)}" }
        }
    }

    private fun bindInternal(quiet: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (binding && now - bindingSince < 8_000) return
        binding = true
        bindingSince = now
        onMain {
            if (!provisioning) {
                working = true
                if (!quiet) status = "Connecting to Shizuku…"
            }
            try {
                Shizuku.bindUserService(serviceArgs(), connection)
                main.postDelayed(
                    {
                        if (binding && SystemClock.uptimeMillis() - bindingSince >= 7_500 && !ShellClient.connected) {
                            binding = false
                            if (!provisioning) {
                                working = false
                                if (!quiet) status = "Timed out waiting for Shizuku helper. Try again or restart Shizuku."
                            }
                        }
                    },
                    7_800,
                )
            } catch (t: Throwable) {
                binding = false
                if (!provisioning) {
                    working = false
                    if (!quiet) status = (t.message ?: t.toString()).take(200)
                }
            }
        }
    }

    /**
     * Bind (or start) the shell helper via Shizuku. [quiet] is used for automatic background attempts.
     */
    fun start(ctx: Context, quiet: Boolean = false) {
        init(ctx)
        if (ShellClient.connected || provisioning) return
        val now = SystemClock.uptimeMillis()
        if (quiet && now - lastAttempt < 5_000) return
        lastAttempt = now

        if (!isRunning()) {
            if (!quiet) onMain { status = "Shizuku is not running. Open Shizuku and start it first." }
            return
        }
        if (!isSupportedVersion()) {
            if (!quiet) onMain { status = "Shizuku v11 or newer is required." }
            return
        }
        if (!hasPermission()) {
            if (!quiet) requestPermission(ctx, thenProvision = false)
            return
        }
        bindInternal(quiet)
    }

    /** Force-restarts the Shizuku UserService daemon (useful after troubleshooting). */
    fun restart(ctx: Context) {
        init(ctx)
        if (!isRunning() || !hasPermission()) {
            start(ctx, quiet = false)
            return
        }
        onMain {
            working = true
            status = "Restarting helper…"
            binding = false
            val prev = boundService
            boundService = null
            ShellClient.detachShizuku(prev)
            try {
                Shizuku.unbindUserService(serviceArgs(), connection, true)
            } catch (_: Throwable) {
            }
            main.postDelayed({ bindInternal(quiet = false) }, 450)
        }
    }

    private fun waitForHelper(): Boolean {
        var waited = 0L
        while (!ShellClient.connected && waited < 8_000L) {
            Thread.sleep(200)
            waited += 200
        }
        return ShellClient.connected
    }

    /**
     * Completes one-tap setup via Shizuku: binds the helper daemon, grants WRITE_SECURE_SETTINGS,
     * enables desktop mode flags and the accessibility service, allows notifications, and adds
     * HyperDesk to the battery optimization whitelist.
     */
    fun provision(ctx: Context) {
        init(ctx)
        if (provisioning) return
        if (!isRunning()) {
            onMain { status = "Shizuku is not running. Open Shizuku and start its service first." }
            return
        }
        if (!isSupportedVersion()) {
            onMain { status = "Shizuku v11 or newer is required." }
            return
        }
        if (!hasPermission()) {
            requestPermission(ctx, thenProvision = true)
            return
        }

        provisioning = true
        onMain {
            working = true
            needsSecurityToggle = false
            status = ""
        }
        val app = ctx.applicationContext
        val labels = listOf(
            "Window helper (Shizuku)",
            "Permission to change settings",
            "Desktop mode",
            "Taskbar service",
            "Notifications on the monitor",
            "Keep running in the background",
        )
        val state = IntArray(labels.size)
        fun publish() {
            val snap = labels.mapIndexed { i, l -> Step(l, state[i]) }
            main.post { steps = snap }
        }
        publish()

        io.execute {
            var at = 0
            var failMsg = ""
            fun step(i: Int, block: () -> Boolean) {
                at = i
                state[i] = 1; publish()
                val ok = block()
                state[i] = if (ok) 2 else 3; publish()
                if (!ok) throw IllegalStateException(failMsg.ifEmpty { labels[i] + " could not be set up." })
            }
            try {
                step(0) {
                    if (ShellClient.connected) return@step true
                    bindInternal(quiet = false)
                    waitForHelper().also {
                        if (!it) failMsg = "Could not connect to the Shizuku helper. Check that Shizuku is running."
                    }
                }
                val pkg = app.packageName
                step(1) {
                    if (Sys.canWrite(app)) return@step true
                    val out = ShellClient.requestBlocking("sh", "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS 2>&1").orEmpty()
                    Thread.sleep(350)
                    if (Sys.canWrite(app)) return@step true
                    val sec = out.contains("Security", ignoreCase = true) || out.contains("GRANT_RUNTIME_PERMISSIONS")
                    main.post { needsSecurityToggle = sec }
                    failMsg = if (sec) {
                        "The phone refused the permission. Turn on “USB debugging (Security settings)” in Developer options, then try again."
                    } else {
                        "The permission was not granted: " + out.take(140)
                    }
                    false
                }
                step(2) {
                    Prefs.enabled = true
                    Sys.enableFlags(app)
                    HyperDeskTileService.requestUpdate(app)
                    Sys.flagsOn(app)
                }
                step(3) {
                    if (Sys.serviceOn(app)) Sys.ensureServiceBound(app) else Sys.enableService(app)
                    var waited = 0
                    while (DeskService.instance == null && waited < 5_000) {
                        Thread.sleep(250)
                        waited += 250
                    }
                    DeskService.instance != null
                }
                step(4) {
                    ShellClient.requestBlocking("sh", "cmd notification allow_listener $pkg/${NotifService::class.java.name} 2>&1")
                    true
                }
                step(5) {
                    ShellClient.requestBlocking("sh", "dumpsys deviceidle whitelist +$pkg 2>&1")
                    true
                }
                main.post { status = "Setup finished." }
            } catch (t: Throwable) {
                if (state.none { it == 3 } && at < state.size) {
                    state[at] = 3
                    publish()
                }
                val msg = failMsg.ifEmpty { (t.message ?: t.toString()).take(200) }
                main.post { status = msg }
            } finally {
                provisioning = false
                main.post { working = false }
            }
        }
    }
}
