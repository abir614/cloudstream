#![allow(unused_variables, dead_code)]

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jstring};
use jni::EnvUnowned;

use crate::security::ssrf::validate_url_safety;

macro_rules! with_jni_env {
    ($unowned_env:ident, $env:ident, $body:block) => {
        $unowned_env
            .with_env(|$env| -> jni::errors::Result<_> { Ok((|| $body)()) })
            .resolve::<jni::errors::LogErrorAndDefault>()
    };
}

/// JNI bridge to validate URL safety against SSRF and private network access.
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_validateUrlSafety(
    mut env: EnvUnowned,
    _class: JClass,
    url_input: JString,
) -> jboolean {
    with_jni_env!(env, env, {
        if url_input.is_null() {
            return false;
        }
        let url_str: String = match url_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };

        let safe_res = std::panic::catch_unwind(|| validate_url_safety(&url_str));

        match safe_res {
            Ok(Ok(_)) => true,
            _ => false,
        }
    })
}

/// Get native core version and architecture
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_getCoreInfo(
    mut env: EnvUnowned,
    _class: JClass,
) -> jstring {
    with_jni_env!(env, env, {
        let arch = if cfg!(target_arch = "aarch64") {
            "ARMv8 (aarch64)"
        } else if cfg!(target_arch = "arm") {
            "ARMv7 (armeabi-v7a)"
        } else if cfg!(target_arch = "x86_64") {
            "x86_64"
        } else {
            "Unknown"
        };

        let info = format!("CloudStream-Core-Rust v0.1.0 [{}]", arch);
        match env.new_string(info) {
            Ok(js) => js.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// JNI bridge to generate a cryptographically secure 256-bit ephemeral session nonce
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_generateSessionNonce(
    mut env: EnvUnowned,
    _class: JClass,
) -> jstring {
    with_jni_env!(env, env, {
        let safe_res =
            std::panic::catch_unwind(|| crate::security::apk_verifier::generate_session_nonce());
        let nonce = match safe_res {
            Ok(Ok(n)) => n,
            _ => return std::ptr::null_mut(),
        };
        match env.new_string(nonce) {
            Ok(js) => js.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// JNI bridge to perform Z+ Zero-Trust End-to-End identity verification on an APK file
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_verifyApkIdentity(
    mut env: EnvUnowned,
    _class: JClass,
    apk_path_input: JString,
    session_nonce_input: JString,
    expected_pkg_input: JString,
    actual_pkg_input: JString,
    expected_cert_input: JString,
    actual_cert_input: JString,
    installed_version_code: jni::sys::jlong,
    apk_version_code: jni::sys::jlong,
    repo_header_hex_input: JString,
) -> jstring {
    with_jni_env!(env, env, {
        let apk_path: String = match apk_path_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return std::ptr::null_mut(),
        };
        let session_nonce: String = match session_nonce_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return std::ptr::null_mut(),
        };
        let expected_pkg: String = match expected_pkg_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return std::ptr::null_mut(),
        };
        let actual_pkg: String = match actual_pkg_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return std::ptr::null_mut(),
        };
        let expected_cert: String = match expected_cert_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return std::ptr::null_mut(),
        };
        let actual_cert: String = match actual_cert_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return std::ptr::null_mut(),
        };
        let repo_header_hex: Option<String> = if !repo_header_hex_input.is_null() {
            match repo_header_hex_input.mutf8_chars(env) {
                Ok(s) => {
                    let str_val: String = s.into();
                    if str_val.trim().is_empty() {
                        None
                    } else {
                        Some(str_val)
                    }
                }
                Err(_) => None,
            }
        } else {
            None
        };

        let safe_res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            crate::security::apk_verifier::verify_apk_identity(
                &apk_path,
                &session_nonce,
                &expected_pkg,
                &actual_pkg,
                &expected_cert,
                &actual_cert,
                installed_version_code,
                apk_version_code,
                repo_header_hex.as_deref(),
            )
        }));

        let result = match safe_res {
            Ok(res) => res,
            Err(_) => crate::security::apk_verifier::ApkVerificationResult {
                is_valid: false,
                package_name: String::new(),
                file_sha256: String::new(),
                attestation_token: String::new(),
                error_message: Some("Panic trapped in native APK identity verifier".to_string()),
            },
        };

        let json_output = serde_json::to_string(&result).unwrap_or_else(|_| {
            "{\"is_valid\":false,\"error_message\":\"Serialization error\"}".to_string()
        });
        match env.new_string(json_output) {
            Ok(js) => js.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// JNI bridge to verify an attestation token
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_verifyAttestationToken(
    mut env: EnvUnowned,
    _class: JClass,
    session_nonce_input: JString,
    token_input: JString,
    file_hash_input: JString,
    pkg_name_input: JString,
    cert_fingerprint_input: JString,
    version_code: jni::sys::jlong,
) -> jboolean {
    with_jni_env!(env, env, {
        let session_nonce: String = match session_nonce_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let token: String = match token_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let file_hash: String = match file_hash_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let pkg_name: String = match pkg_name_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let cert_fingerprint: String = match cert_fingerprint_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };

        let safe_res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            crate::security::apk_verifier::verify_attestation_token(
                &session_nonce,
                &token,
                &file_hash,
                &pkg_name,
                &cert_fingerprint,
                version_code,
            )
        }));

        match safe_res {
            Ok(true) => true,
            _ => false,
        }
    })
}

