//! Android JNI surface for `SipNative`.
//!
//! Every entry point keeps the engine lock only for the duration of a state
//! transition and never across a JNI callback or socket write.
#![allow(non_snake_case)]

use std::sync::{Arc, Mutex, OnceLock};

use jni::objects::{GlobalRef, JObject, JShortArray, JString, JValue};
use jni::sys::{jboolean, jchar, jint, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};

use crate::codec::CodecPreference;
use crate::engine::Transport;
use crate::runtime::{CoreCallbacks, CoreConfig, NativeCore};

struct CallbackTarget {
    vm: JavaVM,
    callback: GlobalRef,
}

struct CallbackSink {
    target: Mutex<Option<Arc<CallbackTarget>>>,
}

impl CallbackSink {
    fn new() -> Self {
        Self {
            target: Mutex::new(None),
        }
    }

    fn set(&self, vm: JavaVM, callback: GlobalRef) {
        *lock(&self.target) = Some(Arc::new(CallbackTarget { vm, callback }));
    }

    fn clear(&self) {
        *lock(&self.target) = None;
    }

    fn with_target<F>(&self, action: F)
    where
        F: FnOnce(&mut JNIEnv<'_>, &GlobalRef),
    {
        let Some(target) = lock(&self.target).clone() else {
            return;
        };
        let Ok(mut env) = target.vm.attach_current_thread() else {
            return;
        };
        let env: &mut JNIEnv<'_> = &mut env;
        action(env, &target.callback);
    }
}

impl CoreCallbacks for CallbackSink {
    fn on_registration_state(&self, registered: bool, reason: &str) {
        self.with_target(|env, callback| {
            let Ok(reason) = env.new_string(reason) else {
                return;
            };
            let _ = env.call_method(
                callback,
                "onRegistrationState",
                "(ZLjava/lang/String;)V",
                &[JValue::Bool(registered as u8), JValue::Object(&reason)],
            );
        });
    }

    fn on_call_state(&self, state: i32, remote_uri: &str, display_name: &str, detail: &str) {
        self.with_target(|env, callback| {
            let (Ok(remote), Ok(display), Ok(detail)) = (
                env.new_string(remote_uri),
                env.new_string(display_name),
                env.new_string(detail),
            ) else {
                return;
            };
            let _ = env.call_method(
                callback,
                "onCallState",
                "(ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
                &[
                    JValue::Int(state),
                    JValue::Object(&remote),
                    JValue::Object(&display),
                    JValue::Object(&detail),
                ],
            );
        });
    }

