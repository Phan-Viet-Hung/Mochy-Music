package com.mochyy.mochymusic.tiktok

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The Quick Settings tile cannot read the clipboard on its own (Android only lets the
 * focused app do that), so it opens the app and leaves a request here instead.
 */
object TikTokImportRequest {
    private val _requests = MutableStateFlow(0L)
    val requests: StateFlow<Long> = _requests.asStateFlow()

    fun request() {
        _requests.update { it + 1L }
    }
}
