//! The emulated FM-1 on a thread of its own.
//!
//! The thread owns the machine. It runs it in chunks of 20k instructions and hands the audio the
//! firmware's I2S DMA produced to a `Sink` (AAudio on Android) whose blocking write paces the
//! emulation to the device's clock. Before the firmware's DMA starts there is no audio to pace by,
//! so the wall clock paces it instead. Input arrives over a channel; the screen and the LEDs go
//! out through a shared `Display` that the UI thread draws from.
//!
//! The key timing (`key`) follows upstream fm1-emu's plugin (crates/fm1-plugin/src/engine.rs, MIT):
//! a touch can press and release a key faster than the firmware polls its matrix, so every change
//! of a key is held for at least `KEY_MIN_MS` of emulated time.

use fm1_soc::{machine, Action};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

/// The firmware's output rate (the FM-1's I2S runs a little above it; upstream treats it as this).
pub const RATE: u32 = 44_100;
/// The shortest a key stays down or up on the emulated clock.
const KEY_MIN_MS: u64 = 80;
/// Instructions per run of the machine (upstream's chunk).
const CHUNK: u32 = 20_000;
/// How far emulated time may run ahead of the wall clock while no audio paces it.
const CLOCK_LEAD_MS: f64 = 30.0;
/// A flash change is written to the save file once the flash has been quiet this long.
const SAVE_QUIET: Duration = Duration::from_secs(2);
/// A flash sector, and a save record: its little-endian offset, then its bytes (the format of
/// upstream's page and plugin saves, so a save moves between them).
pub const SECTOR: usize = machine::SECTOR;
pub const RECORD: usize = SECTOR + 4;

/// Where the audio goes. `write` takes interleaved stereo i16 frames at `rate()` and returns how
/// many frames it took; it blocks while the device's buffer is full, which is what paces the
/// emulation. An error means the device is gone for good.
pub trait Sink: Send {
    fn rate(&self) -> u32;
    fn write(&mut self, frames: &[i16]) -> Result<usize, String>;
    /// Underruns the device has counted so far.
    fn underruns(&self) -> u32 {
        0
    }
    fn pause(&mut self) {}
    fn resume(&mut self) {}
}

/// What the UI asks of the machine.
#[derive(Debug, Clone)]
pub enum Cmd {
    Key { id: u8, down: bool },
    /// The next keys' velocity (1..127).
    KeyVel(u8),
    /// Aftertouch on a held key (1..127).
    Pressure { id: u8, vel: u8 },
    Enc { enc: u8, clicks: i32 },
    /// The MASTER pot (SARADC channel 4), 0..1023.
    Pot(u16),
    /// Bytes for the MIDI IN jack.
    Midi(Vec<u8>),
    /// Stop (true) or go on (false): the app went to the background or came back.
    Pause(bool),
    /// Write the save file now if the flash changed (the app is about to stop).
    Save,
}

/// What the UI draws: the LCD frame and the LEDs as an eye sees them.
pub struct Display {
    pub lcd: Vec<u16>,
    pub leds: [f32; 41],
    /// bumped whenever `lcd` or `leds` changed
    pub seq: u64,
}

/// How the machine is doing, for a status line.
#[derive(Clone, Debug, Default)]
pub struct Status {
    /// emulated time per wall time over the last half second
    pub speed: f32,
    pub emu_ms: u64,
    pub underruns: u32,
    /// the device's rate (the engine resamples to it when it is not 44.1 kHz)
    pub rate: u32,
    /// the firmware's audio halves that were not refilled in time (its own sound broke up)
    pub starved: u64,
    pub halted: Option<String>,
    /// the save file could not be written
    pub save_error: Option<String>,
}

pub struct Options {
    pub mhz: u64,
    pub jit: bool,
    /// The save file (records of `RECORD` bytes) for this firmware's flash: read at the boot, written
    /// when the firmware changes its flash. None: nothing is kept.
    pub save_path: Option<String>,
}

