package com.ditchoom.quic.quiche

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO

/** Threads that judges of clients' chains may hold at once, for the whole process: the number a trust manager is given for its own checks. */
internal const val CLIENT_JUDGE_THREADS = 4

/**
 * Where a server runs the judges of its clients' chains. Clients decide how often one runs, and a judge may block its thread (a trust manager
 * does), so they get a few threads of the pool made for blocking, never the ones the app computes on. The judges beyond those wait for a thread
 * under the handshake's limit, which refuses them when it comes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal val clientJudgeThreads: CoroutineDispatcher by lazy { Dispatchers.IO.limitedParallelism(CLIENT_JUDGE_THREADS) }
