use smithay::output::Scale;

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct OutputScale {
    fractional: f64,
}

impl OutputScale {
    pub fn new(fractional: f64) -> Self {
        assert!(
            fractional.is_finite() && fractional > 0.0,
            "output scale must be a finite positive value",
        );
        Self { fractional }
    }

    pub fn fractional(self) -> f64 {
        self.fractional
    }

    pub fn integer_fallback(self) -> i32 {
        self.fractional.ceil().max(1.0) as i32
    }

    pub fn smithay_scale(self) -> Scale {
        Scale::Fractional(self.fractional)
    }

    pub fn logical_size(self, physical_w: i32, physical_h: i32) -> (i32, i32) {
        (
            logical_extent(physical_w, self.fractional),
            logical_extent(physical_h, self.fractional),
        )
    }

    pub fn logical_coord(self, physical: f64) -> f64 {
        physical / self.fractional
    }

}

/// How large one window is drawn. Its Surface can have fewer pixels than the
/// screen area it covers; Android then scales the picture up.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct WindowScale {
    /// The window's own GUI scale; `None` follows the app-wide one.
    pub gui: Option<OutputScale>,
    /// Surface pixels per screen pixel, at most 1.
    pub resolution: f64,
}

impl WindowScale {
    pub const DEFAULT: Self = Self { gui: None, resolution: 1.0 };

    /// Screen pixels per logical pixel: for input and the pointer icon.
    pub fn screen(self, app_wide: OutputScale) -> OutputScale {
        self.gui.unwrap_or(app_wide)
    }

    /// Surface pixels per logical pixel: for everything drawn.
    pub fn surface(self, app_wide: OutputScale) -> OutputScale {
        OutputScale::new(self.screen(app_wide).fractional() * self.resolution)
    }
}

fn logical_extent(physical: i32, scale: f64) -> i32 {
    if physical <= 0 {
        0
    } else {
        ((physical as f64 / scale).round() as i32).max(1)
    }
}