impl Default for Options {
    fn default() -> Self {
        Options { mhz: 240, jit: true, save_path: None }
    }
}

pub struct Engine {
    tx: Sender<Cmd>,
    pub display: Arc<Mutex<Display>>,
    pub status: Arc<Mutex<Status>>,
    quit: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

impl Engine {
    /// Boot a firmware package (.fwsc) with the flash its save file kept, and start its thread.
    /// Err: the package does not unpack, or the save file is not one (then it is left alone and
    /// the boot goes on without it: see `status.save_error`).
    pub fn start(pkg: &[u8], o: Options, sink: Box<dyn Sink>) -> Result<Engine, String> {
        let mut m = boot(pkg, &o)?;
        let mut st = Status { rate: sink.rate(), ..Default::default() };
        if let Some(path) = &o.save_path {
            match std::fs::read(path) {
                Ok(bytes) => {
                    if let Err(e) = restore(&mut m, &bytes) {
                        st.save_error = Some(format!("the saved flash was not restored: {e}"));
                    }
                }
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => st.save_error = Some(format!("the saved flash could not be read: {e}")),
            }
        }
        let display = Arc::new(Mutex::new(Display { lcd: m.soc.lcd.fb.clone(), leds: [0.0; 41], seq: 1 }));
        let status = Arc::new(Mutex::new(st));
        let quit = Arc::new(AtomicBool::new(false));
        let (tx, rx) = mpsc::channel();
        let thread = {
            let (display, status, quit) = (display.clone(), status.clone(), quit.clone());
            let save_path = o.save_path.clone();
            std::thread::Builder::new()
                .name("fm1-machine".into())
                .stack_size(8 << 20)
                .spawn(move || Runner::new(m, sink, rx, display, status, quit, save_path).run())
                .map_err(|e| format!("could not start the machine's thread: {e}"))?
        };
        Ok(Engine { tx, display, status, quit, thread: Some(thread) })
    }

    pub fn send(&self, c: Cmd) {
        let _ = self.tx.send(c);
    }

    pub fn sender(&self) -> Sender<Cmd> {
        self.tx.clone()
    }

