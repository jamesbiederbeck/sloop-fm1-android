//! The FM-1 emulator (fm1-emu) as a native Android library.
//!
//! - `engine`: the machine on its own thread, paced by the audio device
//! - `ui`: the front panel drawn for the screen and driven by touch
//! - `aaudio`: audio out (Android only)
//! - `jni_api`: what the Kotlin app calls (Android only)

pub mod engine;
pub mod ui;

/// Upstream's front panel: drawing and hit-testing, as its web page includes it.
#[path = "../../third_party/fm1-emu/crates/fm1-live/src/panel.rs"]
#[allow(dead_code)]
mod panel;

#[cfg(target_os = "android")]
mod aaudio;
#[cfg(target_os = "android")]
mod jni_api;