/// JNI bridge to run a capability-gated WebAssembly extension in native Rust.
/// Returns a JSON string with format:
/// {"success": bool, "logs": [String], "error": String?}
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeRunWasmExtension(
    mut env: EnvUnowned,
    _class: JClass,
    wasm_bytes_input: JByteArray,
    initial_fuel: jni::sys::jlong,
    max_memory_bytes: jni::sys::jlong,
) -> jstring {
    with_jni_env!(env, env, {
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            #[cfg(feature = "wasm-sandbox")]
            {
                let bytes: Vec<u8> = match env.convert_byte_array(&wasm_bytes_input) {
                    Ok(b) => b,
                    Err(e) => {
                        let res = serde_json::json!({
                            "success": false,
                            "logs": Vec::<String>::new(),
                            "error": format!("JNI convert_byte_array failed: {}", e)
                        });
                        return match env.new_string(res.to_string()) {
                            Ok(js) => js.into_raw(),
                            Err(_) => std::ptr::null_mut(),
                        };
                    }
                };

                let sandbox = match crate::sandbox::wasm::WasmSandbox::new() {
                    Ok(s) => s,
                    Err(e) => {
                        let res = serde_json::json!({
                            "success": false,
                            "logs": Vec::<String>::new(),
                            "error": format!("WasmSandbox initialization failed: {}", e)
                        });
                        return match env.new_string(res.to_string()) {
                            Ok(js) => js.into_raw(),
                            Err(_) => std::ptr::null_mut(),
                        };
                    }
                };

                let fuel = if initial_fuel <= 0 {
                    500_000
                } else {
                    initial_fuel as u64
                };
                let max_mem = if max_memory_bytes <= 0 {
                    16 * 1024 * 1024
                } else {
                    max_memory_bytes as usize
                };

                let res = match sandbox.run_extension(&bytes, fuel, max_mem) {
                    Ok(logs) => serde_json::json!({
                        "success": true,
                        "logs": logs,
                        "error": null
                    }),
                    Err(e) => serde_json::json!({
                        "success": false,
                        "logs": Vec::<String>::new(),
                        "error": e.to_string()
                    }),
                };

                match env.new_string(res.to_string()) {
                    Ok(js) => js.into_raw(),
                    Err(_) => std::ptr::null_mut(),
                }
            }

            #[cfg(not(feature = "wasm-sandbox"))]
            {
                let _ = (&env, &wasm_bytes_input, initial_fuel, max_memory_bytes);
                let res = serde_json::json!({
                    "success": false,
                    "logs": Vec::<String>::new(),
                    "error": "WASM sandbox runtime is disabled in this lean build"
                });
                match env.new_string(res.to_string()) {
                    Ok(js) => js.into_raw(),
                    Err(_) => std::ptr::null_mut(),
                }
            }
        }));

        match result {
            Ok(ptr) => ptr,
            Err(_) => std::ptr::null_mut(),
        }
    })
}

