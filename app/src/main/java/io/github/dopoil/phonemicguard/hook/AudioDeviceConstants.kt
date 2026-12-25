package io.github.dopoil.phonemicguard.hook

import io.github.dopoil.phonemicguard.config.ModuleConfig

/**
 * AOSP audio device bitmasks, ForceUse routing constants, and unified classification logic
 * covering 3.5mm, Type-C/USB, and optional Bluetooth Classic / LE Audio microphones.
 */
object AudioDeviceConstants {
    // Direction bit & connection states (android.media.AudioSystem)
    const val DEVICE_BIT_IN: Int = Int.MIN_VALUE // 0x80000000
    const val DEVICE_STATE_UNAVAILABLE: Int = 0
    const val DEVICE_STATE_AVAILABLE: Int = 1
    const val AUDIO_STATUS_OK: Int = 0
    const val AUDIO_STATUS_ERROR: Int = -1

    // AudioSystem.setForceUse usage & config constants
    const val FOR_COMMUNICATION: Int = 0
    const val FOR_RECORD: Int = 2
    const val FORCE_NONE: Int = 0
    const val FORCE_BT_SCO: Int = 3

    // AudioSystem strategy role constants (Android 12+ / API 31+)
    const val STRATEGY_PHONE_FALLBACK: Int = 0
    const val DEVICE_ROLE_PREFERRED: Int = 1

    // AudioManager / AudioSystem phone state modes
    const val MODE_NORMAL: Int = 0
    const val MODE_RINGTONE: Int = 1
    const val MODE_IN_CALL: Int = 2
    const val MODE_IN_COMMUNICATION: Int = 3

    // android.telephony.PreciseCallState constants
    const val PRECISE_CALL_STATE_IDLE: Int = 0
    const val PRECISE_CALL_STATE_ACTIVE: Int = 1
    const val PRECISE_CALL_STATE_HOLDING: Int = 2
    const val PRECISE_CALL_STATE_DIALING: Int = 3
    const val PRECISE_CALL_STATE_ALERTING: Int = 4
    const val PRECISE_CALL_STATE_INCOMING: Int = 5
    const val PRECISE_CALL_STATE_WAITING: Int = 6

    // Wired / USB Input bitmasks
    const val DEVICE_IN_WIRED_HEADSET: Int = DEVICE_BIT_IN or 0x10          // 0x80000010
    const val DEVICE_IN_USB_ACCESSORY: Int = DEVICE_BIT_IN or 0x800         // 0x80000800
    const val DEVICE_IN_USB_DEVICE: Int = DEVICE_BIT_IN or 0x1000           // 0x80001000
    const val DEVICE_IN_USB_HEADSET: Int = DEVICE_BIT_IN or 0x2000000       // 0x82000000

    // Wired / USB Output bitmasks (never blocked; tracked for combo USB card detection)
    const val DEVICE_OUT_WIRED_HEADSET: Int = 0x4
    const val DEVICE_OUT_WIRED_HEADPHONE: Int = 0x8
    const val DEVICE_OUT_USB_ACCESSORY: Int = 0x2000
    const val DEVICE_OUT_USB_DEVICE: Int = 0x4000
    const val DEVICE_OUT_USB_HEADSET: Int = 0x4000000

    // Bluetooth Input & Output bitmasks
    const val DEVICE_IN_BLUETOOTH_SCO_HEADSET: Int = DEVICE_BIT_IN or 0x8          // 0x80000008
    const val DEVICE_IN_BLUETOOTH_A2DP: Int = DEVICE_BIT_IN or 0x20000             // 0x80020000
    const val DEVICE_IN_BLUETOOTH_BLE: Int = DEVICE_BIT_IN or 0x4000000            // 0x84000000
    const val DEVICE_IN_BLE_HEADSET: Int = DEVICE_BIT_IN or 0x10000000             // 0x90000000

    const val DEVICE_OUT_BLUETOOTH_SCO: Int = 0x10
    const val DEVICE_OUT_BLUETOOTH_SCO_HEADSET: Int = 0x20
    const val DEVICE_OUT_BLUETOOTH_SCO_CARKIT: Int = 0x40
    const val DEVICE_OUT_BLUETOOTH_A2DP: Int = 0x80
    const val DEVICE_OUT_BLUETOOTH_A2DP_HEADPHONES: Int = 0x100
    const val DEVICE_OUT_BLUETOOTH_A2DP_SPEAKER: Int = 0x200
    const val DEVICE_OUT_HEARING_AID: Int = 0x8000000
    const val DEVICE_OUT_BLE_HEADSET: Int = 0x20000000
    const val DEVICE_OUT_BLE_SPEAKER: Int = 0x20000001
    const val DEVICE_OUT_BLE_BROADCAST: Int = 0x20000002

