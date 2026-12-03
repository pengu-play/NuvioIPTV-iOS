package com.nuvio.app.core.concurrent

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val appIoDispatcher: CoroutineDispatcher = Dispatchers.Default
