//! SLOOP's own package on the engine, as the app runs it: boots, draws its screen, plays a note
//! from a key, keeps what it saves. Skipped when the package is not there.

use fm1android::engine::{Cmd, Engine, Options, Sink, RATE};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const PKG: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/../app/src/main/assets/firmware/sloop-2.8.5.fwsc");

/// A device that takes everything at once and keeps it: the machine runs as fast as it can.
struct Tape(Arc<Mutex<Vec<i16>>>);
impl Sink for Tape {
    fn rate(&self) -> u32 {
        RATE
    }
    fn write(&mut self, frames: &[i16]) -> Result<usize, String> {
        self.0.lock().unwrap().extend_from_slice(frames);
        Ok(frames.len() / 2)
    }
}

fn wait_for(engine: &Engine, ms: u64) {
    let t = Instant::now();
    while engine.status().emu_ms < ms {
        assert!(t.elapsed() < Duration::from_secs(120), "too slow: {:?}", engine.status());
        assert!(engine.status().halted.is_none(), "{:?}", engine.status());
        std::thread::sleep(Duration::from_millis(20));
    }
}

fn peak(a: &[i16]) -> i32 {
    a.iter().map(|&s| (s as i32).abs()).max().unwrap_or(0)
}

#[test]
fn sloop_boots_draws_and_plays_a_key() {
    let Ok(pkg) = std::fs::read(PKG) else {
        eprintln!("skipped: no {PKG}");
        return;
    };
    let tape = Arc::new(Mutex::new(Vec::new()));
    let save = std::env::temp_dir().join(format!("fm1a-test-{}.sav", std::process::id()));
    let _ = std::fs::remove_file(&save);
    let t0 = Instant::now();
    let engine = Engine::start(&pkg, Options { save_path: Some(save.to_string_lossy().into()), ..Default::default() }, Box::new(Tape(tape.clone()))).unwrap();
    engine.send(Cmd::Pot(900));
    wait_for(&engine, 2500);
    let booted = t0.elapsed();
    let lit = engine.display.lock().unwrap().lcd.iter().filter(|&&p| p != 0).count();
    assert!(lit > 5000, "the screen is drawn: {lit} pixels lit");
    let quiet = tape.lock().unwrap().len();
    assert!(peak(&tape.lock().unwrap()) < 64, "silent before a key");
    // C4 is key id 14 + 7 on the panel (F3 is 14)
    engine.send(Cmd::KeyVel(100));
    engine.send(Cmd::Key { id: 21, down: true });
    wait_for(&engine, 2900);
    engine.send(Cmd::Key { id: 21, down: false });
    wait_for(&engine, 3600);
    let played = peak(&tape.lock().unwrap()[quiet..]);
    assert!(played > 1000, "a key plays a note: peak {played}");
    let st = engine.status();
    eprintln!("3.6 s emulated in {:?} (boot to 2.5 s: {booted:?}); {st:?}", t0.elapsed());
    drop(engine);
    // SLOOP keeps its settings in flash; whatever it wrote is in the save file now, as records
    if let Ok(bytes) = std::fs::read(&save) {
        assert_eq!(bytes.len() % (4096 + 4), 0);
        let _ = std::fs::remove_file(&save);
    }
}