    // Public android.media.AudioDeviceInfo.TYPE_* values
    const val TYPE_WIRED_HEADSET: Int = 3
    const val TYPE_WIRED_HEADPHONES: Int = 4
    const val TYPE_BLUETOOTH_SCO: Int = 7
    const val TYPE_BLUETOOTH_A2DP: Int = 8
    const val TYPE_USB_DEVICE: Int = 11
    const val TYPE_USB_ACCESSORY: Int = 12
    const val TYPE_BUILTIN_MIC: Int = 15
    const val TYPE_USB_HEADSET: Int = 22
    const val TYPE_HEARING_AID: Int = 23
    const val TYPE_BLE_HEADSET: Int = 26
    const val TYPE_BLE_SPEAKER: Int = 27
    const val TYPE_BLE_BROADCAST: Int = 30

    // android.media.AudioDeviceAttributes roles
    const val ROLE_UNKNOWN: Int = 0
    const val ROLE_INPUT: Int = 1
    const val ROLE_OUTPUT: Int = 2

    // com.android.server.WiredAccessoryManager bit flags
    const val BIT_HEADSET: Int = 1 shl 0
    const val BIT_HEADSET_NO_MIC: Int = 1 shl 1

    private val CARD_REGEX = Regex("""card\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)

    fun extractAlsaCardKey(address: String?): String? {
        if (address.isNullOrBlank()) return null
        val match = CARD_REGEX.find(address)
        if (match != null) {
            return "card=${match.groupValues[1]}"
        }
        return address.trim().takeIf { it.isNotEmpty() }
    }

    fun isBluetoothInternalType(internalType: Int): Boolean {
        return internalType == DEVICE_IN_BLUETOOTH_SCO_HEADSET ||
            internalType == DEVICE_IN_BLUETOOTH_A2DP ||
            internalType == DEVICE_IN_BLUETOOTH_BLE ||
            internalType == DEVICE_IN_BLE_HEADSET ||
            internalType == DEVICE_OUT_BLUETOOTH_SCO ||
            internalType == DEVICE_OUT_BLUETOOTH_SCO_HEADSET ||
            internalType == DEVICE_OUT_BLUETOOTH_SCO_CARKIT ||
            internalType == DEVICE_OUT_BLUETOOTH_A2DP ||
            internalType == DEVICE_OUT_BLUETOOTH_A2DP_HEADPHONES ||
            internalType == DEVICE_OUT_BLUETOOTH_A2DP_SPEAKER ||
            internalType == DEVICE_OUT_HEARING_AID ||
            internalType == DEVICE_OUT_BLE_HEADSET ||
            internalType == DEVICE_OUT_BLE_SPEAKER ||
            internalType == DEVICE_OUT_BLE_BROADCAST
    }

    fun isBluetoothPublicType(publicType: Int): Boolean {
        return publicType == TYPE_BLUETOOTH_SCO ||
            publicType == TYPE_BLUETOOTH_A2DP ||
            publicType == TYPE_HEARING_AID ||
            publicType == TYPE_BLE_HEADSET ||
            publicType == TYPE_BLE_SPEAKER ||
            publicType == TYPE_BLE_BROADCAST
    }

    fun isBleInput(internalType: Int, publicType: Int): Boolean {
        return internalType == DEVICE_IN_BLE_HEADSET ||
            internalType == DEVICE_IN_BLUETOOTH_BLE ||
            publicType == TYPE_BLE_HEADSET
    }

    fun isBluetoothA2dpOutput(internalType: Int, publicType: Int): Boolean {
        return internalType == DEVICE_OUT_BLUETOOTH_A2DP ||
            internalType == DEVICE_OUT_BLUETOOTH_A2DP_HEADPHONES ||
            internalType == DEVICE_OUT_BLUETOOTH_A2DP_SPEAKER ||
            publicType == TYPE_BLUETOOTH_A2DP
    }

    fun isBluetoothBleOutput(internalType: Int, publicType: Int): Boolean {
        return internalType == DEVICE_OUT_BLE_HEADSET ||
            internalType == DEVICE_OUT_BLE_SPEAKER ||
            internalType == DEVICE_OUT_BLE_BROADCAST ||
            publicType == TYPE_BLE_HEADSET ||
            publicType == TYPE_BLE_SPEAKER
    }

    /**
     * Returns true when the given output device is a Bluetooth voice-call downlink endpoint
     * (Classic HFP SCO or LE Audio BLE Headset) whose Audio HAL voice session pairs with a
     * corresponding Bluetooth microphone on Qualcomm AR-PAL and similar HALs.
     */
    fun isBluetoothCallOutput(internalType: Int, publicType: Int): Boolean {
        return internalType == DEVICE_OUT_BLUETOOTH_SCO ||
            internalType == DEVICE_OUT_BLUETOOTH_SCO_HEADSET ||
            internalType == DEVICE_OUT_BLUETOOTH_SCO_CARKIT ||
            internalType == DEVICE_OUT_BLE_HEADSET ||
            publicType == TYPE_BLUETOOTH_SCO ||
            publicType == TYPE_BLE_HEADSET
    }

    fun isUsbOutputInternalType(internalType: Int): Boolean {
        return internalType == DEVICE_OUT_USB_HEADSET ||
            internalType == DEVICE_OUT_USB_DEVICE ||
            internalType == DEVICE_OUT_USB_ACCESSORY
    }

    fun isUsbOutputPublicType(publicType: Int): Boolean {
        return publicType == TYPE_USB_HEADSET ||
            publicType == TYPE_USB_DEVICE ||
            publicType == TYPE_USB_ACCESSORY
    }

    fun formatInternalType(internalType: Int): String = when (internalType) {
        DEVICE_IN_WIRED_HEADSET -> "IN_WIRED_HEADSET(3.5mm)"
        DEVICE_IN_USB_HEADSET -> "IN_USB_HEADSET(Type-C)"
        DEVICE_IN_USB_DEVICE -> "IN_USB_DEVICE(USB)"
        DEVICE_IN_USB_ACCESSORY -> "IN_USB_ACCESSORY(USB)"
        DEVICE_IN_BLUETOOTH_SCO_HEADSET -> "IN_BT_SCO"
        DEVICE_IN_BLUETOOTH_A2DP -> "IN_BT_A2DP"
        DEVICE_IN_BLUETOOTH_BLE -> "IN_BT_BLE"
        DEVICE_IN_BLE_HEADSET -> "IN_BLE_HEADSET"
        DEVICE_OUT_WIRED_HEADSET -> "OUT_WIRED_HEADSET"
        DEVICE_OUT_WIRED_HEADPHONE -> "OUT_WIRED_HEADPHONE"
        DEVICE_OUT_USB_HEADSET -> "OUT_USB_HEADSET"
        DEVICE_OUT_USB_DEVICE -> "OUT_USB_DEVICE"
        DEVICE_OUT_BLUETOOTH_A2DP -> "OUT_BT_A2DP"
        DEVICE_OUT_BLUETOOTH_SCO_HEADSET -> "OUT_BT_SCO"
        DEVICE_OUT_BLE_HEADSET -> "OUT_BLE_HEADSET"
        else -> "0x${Integer.toHexString(internalType)}"
    }

    /**
     * Maps AOSP native audio_format_t codec constants passed to AudioSystem.setDeviceConnectionState
     * into human-readable Bluetooth codec labels as a fallback when BluetoothCodecStatus isn't cached yet.
     */
    fun audioFormatToCodecName(codecFormat: Int): String? = when (codecFormat) {
        0x1F000000 -> "SBC"
        0x04000000, 0x04000001, 0x04000002 -> "AAC"
        0x20000000 -> "aptX"
        0x21000000 -> "aptX HD"
        0x23000000 -> "LDAC"
        0x24000000 -> "aptX Adaptive"
        0x25000000 -> "CELT"
        0x27000000 -> "aptX TWS+"
        0x28000000, 0x29000000, 0x2A000000 -> "LHDC"
        0x2B000000 -> "LC3"
        0x2C000000 -> "Opus"
        else -> null
    }
}

data class ParsedAudioDevice(
    val internalType: Int,
    val role: Int,
    val publicType: Int,
    val address: String,
    val name: String
) {
    val isInput: Boolean
        get() = role == AudioDeviceConstants.ROLE_INPUT ||
            (internalType != 0 && (internalType and AudioDeviceConstants.DEVICE_BIT_IN) != 0)

    val isOutput: Boolean
        get() = role == AudioDeviceConstants.ROLE_OUTPUT ||
            (internalType != 0 && (internalType and AudioDeviceConstants.DEVICE_BIT_IN) == 0)

    val isBluetooth: Boolean
        get() = AudioDeviceConstants.isBluetoothInternalType(internalType) ||
            AudioDeviceConstants.isBluetoothPublicType(publicType)

    val isUsbOutput: Boolean
        get() = isOutput && (
            AudioDeviceConstants.isUsbOutputInternalType(internalType) ||
                AudioDeviceConstants.isUsbOutputPublicType(publicType)
            )

    fun stableKey(): String {
        val typePart = if (internalType != 0) "0x${Integer.toHexString(internalType)}" else "t$publicType:r$role"
        return "$typePart|${address.trim()}"
    }

    fun summary(): String {
        val label = if (internalType != 0) {
            AudioDeviceConstants.formatInternalType(internalType)
        } else {
            "type=$publicType,role=$role"
        }
        return "$label(addr='${address}',name='${name}')"
    }
}

enum class FilterDecision(val shouldBlock: Boolean, val reason: String) {
    ALLOW_DISABLED(false, "模块总开关已关闭"),
    ALLOW_BLUETOOTH(false, "蓝牙麦拦截未开启（放行）"),
    ALLOW_BT_CELLULAR_CALL(false, "蜂窝通话自动放行蓝牙麦"),
    ALLOW_OUTPUT(false, "输出设备放行"),
    ALLOW_OTHER_INPUT(false, "非目标输入设备放行"),
    ALLOW_35MM_DISABLED(false, "未启用 3.5mm 拦截"),
    ALLOW_USB_DISABLED(false, "未启用 Type-C 拦截"),
    ALLOW_PURE_USB_MIC(false, "纯 USB 外置麦克风（无放音通道）放行"),
    BLOCK_35MM(true, "拦截 3.5mm/模拟耳机麦"),
    BLOCK_USB_HEADSET(true, "拦截 Type-C 数字耳机麦"),
    BLOCK_USB_COMBO_DEVICE(true, "拦截 Type-C 转接线/复合耳机麦"),
    BLOCK_PURE_USB_MIC(true, "拦截纯 USB 外置麦克风（已开启全拦）"),
    BLOCK_BT_SCO(true, "拦截经典蓝牙耳机麦 (SCO/A2DP)"),
    BLOCK_BT_BLE(true, "拦截蓝牙 LE Audio 耳机麦")
}

object AudioDeviceMatcher {
    fun parseFromAttributes(attr: Any): ParsedAudioDevice {
        val role = (ReflectUtil.callNoArg(attr, "getRole") as? Int)
            ?: AudioDeviceConstants.ROLE_UNKNOWN
        val publicType = (ReflectUtil.callNoArg(attr, "getType") as? Int) ?: 0
        val internalType = (ReflectUtil.callNoArg(attr, "getInternalType") as? Int) ?: 0
        val address = (ReflectUtil.callNoArg(attr, "getAddress") as? String).orEmpty()
        val name = (ReflectUtil.callNoArg(attr, "getName") as? String).orEmpty()
        return ParsedAudioDevice(
            internalType = internalType,
            role = role,
            publicType = publicType,
            address = address,
            name = name
        )
    }

    fun parseFromLegacyInt(device: Int, address: String?, name: String?): ParsedAudioDevice {
        val role = if ((device and AudioDeviceConstants.DEVICE_BIT_IN) != 0) {
            AudioDeviceConstants.ROLE_INPUT
        } else {
            AudioDeviceConstants.ROLE_OUTPUT
        }
        return ParsedAudioDevice(
            internalType = device,
            role = role,
            publicType = 0,
            address = address.orEmpty(),
            name = name.orEmpty()
        )
    }

    /**
     * Evaluates whether a newly connecting device should be blocked.
     * Output devices are strictly guaranteed never to be blocked.
     * Bluetooth inputs are blocked ONLY when config.blockBluetoothMic == true.
     */
    fun evaluateInputConnection(
        device: ParsedAudioDevice,
        config: ModuleConfig,
        usbRegistry: UsbAudioCardRegistry,
        inCellularCall: Boolean = false
    ): FilterDecision {
        // Guard 1: Outputs are NEVER blocked.
        if (!device.isInput) return FilterDecision.ALLOW_OUTPUT

        // Guard 2: Master switch.
        if (!config.enabled) return FilterDecision.ALLOW_DISABLED

        // Case 0: Bluetooth input (Classic SCO / A2DP / LE Audio BLE)
        if (device.isBluetooth) {
            if (!config.blockBluetoothMic) {
                return FilterDecision.ALLOW_BLUETOOTH
            }
            if (inCellularCall && config.allowBluetoothMicInCellularCall) {
                return FilterDecision.ALLOW_BT_CELLULAR_CALL
            }
            return if (AudioDeviceConstants.isBleInput(device.internalType, device.publicType)) {
                FilterDecision.BLOCK_BT_BLE
            } else {
                FilterDecision.BLOCK_BT_SCO
            }
        }

        // Case A: 3.5mm / Type-C analog wired headset mic
        val isWiredHeadsetIn = device.internalType == AudioDeviceConstants.DEVICE_IN_WIRED_HEADSET ||
            device.publicType == AudioDeviceConstants.TYPE_WIRED_HEADSET
        if (isWiredHeadsetIn) {
            return if (config.block35mmMic) {
                FilterDecision.BLOCK_35MM
            } else {
                FilterDecision.ALLOW_35MM_DISABLED
            }
        }

        // Case B: Type-C / USB digital headset mic
        val isUsbHeadsetIn = device.internalType == AudioDeviceConstants.DEVICE_IN_USB_HEADSET ||
            device.publicType == AudioDeviceConstants.TYPE_USB_HEADSET
        if (isUsbHeadsetIn) {
            return if (config.blockUsbHeadsetMic) {
                FilterDecision.BLOCK_USB_HEADSET
            } else {
                FilterDecision.ALLOW_USB_DISABLED
            }
        }

        // Case C: Generic USB audio input (combo dongle vs standalone USB mic)
        val isUsbGenericIn = device.internalType == AudioDeviceConstants.DEVICE_IN_USB_DEVICE ||
            device.internalType == AudioDeviceConstants.DEVICE_IN_USB_ACCESSORY ||
            device.publicType == AudioDeviceConstants.TYPE_USB_DEVICE ||
            device.publicType == AudioDeviceConstants.TYPE_USB_ACCESSORY
        if (isUsbGenericIn) {
            if (config.blockPureUsbMic) {
                return FilterDecision.BLOCK_PURE_USB_MIC
            }
            if (config.blockUsbHeadsetMic && usbRegistry.hasOutputForAddress(device.address)) {
                return FilterDecision.BLOCK_USB_COMBO_DEVICE
            }
            return FilterDecision.ALLOW_PURE_USB_MIC
        }

        return FilterDecision.ALLOW_OTHER_INPUT
    }

    /**
     * Returns the status code that AudioSystem.setDeviceConnectionState should return when an
     * input connection is intercepted without forwarding to native AudioPolicyManager:
     * - Bluetooth inputs MUST return AUDIO_STATUS_OK (0) so AOSP AudioDeviceInventory and
     *   BtHelper.onSetBtScoActiveDevice() preserve mBluetoothHeadsetDevice and SCO downlink audio.
     * - Wired / USB inputs return AUDIO_STATUS_ERROR (-1) so AudioDeviceInventory bails out
     *   before sendDeviceConnectionIntent(DEVICE_IN_USB_HEADSET) can broadcast microphone=1.
     */
    fun blockedReturnStatusFor(device: ParsedAudioDevice): Int {
        return if (device.isBluetooth) {
            AudioDeviceConstants.AUDIO_STATUS_OK
        } else {
            AudioDeviceConstants.AUDIO_STATUS_ERROR
        }
    }

    /**
     * All wired, USB, and Bluetooth input devices are tracked for seamless hot-toggle reconciliation.
     */
    fun isTrackableManagedInput(device: ParsedAudioDevice): Boolean {
        if (!device.isInput) return false
        return device.isBluetooth ||
            device.internalType == AudioDeviceConstants.DEVICE_IN_WIRED_HEADSET ||
            device.internalType == AudioDeviceConstants.DEVICE_IN_USB_HEADSET ||
            device.internalType == AudioDeviceConstants.DEVICE_IN_USB_DEVICE ||
            device.internalType == AudioDeviceConstants.DEVICE_IN_USB_ACCESSORY ||
            device.publicType == AudioDeviceConstants.TYPE_WIRED_HEADSET ||
            device.publicType == AudioDeviceConstants.TYPE_USB_HEADSET ||
            device.publicType == AudioDeviceConstants.TYPE_USB_DEVICE ||
            device.publicType == AudioDeviceConstants.TYPE_USB_ACCESSORY
    }
}
