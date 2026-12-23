use std::{
    collections::VecDeque,
    path::PathBuf,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex, OnceLock,
    },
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
const DIAG_LOG_CAPACITY: usize = 48;
const DIAG_LINE_MAX_CHARS: usize = 160;
const UNAVAILABLE_DETAIL_MAX_CHARS: usize = 220;

struct ActiveEngine {
    session: Session,
    player: Arc<Player>,
    event_task: JoinHandle<()>,
}

struct SpotfurryLogger {
    inner: android_logger::AndroidLogger,
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct DiagLogEntry {
    epoch: u64,
    level: log::Level,
    line: String,
}

static JVM: OnceLock<JavaVM> = OnceLock::new();
static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static LOGGER: OnceLock<SpotfurryLogger> = OnceLock::new();
static CALLBACK: Mutex<Option<GlobalRef>> = Mutex::new(None);
static ENGINE: Mutex<Option<ActiveEngine>> = Mutex::new(None);
static CACHE_DIR: Mutex<Option<PathBuf>> = Mutex::new(None);
static DIAG_LOGS: Mutex<VecDeque<DiagLogEntry>> = Mutex::new(VecDeque::new());
static LOAD_EPOCH: AtomicU64 = AtomicU64::new(0);

fn truncate_chars(s: &str, max_chars: usize) -> String {
    if max_chars == 0 {
        return String::new();
    }
    let mut iter = s.chars();
    let prefix: String = iter.by_ref().take(max_chars).collect();
    if iter.next().is_none() {
        prefix
    } else if max_chars == 1 {
        "…".to_string()
    } else {
        let mut out: String = prefix.chars().take(max_chars - 1).collect();
        out.push('…');
        out
    }
}

fn normalize_single_line(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn short_log_target(target: &str) -> &str {
    target
        .rsplit("::")
        .find(|part| !part.is_empty())
        .unwrap_or(target)
}

fn should_capture_diag_target(target: &str) -> bool {
    let lower = target.to_ascii_lowercase();
    lower.starts_with("librespot") || lower.starts_with("spotfurry")
}

fn capture_diag_record(
    logs: &mut VecDeque<DiagLogEntry>,
    epoch: u64,
    record: &log::Record<'_>,
) {
    if record.level() > log::Level::Warn || !should_capture_diag_target(record.target()) {
        return;
    }
    let target = short_log_target(record.target());
    let raw = if target.is_empty() {
        format!("{}", record.args())
    } else {
        format!("{target}: {}", record.args())
    };
    let normalized = normalize_single_line(&raw);
    if normalized.is_empty() {
        return;
    }
    let truncated = truncate_chars(&normalized, DIAG_LINE_MAX_CHARS);
    while logs.len() >= DIAG_LOG_CAPACITY {
        logs.pop_front();
    }
    logs.push_back(DiagLogEntry {
        epoch,
        level: record.level(),
        line: truncated,
    });
}

impl log::Log for SpotfurryLogger {
    fn enabled(&self, metadata: &log::Metadata<'_>) -> bool {
        self.inner.enabled(metadata)
    }

    fn log(&self, record: &log::Record<'_>) {
        self.inner.log(record);
        if record.level() <= log::Level::Warn && should_capture_diag_target(record.target()) {
            if let Ok(mut guard) = DIAG_LOGS.try_lock() {
                capture_diag_record(&mut guard, LOAD_EPOCH.load(Ordering::Relaxed), record);
            }
        }
    }

    fn flush(&self) {
        self.inner.flush();
    }
}

fn init_logger() {
    let logger = LOGGER.get_or_init(|| SpotfurryLogger {
        inner: android_logger::AndroidLogger::new(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Info)
                .with_tag("SpotfurryLibrespot"),
        ),
    });
    if log::set_logger(logger).is_ok() {
        log::set_max_level(log::LevelFilter::Info);
    }
}

fn is_generic_skip_line(line: &str) -> bool {
    line.to_ascii_lowercase().contains("skipping to next track")
}

fn is_audio_key_line(line: &str) -> bool {
    line.to_ascii_lowercase().starts_with("audio_key:")
}

fn contains_isolated_token(haystack: &str, token: &str) -> bool {
    let bytes = haystack.as_bytes();
    let mut start = 0;
    while let Some(rel) = haystack[start..].find(token) {
        let idx = start + rel;
        let end = idx + token.len();
        let left_ok = idx == 0 || !bytes[idx - 1].is_ascii_alphanumeric();
        let right_ok = end == bytes.len() || !bytes[end].is_ascii_alphanumeric();
        if left_ok && right_ok {
            return true;
        }
        start = idx + 1;
    }
    false
}

fn select_diag_entries<'a>(
    logs: impl IntoIterator<Item = &'a DiagLogEntry>,
    epoch: u64,
) -> Vec<DiagLogEntry> {
    let mut current_epoch = Vec::new();
    let mut fallback = Vec::new();
    for entry in logs {
        if is_generic_skip_line(&entry.line) {
            continue;
        }
        if entry.epoch == epoch {
            current_epoch.push(entry.clone());
        }
        fallback.push(entry.clone());
    }
    if !current_epoch.is_empty() {
        current_epoch
    } else {
        let start = fallback.len().saturating_sub(2);
        fallback[start..].to_vec()
    }
}