    fn on_media_active(&self, active: bool, sample_rate: u32) {
        self.with_target(|env, callback| {
            let _ = env.call_method(
                callback,
                "onMediaActive",
                "(ZI)V",
                &[
                    JValue::Bool(active as u8),
                    JValue::Int(sample_rate.min(i32::MAX as u32) as i32),
                ],
            );
        });
    }
}

struct GlobalState {
    callbacks: Arc<CallbackSink>,
    core: Option<Arc<NativeCore>>,
    config: Option<CoreConfig>,
    codec_preference: CodecPreference,
}

static STATE: OnceLock<Mutex<GlobalState>> = OnceLock::new();

fn state() -> &'static Mutex<GlobalState> {
    STATE.get_or_init(|| {
        Mutex::new(GlobalState {
            callbacks: Arc::new(CallbackSink::new()),
            core: None,
            config: None,
            codec_preference: CodecPreference::Auto,
        })
    })
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn with_core(action: impl FnOnce(&NativeCore)) -> bool {
    let guard = lock(state());
    let Some(core) = guard.core.as_ref() else {
        return false;
    };
    let core = Arc::clone(core);
    drop(guard);
    action(&core);
    true
}

fn read_string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Option<String> {
    if value.is_null() {
        return None;
    }
    env.get_string(value)
        .ok()
        .map(|text| text.to_string_lossy().into_owned())
}

/// Upper bound for one JNI PCM transfer. Android audio buffers are a few
/// hundred samples; 4096 samples is 8 KB of stack and never allocates.
const MAX_PCM_SAMPLES: usize = 4096;

fn registration_failure(reason: &str) {
    let callbacks = Arc::clone(&lock(state()).callbacks);
    callbacks.on_registration_state(false, reason);
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_init<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    callback_object: JObject<'local>,
) {
    android_logger::init_once(
        android_logger::Config::default()
            .with_max_level(if cfg!(debug_assertions) {
                log::LevelFilter::Debug
            } else {
                log::LevelFilter::Info
            })
            .with_tag("SipCore"),
    );
    let sink = Arc::clone(&lock(state()).callbacks);
    if callback_object.is_null() {
        sink.clear();
        return;
    }
    let Ok(vm) = env.get_java_vm() else {
        log::error!("unable to obtain JavaVM");
        return;
    };
    match env.new_global_ref(callback_object) {
        Ok(global) => sink.set(vm, global),
        Err(error) => log::error!("unable to retain callback object: {error}"),
    }
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_configureAndRegister<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    username: JString<'local>,
    password: JString<'local>,
    server: JString<'local>,
    port: jint,
    transport: JString<'local>,
    stun_enabled: jboolean,
) {
    let Some(username) = read_string(&mut env, &username) else {
        registration_failure("Username is not configured");
        return;
    };
    let Some(server) = read_string(&mut env, &server) else {
        registration_failure("Server is not configured");
        return;
    };
    let password = read_string(&mut env, &password).unwrap_or_default();
    let transport = match read_string(&mut env, &transport) {
        Some(value) if value.eq_ignore_ascii_case("tcp") => Transport::Tcp,
        _ => Transport::Udp,
    };
    let port = if port <= 0 || port > u16::MAX as i32 {
        5060
    } else {
        port as u16
    };
    let codec_preference = lock(state()).codec_preference;
    let config = CoreConfig {
        username,
        password,
        server,
        port,
        transport,
        codec_preference,
        stun_enabled: stun_enabled != 0,
    };

    let callbacks = Arc::clone(&lock(state()).callbacks);
    lock(state()).config = Some(config.clone());

    // Best-effort Expires: 0 on the old socket before it is torn down, so the
    // registrar does not keep the previous Contact alive for minutes. This
    // runs on SipCallController's config worker; the short grace lets the old
    // tokio sender flush the datagram before its runtime is dropped.
    let old_core = lock(state()).core.take();
    if let Some(core) = old_core {
        core.unregister();
        // Flush the Expires: 0 datagram and close the old socket so the new
        // core can bind the same stable local port.
        core.shutdown();
    }

    match NativeCore::start(config, callbacks.clone()) {
        Ok(core) => {
            lock(state()).core = Some(Arc::new(core));
        }
        Err(error) => {
            log::error!("configure failed: {error}");
            callbacks.on_registration_state(false, &error);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_unregister<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
) {
    with_core(|core| core.unregister());
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_onNetworkChanged<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
) {
    let (config, callbacks, had_call, old_core) = {
        let guard = lock(state());
        let core = guard.core.clone();
        let had_call = core
            .as_ref()
            .map(|core| core.has_active_call())
            .unwrap_or(false);
        (
            guard.config.clone(),
            Arc::clone(&guard.callbacks),
            had_call,
            core,
        )
    };
    let Some(config) = config else {
        with_core(|core| core.on_network_changed());
        return;
    };
    // Rebind sockets for the new interface and re-register from scratch. An
    // active call cannot survive an interface change without ICE, so send a
    // best-effort BYE on the old transport before the core is dropped, then
    // tell the UI it is gone. Do not emit fake call callbacks when the
    // account was simply idle.
    if had_call {
        if let Some(core) = &old_core {
            core.hangup_call();
        }
        callbacks.on_media_active(false, 8000);
        callbacks.on_call_state(0, "", "", "Network changed");
    }
    let callback_trait: Arc<dyn CoreCallbacks> = callbacks.clone();
    match NativeCore::start(config.clone(), callback_trait) {
        Ok(core) => {
            let mut guard = lock(state());
            guard.core = Some(Arc::new(core));
            guard.config = Some(config);
        }
        Err(error) => {
            log::error!("network change failed: {error}");
            // Drop the dead core so the client reports a clean offline state;
            // the next onNetworkChanged (once connectivity returns) rebuilds
            // from the retained config.
            lock(state()).core = None;
            callbacks.on_registration_state(false, &error);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_placeCall<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    target: JString<'local>,
) -> jboolean {
    let Some(target) = read_string(&mut env, &target) else {
        return JNI_FALSE;
    };
    let mut placed = false;
    with_core(|core| placed = core.place_call(&target));
    if placed {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_answerCall<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
) {
    with_core(|core| core.answer_call());
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_hangupCall<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
) {
    with_core(|core| core.hangup_call());
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_setMuted<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    muted: jboolean,
) {
    with_core(|core| core.set_muted(muted != JNI_FALSE));
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_setHeld<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    held: jboolean,
) {
    with_core(|core| core.set_held(held != JNI_FALSE));
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_setCodecPreference<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    preference: JString<'local>,
) {
    let raw = read_string(&mut env, &preference).unwrap_or_default();
    let parsed = CodecPreference::parse(&raw);
    {
        let mut guard = lock(state());
        guard.codec_preference = parsed;
        if let Some(config) = guard.config.as_mut() {
            config.codec_preference = parsed;
        }
    }
    with_core(|core| core.set_codec_preference(parsed));
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_sendDtmf<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    digit: jchar,
) {
    let Some(digit) = char::from_u32(u32::from(digit)) else {
        return;
    };
    with_core(|core| core.send_dtmf(digit));
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_writeTxPcm<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    pcm: JShortArray<'local>,
    len: jint,
) {
    if len <= 0 {
        return;
    }
    let Ok(array_len) = env.get_array_length(&pcm) else {
        return;
    };
    let count = (len as usize).min(array_len.max(0) as usize);
    let count = count.min(MAX_PCM_SAMPLES);
    if count == 0 {
        return;
    }
    let mut samples = [0i16; MAX_PCM_SAMPLES];
    if env
        .get_short_array_region(&pcm, 0, &mut samples[..count])
        .is_err()
    {
        return;
    }
    with_core(|core| core.write_tx_pcm(&samples[..count]));
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_readRxPcm<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    out: JShortArray<'local>,
    len: jint,
) -> jint {
    if len <= 0 {
        return 0;
    }
    let Ok(array_len) = env.get_array_length(&out) else {
        return 0;
    };
    let count = (len as usize).min(array_len.max(0) as usize);
    let count = count.min(MAX_PCM_SAMPLES);
    if count == 0 {
        return 0;
    }
    let mut samples = [0i16; MAX_PCM_SAMPLES];
    let mut written = 0usize;
    with_core(|core| written = core.read_rx_pcm(&mut samples[..count]));
    if written == 0 {
        return 0;
    }
    if env
        .set_short_array_region(&out, 0, &samples[..written])
        .is_err()
    {
        return 0;
    }
    written as jint
}

#[no_mangle]
pub extern "system" fn Java_org_sipdroid_sipua_SipNative_getCallQuality<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jint {
    let mut quality = 0i32;
    with_core(|core| quality = core.call_quality());
    quality
}
