use std::{
    path::PathBuf,
    sync::{Arc, Mutex, OnceLock},
    time::Duration,
};

use jni::{
    objects::{GlobalRef, JClass, JObject, JShortArray, JString, JValue},
    sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE},
    JNIEnv, JavaVM,
};
use librespot_core::{
    authentication::Credentials,
    cache::Cache,
    config::SessionConfig,
    session::Session,
    SpotifyUri,
};
use librespot_playback::{
    audio_backend::{Sink, SinkError, SinkResult},
    config::{AudioFormat, Bitrate, PlayerConfig},
    convert::Converter,
    decoder::AudioPacket,
    mixer::NoOpVolume,
    player::{Player, PlayerEvent},
};
use log::{debug, error, info, warn};
use tokio::{runtime::Runtime, task::JoinHandle};

const KEYMASTER_CLIENT_ID: &str = "65b708073fc0480ea92a077233ca87bd";
const SAMPLE_RATE_HZ: i32 = 44_100;
const CHANNELS: i32 = 2;

struct ActiveEngine {
    session: Session,
    player: Arc<Player>,
    event_task: JoinHandle<()>,
}

static JVM: OnceLock<JavaVM> = OnceLock::new();
static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static CALLBACK: Mutex<Option<GlobalRef>> = Mutex::new(None);
static ENGINE: Mutex<Option<ActiveEngine>> = Mutex::new(None);

fn runtime() -> Result<&'static Runtime, String> {
    if let Some(rt) = RUNTIME.get() {
        return Ok(rt);
    }
    let created = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .thread_name("spotfurry-rs")
        .enable_all()
        .build()
        .map_err(|e| format!("无法初始化音频运行时: {e}"))?;
    let _ = RUNTIME.set(created);
    RUNTIME
        .get()
        .ok_or_else(|| "音频运行时不可用".to_string())
}

fn current_callback() -> Option<GlobalRef> {
    CALLBACK.lock().ok().and_then(|guard| guard.clone())
}

fn throw_illegal_state(env: &mut JNIEnv<'_>, message: &str) {
    if env.exception_check().unwrap_or(false) {
        return;
    }
    let _ = env.throw_new("java/lang/IllegalStateException", message);
}

fn get_string(env: &mut JNIEnv<'_>, value: JString<'_>) -> Result<String, String> {
    env.get_string(&value)
        .map(Into::into)
        .map_err(|_| "无效的 JNI 字符串参数".to_string())
}

fn notify_player_event(
    kind: &str,
    track_uri: &str,
    title: &str,
    artist: &str,
    position_ms: i64,
    duration_ms: i64,
    detail: &str,
) {
    let Some(jvm) = JVM.get() else {
        return;
    };
    let Some(callback) = current_callback() else {
        return;
    };
    let Ok(mut env) = jvm.attach_current_thread() else {
        return;
    };

    let _ = env.with_local_frame(16, |env| {
        let j_kind = env.new_string(kind)?;
        let j_uri = env.new_string(track_uri)?;
        let j_title = env.new_string(title)?;
        let j_artist = env.new_string(artist)?;
        let j_detail = env.new_string(detail)?;
        let res = env.call_method(
            callback.as_obj(),
            "onPlayerEvent",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JJLjava/lang/String;)V",
            &[
                JValue::Object(&j_kind),
                JValue::Object(&j_uri),
                JValue::Object(&j_title),
                JValue::Object(&j_artist),
                JValue::Long(position_ms as jlong),
                JValue::Long(duration_ms as jlong),
                JValue::Object(&j_detail),
            ],
        );
        if res.is_err() && env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
        }
        Ok::<(), jni::errors::Error>(())
    });
}

struct AndroidAudioTrackSink {
    scratch: Option<(GlobalRef, usize)>,
}

impl AndroidAudioTrackSink {
    fn new() -> Self {
        Self { scratch: None }
    }

