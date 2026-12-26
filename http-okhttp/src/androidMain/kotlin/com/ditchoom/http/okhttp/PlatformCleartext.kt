package com.ditchoom.http.okhttp

import android.security.NetworkSecurityPolicy

/** The app's network security configuration, asked each time, as OkHttp asks it: `usesCleartextTraffic` and what it says of a domain. */
internal val platformCleartext: CleartextPolicy =
    CleartextPolicy { host -> NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host) }

/** Android's main thread may not wait for the network: `execute` there throws what OkHttp's own sockets throw under StrictMode. */
internal val platformMainThread: MainThreadGuard =
    MainThreadGuard {
        if (android.os.Looper.myLooper() === android.os.Looper.getMainLooper()) throw android.os.NetworkOnMainThreadException()
    }
