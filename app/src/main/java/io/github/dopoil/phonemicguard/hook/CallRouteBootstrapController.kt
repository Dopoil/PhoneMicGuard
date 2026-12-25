package io.github.dopoil.phonemicguard.hook

import io.github.dopoil.phonemicguard.config.ModuleConfig

/**
 * Coordinates a brief, cancellable non-Bluetooth route bootstrap (~250ms) when a cellular voice
 * call starts while STRATEGY_PHONE is already routed to Bluetooth SCO / BLE Headset and the user
 * chose to keep the Bluetooth mic blocked during cellular calls (`allowBluetoothMicInCellularCall
 * == false`).
 *
 * Why this is required:
 * On Qualcomm AR-PAL (and similar Audio HALs), `AudioVoice::VoiceStart()` pairs
 * `OUT_BLUETOOTH_SCO` with `PAL_DEVICE_IN_BLUETOOTH_SCO_HEADSET` and aborts `pal_stream_open()`
 * with `-ENODEV (-19) [TF-NOSOUND]` if the BT input device was never registered as available.
 * Opening the voice call stream on Earpiece/Built-in Mic first (exactly matching Android's natural
 * outgoing-call sequence) lets `PAL_STREAM_VOICE_CALL` enter `ACTIVE` with the phone's built-in
 * microphone, after which restoring the Bluetooth downlink strategy seamlessly moves downlink audio
 * back to the Bluetooth headset without disconnecting HFP SCO or touching Telecom UI state.
 */