fn collect_recent_diag_logs(epoch: u64) -> Vec<DiagLogEntry> {
    DIAG_LOGS
        .lock()
        .ok()
        .map(|guard| select_diag_entries(guard.iter(), epoch))
        .unwrap_or_default()
}

fn find_best_matching_entry<'a, F>(
    entries: &'a [DiagLogEntry],
    predicate: F,
) -> Option<&'a DiagLogEntry>
where
    F: Fn(&str) -> bool,
{
    let matches = |entry: &&DiagLogEntry| predicate(&entry.line.to_ascii_lowercase());

    entries
        .iter()
        .rev()
        .find(|e| e.level == log::Level::Error && is_audio_key_line(&e.line) && matches(e))
        .or_else(|| {
            entries
                .iter()
                .rev()
                .find(|e| e.level == log::Level::Error && matches(e))
        })
        .or_else(|| {
            entries
                .iter()
                .rev()
                .find(|e| is_audio_key_line(&e.line) && matches(e))
        })
        .or_else(|| entries.iter().rev().find(matches))
}

fn select_fallback_entry(entries: &[DiagLogEntry]) -> Option<&DiagLogEntry> {
    entries
        .iter()
        .rev()
        .find(|e| e.level == log::Level::Error && is_audio_key_line(&e.line))
        .or_else(|| entries.iter().rev().find(|e| e.level == log::Level::Error))
        .or_else(|| entries.last())
}