    pub fn status(&self) -> Status {
        self.status.lock().unwrap().clone()
    }
}

impl Drop for Engine {
    /// Stop the thread; it writes the save file on its way out.
    fn drop(&mut self) {
        self.quit.store(true, Ordering::Relaxed);
        let _ = self.tx.send(Cmd::Save);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

/// A panic in the emulator's own code as an error (upstream's plugin does the same).
fn caught<T>(f: impl FnOnce() -> Result<T, String> + std::panic::UnwindSafe) -> Result<T, String> {
    std::panic::catch_unwind(f).unwrap_or_else(|p| {
        let said = p.downcast_ref::<&str>().map(|s| s.to_string()).or_else(|| p.downcast_ref::<String>().cloned());
        Err(format!("the emulator failed ({})", said.as_deref().unwrap_or("a panic")))
    })
}

fn boot(pkg: &[u8], o: &Options) -> Result<machine::Machine, String> {
    let st = caught(std::panic::AssertUnwindSafe(|| fm1_soc::stock_from_package(pkg, None)))
        .map_err(|e| format!("not an FM-1 firmware package: {e}"))?;
    // (as upstream's page and plugin boot: no chip key, the XIP window shows the chip as stored)
    let opts = machine::Options { mhz: o.mhz, jit: o.jit, sfc: false, ..Default::default() };
    Ok(machine::Machine::from_stock(st, &opts))
}

/// Saved records over the booted flash (all of them or none).
pub fn restore(m: &mut machine::Machine, bytes: &[u8]) -> Result<(), String> {
    if bytes.len() % RECORD != 0 {
        return Err("not a whole number of sectors".into());
    }
    let sectors: Vec<(u32, &[u8])> =
        bytes.chunks_exact(RECORD).map(|r| (u32::from_le_bytes(r[..4].try_into().unwrap()), &r[4..])).collect();
    m.restore_sectors(&sectors)
}

/// The flash sectors the firmware changed, as save records.
pub fn records(m: &machine::Machine) -> Vec<u8> {
    let mut out = Vec::new();
    for (at, data) in m.changed_sectors() {
        out.extend_from_slice(&at.to_le_bytes());
        out.extend_from_slice(&data);
    }
    out
}

/// Write a file whole or not at all: to a temporary file beside it, then renamed over it.
fn write_atomic(path: &str, bytes: &[u8]) -> std::io::Result<()> {
    let tmp = format!("{path}.tmp");
    std::fs::write(&tmp, bytes)?;
    std::fs::rename(&tmp, path)
}

/// Linear resampling of interleaved stereo i16 from `RATE` to the device's rate. Plain, and
/// enough for a device that will not take 44.1 kHz: most do, and AAudio converts for them.
struct Resampler {
    step: f64,
    pos: f64,
    last: [i16; 2],
}

impl Resampler {
    fn new(to: u32) -> Resampler {
        Resampler { step: RATE as f64 / to as f64, pos: 0.0, last: [0; 2] }
    }

    fn passthrough(&self) -> bool {
        self.step == 1.0
    }

    /// `input` frames after the last one seen; output appended to `out`.
    fn run(&mut self, input: &[i16], out: &mut Vec<i16>) {
        let n = input.len() / 2;
        let at = |i: isize, c: usize| -> f64 {
            if i < 0 { self.last[c] as f64 } else { input[i as usize * 2 + c] as f64 }
        };
        // pos counts from the last frame of the previous call (-1 here)
        while self.pos < n as f64 {
            let i = self.pos.floor() as isize - 1;
            let f = self.pos - self.pos.floor();
            for c in 0..2 {
                let v = at(i, c) + (at(i + 1, c) - at(i, c)) * f;
                out.push(v.round().clamp(-32768.0, 32767.0) as i16);
            }
            self.pos += self.step;
        }
        self.pos -= n as f64;
        if n > 0 {
            self.last = [input[(n - 1) * 2], input[(n - 1) * 2 + 1]];
        }
    }
}

struct Runner {
    m: machine::Machine,
    sink: Box<dyn Sink>,
    rx: Receiver<Cmd>,
    display: Arc<Mutex<Display>>,
    status: Arc<Mutex<Status>>,
    quit: Arc<AtomicBool>,
    save_path: Option<String>,
    /// the cycle each key may next change at, and its state once its queued changes are done
    key_free: [u64; 64],
    key_last: [bool; 64],
    resampler: Resampler,
    /// audio at the device's rate not yet taken by the sink
    pending: Vec<i16>,
    /// the flash revision last saved, and when the flash last changed
    saved_rev: u32,
    changed_at: Option<Instant>,
    halted: bool,
}

impl Runner {
    fn new(
        m: machine::Machine,
        sink: Box<dyn Sink>,
        rx: Receiver<Cmd>,
        display: Arc<Mutex<Display>>,
        status: Arc<Mutex<Status>>,
        quit: Arc<AtomicBool>,
        save_path: Option<String>,
    ) -> Runner {
        let resampler = Resampler::new(sink.rate());
        let saved_rev = m.soc.flash.revision;
        Runner {
            m, sink, rx, display, status, quit, save_path,
            key_free: [0; 64], key_last: [false; 64], resampler, pending: Vec::with_capacity(8192),
            saved_rev, changed_at: None, halted: false,
        }
    }

    fn key(&mut self, id: u8, down: bool) {
        if id as usize >= self.key_free.len() {
            return;
        }
        let p = &mut self.m.soc.periph;
        let (i, now, hold) = (id as usize, p.cycles, p.cycle_of_ms(KEY_MIN_MS));
        let at = self.key_free[i].max(now);
        // (a press that would wait more than two holds is dropped, and its release with it)
        if down == self.key_last[i] || (down && at - now > 2 * hold) {
            return;
        }
        self.key_last[i] = down;
        self.key_free[i] = at + hold;
        if at > now {
            p.schedule(at, Action::Key { id, down });
        } else {
            p.apply(&Action::Key { id, down });
        }
    }

    /// Returns true when the app asked to pause.
    fn apply(&mut self, c: Cmd) -> Option<bool> {
        let p = &mut self.m.soc.periph;
        match c {
            Cmd::Key { id, down } => self.key(id, down),
            Cmd::KeyVel(vel) => p.apply(&Action::KeyVel { vel: vel.clamp(1, 127) }),
            Cmd::Pressure { id, vel } => p.apply(&Action::Pressure { id, vel: vel.clamp(1, 127) }),
            Cmd::Enc { enc, clicks } => p.apply(&Action::Enc { enc, clicks }),
            Cmd::Pot(v) => p.apply(&Action::Adc { ch: 4, value: v.min(1023) }),
            Cmd::Midi(bytes) => {
                for b in bytes {
                    p.apply(&Action::Midi { b });
                }
            }
            Cmd::Pause(on) => return Some(on),
            Cmd::Save => self.save(true),
        }
        None
    }

    /// Write the save file when the flash changed: `now`, or once it has been quiet a while and the
    /// firmware is not in the middle of an erase or a program.
    fn save(&mut self, now: bool) {
        let Some(path) = self.save_path.clone() else { return };
        let rev = self.m.soc.flash.revision;
        if rev == self.saved_rev {
            self.changed_at = None;
            return;
        }
        let quiet = self.changed_at.is_some_and(|t| t.elapsed() >= SAVE_QUIET);
        if self.changed_at.is_none() {
            self.changed_at = Some(Instant::now());
        }
        if !(now || quiet) || (!now && self.m.soc.flash.busy()) {
            return;
        }
        let bytes = records(&self.m);
        let result = write_atomic(&path, &bytes);
        let mut st = self.status.lock().unwrap();
        match result {
            Ok(()) => {
                self.saved_rev = rev;
                self.changed_at = None;
                st.save_error = None;
            }
            Err(e) => st.save_error = Some(format!("the flash could not be saved: {e}")),
        }
    }

    fn publish(&mut self) {
        let leds = if self.m.soc.board == fm1_soc::Board::Smk37 { [0.0; 41] } else { self.m.soc.periph.led_shown() };
        let mut d = self.display.lock().unwrap();
        d.lcd.copy_from_slice(&self.m.soc.lcd.fb);
        d.leds = leds;
        d.seq += 1;
    }

    fn run(mut self) {
        let mut wall0 = Instant::now();
        let mut emu0 = self.m.soc.periph.ms() as f64;
        let mut last_frame = Instant::now();
        let (mut stat_at, mut stat_emu) = (Instant::now(), self.m.soc.periph.ms());
        let mut paused = false;
        let mut sink_dead = false;
        while !self.quit.load(Ordering::Relaxed) {
            // ---- input (and, while paused, wait for it)
            loop {
                let c = if paused {
                    match self.rx.recv_timeout(Duration::from_millis(200)) {
                        Ok(c) => c,
                        Err(RecvTimeoutError::Timeout) if !self.quit.load(Ordering::Relaxed) => continue,
                        Err(_) => break,
                    }
                } else {
                    match self.rx.try_recv() {
                        Ok(c) => c,
                        Err(_) => break,
                    }
                };
                if let Some(p) = self.apply(c) {
                    if p != paused {
                        paused = p;
                        if paused {
                            self.sink.pause();
                            self.save(true);
                        } else {
                            self.sink.resume();
                            // the clock starts again from here
                            wall0 = Instant::now();
                            emu0 = self.m.soc.periph.ms() as f64;
                            stat_at = Instant::now();
                            stat_emu = self.m.soc.periph.ms();
                        }
                    }
                }
                if self.quit.load(Ordering::Relaxed) {
                    break;
                }
            }
            if self.quit.load(Ordering::Relaxed) {
                break;
            }

            // ---- audio out, or run the machine for more
            let threshold = 256 * 2;
            if !self.pending.is_empty() && (self.pending.len() >= threshold || self.halted) && !sink_dead {
                match self.sink.write(&self.pending) {
                    Ok(n) => {
                        self.pending.drain(..(n * 2).min(self.pending.len()));
                    }
                    Err(e) => {
                        sink_dead = true;
                        self.status.lock().unwrap().halted.get_or_insert(format!("audio stopped: {e}"));
                    }
                }
            } else if !self.halted {
                let m = &mut self.m;
                if let Err(e) = caught(std::panic::AssertUnwindSafe(|| m.run(CHUNK))) {
                    m.halt(e.clone());
                    self.halted = true;
                    self.status.lock().unwrap().halted = Some(e);
                }
                let audio = std::mem::take(&mut self.m.soc.periph.audio);
                // (most chunks bring no audio: the DMA hands it out in halves of a few
                // milliseconds; once it streams, the sink's blocking write paces the machine)
                if self.m.soc.periph.audio_halves == 0 || sink_dead {
                    // no audio paces this yet: the wall clock does
                    let ahead = self.m.soc.periph.ms() as f64 - emu0 - wall0.elapsed().as_secs_f64() * 1000.0;
                    if ahead > CLOCK_LEAD_MS {
                        std::thread::sleep(Duration::from_millis(ahead as u64 - CLOCK_LEAD_MS as u64 / 2));
                    } else if ahead < -250.0 {
                        // far behind (a slow device): give the time up rather than race
                        wall0 = Instant::now();
                        emu0 = self.m.soc.periph.ms() as f64;
                    }
                } else if audio.is_empty() {
                } else if self.resampler.passthrough() {
                    self.pending.extend_from_slice(&audio);
                } else {
                    self.resampler.run(&audio, &mut self.pending);
                }
                // (the vector goes back to be filled again: no allocation per chunk)
                let mut audio = audio;
                audio.clear();
                self.m.soc.periph.audio = audio;
            } else {
                // halted: nothing to run, nothing to play
                std::thread::sleep(Duration::from_millis(20));
            }

            // ---- the screen and LEDs, about 60 times a second
            if last_frame.elapsed() >= Duration::from_millis(16) {
                last_frame = Instant::now();
                // (every frame, not only when the LCD changed: the LEDs fade as the eye sees them)
                self.publish();
                self.status.lock().unwrap().emu_ms = self.m.soc.periph.ms();
                self.save(false);
            }
            if stat_at.elapsed() >= Duration::from_millis(500) {
                let e = self.m.soc.periph.ms();
                let mut st = self.status.lock().unwrap();
                st.speed = (e - stat_emu) as f32 / (stat_at.elapsed().as_secs_f32() * 1000.0);
                st.emu_ms = e;
                st.underruns = self.sink.underruns();
                st.starved = starved(&self.m);
                stat_at = Instant::now();
                stat_emu = e;
            }
        }
        self.save(true);
    }
}

fn starved(m: &machine::Machine) -> u64 {
    m.soc.refill.starved as u64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resampling_keeps_the_length_and_a_constant() {
        let mut r = Resampler::new(48_000);
        let input: Vec<i16> = std::iter::repeat([1000i16, -1000]).take(44_100).flatten().collect();
        let mut out = Vec::new();
        for chunk in input.chunks(2 * 300) {
            r.run(chunk, &mut out);
        }
        let frames = out.len() / 2;
        assert!((47_990..=48_010).contains(&frames), "{frames}");
        assert!(out[200..].chunks(2).all(|f| f == [1000, -1000]));
    }

    #[test]
    fn records_round_trip() {
        // (a bare image: a blank chip, no package)
        let mut m = machine::Machine::from_image(vec![0; 0x1000], 0x0200_0000, &Default::default());
        let mut rec = 0x74000u32.to_le_bytes().to_vec();
        rec.extend(vec![0x5a; SECTOR]);
        restore(&mut m, &rec).unwrap();
        assert_eq!(records(&m), rec);
        assert!(restore(&mut m, &rec[..100]).is_err());
    }
}
