package io.github.dopoil.phonemicguard.hook

import io.github.dopoil.phonemicguard.config.ModuleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallRouteBootstrapControllerTest {

    private class FakeScheduler {
        data class Entry(
            val delayMs: Long,
            val task: () -> Unit,
            var cancelled: Boolean = false,
            var executed: Boolean = false
        )

        val entries = mutableListOf<Entry>()

        fun schedule(delayMs: Long, task: () -> Unit): CallRouteBootstrapController.CancellableTask {
            val entry = Entry(delayMs, task)
            entries.add(entry)
            return CallRouteBootstrapController.CancellableTask { entry.cancelled = true }
        }

        fun runAllPending() {
            val snapshot = entries.toList()
            for (e in snapshot) {
                if (!e.cancelled && !e.executed) {
                    e.executed = true
                    e.task()
                }
            }
        }

        fun forceRunEvenIfCancelled(index: Int) {
            entries[index].task()
        }
    }

    private fun blockBtKeepPhoneMicConfig() = ModuleConfig(
        enabled = true,
        blockBluetoothMic = true,
        allowBluetoothMicInCellularCall = false
    )

    @Test
    fun incomingCallWithInBandScoBootstrapsViaNonBtAndDeduplicatesPreciseActive() {
        var nowMs = 10_000L
        val scheduler = FakeScheduler()
        val cleared = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()
        val restored = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()

        val controller = CallRouteBootstrapController(
            restoreDelayMs = 250L,
            dedupCooldownMs = 1500L,
            clockMs = { nowMs },
            scheduler = scheduler::schedule,
            clearRouteAction = { cleared.add(it); true },
            restoreRouteAction = { restored.add(it); true }
        )

        val cfg = blockBtKeepPhoneMicConfig()
        val btScoAttr = "FAKE_BT_SCO_ATTR"

        // Ringing starts -> in-band ringtone activates BT SCO on STRATEGY_PHONE
        assertNull(controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_RINGTONE, cfg, true))
        assertFalse(controller.onExternalStrategySet(0, listOf(btScoAttr), containsBluetoothCallOut = true))

        // Modem may notify ACTIVE slightly before Telecom calls setMode(MODE_IN_CALL) (as in TC@28)
        assertFalse(
            controller.onPreciseCallStateChanged(
                slotIndex = 0,
                foregroundCallState = AudioDeviceConstants.PRECISE_CALL_STATE_ACTIVE,
                config = cfg,
                hasBlockedBtInput = true
            )
        )

        // Telecom calls setMode(MODE_IN_CALL) -> Trigger 1 must clear BT route BEFORE proceed
        val token = controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, cfg, true)
        assertNotNull(token)
        assertEquals(1, cleared.size)
        assertEquals(0, restored.size)
        assertTrue(controller.isBootstrapActive())

        controller.onAfterSetPhoneState(token)
        assertEquals(1, scheduler.entries.size)
        assertEquals(250L, scheduler.entries[0].delayMs)

        // Duplicate PreciseCallState ACTIVE within cooldown must NOT trigger a second pulse
        nowMs += 100L
        assertFalse(
            controller.onPreciseCallStateChanged(
                slotIndex = 0,
                foregroundCallState = AudioDeviceConstants.PRECISE_CALL_STATE_ACTIVE,
                config = cfg,
                hasBlockedBtInput = true
            )
        )
        assertEquals(1, cleared.size)

        // 250ms elapses -> BT route restored cleanly
        nowMs += 250L
        scheduler.runAllPending()
        assertFalse(controller.isBootstrapActive())
        assertEquals(1, restored.size)
        assertEquals(
            CallRouteBootstrapController.PhoneRouteSnapshot.StrategyDevices(0, listOf(btScoAttr)),
            restored[0]
        )
    }

    @Test
    fun outgoingCallWithFastScoBootstrapsOnDialingToActiveTransitionOnlyOnce() {
        var nowMs = 20_000L
        val scheduler = FakeScheduler()
        val cleared = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()
        val restored = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()

        val controller = CallRouteBootstrapController(
            clockMs = { nowMs },
            scheduler = scheduler::schedule,
            clearRouteAction = { cleared.add(it); true },
            restoreRouteAction = { restored.add(it); true }
        )
        val cfg = blockBtKeepPhoneMicConfig()
        val btScoAttr = "FAKE_BT_SCO_ATTR"

        // Outgoing call enters MODE_IN_CALL on Earpiece first -> Trigger 1 does nothing
        assertNull(controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, cfg, true))
        assertEquals(0, cleared.size)

        // Dialing starts and BT SCO connects BEFORE remote picks up (TC@27 scenario)
        assertFalse(controller.onPreciseCallStateChanged(0, AudioDeviceConstants.PRECISE_CALL_STATE_DIALING, cfg, true))
        nowMs += 87L
        assertFalse(controller.onExternalStrategySet(0, listOf(btScoAttr), containsBluetoothCallOut = true))

        // Remote picks up -> DIALING -> ACTIVE triggers single non-BT bootstrap pulse
        nowMs += 1800L
        assertTrue(controller.onPreciseCallStateChanged(0, AudioDeviceConstants.PRECISE_CALL_STATE_ACTIVE, cfg, true))
        assertEquals(1, cleared.size)
        assertEquals(1, scheduler.entries.size)

        // Repeated ACTIVE callback (e.g. onCallUpdated) must NOT re-pulse
        nowMs += 5000L
        scheduler.runAllPending()
        assertEquals(1, restored.size)
        assertFalse(controller.onPreciseCallStateChanged(0, AudioDeviceConstants.PRECISE_CALL_STATE_ACTIVE, cfg, true))
        assertEquals(1, cleared.size)
    }

    @Test
    fun manualSpeakerSwitchDuringBootstrapCancelsRestoreAndNeverFightsUser() {
        val scheduler = FakeScheduler()
        val cleared = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()
        val restored = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()

        val controller = CallRouteBootstrapController(
            scheduler = scheduler::schedule,
            clearRouteAction = { cleared.add(it); true },
            restoreRouteAction = { restored.add(it); true }
        )
        val cfg = blockBtKeepPhoneMicConfig()

        controller.onExternalStrategySet(0, listOf("BT_SCO"), containsBluetoothCallOut = true)
        val token = controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, cfg, true)
        controller.onAfterSetPhoneState(token)
        assertTrue(controller.isBootstrapActive())

        // User taps Speaker inside the 250ms window
        assertFalse(controller.onExternalStrategySet(0, listOf("SPEAKER"), containsBluetoothCallOut = false))
        assertFalse(controller.isBootstrapActive())
        assertTrue(scheduler.entries[0].cancelled)

        // Even if the timer callback raced and executed, generation guard blocks restoring BT
        scheduler.forceRunEvenIfCancelled(0)
        assertEquals(0, restored.size)
    }

    @Test
    fun hangupOrExternalClearDuringBootstrapCancelsPendingRestore() {
        val scheduler = FakeScheduler()
        val restored = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()

        val controller = CallRouteBootstrapController(
            scheduler = scheduler::schedule,
            clearRouteAction = { true },
            restoreRouteAction = { restored.add(it); true }
        )
        val cfg = blockBtKeepPhoneMicConfig()

        // Case A: Hangup (MODE_IN_CALL -> MODE_NORMAL) cancels restore
        controller.onExternalStrategySet(0, listOf("BT_SCO"), containsBluetoothCallOut = true)
        val token1 = controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, cfg, true)
        controller.onAfterSetPhoneState(token1)
        controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_NORMAL, cfg, true)
        assertTrue(scheduler.entries[0].cancelled)
        scheduler.forceRunEvenIfCancelled(0)
        assertEquals(0, restored.size)

        // Case B: External clearDevicesRoleForStrategy cancels restore
        controller.onExternalStrategySet(0, listOf("BT_SCO"), containsBluetoothCallOut = true)
        val token2 = controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, cfg, true)
        controller.onAfterSetPhoneState(token2)
        controller.onExternalStrategyCleared()
        assertTrue(scheduler.entries[1].cancelled)
        scheduler.forceRunEvenIfCancelled(1)
        assertEquals(0, restored.size)
    }

    @Test
    fun concurrentBtReassertionDuringBootstrapIsDeferredAndLatestDeviceIsRestored() {
        val scheduler = FakeScheduler()
        val restored = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()

        val controller = CallRouteBootstrapController(
            scheduler = scheduler::schedule,
            clearRouteAction = { true },
            restoreRouteAction = { restored.add(it); true }
        )
        val cfg = blockBtKeepPhoneMicConfig()

        controller.onExternalStrategySet(0, listOf("BT_OLD"), containsBluetoothCallOut = true)
        val token = controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, cfg, true)
        controller.onAfterSetPhoneState(token)

        // System re-asserts BT route during active 250ms bootstrap -> deferred & snapshot updated
        assertTrue(controller.onExternalStrategySet(0, listOf("BT_LATEST"), containsBluetoothCallOut = true))
        assertEquals(0, restored.size)

        scheduler.runAllPending()
        assertEquals(1, restored.size)
        assertEquals(
            CallRouteBootstrapController.PhoneRouteSnapshot.StrategyDevices(0, listOf("BT_LATEST")),
            restored[0]
        )
    }

    @Test
    fun bypassesCompletelyWhenAllowBtInCallOrDisabledOrNoBlockedBtInput() {
        val scheduler = FakeScheduler()
        var clearCalls = 0
        val controller = CallRouteBootstrapController(
            scheduler = scheduler::schedule,
            clearRouteAction = { clearCalls++; true },
            restoreRouteAction = { true }
        )
        controller.onExternalStrategySet(0, listOf("BT_SCO"), containsBluetoothCallOut = true)

        // 1. allowBluetoothMicInCellularCall = true -> bypass
        val allowInCallCfg = ModuleConfig(
            enabled = true,
            blockBluetoothMic = true,
            allowBluetoothMicInCellularCall = true
        )
        assertNull(controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, allowInCallCfg, true))
        assertFalse(controller.onPreciseCallStateChanged(0, AudioDeviceConstants.PRECISE_CALL_STATE_ACTIVE, allowInCallCfg, true))
        controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_NORMAL, allowInCallCfg, true)

        // 2. blockBluetoothMic = false -> bypass
        val btOffCfg = ModuleConfig(enabled = true, blockBluetoothMic = false)
        assertNull(controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, btOffCfg, true))
        controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_NORMAL, btOffCfg, true)

        // 3. No blocked BT input connected -> bypass
        val activeCfg = blockBtKeepPhoneMicConfig()
        assertNull(controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, activeCfg, hasBlockedBtInput = false))
        assertFalse(controller.onPreciseCallStateChanged(0, AudioDeviceConstants.PRECISE_CALL_STATE_ACTIVE, activeCfg, hasBlockedBtInput = false))

        assertEquals(0, clearCalls)
        assertEquals(0, scheduler.entries.size)
    }

    @Test
    fun legacyAndroid10To11ForceUsePathWorksEndToEnd() {
        val scheduler = FakeScheduler()
        val cleared = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()
        val restored = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()

        val controller = CallRouteBootstrapController(
            scheduler = scheduler::schedule,
            clearRouteAction = { cleared.add(it); true },
            restoreRouteAction = { restored.add(it); true }
        )
        val cfg = blockBtKeepPhoneMicConfig()

        assertFalse(controller.onExternalLegacyForceCommunication(AudioDeviceConstants.FORCE_BT_SCO))
        val token = controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, cfg, true)
        assertNotNull(token)
        controller.onAfterSetPhoneState(token)

        // Concurrent FORCE_BT_SCO re-assertion deferred
        assertTrue(controller.onExternalLegacyForceCommunication(AudioDeviceConstants.FORCE_BT_SCO))

        scheduler.runAllPending()
        assertEquals(listOf(CallRouteBootstrapController.PhoneRouteSnapshot.LegacyForceBtSco), cleared)
        assertEquals(listOf(CallRouteBootstrapController.PhoneRouteSnapshot.LegacyForceBtSco), restored)
    }

    @Test
    fun incomingCallPreciseIdleDuringClearDoesNotCancelBootstrapRestore() {
        var nowMs = 30_000L
        val scheduler = FakeScheduler()
        val restored = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()
        val cfg = blockBtKeepPhoneMicConfig()
        lateinit var controller: CallRouteBootstrapController

        controller = CallRouteBootstrapController(
            restoreDelayMs = 250L,
            dedupCooldownMs = 1500L,
            clockMs = { nowMs },
            scheduler = scheduler::schedule,
            clearRouteAction = {
                // Reproduce real IMS/Telephony race observed on Xiaomi 12S:
                // while clearDevicesRoleForStrategy blocks (~175ms), notifyPreciseCallState
                // fires with foregroundCallState=IDLE because the call is still RINGING/ANSWERING.
                controller.onPreciseCallStateChanged(
                    slotIndex = 0,
                    foregroundCallState = AudioDeviceConstants.PRECISE_CALL_STATE_IDLE,
                    config = cfg,
                    hasBlockedBtInput = true
                )
                true
            },
            restoreRouteAction = { restored.add(it); true }
        )

        val btScoAttr = "FAKE_BT_SCO_ATTR"
        assertNull(controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_RINGTONE, cfg, true))
        assertFalse(controller.onExternalStrategySet(15, listOf(btScoAttr), containsBluetoothCallOut = true))

        val token = controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, cfg, true)
        assertNotNull(token)
        assertTrue(controller.isBootstrapActive())

        controller.onAfterSetPhoneState(token)
        assertEquals(1, scheduler.entries.size)
        assertFalse(scheduler.entries[0].cancelled)

        nowMs += 250L
        scheduler.runAllPending()
        assertFalse(controller.isBootstrapActive())
        assertEquals(
            listOf(CallRouteBootstrapController.PhoneRouteSnapshot.StrategyDevices(15, listOf(btScoAttr))),
            restored
        )
    }

    @Test
    fun externalSpeakerSwitchDuringClearCancelsBeforeScheduling() {
        val scheduler = FakeScheduler()
        val restored = mutableListOf<CallRouteBootstrapController.PhoneRouteSnapshot>()
        val cfg = blockBtKeepPhoneMicConfig()
        lateinit var controller: CallRouteBootstrapController

        controller = CallRouteBootstrapController(
            scheduler = scheduler::schedule,
            clearRouteAction = {
                // User switches to Speaker while clearRouteAction is still running
                controller.onExternalStrategySet(15, listOf("SPEAKER"), containsBluetoothCallOut = false)
                true
            },
            restoreRouteAction = { restored.add(it); true }
        )

        controller.onExternalStrategySet(15, listOf("BT_SCO"), containsBluetoothCallOut = true)
        val token = controller.onBeforeSetPhoneState(AudioDeviceConstants.MODE_IN_CALL, cfg, true)
        assertNull(token)
        assertFalse(controller.isBootstrapActive())

        controller.onAfterSetPhoneState(token)
        assertEquals(0, scheduler.entries.size)
        assertEquals(0, restored.size)
    }

    @Test
    fun bluetoothCallOutputClassifierMatchesScoAndBleHeadsetOnly() {
        assertTrue(AudioDeviceConstants.isBluetoothCallOutput(AudioDeviceConstants.DEVICE_OUT_BLUETOOTH_SCO, 0))
        assertTrue(AudioDeviceConstants.isBluetoothCallOutput(AudioDeviceConstants.DEVICE_OUT_BLUETOOTH_SCO_HEADSET, 0))
        assertTrue(AudioDeviceConstants.isBluetoothCallOutput(AudioDeviceConstants.DEVICE_OUT_BLUETOOTH_SCO_CARKIT, 0))
        assertTrue(AudioDeviceConstants.isBluetoothCallOutput(AudioDeviceConstants.DEVICE_OUT_BLE_HEADSET, 0))
        assertTrue(AudioDeviceConstants.isBluetoothCallOutput(0, AudioDeviceConstants.TYPE_BLUETOOTH_SCO))
        assertTrue(AudioDeviceConstants.isBluetoothCallOutput(0, AudioDeviceConstants.TYPE_BLE_HEADSET))

        assertFalse(AudioDeviceConstants.isBluetoothCallOutput(AudioDeviceConstants.DEVICE_OUT_BLUETOOTH_A2DP, AudioDeviceConstants.TYPE_BLUETOOTH_A2DP))
        assertFalse(AudioDeviceConstants.isBluetoothCallOutput(AudioDeviceConstants.DEVICE_OUT_WIRED_HEADSET, AudioDeviceConstants.TYPE_WIRED_HEADSET))
        assertFalse(AudioDeviceConstants.isBluetoothCallOutput(0x2 /* SPEAKER */, 2))
        assertFalse(AudioDeviceConstants.isBluetoothCallOutput(0x1 /* EARPIECE */, 1))
    }
}
