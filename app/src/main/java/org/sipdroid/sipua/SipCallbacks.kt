package org.sipdroid.sipua

/**
 * Callbacks delivered by the Rust SIP/RTP core on its own worker threads.
 * Implementations must not call back into [SipNative] synchronously.
 */
interface SipCallbacks {
    fun onRegistrationState(registered: Boolean, reason: String)

    /** [state] matches [CallState]: 0 idle, 1 incoming, 2 dialing, 3 ringing, 4 active, 5 hold. */
    fun onCallState(state: Int, remoteUri: String, displayName: String, detail: String)

    fun onMediaActive(active: Boolean, sampleRate: Int)
}
