//! OEM flavor, power profile, scale mode, and preset definitions.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum OemFlavor {
    Generic = 0,
    HyperOs = 1,
    OxygenOs = 2,
    ColorOs = 3,
}

impl OemFlavor {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Self::HyperOs,
            2 => Self::OxygenOs,
            3 => Self::ColorOs,
            _ => Self::Generic,
        }
    }

    /// Fallback hardware decoder bounds `(max_w, max_h, max_fps)` when caller
    /// cannot obtain explicit `MediaCodecList.VideoCapabilities` bounds.
    pub fn default_decoder_caps(self) -> (i32, i32, f32) {
        match self {
            Self::HyperOs => (3840, 2160, 60.0),
            Self::OxygenOs => (1920, 1080, 60.0),
            Self::ColorOs => (1920, 1080, 30.0),
            Self::Generic => (1920, 1080, 60.0),
        }
    }

    /// Safe surface buffer ceiling `(max_long_edge, max_pixel_area)` to prevent
    /// SurfaceFlinger / binder / GPU resolution-too-high errors on strict OEMs.
    pub fn surface_caps(self) -> (i32, i64) {
        match self {
            // Redmi Pad Pro / HyperOS 3.0 (1600x2560 = 4,096,000 px)
            Self::HyperOs => (2560, 1600 * 2560),
            // OnePlus OxygenOS 15 (1080x2400 = 2,592,000 px)
            Self::OxygenOs => (2400, 1440 * 2560),
            // OPPO/Realme ColorOS 14 budget SoCs
            Self::ColorOs => (2400, 1080 * 2400),
            Self::Generic => (2560, 1440 * 2560),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum PowerProfile {
    Quality = 0,
    Balanced = 1,
    Eco = 2,
}

impl PowerProfile {
    pub fn from_code(code: i32) -> Self {
        match code {
            0 => Self::Quality,
            2 => Self::Eco,
            _ => Self::Balanced,
        }
    }

    pub fn display_scale(self) -> f32 {
        match self {
            Self::Quality => 1.0,
            Self::Balanced => 0.88,
            Self::Eco => 0.72,
        }
    }

    pub fn max_pixel_budget(self) -> i64 {
        match self {
            Self::Quality => 2560 * 1600,
            Self::Balanced => 2560 * 1440,
            Self::Eco => 1920 * 1080,
        }
    }

    pub fn fps_cap(self) -> f32 {
        match self {
            Self::Quality => 60.0,
            Self::Balanced => 30.0,
            Self::Eco => 24.0,
        }
    }

    pub fn bitrate_multiplier(self) -> f32 {
        match self {
            Self::Quality => 1.0,
            Self::Balanced => 0.82,
            Self::Eco => 0.65,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum ScreenTarget {
    Home = 0,
    Lock = 1,
}

impl ScreenTarget {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Self::Lock,
            _ => Self::Home,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum ScaleMode {
    SmartFill = 0,
    CenterCrop = 1,
    FitLetterbox = 2,
}

impl ScaleMode {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Self::CenterCrop,
            2 => Self::FitLetterbox,
            _ => Self::SmartFill,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum PresetId {
    ObsidianAurora = 0,
    EmeraldPulse = 1,
    SolarPrism = 2,
}

impl PresetId {
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Self::EmeraldPulse,
            2 => Self::SolarPrism,
            _ => Self::ObsidianAurora,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn enum_code_roundtrips_and_fallbacks() {
        assert_eq!(OemFlavor::from_code(0), OemFlavor::Generic);
        assert_eq!(OemFlavor::from_code(1), OemFlavor::HyperOs);
        assert_eq!(OemFlavor::from_code(2), OemFlavor::OxygenOs);
        assert_eq!(OemFlavor::from_code(3), OemFlavor::ColorOs);
        assert_eq!(OemFlavor::from_code(99), OemFlavor::Generic);

        assert_eq!(PowerProfile::from_code(0), PowerProfile::Quality);
        assert_eq!(PowerProfile::from_code(1), PowerProfile::Balanced);
        assert_eq!(PowerProfile::from_code(2), PowerProfile::Eco);
        assert_eq!(PowerProfile::from_code(-1), PowerProfile::Balanced);

        assert_eq!(ScreenTarget::from_code(0), ScreenTarget::Home);
        assert_eq!(ScreenTarget::from_code(1), ScreenTarget::Lock);
        assert_eq!(ScreenTarget::from_code(5), ScreenTarget::Home);

        assert_eq!(ScaleMode::from_code(0), ScaleMode::SmartFill);
        assert_eq!(ScaleMode::from_code(1), ScaleMode::CenterCrop);
        assert_eq!(ScaleMode::from_code(2), ScaleMode::FitLetterbox);
        assert_eq!(ScaleMode::from_code(42), ScaleMode::SmartFill);

        assert_eq!(PresetId::from_code(0), PresetId::ObsidianAurora);
        assert_eq!(PresetId::from_code(1), PresetId::EmeraldPulse);
        assert_eq!(PresetId::from_code(2), PresetId::SolarPrism);
        assert_eq!(PresetId::from_code(-7), PresetId::ObsidianAurora);
    }

    #[test]
    fn power_profile_scaling_monotonic() {
        assert!(PowerProfile::Quality.display_scale() > PowerProfile::Balanced.display_scale());
        assert!(PowerProfile::Balanced.display_scale() > PowerProfile::Eco.display_scale());
        assert!(PowerProfile::Quality.fps_cap() > PowerProfile::Balanced.fps_cap());
        assert!(PowerProfile::Balanced.fps_cap() > PowerProfile::Eco.fps_cap());
    }
}