fn classify_unavailable_cause(entries: &[DiagLogEntry]) -> Option<(&'static str, &str)> {
    if let Some(matched) =
        find_best_matching_entry(entries, |lower| lower.contains("error audio key 0 1"))
    {
        return Some((
            "Spotify 服务端已对该账号关闭旧版 AudioKey (0 1)，librespot 无法解密",
            matched.line.as_str(),
        ));
    }

    if let Some(matched) =
        find_best_matching_entry(entries, |lower| lower.contains("error audio key 0 2"))
    {
        return Some((
            "Spotify AudioKey 请求限流 (0 2)，请稍后重试",
            matched.line.as_str(),
        ));
    }

    if let Some(matched) = find_best_matching_entry(entries, |lower| {
        lower.contains("audio key response timeout")
            || ((lower.contains("audio key") || lower.contains("unable to load key"))
                && (lower.contains("timeout") || lower.contains("timed out")))
    }) {
        return Some((
            "Spotify AudioKey 请求超时，请检查网络",
            matched.line.as_str(),
        ));
    }

    if let Some(matched) = find_best_matching_entry(entries, |lower| {
        lower.contains("error audio key")
            || lower.contains("audio key unavailable")
            || lower.contains("unable to load key")
            || lower.contains("audio key")
    }) {
        return Some(("Spotify 拒发 AudioKey", matched.line.as_str()));
    }

    if let Some(matched) = find_best_matching_entry(entries, |lower| {
        lower.contains("permissiondenied")
            || lower.contains("permission denied")
            || lower.contains("eacces")
    }) {
        return Some(("缓存目录无写权限", matched.line.as_str()));
    }

    if let Some(matched) = find_best_matching_entry(entries, |lower| {
        lower.contains("notwhitelisted")
            || lower.contains("not whitelisted")
            || lower.contains("blacklisted")
            || lower.contains("embargo")
            || lower.contains("track is unavailable")
    }) {
        return Some(("曲目在当前地区受限", matched.line.as_str()));
    }

    if let Some(matched) = find_best_matching_entry(entries, |lower| {
        lower.contains("bad_request")
            || lower.contains("login5")
            || lower.contains("login request")
            || lower.contains("invalid_credentials")
            || lower.contains("hash cash")
            || lower.contains("client token")
            || lower.contains("client_token")
            || lower.contains("login")
    }) {
        return Some(("Spotify login5 鉴权失败", matched.line.as_str()));
    }

    if let Some(matched) = find_best_matching_entry(entries, |lower| {
        contains_isolated_token(lower, "429")
            || lower.contains("too many requests")
            || lower.contains("rate limit")
    }) {
        return Some((
            "Spotify 请求过于频繁 (429)，请稍后重试",
            matched.line.as_str(),
        ));
    }

    if let Some(matched) = find_best_matching_entry(entries, |lower| {
        contains_isolated_token(lower, "403") || lower.contains("forbidden")
    }) {
        return Some(("Spotify 拒绝访问 (403)", matched.line.as_str()));
    }

    if let Some(matched) = find_best_matching_entry(entries, |lower| {
        lower.contains("timeout")
            || lower.contains("timed out")
            || lower.contains("deadline exceeded")
    }) {
        return Some((
            "Spotify 网络请求超时，请检查网络",
            matched.line.as_str(),
        ));
    }

    None
}

fn format_unavailable_detail(
    entries: &[DiagLogEntry],
    country: &str,
    account_type: Option<&str>,
) -> String {
    let filtered: Vec<DiagLogEntry> = entries
        .iter()
        .filter(|entry| !is_generic_skip_line(&entry.line))
        .filter_map(|entry| {
            let normalized = normalize_single_line(&entry.line);
            if normalized.is_empty() {
                None
            } else {
                Some(DiagLogEntry {
                    epoch: entry.epoch,
                    level: entry.level,
                    line: normalized,
                })
            }
        })
        .collect();

    let cc = {
        let trimmed = country.trim();
        if trimmed.is_empty() {
            "empty"
        } else {
            trimmed
        }
    };
    let ty = account_type
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("none");
    let tag = format!("[cc={cc} type={ty}]");

    let (prefix, snippet): (&str, Option<&str>) =
        if let Some((label, matched)) = classify_unavailable_cause(&filtered) {
            (label, Some(matched))
        } else if let Some(fallback) = select_fallback_entry(&filtered) {
            ("当前曲目在账号下暂不可播放", Some(fallback.line.as_str()))
        } else {
            ("当前曲目在账号下暂不可播放", None)
        };

    match snippet {
        Some(raw) => {
            let overhead = prefix.chars().count() + 2 + 1 + tag.chars().count();
            let budget = UNAVAILABLE_DETAIL_MAX_CHARS.saturating_sub(overhead);
            if budget >= 8 {
                let clipped = truncate_chars(raw, budget);
                format!("{prefix}: {clipped} {tag}")
            } else {
                truncate_chars(&format!("{prefix} {tag}"), UNAVAILABLE_DETAIL_MAX_CHARS)
            }
        }
        None => truncate_chars(&format!("{prefix} {tag}"), UNAVAILABLE_DETAIL_MAX_CHARS),
    }
}

fn store_cache_dir(raw: &str) {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return;
    }
    let path = PathBuf::from(trimmed);
    if let Err(e) = std::fs::create_dir_all(&path) {
        warn!("Failed to create native cacheDir {}: {e}", path.display());
    }
    if let Ok(mut guard) = CACHE_DIR.lock() {
        *guard = Some(path);
    }
}

