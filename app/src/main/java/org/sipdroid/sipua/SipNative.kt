package org.sipdroid.sipua

/**
 * Thin JNI surface for the Rust `sip-core` engine. Android-only work
 * (AudioRecord/AudioTrack, routing, notifications) stays on the Kotlin side.
 */
object SipNative {
    init {
        System.loadLibrary("sip_core")
    }

    external fun init(callbacks: SipCallbacks)

    external fun configureAndRegister(
        username: String,
        password: String,
        server: String,
        port: Int,
        transport: String,
        stunEnabled: Boolean,
    )

    external fun unregister()

    external fun onNetworkChanged()

    external fun placeCall(target: String): Boolean

    external fun answerCall()

    external fun hangupCall()

    external fun setMuted(muted: Boolean)

    external fun setHeld(held: Boolean)

    external fun setCodecPreference(preference: String)

    external fun sendDtmf(digit: Char)

    /** Called from the AudioRecord loop. Never blocks. */
    external fun writeTxPcm(pcm16: ShortArray, len: Int)

    /** Called from the AudioTrack loop. Returns the number of samples written. */
    external fun readRxPcm(outPcm16: ShortArray, len: Int): Int

    /** 0 unknown/idle, 1 good, 2 fair, 3 poor (recent RX loss). */
    external fun getCallQuality(): Int

    /** Mirrors the Rust `CallState` enum. */
    object CallState {
        const val IDLE = 0
        const val INCOMING = 1
        const val DIALING = 2
        const val RINGING = 3
        const val ACTIVE = 4
        const val HOLD = 5
    }
}
