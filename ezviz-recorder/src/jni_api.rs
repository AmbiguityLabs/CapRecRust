//! Minimal Android JNI boundary (ZERO video bytes cross JNI).
//!
//! Corresponding Kotlin declarations:
//! ```kotlin
//! package com.ezviz.recorder
//!
//! object RecorderBridge {
//!     init { System.loadLibrary("ezviz_recorder") }
//!     external fun start(config_json: String): Int
//!     external fun stop(): Int
//!     external fun get_status_json(): String
//! }
//! ```
//!
//! Note on Android Wi-Fi network binding (`bind_fd_protect`):
//! `retina = "0.4"` (inspected v0.4.23 `src/tokio.rs`) only exposes
//! `SessionOptions::bind(Option<IpAddr>)` for source-IP binding; it does not expose a
//! pre-connect raw socket FD callback for `ConnectivityManager.bindProcessToNetwork` /
//! `Network.bindSocket(fd)` or `VpnService.protect(fd)`. Bind the process/app to the
//! camera Wi-Fi `Network` in Kotlin before calling `start(...)`, or apply a small patch
//! to `retina`'s `Connection::connect_bound` if per-socket FD protection is needed.

use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JClass, JString};
use jni::sys::{jint, jstring};
use jni::JNIEnv;

use crate::engine::{global_controller, CODE_JNI_ERROR, CODE_PANIC};

/// Starts the recorder engine with a JSON config string. Returns `0` on success.
#[no_mangle]
pub extern "system" fn Java_com_ezviz_recorder_RecorderBridge_start<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    config_json: JString<'local>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let java_str = match env.get_string(&config_json) {
            Ok(s) => s,
            Err(err) => {
                global_controller()
                    .record_error(format!("JNI get_string failed: {err}"));
                return CODE_JNI_ERROR;
            }
        };
        let rust_str = match java_str.to_str() {
            Ok(s) => s,
            Err(err) => {
                global_controller()
                    .record_error(format!("JNI UTF-8 conversion failed: {err}"));
                return CODE_JNI_ERROR;
            }
        };
        global_controller().start_json(rust_str)
    }));

    result.unwrap_or(CODE_PANIC)
}

/// Requests cooperative stop and waits up to 2s for flush & clean shutdown. Returns `0` on success.
#[no_mangle]
pub extern "system" fn Java_com_ezviz_recorder_RecorderBridge_stop<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| global_controller().stop())).unwrap_or(CODE_PANIC)
}

/// Returns status JSON containing:
/// `state`, `codec`, `bytes_written`, `active_file`, `segments_completed`,
/// `reconnect_count`, `last_error`, `uptime_secs`, and the last 32 RAM `events`.
#[no_mangle]
pub extern "system" fn Java_com_ezviz_recorder_RecorderBridge_get_1status_1json<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let json = global_controller().status_json();
        match env.new_string(json) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }));

    match result {
        Ok(ptr) => ptr,
        Err(_) => env
            .new_string(r#"{"state":"IDLE","codec":"","bytes_written":0,"active_file":"","segments_completed":0,"reconnect_count":0,"last_error":"panic caught in JNI get_status_json","uptime_secs":0,"events":[]}"#)
            .map(JString::into_raw)
            .unwrap_or(std::ptr::null_mut()),
    }
}
