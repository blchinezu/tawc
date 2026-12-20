//! Server bindings for Wayland protocols the crates don't have:
//!   * `android_wlegl` — used by libhybris's Wayland EGL platform to
//!     ship gralloc buffer handles.
//!   * `tawc_gfxstream` — optional gfxstream-bridge custom Vulkan WSI (chroot
//!     hands the compositor a colorbuffer_id; compositor looks up the
//!     backing AHardwareBuffer in its in-process gfxstream FrameBuffer).
//!   * `tawc_x11_text_input_v1` — the X11 input-method module's stand-in
//!     surface (x11_text_input.rs).

pub mod android_wlegl {
    pub mod server {
        use wayland_server;
        use wayland_server::protocol::*;
        pub mod __interfaces {
            use wayland_server::backend as wayland_backend;
            use wayland_server::protocol::__interfaces::*;
            wayland_scanner::generate_interfaces!("protocols/android_wlegl.xml");
        }
        use self::__interfaces::*;

        wayland_scanner::generate_server_code!("protocols/android_wlegl.xml");
    }
}

/// `zwp_text_input_v3` version 2 (wayland-protocols main): the
/// `wayland-protocols` crate still has version 1, without
/// `show_input_panel` (see text_input.rs).
pub mod text_input {
    pub mod server {
        use wayland_server;
        use wayland_server::protocol::*;
        pub mod __interfaces {
            use wayland_server::backend as wayland_backend;
            use wayland_server::protocol::__interfaces::*;
            wayland_scanner::generate_interfaces!("protocols/text-input-unstable-v3.xml");
        }
        use self::__interfaces::*;

        wayland_scanner::generate_server_code!("protocols/text-input-unstable-v3.xml");
    }
}

/// `tawc_x11_text_input_v1`: the stand-in surface of an X11 program's
/// input-method module (x11_text_input.rs).
pub mod tawc_x11_text_input {
    pub mod server {
        use wayland_server;
        use wayland_server::protocol::*;
        pub mod __interfaces {
            use wayland_server::backend as wayland_backend;
            use wayland_server::protocol::__interfaces::*;
            wayland_scanner::generate_interfaces!("protocols/tawc_x11_text_input_v1.xml");
        }
        use self::__interfaces::*;

        wayland_scanner::generate_server_code!("protocols/tawc_x11_text_input_v1.xml");
    }
}

#[cfg(feature = "gfxstream")]
pub mod tawc_gfxstream {
    pub mod server {
        use wayland_server;
        use wayland_server::protocol::*;
        pub mod __interfaces {
            use wayland_server::backend as wayland_backend;
            use wayland_server::protocol::__interfaces::*;
            wayland_scanner::generate_interfaces!("protocols/tawc_gfxstream.xml");
        }
        use self::__interfaces::*;

        wayland_scanner::generate_server_code!("protocols/tawc_gfxstream.xml");
    }
}