    fn ensure_buffer(&mut self, env: &mut JNIEnv<'_>, needed: usize) -> SinkResult<GlobalRef> {
        if let Some((ref existing, capacity)) = self.scratch {
            if capacity >= needed {
                return Ok(existing.clone());
            }
        }
        let array = env
            .new_short_array(needed as i32)
            .map_err(|e| SinkError::OnWrite(format!("alloc pcm buffer failed: {e}")))?;
        let global = env
            .new_global_ref(array)
            .map_err(|e| SinkError::OnWrite(format!("global ref failed: {e}")))?;
        self.scratch = Some((global.clone(), needed));
        Ok(global)
    }
}

impl Sink for AndroidAudioTrackSink {
    fn start(&mut self) -> SinkResult<()> {
        let jvm = JVM
            .get()
            .ok_or_else(|| SinkError::NotConnected("JVM 未初始化".into()))?;
        let callback = current_callback()
            .ok_or_else(|| SinkError::NotConnected("未注册音频回调".into()))?;
        let mut env = jvm
            .attach_current_thread()
            .map_err(|e| SinkError::StateChange(format!("attach failed: {e}")))?;

        let ok = env
            .with_local_frame(8, |env| {
                let result = env.call_method(
                    callback.as_obj(),
                    "onSinkStart",
                    "(II)Z",
                    &[JValue::Int(SAMPLE_RATE_HZ), JValue::Int(CHANNELS)],
                );
                match result {
                    Ok(val) => Ok(val.z().unwrap_or(false)),
                    Err(err) => {
                        if env.exception_check().unwrap_or(false) {
                            let _ = env.exception_clear();
                        }
                        Err(err)
                    }
                }
            })
            .map_err(|e| SinkError::StateChange(format!("onSinkStart failed: {e}")))?;

        if ok {
            Ok(())
        } else {
            Err(SinkError::NotConnected("音频输出未就绪或已阻止外放".into()))
        }
    }

    fn stop(&mut self) -> SinkResult<()> {
        self.scratch = None;
        let Some(jvm) = JVM.get() else {
            return Ok(());
        };
        let Some(callback) = current_callback() else {
            return Ok(());
        };
        let Ok(mut env) = jvm.attach_current_thread() else {
            return Ok(());
        };

        let _ = env.with_local_frame(8, |env| {
            let res = env.call_method(callback.as_obj(), "onSinkStop", "()V", &[]);
            if res.is_err() && env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            Ok::<(), jni::errors::Error>(())
        });
        Ok(())
    }

    fn write(&mut self, packet: AudioPacket, converter: &mut Converter) -> SinkResult<()> {
        let samples = match packet {
            AudioPacket::Samples(samples) => samples,
            AudioPacket::Raw(_) => return Ok(()),
        };
        if samples.is_empty() {
            return Ok(());
        }
        let pcm: &[i16] = &converter.f64_to_s16(&samples);
        if pcm.is_empty() {
            return Ok(());
        }

        let jvm = JVM
            .get()
            .ok_or_else(|| SinkError::NotConnected("JVM 未初始化".into()))?;
        let callback = current_callback()
            .ok_or_else(|| SinkError::NotConnected("未注册音频回调".into()))?;
        let mut env = jvm
            .attach_current_thread()
            .map_err(|e| SinkError::OnWrite(format!("attach failed: {e}")))?;

        let buffer_ref = self.ensure_buffer(&mut env, pcm.len())?;

        let written = env
            .with_local_frame(8, |env| {
                let short_array: &JShortArray<'_> = buffer_ref.as_obj().into();
                env.set_short_array_region(short_array, 0, pcm)?;
                let result = env.call_method(
                    callback.as_obj(),
                    "onSinkWrite",
                    "([SI)I",
                    &[
                        JValue::Object(buffer_ref.as_obj()),
                        JValue::Int(pcm.len() as jint),
                    ],
                );
                match result {
                    Ok(val) => Ok(val.i().unwrap_or(-1)),
                    Err(err) => {
                        if env.exception_check().unwrap_or(false) {
                            let _ = env.exception_clear();
                        }
                        Err(err)
                    }
                }
            })
            .map_err(|e| SinkError::OnWrite(format!("onSinkWrite JNI error: {e}")))?;

        if written < 0 {
            Err(SinkError::OnWrite("AudioTrack 已停止".into()))
        } else {
            Ok(())
        }
    }
}