fn build_session_config(device_id: &str, cache_dir: Option<PathBuf>) -> SessionConfig {
    let mut session_config = SessionConfig::default();
    session_config.client_id = KEYMASTER_CLIENT_ID.to_string();
    if !device_id.trim().is_empty() {
        session_config.device_id = device_id.to_string();
    }
    if let Some(dir) = cache_dir.filter(|p| !p.as_os_str().is_empty()) {
        if let Err(e) = std::fs::create_dir_all(&dir) {
            warn!("Failed to ensure librespot tmp_dir {}: {e}", dir.display());
        }
        session_config.tmp_dir = dir;
    }
    session_config
}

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

    let cache_dir = CACHE_DIR.lock().ok().and_then(|guard| guard.clone());
    let session_config = build_session_config(&device_id, cache_dir);
    info!(
        "Connecting librespot session (tmp_dir={})",
        session_config.tmp_dir.display()
    );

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

        // Wait briefly for Spotify AP's ProductInfo and CountryCode packets so non-Premium
        // accounts are rejected cleanly and country-based availability checks have a
        // populated country code before the first Player::load.
        let mut account_type: Option<String> = None;
        for _ in 0..60 {
            if account_type.is_none() {
                account_type = session.get_user_attribute("type");
            }
            if let Some(ref acct) = account_type {
                if !acct.trim().eq_ignore_ascii_case("premium") {
                    break;
                }
                if !session.country().trim().is_empty() {
                    break;
                }
            }
            if session.is_invalid() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        if account_type.is_none() {
            account_type = session.get_user_attribute("type");
        }
        if let Some(acct) = account_type {
            let trimmed = acct.trim();
            if !trimmed.eq_ignore_ascii_case("premium") {
                session.shutdown();
                return Err(format!("NON_PREMIUM:{trimmed}"));
            }
        }
        info!(
            "Spotfurry session metadata ready (country={}, type={:?})",
            session.country(),
            session.get_user_attribute("type")
        );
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

    let event_session = session.clone();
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
                    let epoch = LOAD_EPOCH.load(Ordering::Acquire);
                    let entries = collect_recent_diag_logs(epoch);
                    let country = event_session.country();
                    let account_type = event_session.get_user_attribute("type");
                    let detail =
                        format_unavailable_detail(&entries, &country, account_type.as_deref());
                    info!("Track unavailable ({}): {detail}", track_id.to_uri());
                    notify_player_event(
                        "UNAVAILABLE",
                        &track_id.to_uri(),
                        "",
                        "",
                        0,
                        0,
                        &detail,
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
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    callbacks: JObject<'_>,
    cache_dir: JString<'_>,
) {
    init_logger();

    if !cache_dir.is_null() {
        match get_string(&mut env, cache_dir) {
            Ok(dir) => store_cache_dir(&dir),
            Err(msg) => warn!("Failed to read cacheDir in nativeInit: {msg}"),
        }
    }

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
        Some(p) => {
            LOAD_EPOCH.fetch_add(1, Ordering::AcqRel);
            p.load(uri, start_playing == JNI_TRUE, position_ms.max(0) as u32);
        }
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
    fn connect_engine_initializes_session_tmp_dir_and_tls_without_panicking_from_plain_thread() {
        // Exercises the exact non-Tokio entry path used by Android's nativeExecutor thread:
        // build_session_config(tmp_dir) + Session::new (Tokio handle) + HttpClient/rustls
        // initialization (apresolver).
        let test_tmp_dir = std::env::temp_dir().join(format!(
            "spotfurry_librespot_test_{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&test_tmp_dir);

        let rt = runtime().expect("runtime");
        let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            rt.block_on(async {
                let config =
                    build_session_config("wear-test-device", Some(test_tmp_dir.clone()));
                assert_eq!(config.client_id, KEYMASTER_CLIENT_ID);
                assert_eq!(config.device_id, "wear-test-device");
                assert_eq!(config.tmp_dir, test_tmp_dir);
                assert!(
                    test_tmp_dir.is_dir(),
                    "build_session_config should create configured tmp_dir"
                );

                let cache = Cache::new(None::<PathBuf>, None::<PathBuf>, None::<PathBuf>, None)
                    .expect("cache")
                    .with_memory_credentials();
                let session = Session::new(config, Some(cache));
                assert_eq!(session.config().tmp_dir, test_tmp_dir);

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

        let _ = std::fs::remove_dir_all(&test_tmp_dir);
        assert!(
            res.is_ok(),
            "Session::new or rustls HttpClient panicked: {:?}",
            res.err().map(panic_payload_message)
        );
    }

    fn diag_entry(epoch: u64, level: log::Level, line: &str) -> DiagLogEntry {
        DiagLogEntry {
            epoch,
            level,
            line: line.to_string(),
        }
    }

    #[test]
    fn symphonia_warn_flood_does_not_evict_audio_key_error() {
        let mut logs = VecDeque::new();
        let epoch = 7;

        let audio_key_record = log::Record::builder()
            .level(log::Level::Error)
            .target("librespot_core::audio_key")
            .args(format_args!("error audio key 0 1"))
            .build();
        capture_diag_record(&mut logs, epoch, &audio_key_record);

        let load_key_warn = log::Record::builder()
            .level(log::Level::Warn)
            .target("librespot_playback::player")
            .args(format_args!(
                "Unable to load key, continuing without decryption: audio key error"
            ))
            .build();
        capture_diag_record(&mut logs, epoch, &load_key_warn);

        for i in 0..500 {
            let offset = i * 5178;
            capture_diag_record(
                &mut logs,
                epoch,
                &log::Record::builder()
                    .level(log::Level::Warn)
                    .target("symphonia_bundle_mp3::demuxer")
                    .args(format_args!("skipping junk at {offset} bytes"))
                    .build(),
            );
        }

        let player_eof_record = log::Record::builder()
            .level(log::Level::Error)
            .target("librespot_playback::player")
            .args(format_args!(
                "Unable to read audio file: Symphonia Decoder Error: end of stream"
            ))
            .build();
        capture_diag_record(&mut logs, epoch, &player_eof_record);

        let skip_record = log::Record::builder()
            .level(log::Level::Warn)
            .target("librespot_playback::player")
            .args(format_args!("Skipping to next track, unable to load track"))
            .build();
        capture_diag_record(&mut logs, epoch, &skip_record);

        assert_eq!(logs.len(), 4);
        assert!(logs.iter().all(|e| !e.line.contains("demuxer")));
        assert!(logs
            .iter()
            .any(|e| e.line == "audio_key: error audio key 0 1"));

        let selected = select_diag_entries(logs.iter(), epoch);
        let detail = format_unavailable_detail(&selected, "NG", Some("premium"));
        assert!(detail.starts_with(
            "Spotify 服务端已对该账号关闭旧版 AudioKey (0 1)，librespot 无法解密: "
        ));
        assert!(detail.contains("audio_key: error audio key 0 1"));
        assert!(!detail.contains("Symphonia"));
        assert!(detail.ends_with("[cc=NG type=premium]"));
        assert!(detail.chars().count() <= UNAVAILABLE_DETAIL_MAX_CHARS);
    }

    #[test]
    fn format_unavailable_detail_distinguishes_audio_key_causes() {
        let code_1_detail = format_unavailable_detail(
            &[
                diag_entry(1, log::Level::Error, "audio_key: error audio key 0 1"),
                diag_entry(
                    1,
                    log::Level::Warn,
                    "player: Unable to load key, continuing without decryption: timeout",
                ),
                diag_entry(
                    1,
                    log::Level::Error,
                    "player: Unable to read audio file: end of stream",
                ),
                diag_entry(
                    1,
                    log::Level::Warn,
                    "player: Skipping to next track, unable to load track",
                ),
            ],
            "US",
            Some("premium"),
        );
        assert!(code_1_detail.starts_with(
            "Spotify 服务端已对该账号关闭旧版 AudioKey (0 1)，librespot 无法解密: "
        ));
        assert!(code_1_detail.contains("audio_key: error audio key 0 1"));
        assert!(code_1_detail.ends_with("[cc=US type=premium]"));
        assert!(code_1_detail.chars().count() <= UNAVAILABLE_DETAIL_MAX_CHARS);

        let code_2_detail = format_unavailable_detail(
            &[
                diag_entry(2, log::Level::Error, "audio_key: error audio key 0 2"),
                diag_entry(
                    2,
                    log::Level::Warn,
                    "audio_key: Audio key rate-limited (0 2), retrying once after 600ms",
                ),
                diag_entry(2, log::Level::Error, "audio_key: error audio key 0 2"),
                diag_entry(
                    2,
                    log::Level::Error,
                    "player: Audio key unavailable for encrypted track: audio key error",
                ),
            ],
            "JP",
            Some("premium"),
        );
        assert!(code_2_detail.starts_with("Spotify AudioKey 请求限流 (0 2)，请稍后重试: "));
        assert!(code_2_detail.contains("audio_key: error audio key 0 2"));
        assert!(!code_2_detail.contains("retrying once"));
        assert!(code_2_detail.ends_with("[cc=JP type=premium]"));
        assert!(code_2_detail.chars().count() <= UNAVAILABLE_DETAIL_MAX_CHARS);

        let timeout_detail = format_unavailable_detail(
            &[
                diag_entry(3, log::Level::Error, "audio_key: Audio key response timeout"),
                diag_entry(
                    3,
                    log::Level::Error,
                    "player: Audio key unavailable for encrypted track: audio key response timeout",
                ),
            ],
            "DE",
            Some("premium"),
        );
        assert!(timeout_detail.starts_with("Spotify AudioKey 请求超时，请检查网络: "));
        assert!(timeout_detail.contains("audio_key: Audio key response timeout"));
        assert!(timeout_detail.ends_with("[cc=DE type=premium]"));
        assert!(timeout_detail.chars().count() <= UNAVAILABLE_DETAIL_MAX_CHARS);

        let unavailable_detail = format_unavailable_detail(
            &[diag_entry(
                4,
                log::Level::Error,
                "player: Audio key unavailable for encrypted track: other end of channel disconnected",
            )],
            "NG",
            Some("premium"),
        );
        assert!(unavailable_detail.starts_with("Spotify 拒发 AudioKey: "));
        assert!(unavailable_detail.contains("Audio key unavailable for encrypted track"));
        assert!(unavailable_detail.ends_with("[cc=NG type=premium]"));
        assert!(unavailable_detail.chars().count() <= UNAVAILABLE_DETAIL_MAX_CHARS);
    }

    #[test]
    fn format_unavailable_detail_classifies_known_causes_and_bounds_length() {
        let perm_detail = format_unavailable_detail(
            &[diag_entry(
                1,
                log::Level::Error,
                "player: Unable to load encrypted file: Os { code: 13, kind: PermissionDenied }",
            )],
            "JP",
            Some("premium"),
        );
        assert!(perm_detail.starts_with("缓存目录无写权限: "));
        assert!(perm_detail.ends_with("[cc=JP type=premium]"));

        let region_detail = format_unavailable_detail(
            &[diag_entry(
                1,
                log::Level::Warn,
                "player: Track is unavailable: NotWhitelisted",
            )],
            "",
            None,
        );
        assert!(region_detail.starts_with("曲目在当前地区受限: "));
        assert!(region_detail.ends_with("[cc=empty type=none]"));

        let login5_bad_req = format_unavailable_detail(
            &[diag_entry(
                1,
                log::Level::Error,
                "login5: Login request was denied: BAD_REQUEST",
            )],
            "US",
            Some("premium"),
        );
        assert!(login5_bad_req.starts_with("Spotify login5 鉴权失败: "));

        let client_token_err = format_unavailable_detail(
            &[diag_entry(
                1,
                log::Level::Error,
                "spclient: Failed to fetch client token",
            )],
            "SG",
            Some("premium"),
        );
        assert!(client_token_err.starts_with("Spotify login5 鉴权失败: "));

        let rate_limit_429 = format_unavailable_detail(
            &[diag_entry(
                1,
                log::Level::Error,
                "fetch: CDN returned HTTP 429 Too Many Requests",
            )],
            "US",
            Some("premium"),
        );
        assert!(rate_limit_429.starts_with("Spotify 请求过于频繁 (429)，请稍后重试: "));

        let forbidden_403 = format_unavailable_detail(
            &[diag_entry(
                1,
                log::Level::Error,
                "fetch: CDN returned status 403",
            )],
            "US",
            Some("premium"),
        );
        assert!(forbidden_403.starts_with("Spotify 拒绝访问 (403): "));

        let net_timeout = format_unavailable_detail(
            &[diag_entry(
                1,
                log::Level::Error,
                "fetch: wait timeout exceeded while reading chunk",
            )],
            "US",
            Some("premium"),
        );
        assert!(net_timeout.starts_with("Spotify 网络请求超时，请检查网络: "));

        // Numbers containing 403/429 inside larger digits must not false-match, and fallback
        // must prefer ERROR over trailing WARN.
        let fallback_error_over_warn = format_unavailable_detail(
            &[
                diag_entry(1, log::Level::Error, "fetch: unexpected chunk size 4032"),
                diag_entry(
                    1,
                    log::Level::Warn,
                    "player: Unable to get normalisation data, continuing with defaults.",
                ),
            ],
            "US",
            Some("premium"),
        );
        assert!(fallback_error_over_warn.starts_with("当前曲目在账号下暂不可播放: "));
        assert!(fallback_error_over_warn.contains("unexpected chunk size 4032"));

        let long_raw = format!(
            "player: Unable to load audio item: {}",
            "很长错误信息x".repeat(40)
        );
        let bounded = format_unavailable_detail(
            &[diag_entry(1, log::Level::Error, &long_raw)],
            "US",
            Some("premium"),
        );
        assert!(bounded.chars().count() <= UNAVAILABLE_DETAIL_MAX_CHARS);
        assert!(bounded.ends_with("[cc=US type=premium]"));

        let empty_detail = format_unavailable_detail(&[], "", None);
        assert_eq!(empty_detail, "当前曲目在账号下暂不可播放 [cc=empty type=none]");
    }

    #[test]
    fn select_diag_entries_prefers_current_epoch_and_falls_back_to_latest_two() {
        let logs = vec![
            diag_entry(1, log::Level::Warn, "spclient: first old warning"),
            diag_entry(2, log::Level::Error, "audio_key: second old error"),
            diag_entry(3, log::Level::Error, "fetch: third old error"),
            diag_entry(
                4,
                log::Level::Warn,
                "player: Skipping to next track, unable to load track",
            ),
        ];

        // Epoch 4 only has the generic skip line -> fall back to latest 2 non-skip entries.
        let fallback = select_diag_entries(logs.iter(), 4);
        assert_eq!(
            fallback,
            vec![
                diag_entry(2, log::Level::Error, "audio_key: second old error"),
                diag_entry(3, log::Level::Error, "fetch: third old error"),
            ]
        );

        // Epoch 2 has a direct match -> return only epoch 2 entries.
        let matched = select_diag_entries(logs.iter(), 2);
        assert_eq!(
            matched,
            vec![diag_entry(
                2,
                log::Level::Error,
                "audio_key: second old error"
            )]
        );
    }

    #[test]
    fn short_log_target_and_truncate_chars_handle_utf8_safely() {
        assert!(should_capture_diag_target("librespot_core::audio_key"));
        assert!(should_capture_diag_target("spotfurry_librespot"));
        assert!(!should_capture_diag_target("symphonia_bundle_mp3::demuxer"));
        assert!(!should_capture_diag_target("hyper_util::client"));
        assert_eq!(short_log_target("librespot_core::audio_key"), "audio_key");
        assert_eq!(short_log_target("spotfurry_librespot"), "spotfurry_librespot");
        assert_eq!(truncate_chars("你好世界abc", 4), "你好世…");
        assert_eq!(truncate_chars("你好世界", 4), "你好世界");
        assert_eq!(truncate_chars("abc", 0), "");
    }
}
