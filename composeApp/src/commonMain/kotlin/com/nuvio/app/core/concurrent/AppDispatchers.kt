package com.nuvio.app.core.concurrent

import kotlinx.coroutines.CoroutineDispatcher

/**
 * `Dispatchers.IO` exists on the JVM but is internal/absent in Kotlin/Native. Android keeps the
 * IO pool; other platforms use the default pool for file and network work.
 */
internal expect val appIoDispatcher: CoroutineDispatcher
