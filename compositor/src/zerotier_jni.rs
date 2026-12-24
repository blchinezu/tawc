//! JNI glue for the embedded ZeroTier node (the `tawc_zerotier` crate;
//! see notes/zerotier.md). Inert until `nativeZtStart`. One node per
//! process. Status changes call `NativeBridge.onZtChanged` from the node's
//! thread; Kotlin reads `nativeZtStatus` afterwards and must not call
//! `nativeZtStop` from inside that callback (it joins the thread).

use std::os::fd::{FromRawFd, OwnedFd};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use jni::objects::{JClass, JString};
use jni::sys::{jint, jintArray, jstring};
use jni::JNIEnv;

use tawc_zerotier::{Config, Node};

static NODE: Mutex<Option<Node>> = Mutex::new(None);

const STOPPED: &str = r#"{"running":false,"address":"","online":false,"port":0,"tunnel":false,"tun_index":0,"tun_name":"","networks":[],"selftest_src":"","selftest_at":0,"error":""}"#;

fn notify() {
    crate::with_native_bridge("onZtChanged", |env, class| {
        env.call_static_method(class, "onZtChanged", "()V", &[])?;
        Ok(())
    });
}

fn string(env: &mut JNIEnv, s: &JString) -> Option<String> {
    env.get_string(s).ok().map(Into::into)
}

fn nwid(s: &str) -> Option<u64> {
    (s.len() == 16).then(|| u64::from_str_radix(s, 16).ok()).flatten()
}

/// Starts the node with its state under `stateDir`. Null when running
/// (or already running), else why not.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeZtStart(
    mut env: JNIEnv,
    _class: JClass,
    state_dir: JString,
) -> jstring {
    crate::init_native_logging();
    crate::cache_jni_globals(&mut env);
    let result = match string(&mut env, &state_dir) {
        None => Err("bad state dir".to_string()),
        Some(dir) => {
            let mut slot = NODE.lock().unwrap();
            if slot.is_some() {
                Ok(())
            } else {
                Node::start(Config { state_dir: PathBuf::from(dir), on_change: Arc::new(notify) })
                    .map(|n| *slot = Some(n))
                    .map_err(|e| e.to_string())
            }
        }
    };
    match result {
        Ok(()) => std::ptr::null_mut(),
        Err(e) => {
            log::error!("zerotier: start failed: {e}");
            env.new_string(e).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
        }
    }
}

/// Stops and joins the node. Idempotent.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeZtStop(_env: JNIEnv, _class: JClass) {
    let node = NODE.lock().unwrap().take();
    drop(node);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeZtJoin(mut env: JNIEnv, _class: JClass, id: JString) {
    if let (Some(n), Some(node)) = (string(&mut env, &id).as_deref().and_then(nwid), NODE.lock().unwrap().as_ref()) {
        node.join(n);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeZtLeave(mut env: JNIEnv, _class: JClass, id: JString) {
    if let (Some(n), Some(node)) = (string(&mut env, &id).as_deref().and_then(nwid), NODE.lock().unwrap().as_ref()) {
        node.leave(n);
    }
}

fn ids(env: &mut JNIEnv, s: &JString) -> Vec<u64> {
    string(env, s).unwrap_or_default().split(',').filter_map(nwid).collect()
}

/// Hands the tunnel fd (detached from its ParcelFileDescriptor; owned by
/// the node from now on), the comma-separated network ids it carries and
/// those of them routing all traffic. Returns the interface index (0 when
/// unknown), so the app's policies never lag behind the node's status.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeZtSetTunnel(
    mut env: JNIEnv,
    _class: JClass,
    fd: jint,
    carried: JString,
    route_all: JString,
) -> jint {
    let owned = unsafe { OwnedFd::from_raw_fd(fd) };
    let (_, index) = tawc_zerotier::tun_info(&owned);
    let nets = ids(&mut env, &carried);
    let all = ids(&mut env, &route_all);
    match NODE.lock().unwrap().as_ref() {
        Some(node) => {
            node.set_tunnel(owned, nets, all);
            index as jint
        }
        None => {
            drop(owned);
            0
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeZtClearTunnel(_env: JNIEnv, _class: JClass) {
    if let Some(node) = NODE.lock().unwrap().as_ref() {
        node.clear_tunnel();
    }
}

/// The phone's traffic takes another network now, or has another address.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeZtNetworkChanged(_env: JNIEnv, _class: JClass) {
    if let Some(node) = NODE.lock().unwrap().as_ref() {
        node.network_changed();
    }
}

/// The node's UDP socket fds, for `VpnService.protect`. Empty when stopped.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeZtSockets(env: JNIEnv, _class: JClass) -> jintArray {
    let fds: Vec<jint> = NODE.lock().unwrap().as_ref().map(|n| n.sockets().to_vec()).unwrap_or_default();
    match env.new_int_array(fds.len() as i32) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &fds);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

/// Status JSON (`tawc_zerotier::Snapshot`).
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeZtStatus(env: JNIEnv, _class: JClass) -> jstring {
    let json = NODE.lock().unwrap().as_ref().map(|n| n.status_json()).unwrap_or_else(|| STOPPED.to_string());
    env.new_string(json).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}