/// JNI bridge to verify an offline Ed25519 signature on an update manifest or artifact
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeVerifyEd25519(
    mut env: EnvUnowned,
    _class: JClass,
    manifest_input: JString,
    signature_hex_input: JString,
    public_key_hex_input: JString,
) -> jboolean {
    with_jni_env!(env, env, {
        if manifest_input.is_null()
            || signature_hex_input.is_null()
            || public_key_hex_input.is_null()
        {
            return false;
        }
        let manifest: String = match manifest_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let signature_hex: String = match signature_hex_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let public_key_hex: String = match public_key_hex_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };

        let safe_res = std::panic::catch_unwind(|| {
            crate::crypto::ed25519::verify_manifest_signature(
                &manifest,
                &signature_hex,
                &public_key_hex,
            )
        });

        match safe_res {
            Ok(true) => true,
            _ => false,
        }
    })
}

/// JNI bridge to encrypt backup bytes with user passphrase using Argon2id + ChaCha20-Poly1305
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeEncryptBackup(
    mut env: EnvUnowned,
    _class: JClass,
    data_input: jni::objects::JByteArray,
    passphrase_input: JString,
) -> jni::sys::jbyteArray {
    with_jni_env!(env, env, {
        if data_input.is_null() || passphrase_input.is_null() {
            return std::ptr::null_mut();
        }
        let data = match env.convert_byte_array(&data_input) {
            Ok(b) => b,
            Err(_) => return std::ptr::null_mut(),
        };
        let passphrase: String = match passphrase_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return std::ptr::null_mut(),
        };

        let safe_res = std::panic::catch_unwind(|| {
            crate::crypto::backup_cipher::encrypt_backup_payload(&data, &passphrase)
        });

        match safe_res {
            Ok(Ok(encrypted)) => match env.byte_array_from_slice(&encrypted) {
                Ok(arr) => arr.into_raw(),
                Err(_) => std::ptr::null_mut(),
            },
            _ => std::ptr::null_mut(),
        }
    })
}

/// JNI bridge to decrypt backup bytes with user passphrase
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeDecryptBackup(
    mut env: EnvUnowned,
    _class: JClass,
    encrypted_input: JByteArray,
    passphrase_input: JString,
) -> jbyteArray {
    with_jni_env!(env, env, {
        if encrypted_input.is_null() || passphrase_input.is_null() {
            return std::ptr::null_mut();
        }
        let encrypted = match env.convert_byte_array(&encrypted_input) {
            Ok(b) => b,
            Err(_) => return std::ptr::null_mut(),
        };
        let passphrase: String = match passphrase_input.mutf8_chars(env) {
            Ok(s) => s.into(),
            Err(_) => return std::ptr::null_mut(),
        };

        let safe_res = std::panic::catch_unwind(|| {
            crate::crypto::backup_cipher::decrypt_backup_payload(&encrypted, &passphrase)
        });

        match safe_res {
            Ok(Ok(plaintext)) => match env.byte_array_from_slice(&plaintext) {
                Ok(arr) => arr.into_raw(),
                Err(_) => std::ptr::null_mut(),
            },
            _ => std::ptr::null_mut(),
        }
    })
}

