pub mod crypto;
pub mod lifted;

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jbyteArray, jlong, jstring};
use jni::JNIEnv;
use p256::ecdsa::SigningKey;
use p256::pkcs8::{EncodePrivateKey, LineEnding};
use rand_core::OsRng;

pub const SPOTIFY_CLIENT_ID: &str = "65b708073fc0480ea92a077233ca87bd";
pub const PLAYPLAY_VERSION: u64 = 5;
pub const PLAYPLAY_TOKEN: [u8; 16] = [
    0x02, 0x5E, 0xE5, 0x0F, 0x4D, 0x14, 0x89, 0xD0, 0x24, 0x01, 0x28, 0x6D, 0xF8, 0x3F, 0x03, 0x32,
];
pub const SPOTIFY_AUDIO_IV: [u8; 16] = [
    0x72, 0xE0, 0x67, 0xFB, 0xDD, 0xCB, 0xCF, 0x77, 0xEB, 0xE8, 0xBC, 0x64, 0x3F, 0x63, 0x0D, 0x93,
];
pub const SPOTIFY_OGG_HEADER_SIZE: usize = 0xA7;

#[derive(Debug, thiserror::Error)]
pub enum PlayPlayError {
    #[error("vm error: {0}")]
    Vm(String),
    #[error("crypto error: {0}")]
    Crypto(String),
}

pub type Result<T> = std::result::Result<T, PlayPlayError>;

fn throw_runtime(env: &mut JNIEnv, message: &str) {
    let _ = env.throw_new("java/lang/IllegalStateException", message);
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_playplay_PlayPlayNative_nativeExtractAudioKey(
    mut env: JNIEnv,
    _class: JClass,
    obfuscated_key: JByteArray,
) -> jbyteArray {
    let bytes = match env.convert_byte_array(&obfuscated_key) {
        Ok(b) => b,
        Err(e) => {
            throw_runtime(&mut env, &format!("read obfuscated key failed: {e}"));
            return std::ptr::null_mut();
        }
    };
    if bytes.len() != 16 {
        throw_runtime(
            &mut env,
            &format!("obfuscated key must be 16 bytes, got {}", bytes.len()),
        );
        return std::ptr::null_mut();
    }
    let mut obf = [0u8; 16];
    obf.copy_from_slice(&bytes);

    let key = match lifted::extract_audio_key_cached(&obf) {
        Ok(k) => k,
        Err(e) => {
            throw_runtime(&mut env, &format!("playplay key extraction failed: {e}"));
            return std::ptr::null_mut();
        }
    };

    match env.byte_array_from_slice(&key) {
        Ok(arr) => arr.into_raw(),
        Err(e) => {
            throw_runtime(&mut env, &format!("allocate key array failed: {e}"));
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_playplay_PlayPlayNative_nativeDecryptRange(
    mut env: JNIEnv,
    _class: JClass,
    audio_key: JByteArray,
    file_offset: jlong,
    encrypted: JByteArray,
) -> jbyteArray {
    if file_offset < 0 {
        throw_runtime(&mut env, "file_offset must be non-negative");
        return std::ptr::null_mut();
    }
    let key_vec = match env.convert_byte_array(&audio_key) {
        Ok(b) => b,
        Err(e) => {
            throw_runtime(&mut env, &format!("read audio key failed: {e}"));
            return std::ptr::null_mut();
        }
    };
    if key_vec.len() != 16 {
        throw_runtime(&mut env, "audio key must be 16 bytes");
        return std::ptr::null_mut();
    }
    let mut key = [0u8; 16];
    key.copy_from_slice(&key_vec);

    let input = match env.convert_byte_array(&encrypted) {
        Ok(b) => b,
        Err(e) => {
            throw_runtime(&mut env, &format!("read encrypted bytes failed: {e}"));
            return std::ptr::null_mut();
        }
    };

    let out = crypto::decrypt_aes128_ctr_range(&key, file_offset as u64, &input);
    match env.byte_array_from_slice(&out) {
        Ok(arr) => arr.into_raw(),
        Err(e) => {
            throw_runtime(&mut env, &format!("allocate decrypted array failed: {e}"));
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_playplay_PlayPlayNative_nativeGenerateEs256Pem(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let key = SigningKey::random(&mut OsRng);
    let pem = match key.to_pkcs8_pem(LineEnding::LF) {
        Ok(p) => p,
        Err(e) => {
            throw_runtime(&mut env, &format!("encode ES256 PEM failed: {e}"));
            return std::ptr::null_mut();
        }
    };
    match env.new_string(pem.as_str()) {
        Ok(s) => s.into_raw(),
        Err(e) => {
            throw_runtime(&mut env, &format!("allocate PEM string failed: {e}"));
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_weifurry_spotfurry_playplay_PlayPlayNative_nativeMakeDpopJwt(
    mut env: JNIEnv,
    _class: JClass,
    pem: JString,
    htm: JString,
    htu: JString,
    nonce: JString,
) -> jstring {
    let pem_str: String = match env.get_string(&pem) {
        Ok(s) => s.into(),
        Err(e) => {
            throw_runtime(&mut env, &format!("read pem failed: {e}"));
            return std::ptr::null_mut();
        }
    };
    let htm_str: String = match env.get_string(&htm) {
        Ok(s) => s.into(),
        Err(e) => {
            throw_runtime(&mut env, &format!("read htm failed: {e}"));
            return std::ptr::null_mut();
        }
    };
    let htu_str: String = match env.get_string(&htu) {
        Ok(s) => s.into(),
        Err(e) => {
            throw_runtime(&mut env, &format!("read htu failed: {e}"));
            return std::ptr::null_mut();
        }
    };
    let nonce_opt: Option<String> = if nonce.is_null() {
        None
    } else {
        match env.get_string(&nonce) {
            Ok(s) => {
                let value: String = s.into();
                if value.is_empty() {
                    None
                } else {
                    Some(value)
                }
            }
            Err(_) => None,
        }
    };

    let jwt = match crypto::make_dpop_jwt(&pem_str, &htm_str, &htu_str, nonce_opt.as_deref()) {
        Ok(j) => j,
        Err(e) => {
            throw_runtime(&mut env, &format!("make DPoP JWT failed: {e}"));
            return std::ptr::null_mut();
        }
    };
    match env.new_string(jwt) {
        Ok(s) => s.into_raw(),
        Err(e) => {
            throw_runtime(&mut env, &format!("allocate JWT string failed: {e}"));
            std::ptr::null_mut()
        }
    }
}
