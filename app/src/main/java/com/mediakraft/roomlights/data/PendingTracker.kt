package com.mediakraft.roomlights.data

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class PendingTracker(private val onRevert: (String) -> Unit) {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val pendingJobs = mutableMapOf<String, Job>()
    private val _pendingKeys = MutableStateFlow<Set<String>>(emptySet())
    val pendingKeys: StateFlow<Set<String>> = _pendingKeys.asStateFlow()

    fun markPending(key: String, timeoutMs: Long = 2000L) {
        pendingJobs[key]?.cancel()
        _pendingKeys.value = _pendingKeys.value + key
        pendingJobs[key] = scope.launch {
            delay(timeoutMs)
            clear(key)
            onRevert(key)
        }
    }

    fun clear(key: String) {
        pendingJobs[key]?.cancel()
        pendingJobs.remove(key)
        _pendingKeys.value = _pendingKeys.value - key
    }

    fun isPending(key: String): Boolean = _pendingKeys.value.contains(key)
}