/// JNI bridge to check if backup bytes are encrypted with CSENC1 header
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeIsEncryptedBackup(
    mut env: EnvUnowned,
    _class: JClass,
    data_input: JByteArray,
) -> jboolean {
    with_jni_env!(env, env, {
        if data_input.is_null() {
            return false;
        }
        let data = match env.convert_byte_array(&data_input) {
            Ok(b) => b,
            Err(_) => return false,
        };

        let safe_res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            crate::crypto::backup_cipher::is_encrypted_backup(&data)
        }));

        match safe_res {
            Ok(true) => true,
            _ => false,
        }
    })
}

/// JNI bridge to evaluate text safety against adult and NSFW tokens using native Rust classifier.
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeIsNsfwText(
    mut env: EnvUnowned,
    _class: JClass,
    title_input: JString,
    url_input: JString,
    tags_input: JString,
    level: jni::sys::jint,
) -> jboolean {
    with_jni_env!(env, env, {
        let title: String = if !title_input.is_null() {
            match title_input.mutf8_chars(env) {
                Ok(s) => s.into(),
                Err(_) => String::new(),
            }
        } else {
            String::new()
        };
        let url: String = if !url_input.is_null() {
            match url_input.mutf8_chars(env) {
                Ok(s) => s.into(),
                Err(_) => String::new(),
            }
        } else {
            String::new()
        };
        let tags: Option<String> = if !tags_input.is_null() {
            match tags_input.mutf8_chars(env) {
                Ok(s) => Some(s.into()),
                Err(_) => None,
            }
        } else {
            None
        };

        let lvl = match level {
            0 => crate::security::nsfw_classifier::LEVEL_LOW,
            2 => crate::security::nsfw_classifier::LEVEL_EXTREME,
            _ => crate::security::nsfw_classifier::LEVEL_MODERATE,
        };

        let safe_res = std::panic::catch_unwind(|| {
            crate::security::nsfw_classifier::is_nsfw_text_with_level(
                &title,
                &url,
                tags.as_deref(),
                lvl,
            )
        });

        match safe_res {
            Ok(true) => true,
            _ => false,
        }
    })
}

/// JNI bridge to compress raw bytes using DEFLATE
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeCompressDeflate(
    mut env: EnvUnowned,
    _class: JClass,
    data_input: JByteArray,
) -> jbyteArray {
    with_jni_env!(env, env, {
        if data_input.is_null() {
            return std::ptr::null_mut();
        }
        let data = match env.convert_byte_array(&data_input) {
            Ok(b) => b,
            Err(_) => return std::ptr::null_mut(),
        };

        let safe_res = std::panic::catch_unwind(|| crate::compression::compress_deflate(&data));

        match safe_res {
            Ok(compressed) => match env.byte_array_from_slice(&compressed) {
                Ok(arr) => arr.into_raw(),
                Err(_) => std::ptr::null_mut(),
            },
            _ => std::ptr::null_mut(),
        }
    })
}

/// JNI bridge to decompress raw DEFLATE bytes
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeDecompressDeflate(
    mut env: EnvUnowned,
    _class: JClass,
    data_input: JByteArray,
) -> jbyteArray {
    with_jni_env!(env, env, {
        if data_input.is_null() {
            return std::ptr::null_mut();
        }
        let data = match env.convert_byte_array(&data_input) {
            Ok(b) => b,
            Err(_) => return std::ptr::null_mut(),
        };

        let safe_res = std::panic::catch_unwind(|| crate::compression::decompress_deflate(&data));

        match safe_res {
            Ok(Ok(decompressed)) => match env.byte_array_from_slice(&decompressed) {
                Ok(arr) => arr.into_raw(),
                Err(_) => std::ptr::null_mut(),
            },
            _ => std::ptr::null_mut(),
        }
    })
}

