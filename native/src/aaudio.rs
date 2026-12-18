//! Audio out through AAudio (Android 8.0, API 26), with blocking writes: the machine's thread
//! writes what the firmware played and waits while the device's buffer is full, which paces the
//! emulation to the device's clock. Plain FFI to libaaudio.so: no wrapper crate.

use crate::engine::{Sink, RATE};
use std::ffi::c_void;

#[allow(non_camel_case_types)]
type aaudio_result_t = i32;
#[repr(C)]
struct AAudioStreamBuilder {
    _p: [u8; 0],
}
#[repr(C)]
struct AAudioStream {
    _p: [u8; 0],
}

const AAUDIO_OK: i32 = 0;
const AAUDIO_DIRECTION_OUTPUT: i32 = 0;
const AAUDIO_FORMAT_PCM_I16: i32 = 1;
const AAUDIO_SHARING_MODE_SHARED: i32 = 1;
const AAUDIO_PERFORMANCE_MODE_LOW_LATENCY: i32 = 12;
const AAUDIO_ERROR_DISCONNECTED: i32 = -899;
const AAUDIO_ERROR_INVALID_STATE: i32 = -895;

#[link(name = "aaudio")]
extern "C" {
    fn AAudio_createStreamBuilder(builder: *mut *mut AAudioStreamBuilder) -> aaudio_result_t;
    fn AAudio_convertResultToText(r: aaudio_result_t) -> *const std::ffi::c_char;
    fn AAudioStreamBuilder_setDirection(b: *mut AAudioStreamBuilder, d: i32);
    fn AAudioStreamBuilder_setSampleRate(b: *mut AAudioStreamBuilder, rate: i32);
    fn AAudioStreamBuilder_setChannelCount(b: *mut AAudioStreamBuilder, n: i32);
    fn AAudioStreamBuilder_setFormat(b: *mut AAudioStreamBuilder, f: i32);
    fn AAudioStreamBuilder_setSharingMode(b: *mut AAudioStreamBuilder, m: i32);
    fn AAudioStreamBuilder_setPerformanceMode(b: *mut AAudioStreamBuilder, m: i32);
    fn AAudioStreamBuilder_openStream(b: *mut AAudioStreamBuilder, s: *mut *mut AAudioStream) -> aaudio_result_t;
    fn AAudioStreamBuilder_delete(b: *mut AAudioStreamBuilder) -> aaudio_result_t;
    fn AAudioStream_requestStart(s: *mut AAudioStream) -> aaudio_result_t;
    fn AAudioStream_requestPause(s: *mut AAudioStream) -> aaudio_result_t;
    fn AAudioStream_close(s: *mut AAudioStream) -> aaudio_result_t;
    fn AAudioStream_write(s: *mut AAudioStream, buf: *const c_void, frames: i32, timeout_ns: i64) -> aaudio_result_t;
    fn AAudioStream_getSampleRate(s: *mut AAudioStream) -> i32;
    fn AAudioStream_getFramesPerBurst(s: *mut AAudioStream) -> i32;
    fn AAudioStream_getBufferCapacityInFrames(s: *mut AAudioStream) -> i32;
    fn AAudioStream_setBufferSizeInFrames(s: *mut AAudioStream, frames: i32) -> aaudio_result_t;
    fn AAudioStream_getXRunCount(s: *mut AAudioStream) -> i32;
}

fn text(r: i32) -> String {
    // SAFETY: AAudio returns a static NUL-terminated string for any value.
    unsafe { std::ffi::CStr::from_ptr(AAudio_convertResultToText(r)) }.to_string_lossy().into_owned()
}

pub struct AAudioSink {
    stream: *mut AAudioStream,
    rate: u32,
    /// the buffer the app asked for, in milliseconds (the device rounds it to whole bursts)
    latency_ms: u32,
    /// underruns of streams closed after a disconnect, so the count keeps going up
    xruns_before: u32,
    started: bool,
    paused: bool,
}

// SAFETY: the stream is used from one thread at a time (the machine's), which AAudio allows.
unsafe impl Send for AAudioSink {}