fn shutdown_active_engine() {
    let previous = ENGINE.lock().ok().and_then(|mut guard| guard.take());
    if let Some(active) = previous {
        active.player.stop();
        active.event_task.abort();
        active.session.shutdown();
    }
}

fn panic_payload_message(payload: Box<dyn std::any::Any + Send>) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "未知原生异常".to_string()
    }
}

fn connect_engine(credentials: Credentials, device_id: String) -> Result<String, String> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        connect_engine_inner(credentials, device_id)
    }))
    .unwrap_or_else(|payload| {
        let msg = panic_payload_message(payload);
        error!("Spotfurry librespot panic intercepted: {msg}");
        Err(format!("本机音频内核异常: {msg}"))
    })
}

fn connect_engine_inner(credentials: Credentials, device_id: String) -> Result<String, String> {
    let rt = runtime()?;
    shutdown_active_engine();

    let mut session_config = SessionConfig::default();
    session_config.client_id = KEYMASTER_CLIENT_ID.to_string();
    if !device_id.trim().is_empty() {
        session_config.device_id = device_id;
    }

    let cache = Cache::new(None::<PathBuf>, None::<PathBuf>, None::<PathBuf>, None)
        .map_err(|e| format!("初始化凭证缓存失败: {e}"))?
        .with_memory_credentials();

    // Session::new calls tokio::runtime::Handle::current(), so it MUST be created inside
    // an active Tokio runtime context (rt.block_on).
    let session = rt.block_on(async {
        let session = Session::new(session_config, Some(cache.clone()));
        session
            .connect(credentials, true)
            .await
            .map_err(|e| format!("连接 Spotify 失败: {e}"))?;

        // Wait briefly for Spotify AP's ProductInfo packet so non-Premium accounts are
        // rejected cleanly without calling the rate-limited /v1/me Web API.
        let mut account_type: Option<String> = None;
        for _ in 0..60 {
            if let Some(t) = session.get_user_attribute("type") {
                account_type = Some(t);
                break;
            }
            if session.is_invalid() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        if let Some(acct) = account_type {
            let trimmed = acct.trim();
            if !trimmed.eq_ignore_ascii_case("premium") {
                session.shutdown();
                return Err(format!("NON_PREMIUM:{trimmed}"));
            }
        }
        Ok::<Session, String>(session)
    })?;

    let reusable_json = cache
        .credentials()
        .map(|creds| {
            serde_json::to_string(&creds).map_err(|e| format!("序列化复用凭证失败: {e}"))
        })
        .transpose()?
        .unwrap_or_default();

    let _enter = rt.enter();
    let player_config = PlayerConfig {
        bitrate: Bitrate::Bitrate160,
        gapless: true,
        normalisation: false,
        position_update_interval: Some(Duration::from_millis(500)),
        ..PlayerConfig::default()
    };

    let _ = AudioFormat::S16;
    let player = Player::new(
        player_config,
        session.clone(),
        Box::new(NoOpVolume),
        move || Box::new(AndroidAudioTrackSink::new()),
    );

    let mut event_rx = player.get_player_event_channel();
    let event_task = rt.spawn(async move {
        while let Some(event) = event_rx.recv().await {
            match event {
                PlayerEvent::Loading {
                    track_id,
                    position_ms,
                    ..
                } => {
                    notify_player_event(
                        "LOADING",
                        &track_id.to_uri(),
                        "",
                        "",
                        position_ms as i64,
                        0,
                        "",
                    );
                }
                PlayerEvent::TrackChanged { audio_item } => {
                    let artist = audio_item.unique_fields.artists_display();
                    notify_player_event(
                        "TRACK",
                        &audio_item.uri,
                        &audio_item.name,
                        &artist,
                        0,
                        audio_item.duration_ms as i64,
                        "",
                    );
                }
                PlayerEvent::Playing {
                    track_id,
                    position_ms,
                    ..
                } => {
                    notify_player_event(
                        "PLAYING",
                        &track_id.to_uri(),
                        "",
                        "",
                        position_ms as i64,
                        0,
                        "",
                    );
                }
                PlayerEvent::Paused {
                    track_id,
                    position_ms,
                    ..
                } => {
                    notify_player_event(
                        "PAUSED",
                        &track_id.to_uri(),
                        "",
                        "",
                        position_ms as i64,
                        0,
                        "",
                    );
                }
                PlayerEvent::PositionChanged {
                    track_id,
                    position_ms,
                    ..
                }
                | PlayerEvent::PositionCorrection {
                    track_id,
                    position_ms,
                    ..
                }
                | PlayerEvent::Seeked {
                    track_id,
                    position_ms,
                    ..
                } => {
                    notify_player_event(
                        "POSITION",
                        &track_id.to_uri(),
                        "",
                        "",
                        position_ms as i64,
                        0,
                        "",
                    );
                }
                PlayerEvent::EndOfTrack { track_id, .. } => {
                    notify_player_event("ENDED", &track_id.to_uri(), "", "", 0, 0, "");
                }
                PlayerEvent::Stopped { track_id, .. } => {
                    notify_player_event("STOPPED", &track_id.to_uri(), "", "", 0, 0, "");
                }
                PlayerEvent::Unavailable { track_id, .. } => {
                    notify_player_event(
                        "UNAVAILABLE",
                        &track_id.to_uri(),
                        "",
                        "",
                        0,
                        0,
                        "当前曲目在账号下暂不可播放",
                    );
                }
                PlayerEvent::SessionDisconnected { .. } => {
                    notify_player_event("DISCONNECTED", "", "", "", 0, 0, "Spotify 会话已断开");
                }
                other => {
                    debug!("Ignoring librespot event: {other:?}");
                }
            }
        }
    });

    if let Ok(mut guard) = ENGINE.lock() {
        *guard = Some(ActiveEngine {
            session,
            player,
            event_task,
        });
    }

    info!("Spotfurry librespot session connected");
    Ok(reusable_json)
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_spotifynative_LibrespotBridge_nativeInit(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    callbacks: JObject<'_>,
) {
    android_logger::init_once(
        android_logger::Config::default()
            .with_max_level(log::LevelFilter::Info)
            .with_tag("SpotfurryLibrespot"),
    );

    if let Ok(vm) = env.get_java_vm() {
        let _ = JVM.set(vm);
    }
    match env.new_global_ref(callbacks) {
        Ok(global) => {
            if let Ok(mut guard) = CALLBACK.lock() {
                *guard = Some(global);
            }
        }
        Err(e) => error!("Failed to retain native callback reference: {e}"),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_spotifynative_LibrespotBridge_nativeConnectWithAccessToken(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    access_token: JString<'_>,
    device_id: JString<'_>,
) -> jstring {
    let token = match get_string(&mut env, access_token) {
        Ok(v) if !v.trim().is_empty() => v,
        Ok(_) => {
            throw_illegal_state(&mut env, "缺少访问令牌");
            return std::ptr::null_mut();
        }
        Err(msg) => {
            throw_illegal_state(&mut env, &msg);
            return std::ptr::null_mut();
        }
    };
    let dev = get_string(&mut env, device_id).unwrap_or_default();

    match connect_engine(Credentials::with_access_token(token), dev) {
        Ok(reusable) => match env.new_string(reusable) {
            Ok(s) => s.into_raw(),
            Err(_) => {
                throw_illegal_state(&mut env, "无法返回复用凭证");
                std::ptr::null_mut()
            }
        },
        Err(msg) => {
            warn!("nativeConnectWithAccessToken failed: {msg}");
            throw_illegal_state(&mut env, &msg);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_spotifynative_LibrespotBridge_nativeConnectWithCredentials(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    credentials_json: JString<'_>,
    device_id: JString<'_>,
) -> jstring {
    let raw = match get_string(&mut env, credentials_json) {
        Ok(v) if !v.trim().is_empty() => v,
        _ => {
            throw_illegal_state(&mut env, "缺少本机保存的 Spotify 凭证");
            return std::ptr::null_mut();
        }
    };
    let dev = get_string(&mut env, device_id).unwrap_or_default();
    let creds: Credentials = match serde_json::from_str(&raw) {
        Ok(c) => c,
        Err(_) => {
            throw_illegal_state(&mut env, "本机 Spotify 凭证格式无效，请重新扫码配对");
            return std::ptr::null_mut();
        }
    };

    match connect_engine(creds, dev) {
        Ok(reusable) => match env.new_string(reusable) {
            Ok(s) => s.into_raw(),
            Err(_) => {
                throw_illegal_state(&mut env, "无法返回更新后的凭证");
                std::ptr::null_mut()
            }
        },
        Err(msg) => {
            warn!("nativeConnectWithCredentials failed: {msg}");
            throw_illegal_state(&mut env, &msg);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_spotifynative_LibrespotBridge_nativeIsConnected(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    let connected = ENGINE
        .lock()
        .ok()
        .and_then(|guard| guard.as_ref().map(|e| !e.session.is_invalid()))
        .unwrap_or(false);
    if connected { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_spotifynative_LibrespotBridge_nativeLoadTrack(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    track_uri: JString<'_>,
    start_playing: jboolean,
    position_ms: jint,
) {
    let uri_str = match get_string(&mut env, track_uri) {
        Ok(v) => v,
        Err(msg) => {
            throw_illegal_state(&mut env, &msg);
            return;
        }
    };
    let uri = match SpotifyUri::from_uri(&uri_str) {
        Ok(u) => u,
        Err(_) => {
            throw_illegal_state(&mut env, "不支持的 Spotify 曲目 URI");
            return;
        }
    };

    let player = ENGINE
        .lock()
        .ok()
        .and_then(|guard| {
            guard
                .as_ref()
                .filter(|e| !e.session.is_invalid())
                .map(|e| e.player.clone())
        });

    match player {
        Some(p) => p.load(uri, start_playing == JNI_TRUE, position_ms.max(0) as u32),
        None => throw_illegal_state(&mut env, "本机 Spotify 会话未连接"),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_spotifynative_LibrespotBridge_nativePlay(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    if let Some(player) = ENGINE
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|e| e.player.clone()))
    {
        player.play();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_spotifynative_LibrespotBridge_nativePause(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    if let Some(player) = ENGINE
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|e| e.player.clone()))
    {
        player.pause();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_spotifynative_LibrespotBridge_nativeStop(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    if let Some(player) = ENGINE
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|e| e.player.clone()))
    {
        player.stop();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_spotifynative_LibrespotBridge_nativeSeek(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    position_ms: jint,
) {
    if let Some(player) = ENGINE
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|e| e.player.clone()))
    {
        player.seek(position_ms.max(0) as u32);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_spotifynative_LibrespotBridge_nativeDisconnect(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    shutdown_active_engine();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn connect_engine_initializes_session_and_tls_without_panicking_from_plain_thread() {
        // Exercises the exact non-Tokio entry path used by Android's nativeExecutor thread:
        // Session::new (Tokio handle) + HttpClient/rustls initialization (apresolver).
        let rt = runtime().expect("runtime");
        let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            rt.block_on(async {
                let mut config = SessionConfig::default();
                config.client_id = KEYMASTER_CLIENT_ID.to_string();
                let cache = Cache::new(None::<PathBuf>, None::<PathBuf>, None::<PathBuf>, None)
                    .expect("cache")
                    .with_memory_credentials();
                let session = Session::new(config, Some(cache));
                // Trigger lazy hyper_rustls HyperClient initialization through apresolver
                // (exact first network step of Session::connect) so any missing rustls
                // CryptoProvider or Tokio runtime panic is caught immediately in CI.
                let _ = tokio::time::timeout(
                    Duration::from_secs(2),
                    session.apresolver().resolve("accesspoint"),
                )
                .await;
            });
        }));
        assert!(
            res.is_ok(),
            "Session::new or rustls HttpClient panicked: {:?}",
            res.err().map(panic_payload_message)
        );
    }
}