/// JNI bridge to compress raw bytes using zlib-wrapped DEFLATE
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeCompressZlib(
    mut env: EnvUnowned,
    _class: JClass,
    data_input: JByteArray,
) -> jbyteArray {
    with_jni_env!(env, env, {
        if data_input.is_null() {
            return std::ptr::null_mut();
        }
        let data = match env.convert_byte_array(&data_input) {
            Ok(b) => b,
            Err(_) => return std::ptr::null_mut(),
        };

        let safe_res = std::panic::catch_unwind(|| crate::compression::compress_zlib(&data));

        match safe_res {
            Ok(compressed) => match env.byte_array_from_slice(&compressed) {
                Ok(arr) => arr.into_raw(),
                Err(_) => std::ptr::null_mut(),
            },
            _ => std::ptr::null_mut(),
        }
    })
}

/// JNI bridge to decompress zlib-wrapped DEFLATE bytes
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeDecompressZlib(
    mut env: EnvUnowned,
    _class: JClass,
    data_input: JByteArray,
) -> jbyteArray {
    with_jni_env!(env, env, {
        if data_input.is_null() {
            return std::ptr::null_mut();
        }
        let data = match env.convert_byte_array(&data_input) {
            Ok(b) => b,
            Err(_) => return std::ptr::null_mut(),
        };

        let safe_res = std::panic::catch_unwind(|| crate::compression::decompress_zlib(&data));

        match safe_res {
            Ok(Ok(decompressed)) => match env.byte_array_from_slice(&decompressed) {
                Ok(arr) => arr.into_raw(),
                Err(_) => std::ptr::null_mut(),
            },
            _ => std::ptr::null_mut(),
        }
    })
}

/// JNI bridge to parse HLS Master Playlists in native Rust
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeParseM3u8(
    mut env: EnvUnowned,
    _class: JClass,
    content: JString,
    base_url: JString,
) -> jstring {
    with_jni_env!(env, env, {
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let content_str: String = match content.mutf8_chars(env) {
                Ok(s) => s.into(),
                Err(_) => return std::ptr::null_mut(),
            };
            let base_url_str: Option<String> = if !base_url.is_null() {
                base_url.mutf8_chars(env).ok().map(|s| s.into())
            } else {
                None
            };
            let streams =
                crate::media::m3u8::parse_master_playlist(&content_str, base_url_str.as_deref());
            if streams.is_empty() {
                return std::ptr::null_mut();
            }
            let json = match serde_json::to_string(&streams) {
                Ok(j) => j,
                Err(_) => return std::ptr::null_mut(),
            };
            match env.new_string(json) {
                Ok(s) => s.into_raw(),
                Err(_) => std::ptr::null_mut(),
            }
        }));
        result.unwrap_or(std::ptr::null_mut())
    })
}

/// JNI bridge to compute Levenshtein fuzzy similarity score (0..100)
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeFuzzyRatio(
    mut env: EnvUnowned,
    _class: JClass,
    s1: JString,
    s2: JString,
) -> jint {
    with_jni_env!(env, env, {
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let str1: String = match s1.mutf8_chars(env) {
                Ok(s) => s.into(),
                Err(_) => return -1,
            };
            let str2: String = match s2.mutf8_chars(env) {
                Ok(s) => s.into(),
                Err(_) => return -1,
            };
            crate::search::levenshtein::fuzzy_ratio(&str1, &str2) as jint
        }));
        result.unwrap_or(-1)
    })
}

/// JNI bridge to unpack Dean Edwards obfuscated JavaScript
#[no_mangle]
pub extern "system" fn Java_com_lagradost_cloudstream3_services_NativeCoreBridge_nativeUnpackJs(
    mut env: EnvUnowned,
    _class: JClass,
    script: JString,
) -> jstring {
    with_jni_env!(env, env, {
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let script_str: String = match script.mutf8_chars(env) {
                Ok(s) => s.into(),
                Err(_) => return std::ptr::null_mut(),
            };
            let unpacked = match crate::extractors::unpacker::unpack_dean_edwards(&script_str) {
                Some(u) => u,
                None => return std::ptr::null_mut(),
            };
            match env.new_string(unpacked) {
                Ok(s) => s.into_raw(),
                Err(_) => std::ptr::null_mut(),
            }
        }));
        result.unwrap_or(std::ptr::null_mut())
    })
}
