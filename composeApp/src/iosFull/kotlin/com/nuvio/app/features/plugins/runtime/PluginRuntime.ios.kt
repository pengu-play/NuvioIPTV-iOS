package com.nuvio.app.features.plugins.runtime

import com.nuvio.app.core.concurrent.appIoDispatcher
import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO

@OptIn(ExperimentalCoroutinesApi::class)
internal val pluginDispatcher: CoroutineDispatcher =
    appIoDispatcher.limitedParallelism(MAX_CONCURRENT_PLUGINS)

internal fun QuickJs.configurePluginRuntime() = Unit
