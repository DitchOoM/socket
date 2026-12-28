package com.ditchoom.io

import kotlinx.coroutines.CoroutineDispatcher

/**
 * The threads the library's own work runs on: its accept loops, the coroutines of its connections, what it hands off a loop's thread. The
 * one place that names them. Every hop of ours asks it, and `scripts/OwnWorkCheck.java` finds a hop that does not.
 *
 * On the JVM and Android it is a view of `Dispatchers.IO` as wide as `Dispatchers.Default`, not `Dispatchers.Default` itself:
 * kotlinx.coroutines 1.11.0 can leave what is dispatched to `Default` asleep until something else is dispatched there (#4528), and a server
 * or a connection must not wait for that. The race is in how a thread of `Default` gives its processor back as it parks; what goes to `IO`
 * always wakes or starts a thread. The view is counted apart from the 64 threads of `Dispatchers.IO`, so files, DNS and what an app blocks
 * there take none of these. Elsewhere it is `Dispatchers.Default`.
 */
@InternalIoApi
expect val ownWork: CoroutineDispatcher

/**
 * [ownWork] for the few coroutines that a loop wakes for each packet or burst, which may cost that loop no allocation: a wake of [ownWork]
 * makes two objects there on the JVM and Android, one of this none. It has no width of its own, so whoever runs here is few by its nature
 * (two coroutines for each socket an application lent): what is ready at once has a thread each.
 */
@InternalIoApi
expect val ownPumps: CoroutineDispatcher
