package com.ditchoom.network

import android.content.Context
import com.ditchoom.outcome.Value
import java.util.concurrent.atomic.AtomicReference

/**
 * The process-wide application [Context] used to build the Android [NetworkMonitor].
 *
 * Normally populated automatically by [NetworkMonitorInitializer] (androidx.startup) before any
 * application code runs, so nothing has to be remembered at the call site. An app that removed the
 * initializer from its merged manifest — or one that wants to install a specific context earlier —
 * sets it via [NetworkMonitor.Companion.installAndroidApplicationContext].
 *
 * Holding the *application* context (never an Activity) is what makes a process-lifetime static safe
 * here: it is already a process singleton, so this leaks nothing that the process does not own.
 */
private val applicationContext = AtomicReference<Context?>(null)

/**
 * Records the application [Context] that [NetworkMonitor.Companion.openAndroid] (and therefore
 * `NetworkMonitor.open()`) will use, **without** constructing a monitor or registering any
 * `ConnectivityManager` callback.
 *
 * [NetworkMonitorInitializer] calls this at process start via androidx.startup, so an app normally
 * never needs to. Call it directly only to supply the context earlier than App Startup would, or when
 * the initializer has been removed from the manifest (see [NetworkMonitorInitializer] for how).
 *
 * [Context.getApplicationContext] is applied here, so passing an Activity is safe.
 */
fun NetworkMonitor.Companion.installAndroidApplicationContext(context: Context) {
    applicationContext.set(context.applicationContext)
}

/** What [openAndroid] answered. */
sealed interface AndroidMonitorOpen {
    /** A reactive [monitor], the caller's to [close][NetworkMonitor.close]. */
    @Value
    class Opened(
        val monitor: NetworkMonitor,
    ) : AndroidMonitorOpen

    /** No application [Context] is known: App Startup did not run, and nobody called [installAndroidApplicationContext]. */
    data object NoApplicationContext : AndroidMonitorOpen
}

/**
 * Opens a reactive [AndroidNetworkMonitor] if an application [Context] is known.
 *
 * Public because the owning platform module (`com.ditchoom:socket`) delegates its Android
 * platform-monitor actual (behind `NetworkMonitor.open()`) here across the module boundary — the same delegation
 * [defaultJvmNetworkMonitor] uses on the JVM.
 *
 * Each call constructs a **new** monitor that registers its own `ConnectivityManager.NetworkCallback`;
 * the caller owns it and must [NetworkMonitor.close] it. `NetworkMonitor.shared()` already
 * calls this at most once per process, so prefer that over calling this repeatedly. Android allows an app 100 callbacks at a time;
 * past them this throws an [IllegalStateException] that says so.
 */
fun NetworkMonitor.Companion.openAndroid(): AndroidMonitorOpen =
    when (val context = applicationContext.get()) {
        null -> AndroidMonitorOpen.NoApplicationContext
        else -> AndroidMonitorOpen.Opened(AndroidNetworkMonitor(context))
    }

/**
 * Whether an application [Context] has been captured — i.e. whether [openAndroid] would open a
 * reactive monitor — **without constructing anything**.
 *
 * This is the configuration-time question: *"if I ask for a monitor here, will it be pushed or polled?"*
 * Every other way to answer it has a side effect. [openAndroid] and `NetworkMonitor.open()` build
 * a monitor that registers a `ConnectivityManager.NetworkCallback`, so a caller probing for reactivity
 * has to register and immediately unregister one. `NetworkMonitor.shared()` is worse in the
 * negative case: it caches whatever it built for the life of the process, so probing an Android app
 * with no captured `Context` leaves a [PollingNetworkMonitor] and its 5-second coroutine running
 * forever, in a caller that then falls back to its own polling anyway.
 *
 * `../webrtc`'s ICE layer is the motivating consumer: it decides at configuration time whether
 * `IceRestartPolicy.OnNetworkChange` can be honoured, and must be able to report an honest
 * "degraded, no Android context" without paying for a monitor it will not use.
 *
 * True here does not promise the monitor will *work* — an app that stripped `ACCESS_NETWORK_STATE`
 * still throws [NetworkMonitorPermissionException] on construction. It promises only that the `Context`
 * `ConnectivityManager` needs is available.
 */
fun NetworkMonitor.Companion.hasAndroidApplicationContext(): Boolean = applicationContext.get() != null

/**
 * Forgets the captured [Context], as in a process where nothing captured one. An app has no use for it: tests call `forgetAndroidContext()` of
 * `:testkit`, which is this.
 */
@InternalNetworkApi
fun NetworkMonitor.Companion.forgetAndroidApplicationContext() {
    applicationContext.set(null)
}

/** The captured application [Context], read at the moment of use; `null` until one is installed. */
internal fun androidApplicationContext(): Context? = applicationContext.get()
