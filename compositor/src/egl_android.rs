//! Android-specific EGL setup and native surface implementation.

use std::ffi::c_void;
use std::sync::Arc;

use smithay::backend::egl::display::EGLDisplayHandle;
use smithay::backend::egl::ffi as egl_ffi;
use smithay::backend::egl::native::EGLNativeSurface;
use smithay::backend::egl::EGLError;

use log::info;

/// Create a raw EGL display, config, and context suitable for GLES 2.0 rendering on Android.
///
/// Returns (EGLDisplay, EGLConfig, EGLContext) as raw pointers.
pub unsafe fn create_raw_egl_context() -> Result<(*const c_void, *const c_void, *const c_void), Box<dyn std::error::Error>> {
    // Load EGL function pointers (Smithay's internal mechanism)
    egl_ffi::make_sure_egl_is_loaded()
        .map_err(|e| format!("Failed to load EGL: {:?}", e))?;

    // Get default display
    let display = egl_ffi::egl::GetDisplay(egl_ffi::egl::DEFAULT_DISPLAY);
    if display == egl_ffi::egl::NO_DISPLAY {
        return Err("eglGetDisplay failed".into());
    }

    // Initialize
    let mut major = 0i32;
    let mut minor = 0i32;
    if egl_ffi::egl::Initialize(display, &mut major, &mut minor) == egl_ffi::egl::FALSE {
        return Err("eglInitialize failed".into());
    }
    info!("EGL initialized: {}.{}", major, minor);

    // Bind OpenGL ES API
    if egl_ffi::egl::BindAPI(egl_ffi::egl::OPENGL_ES_API) == egl_ffi::egl::FALSE {
        return Err("eglBindAPI(OPENGL_ES_API) failed".into());
    }

    // Choose config. PBUFFER_BIT in addition to WINDOW_BIT lets smithay
    // allocate a 1x1 dummy pbuffer for make_current on drivers without
    // EGL_KHR_surfaceless_context (e.g. Android emulator's gfxstream).
    let config_attribs: &[i32] = &[
        egl_ffi::egl::SURFACE_TYPE as i32, (egl_ffi::egl::WINDOW_BIT | egl_ffi::egl::PBUFFER_BIT) as i32,
        egl_ffi::egl::RENDERABLE_TYPE as i32, egl_ffi::egl::OPENGL_ES2_BIT as i32,
        egl_ffi::egl::RED_SIZE as i32, 8,
        egl_ffi::egl::GREEN_SIZE as i32, 8,
        egl_ffi::egl::BLUE_SIZE as i32, 8,
        egl_ffi::egl::ALPHA_SIZE as i32, 8,
        egl_ffi::egl::NONE as i32,
    ];
    let mut config: egl_ffi::egl::types::EGLConfig = std::ptr::null();
    let mut num_configs = 0i32;
    if egl_ffi::egl::ChooseConfig(display, config_attribs.as_ptr(), &mut config, 1, &mut num_configs) == egl_ffi::egl::FALSE || num_configs == 0 {
        return Err("eglChooseConfig failed".into());
    }
    info!("EGL config chosen: {:?} ({} configs)", config, num_configs);

    // Create context
    let context_attribs: &[i32] = &[
        egl_ffi::egl::CONTEXT_CLIENT_VERSION as i32, 2,
        egl_ffi::egl::NONE as i32,
    ];
    let context = egl_ffi::egl::CreateContext(
        display,
        config,
        egl_ffi::egl::NO_CONTEXT,
        context_attribs.as_ptr(),
    );
    if context == egl_ffi::egl::NO_CONTEXT {
        return Err("eglCreateContext failed".into());
    }
    info!("EGL context created: {:?}", context);

    // Make current with no surface (surfaceless) to allow GlesRenderer init
    if egl_ffi::egl::MakeCurrent(display, egl_ffi::egl::NO_SURFACE, egl_ffi::egl::NO_SURFACE, context) == egl_ffi::egl::FALSE {
        // Some drivers don't support surfaceless. That's OK -- we'll make current with a real surface later.
        info!("Surfaceless MakeCurrent failed (may be OK on some drivers)");
    }

    Ok((display, config, context))
}

const EGL_BUFFER_AGE_KHR: i32 = 0x313D;

type FnRects = unsafe extern "C" fn(*const c_void, *const c_void, *const i32, i32) -> u32;

/// `EGL_KHR_partial_update` and `EGL_KHR_swap_buffers_with_damage`, the
/// pair Android's own apps draw with. All calls are for the current
/// surface; areas count from the bottom left.
#[derive(Clone, Copy)]
pub struct PartialUpdate {
    set_damage_region: FnRects,
    swap_with_damage: FnRects,
}