impl AAudioSink {
    pub fn open(latency_ms: u32) -> Result<AAudioSink, String> {
        let mut s = AAudioSink { stream: std::ptr::null_mut(), rate: RATE, latency_ms, xruns_before: 0, started: false, paused: false };
        s.reopen()?;
        Ok(s)
    }

    fn reopen(&mut self) -> Result<(), String> {
        self.close();
        // SAFETY: the builder and the stream are created, used and released here as AAudio documents.
        unsafe {
            let mut b = std::ptr::null_mut();
            let r = AAudio_createStreamBuilder(&mut b);
            if r != AAUDIO_OK {
                return Err(format!("AAudio: {}", text(r)));
            }
            AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
            // 44.1 kHz asked for: in shared mode the system converts to the device's rate; where it
            // gives another rate, the engine resamples (`rate`)
            AAudioStreamBuilder_setSampleRate(b, RATE as i32);
            AAudioStreamBuilder_setChannelCount(b, 2);
            AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
            AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
            AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
            let mut s = std::ptr::null_mut();
            let r = AAudioStreamBuilder_openStream(b, &mut s);
            AAudioStreamBuilder_delete(b);
            if r != AAUDIO_OK {
                return Err(format!("AAudio: {}", text(r)));
            }
            self.stream = s;
            self.rate = AAudioStream_getSampleRate(s).max(8000) as u32;
            let burst = AAudioStream_getFramesPerBurst(s).max(64);
            let want = (self.rate * self.latency_ms / 1000) as i32;
            let bursts = (want + burst - 1) / burst;
            let size = (bursts.max(2) * burst).min(AAudioStream_getBufferCapacityInFrames(s));
            AAudioStream_setBufferSizeInFrames(s, size);
        }
        self.started = false;
        Ok(())
    }

    fn close(&mut self) {
        if !self.stream.is_null() {
            // SAFETY: the stream is open and not used after this.
            unsafe {
                self.xruns_before += AAudioStream_getXRunCount(self.stream).max(0) as u32;
                AAudioStream_close(self.stream);
            }
            self.stream = std::ptr::null_mut();
        }
    }
}

impl Drop for AAudioSink {
    fn drop(&mut self) {
        self.close();
    }
}

impl Sink for AAudioSink {
    fn rate(&self) -> u32 {
        self.rate
    }

    fn write(&mut self, frames: &[i16]) -> Result<usize, String> {
        if self.paused {
            std::thread::sleep(std::time::Duration::from_millis(10));
            return Ok(0);
        }
        let n = (frames.len() / 2) as i32;
        // SAFETY: the buffer holds n interleaved stereo frames; the stream is open.
        let r = unsafe {
            // (a stream fills its buffer before it starts, so it starts with what it will play)
            let r = AAudioStream_write(self.stream, frames.as_ptr() as *const c_void, n, 100_000_000);
            if !self.started && (r >= 0 && r < n) {
                AAudioStream_requestStart(self.stream);
                self.started = true;
            }
            r
        };
        match r {
            r if r >= 0 => Ok(r as usize),
            // headphones plugged or pulled, a Bluetooth device gone: a new stream on what is there
            AAUDIO_ERROR_DISCONNECTED | AAUDIO_ERROR_INVALID_STATE => {
                let old = self.rate;
                self.reopen()?;
                if self.rate != old {
                    // (the engine's resampler was made for the old rate: it asks for another engine)
                    return Err(format!("the audio device changed to {} Hz: start again", self.rate));
                }
                Ok(0)
            }
            r => Err(format!("AAudio: {}", text(r))),
        }
    }

    fn underruns(&self) -> u32 {
        if self.stream.is_null() {
            return self.xruns_before;
        }
        // SAFETY: the stream is open.
        self.xruns_before + unsafe { AAudioStream_getXRunCount(self.stream) }.max(0) as u32
    }

    fn pause(&mut self) {
        self.paused = true;
        if self.started {
            // SAFETY: the stream is open.
            unsafe { AAudioStream_requestPause(self.stream) };
        }
    }

    fn resume(&mut self) {
        self.paused = false;
        if self.started {
            // SAFETY: the stream is open.
            unsafe { AAudioStream_requestStart(self.stream) };
        }
    }
}
