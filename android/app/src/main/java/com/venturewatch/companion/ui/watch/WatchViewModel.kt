package com.venturewatch.companion.ui.watch

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.venturewatch.companion.data.SavedWatch
import com.venturewatch.companion.watch.WatchManager
import com.venturewatch.transport.SendResult
import com.venturewatch.transport.ble.BluetoothOffException
import com.venturewatch.transport.ble.ScanHit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class ScanProblem { BluetoothOff, Failed }

data class ScanUi(
    val scanning: Boolean = false,
    /** Strongest signal first. */
    val hits: List<ScanHit> = emptyList(),
    /** True once a scan has finished, so "none found" can be shown. */
    val finished: Boolean = false,
    val problem: ScanProblem? = null
)

/** Scanning lives here; the link itself lives in [WatchManager] (the app scope). */
class WatchViewModel(
    val manager: WatchManager,
    private val scan: () -> Flow<ScanHit>,
    private val scanTimeoutMs: Long = SCAN_TIMEOUT_MS
) : ViewModel() {
    private val _scanUi = MutableStateFlow(ScanUi())
    val scanUi: StateFlow<ScanUi> = _scanUi.asStateFlow()
    private var job: Job? = null

    fun startScan() {
        job?.cancel()
        _scanUi.value = ScanUi(scanning = true)
        job = viewModelScope.launch {
            try {
                withTimeoutOrNull(scanTimeoutMs) {
                    scan().collect { hit ->
                        _scanUi.update { s ->
                            s.copy(
                                hits = (
                                    s.hits.filter {
                                        it.address != hit.address
                                    } + hit
                                    ).sortedByDescending { it.rssi }
                            )
                        }
                    }
                }
                _scanUi.update { it.copy(scanning = false, finished = true) }
            } catch (e: CancellationException) {
                _scanUi.update { it.copy(scanning = false, finished = true) }
                throw e
            } catch (_: BluetoothOffException) {
                _scanUi.update { it.copy(scanning = false, problem = ScanProblem.BluetoothOff) }
            } catch (_: Exception) {
                _scanUi.update { it.copy(scanning = false, problem = ScanProblem.Failed) }
            }
        }
    }

    private val _testResult = MutableStateFlow<String?>(null)
    val testResult: StateFlow<String?> = _testResult.asStateFlow()

    fun sendTest(send: suspend () -> SendResult) {
        viewModelScope.launch {
            _testResult.value = null
            _testResult.value = when (val r = send()) {
                SendResult.Ok -> "Test notification delivered."
                is SendResult.Rejected -> "The watch refused it (${r.err})."
                SendResult.TimedOut -> "The watch did not answer."
                SendResult.NotConnected -> "Not connected."
            }
        }
    }

    fun stopScan() {
        job?.cancel()
    }

    fun connectTo(hit: ScanHit) {
        stopScan()
        manager.connectTo(SavedWatch(hit.address, hit.name))
    }

    companion object {
        const val SCAN_TIMEOUT_MS = 15_000L
    }
}