impl PartialUpdate {
    pub fn load(display: *const c_void) -> Option<Self> {
        // SAFETY: an initialized display; the functions have these
        // signatures by their extensions.
        unsafe {
            let ext = egl_ffi::egl::QueryString(display as _, egl_ffi::egl::EXTENSIONS as i32);
            if ext.is_null() {
                return None;
            }
            let ext = std::ffi::CStr::from_ptr(ext).to_string_lossy();
            let function = |extension: &str, name: &std::ffi::CStr| {
                let listed = ext.split(' ').any(|e| e == extension);
                let f = listed.then(|| egl_ffi::egl::GetProcAddress(name.as_ptr()) as *const c_void)?;
                (!f.is_null()).then(|| std::mem::transmute::<*const c_void, FnRects>(f))
            };
            Some(Self {
                set_damage_region: function("EGL_KHR_partial_update", c"eglSetDamageRegionKHR")?,
                swap_with_damage: function("EGL_KHR_swap_buffers_with_damage", c"eglSwapBuffersWithDamageKHR")?,
            })
        }
    }

    /// How many frames old the back buffer is, 0 if it holds none. Asked
    /// before anything is drawn into it.
    pub fn buffer_age(&self, display: *const c_void, surface: *const c_void) -> i32 {
        let mut age = 0;
        let ok = unsafe { egl_ffi::egl::QuerySurface(display as _, surface as _, EGL_BUFFER_AGE_KHR, &mut age) };
        if ok == egl_ffi::egl::FALSE { 0 } else { age }
    }

    /// Only `area` will be drawn; the rest stays as the buffer has it.
    pub fn set_region(&self, display: *const c_void, surface: *const c_void, area: [i32; 4]) -> bool {
        unsafe { (self.set_damage_region)(display, surface, area.as_ptr(), 1) != 0 }
    }

    /// Swap and tell Android that only `area` differs from the last frame.
    pub fn swap(&self, display: *const c_void, surface: *const c_void, area: [i32; 4]) -> bool {
        unsafe { (self.swap_with_damage)(display, surface, area.as_ptr(), 1) != 0 }
    }
}

/// `eglPresentationTimeANDROID`: when Android is to show what is swapped
/// next on the current surface, and from then on.
#[derive(Clone, Copy)]
pub struct ShowAt(unsafe extern "C" fn(*const c_void, *const c_void, i64) -> u32);

impl ShowAt {
    pub fn load(display: *const c_void) -> Option<Self> {
        // SAFETY: an initialized display; the signature is the extension's.
        unsafe {
            let ext = egl_ffi::egl::QueryString(display as _, egl_ffi::egl::EXTENSIONS as i32);
            if ext.is_null() || !std::ffi::CStr::from_ptr(ext).to_bytes().split(|b| *b == b' ').any(|e| e == b"EGL_ANDROID_presentation_time") {
                return None;
            }
            let f = egl_ffi::egl::GetProcAddress(c"eglPresentationTimeANDROID".as_ptr()) as *const c_void;
            (!f.is_null()).then(|| Self(std::mem::transmute(f)))
        }
    }

    /// `ns` of `CLOCK_MONOTONIC`; one that is over means at once.
    pub fn set(&self, display: *const c_void, surface: *const c_void, ns: i64) {
        unsafe { (self.0)(display, surface, ns) };
    }
}

/// Wraps a raw ANativeWindow pointer as an EGLNativeSurface for Smithay.
pub struct AndroidNativeSurface {
    window: *mut c_void,
}

// SAFETY: ANativeWindow is reference-counted with thread-safe refcount ops.
// Created on JNI thread, moved to compositor thread (one owner at a time).
unsafe impl Send for AndroidNativeSurface {}

impl AndroidNativeSurface {
    pub fn new(window: *mut c_void) -> Self {
        Self { window }
    }
}

unsafe impl EGLNativeSurface for AndroidNativeSurface {
    unsafe fn create(
        &self,
        display: &Arc<EGLDisplayHandle>,
        config_id: egl_ffi::egl::types::EGLConfig,
    ) -> Result<*const c_void, EGLError> {
        let attribs: &[i32] = &[egl_ffi::egl::NONE as i32];
        let surface = egl_ffi::egl::CreateWindowSurface(
            display.handle,
            config_id,
            self.window as egl_ffi::egl::types::EGLNativeWindowType,
            attribs.as_ptr(),
        );
        if surface == egl_ffi::egl::NO_SURFACE {
            Err(EGLError::BadNativeWindow)
        } else {
            Ok(surface)
        }
    }

    fn identifier(&self) -> Option<String> {
        Some("Android/ANativeWindow".to_string())
    }
}
