//! Lightweight SIP/RTP core for the Sipdroid Android client.
//!
//! The crate is deliberately free of Android APIs. Phase 2 adds the JNI
//! exports; phase 3 adds the tokio UDP/TCP transport. Everything in this phase
//! is pure Rust and covered by `cargo test`.

#![deny(unsafe_op_in_unsafe_fn)]

pub mod codec;
pub mod dtmf;
pub mod engine;
pub mod g711;
pub mod jitter;
pub mod pcm_ring;
pub mod rtp;
pub mod runtime;
pub mod sdp;
pub mod sip;
pub mod stun;

#[cfg(target_os = "android")]
mod jni_bridge;

pub use codec::{Codec, CLOCK_RATE, FRAME_MS, FRAME_SAMPLES};
pub use dtmf::{DtmfEvent, DtmfTone};
pub use engine::{AccountConfig, CallState, EngineAction, SipEngine, Transport};
pub use jitter::{JitterBuffer, JitterFrame, JitterStatus};
pub use pcm_ring::PcmRing;
pub use rtp::{RtpEndpoint, RtpPacket};
pub use sdp::{Direction, Sdp};
pub use sip::{CSeq, Method, SipMessage, StartLine};