class CallRouteBootstrapController(
    private val restoreDelayMs: Long = DEFAULT_RESTORE_DELAY_MS,
    private val dedupCooldownMs: Long = DEFAULT_DEDUP_COOLDOWN_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val scheduler: (delayMs: Long, task: () -> Unit) -> CancellableTask,
    private val clearRouteAction: (PhoneRouteSnapshot) -> Boolean,
    private val restoreRouteAction: (PhoneRouteSnapshot) -> Boolean,
    private val onLog: (String) -> Unit = {}
) {

    fun interface CancellableTask {
        fun cancel()
    }

    sealed class PhoneRouteSnapshot {
        data class StrategyDevices(
            val strategyId: Int,
            val devices: List<Any>
        ) : PhoneRouteSnapshot()

        data object LegacyForceBtSco : PhoneRouteSnapshot()
    }

    data class PendingBootstrap(
        val generation: Long,
        val route: PhoneRouteSnapshot
    )

    private val lock = Any()

    private var currentPhoneState: Int = AudioDeviceConstants.MODE_NORMAL
    private var currentBtRoute: PhoneRouteSnapshot? = null
    private var activeBootstrapRoute: PhoneRouteSnapshot? = null
    private var pendingRestoreTask: CancellableTask? = null
    private var generation: Long = 0L
    private var lastBootstrapAtMs: Long = Long.MIN_VALUE
    private val slotForegroundStates = HashMap<Int, Int>()

    /**
     * Observes an external (non-module) `AudioSystem.setDevicesRoleForStrategy` call for
     * STRATEGY_PHONE / ROLE_PREFERRED.
     *
     * Returns `true` when this call is a Bluetooth re-assertion arriving inside an active
     * bootstrap window and should be deferred until the scheduled restore fires.
     * Non-Bluetooth routes (e.g. user tapping Speaker or Earpiece) immediately cancel any active
     * bootstrap and return `false` so the user's explicit route choice is never overridden.
     */
    fun onExternalStrategySet(
        strategyId: Int,
        devices: List<Any>,
        containsBluetoothCallOut: Boolean
    ): Boolean {
        val toCancel: CancellableTask?
        val defer: Boolean
        synchronized(lock) {
            if (containsBluetoothCallOut) {
                val snapshot = PhoneRouteSnapshot.StrategyDevices(strategyId, devices.toList())
                currentBtRoute = snapshot
                if (activeBootstrapRoute != null) {
                    activeBootstrapRoute = snapshot
                    defer = true
                } else {
                    defer = false
                }
                toCancel = null
            } else {
                currentBtRoute = null
                defer = false
                toCancel = cancelActiveBootstrapLocked("external non-BT strategy route")
            }
        }
        toCancel?.cancel()
        return defer
    }

    /**
     * Observes an external `clearDevicesRoleForStrategy` / `removeDevicesRoleForStrategy` for
     * STRATEGY_PHONE / ROLE_PREFERRED. Cancels any pending bootstrap restore so we never fight an
     * explicit clear (manual earpiece switch, BT disconnect, or call teardown).
     */
    fun onExternalStrategyCleared() {
        val toCancel = synchronized(lock) {
            currentBtRoute = null
            cancelActiveBootstrapLocked("external strategy clear")
        }
        toCancel?.cancel()
    }

    /**
     * Android 10–11 fallback observer for `AudioSystem.setForceUse(FOR_COMMUNICATION, forceConfig)`.
     * Returns `true` if a `FORCE_BT_SCO` re-assertion should be deferred during an active bootstrap.
     */
    fun onExternalLegacyForceCommunication(forceConfig: Int): Boolean {
        val toCancel: CancellableTask?
        val defer: Boolean
        synchronized(lock) {
            if (forceConfig == AudioDeviceConstants.FORCE_BT_SCO) {
                currentBtRoute = PhoneRouteSnapshot.LegacyForceBtSco
                if (activeBootstrapRoute != null) {
                    activeBootstrapRoute = PhoneRouteSnapshot.LegacyForceBtSco
                    defer = true
                } else {
                    defer = false
                }
                toCancel = null
            } else {
                currentBtRoute = null
                defer = false
                toCancel = cancelActiveBootstrapLocked("external legacy force=$forceConfig")
            }
        }
        toCancel?.cancel()
        return defer
    }

    /**
     * Trigger 1 (Phase A — before native `AudioSystem.setPhoneState` proceeds):
     * Handles incoming calls whose in-band ringtone already activated Bluetooth SCO before
     * `MODE_IN_CALL` begins. If eligible, synchronously clears the Bluetooth strategy route so
     * native `setPhoneState(MODE_IN_CALL)` opens the voice stream on Earpiece + Built-in Mic.
     */
    fun onBeforeSetPhoneState(
        newState: Int,
        config: ModuleConfig,
        hasBlockedBtInput: Boolean
    ): PendingBootstrap? {
        val toCancel: CancellableTask?
        val candidate: PendingBootstrap?

        synchronized(lock) {
            val prevState = currentPhoneState
            currentPhoneState = newState

            if (newState != AudioDeviceConstants.MODE_IN_CALL) {
                if (newState == AudioDeviceConstants.MODE_NORMAL) {
                    slotForegroundStates.clear()
                }
                toCancel = cancelActiveBootstrapLocked("phoneState=$newState")
                candidate = null
            } else if (prevState != AudioDeviceConstants.MODE_IN_CALL &&
                isEligible(config, hasBlockedBtInput)
            ) {
                val btRoute = currentBtRoute
                if (btRoute != null) {
                    toCancel = pendingRestoreTask
                    pendingRestoreTask = null
                    val nextGen = ++generation
                    activeBootstrapRoute = btRoute
                    lastBootstrapAtMs = clockMs()
                    candidate = PendingBootstrap(nextGen, btRoute)
                } else {
                    toCancel = null
                    candidate = null
                }
            } else {
                toCancel = null
                candidate = null
            }
        }

        toCancel?.cancel()
        if (candidate == null) return null

        val cleared = runCatching { clearRouteAction(candidate.route) }.getOrDefault(false)
        val stillCurrent = synchronized(lock) {
            if (!cleared) {
                if (generation == candidate.generation) {
                    activeBootstrapRoute = null
                }
                false
            } else {
                generation == candidate.generation &&
                    currentPhoneState == AudioDeviceConstants.MODE_IN_CALL &&
                    activeBootstrapRoute != null
            }
        }
        if (!stillCurrent) return null

        onLog("Call-bootstrap [setPhoneState->IN_CALL] cleared BT route for safe VoiceStart (gen=${candidate.generation})")
        return candidate
    }

    /**
     * Trigger 1 (Phase B — immediately after native `AudioSystem.setPhoneState` returns):
     * Schedules restoration of the saved Bluetooth call output route after `restoreDelayMs`.
     */
    fun onAfterSetPhoneState(pending: PendingBootstrap?) {
        if (pending == null) return
        scheduleRestoreIfStillCurrent(pending.generation)
    }

    /**
     * Trigger 2 (`TelephonyRegistry.notifyPreciseCallState`):
     * Handles fast-SCO outgoing calls where BT SCO connects during DIALING/ALERTING before the
     * modem brings the voice call ACTIVE (`PRECISE_CALL_STATE_ACTIVE`). Runs a single deduplicated
     * `Earpiece -> BT` bootstrap pulse when foreground call transitions into `ACTIVE` while
     * already in `MODE_IN_CALL` on a Bluetooth call output.
     */
    fun onPreciseCallStateChanged(
        slotIndex: Int,
        foregroundCallState: Int,
        config: ModuleConfig,
        hasBlockedBtInput: Boolean
    ): Boolean {
        val toCancel: CancellableTask?
        val candidate: PendingBootstrap?

        synchronized(lock) {
            val prevFg = slotForegroundStates[slotIndex] ?: AudioDeviceConstants.PRECISE_CALL_STATE_IDLE
            slotForegroundStates[slotIndex] = foregroundCallState

            // Never cancel an active audio-route bootstrap based on PreciseCallState IDLE:
            // during incoming-call answer (RINGING -> ANSWERING -> ACTIVE), IMS/Telephony
            // routinely delivers foregroundCallState=IDLE while ringingCallState is INCOMING,
            // and dual-SIM slots report IDLE/-1 independently. Real call end and manual route
            // changes are cancelled authoritatively via setPhoneState(!= IN_CALL) and external
            // strategy/forceUse hooks.
            val transitionedToActive =
                prevFg != AudioDeviceConstants.PRECISE_CALL_STATE_ACTIVE &&
                    foregroundCallState == AudioDeviceConstants.PRECISE_CALL_STATE_ACTIVE
            val now = clockMs()
            val withinCooldown =
                lastBootstrapAtMs != Long.MIN_VALUE && (now - lastBootstrapAtMs) < dedupCooldownMs

            if (transitionedToActive &&
                currentPhoneState == AudioDeviceConstants.MODE_IN_CALL &&
                activeBootstrapRoute == null &&
                !withinCooldown &&
                isEligible(config, hasBlockedBtInput)
            ) {
                val btRoute = currentBtRoute
                if (btRoute != null) {
                    toCancel = pendingRestoreTask
                    pendingRestoreTask = null
                    val nextGen = ++generation
                    activeBootstrapRoute = btRoute
                    lastBootstrapAtMs = now
                    candidate = PendingBootstrap(nextGen, btRoute)
                } else {
                    toCancel = null
                    candidate = null
                }
            } else {
                toCancel = null
                candidate = null
            }
        }

        toCancel?.cancel()
        if (candidate == null) return false

        val cleared = runCatching { clearRouteAction(candidate.route) }.getOrDefault(false)
        val stillCurrent = synchronized(lock) {
            if (!cleared) {
                if (generation == candidate.generation) {
                    activeBootstrapRoute = null
                }
                false
            } else {
                generation == candidate.generation &&
                    currentPhoneState == AudioDeviceConstants.MODE_IN_CALL &&
                    activeBootstrapRoute != null
            }
        }
        if (!stillCurrent) return false

        onLog("Call-bootstrap [PreciseCallState->ACTIVE] pulsed non-BT route for safe VoiceStart (slot=$slotIndex, gen=${candidate.generation})")
        scheduleRestoreIfStillCurrent(candidate.generation)
        return true
    }

    fun isBootstrapActive(): Boolean = synchronized(lock) { activeBootstrapRoute != null }

    fun trackedBluetoothRoute(): PhoneRouteSnapshot? = synchronized(lock) { currentBtRoute }

    private fun isEligible(config: ModuleConfig, hasBlockedBtInput: Boolean): Boolean {
        return config.enabled &&
            config.blockBluetoothMic &&
            !config.allowBluetoothMicInCellularCall &&
            hasBlockedBtInput
    }

    private fun scheduleRestoreIfStillCurrent(expectedGen: Long) {
        val shouldSchedule = synchronized(lock) {
            generation == expectedGen &&
                currentPhoneState == AudioDeviceConstants.MODE_IN_CALL &&
                activeBootstrapRoute != null
        }
        if (!shouldSchedule) return

        val task = scheduler(restoreDelayMs) {
            executeRestore(expectedGen)
        }

        val obsolete = synchronized(lock) {
            if (generation == expectedGen &&
                currentPhoneState == AudioDeviceConstants.MODE_IN_CALL &&
                activeBootstrapRoute != null
            ) {
                val prev = pendingRestoreTask
                pendingRestoreTask = task
                prev
            } else {
                task
            }
        }
        obsolete?.cancel()
    }

    private fun executeRestore(expectedGen: Long) {
        val routeToRestore: PhoneRouteSnapshot = synchronized(lock) {
            if (generation != expectedGen ||
                currentPhoneState != AudioDeviceConstants.MODE_IN_CALL ||
                activeBootstrapRoute == null
            ) {
                return
            }
            val saved = activeBootstrapRoute!!
            activeBootstrapRoute = null
            pendingRestoreTask = null
            currentBtRoute = saved
            saved
        }

        val ok = runCatching { restoreRouteAction(routeToRestore) }.getOrDefault(false)
        onLog("Call-bootstrap RESTORED BT route (gen=$expectedGen, ok=$ok)")
    }

    private fun cancelActiveBootstrapLocked(reason: String): CancellableTask? {
        val hadActive = activeBootstrapRoute != null || pendingRestoreTask != null
        generation++
        activeBootstrapRoute = null
        val prevTask = pendingRestoreTask
        pendingRestoreTask = null
        if (hadActive) {
            onLog("Call-bootstrap CANCELLED ($reason)")
        }
        return prevTask
    }

    companion object {
        const val DEFAULT_RESTORE_DELAY_MS: Long = 250L
        const val DEFAULT_DEDUP_COOLDOWN_MS: Long = 1500L
    }
}
