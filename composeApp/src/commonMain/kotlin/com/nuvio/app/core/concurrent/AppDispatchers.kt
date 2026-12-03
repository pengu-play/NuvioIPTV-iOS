package com.nuvio.app.core.concurrent

import kotlinx.coroutines.CoroutineDispatcher

/** `Dispatchers.IO` is JVM-only; Android keeps the IO pool, other platforms use Default. */
internal expect val appIoDispatcher: CoroutineDispatcher
