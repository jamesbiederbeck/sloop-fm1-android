//! What the Kotlin app calls: `dev.fm1port.Native`'s external functions.
//!
//! One machine at a time, kept here with its panel. Every call comes from the app's main thread
//! except `midi`, which Android's MIDI service calls on its own thread; the lock covers both.

use crate::engine::{Cmd, Engine, Options};
use crate::ui::{Ui, H, W};
use jni::objects::{JByteArray, JByteBuffer, JClass, JString};
use jni::sys::{jboolean, jfloat, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::sync::Mutex;

struct App {
    // (the panel first: its sender goes before the engine, which then stops its thread)
    ui: Ui,
    engine: Engine,
}

static APP: Mutex<Option<App>> = Mutex::new(None);

fn with_app<T>(f: impl FnOnce(&mut App) -> T) -> Option<T> {
    let mut g = APP.lock().unwrap_or_else(|p| p.into_inner());
    g.as_mut().map(f)
}

/// A panic here would cross into the JVM: it becomes a failed call instead.
fn guard<T>(fallback: T, f: impl FnOnce() -> T) -> T {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).unwrap_or(fallback)
}

fn jstr(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

/// Boot a firmware package and start it. Returns null, or why it did not start.
#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_start<'l>(
    mut env: JNIEnv<'l>,
    _: JClass<'l>,
    pkg: JByteArray<'l>,
    save_path: JString<'l>,
    latency_ms: jint,
    theme: jint,
) -> jstring {
    let result = guard(Err("the emulator failed while starting".to_string()), || {
        let pkg = env.convert_byte_array(&pkg).map_err(|e| e.to_string())?;
        let save_path: Option<String> =
            if save_path.is_null() { None } else { env.get_string(&save_path).ok().map(|s| s.into()) };
        // (the old machine stops, and saves, before the new one reads the save file)
        *APP.lock().unwrap_or_else(|p| p.into_inner()) = None;
        let sink = crate::aaudio::AAudioSink::open(latency_ms.clamp(5, 500) as u32)?;
        let engine = Engine::start(&pkg, Options { save_path, ..Default::default() }, Box::new(sink))?;
        let ui = Ui::new(engine.sender(), theme.max(0) as usize);
        ui.init_machine();
        *APP.lock().unwrap_or_else(|p| p.into_inner()) = Some(App { ui, engine });
        Ok(())
    });
    match result {
        Ok(()) => std::ptr::null_mut(),
        Err(e) => jstr(&mut env, &e),
    }
}

/// Stop the machine (it saves its flash first).
#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_stop(_: JNIEnv, _: JClass) {
    guard((), || *APP.lock().unwrap_or_else(|p| p.into_inner()) = None);
}

#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_pause(_: JNIEnv, _: JClass, on: jboolean) {
    guard((), || {
        with_app(|a| {
            a.ui.release_all();
            a.engine.send(Cmd::Pause(on != JNI_FALSE));
        });
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_save(_: JNIEnv, _: JClass) {
    guard((), || {
        with_app(|a| a.engine.send(Cmd::Save));
    });
}

/// A pointer at panel coordinates: action 0 down, 1 move, 2 up, 3 every pointer lifted.
#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_touch(_: JNIEnv, _: JClass, action: jint, pid: jint, x: jfloat, y: jfloat) {
    guard((), || {
        with_app(|a| match action {
            0 => a.ui.touch_down(pid, x, y),
            1 => a.ui.touch_move(pid, x, y),
            2 => a.ui.touch_up(pid),
            _ => a.ui.release_all(),
        });
    });
}

/// MIDI bytes for the MIDI IN jack.
#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_midi<'l>(env: JNIEnv<'l>, _: JClass<'l>, data: JByteArray<'l>, offset: jint, count: jint) {
    guard((), || {
        if offset < 0 || count <= 0 {
            return;
        }
        let mut buf = vec![0i8; count as usize];
        if env.get_byte_array_region(&data, offset, &mut buf).is_err() {
            return;
        }
        // (realtime bytes, clock and active sensing, go too: SLOOP follows MIDI clock)
        let bytes: Vec<u8> = buf.into_iter().map(|b| b as u8).collect();
        with_app(|a| a.engine.send(Cmd::Midi(bytes)));
    });
}

/// Draw the panel into a direct buffer of W*H*4 bytes (RGBA) when something changed.
#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_draw<'l>(env: JNIEnv<'l>, _: JClass<'l>, buf: JByteBuffer<'l>) -> jboolean {
    guard(JNI_FALSE, || {
        let (Ok(ptr), Ok(len)) = (env.get_direct_buffer_address(&buf), env.get_direct_buffer_capacity(&buf)) else {
            return JNI_FALSE;
        };
        if ptr.is_null() || len < W * H * 4 {
            return JNI_FALSE;
        }
        // SAFETY: a direct buffer of `len` bytes that the app keeps alive during the call and
        // reads only after it returns.
        let out = unsafe { std::slice::from_raw_parts_mut(ptr, W * H * 4) };
        with_app(|a| {
            let d = a.engine.display.lock().unwrap();
            a.ui.draw(&d, out)
        })
        .map_or(JNI_FALSE, |drew| if drew { JNI_TRUE } else { JNI_FALSE })
    })
}

/// One line on how the machine is doing ("" when none runs).
#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_status<'l>(mut env: JNIEnv<'l>, _: JClass<'l>) -> jstring {
    let line = guard(String::new(), || {
        with_app(|a| {
            let s = a.engine.status();
            if let Some(h) = &s.halted {
                return format!("Stopped: {h}");
            }
            let mut line = format!("{:.2}x real time, {} Hz, {} underruns", s.speed, s.rate, s.underruns);
            if s.starved > 0 {
                line += &format!(", {} late audio halves", s.starved);
            }
            if let Some(e) = &s.save_error {
                line += &format!(" | {e}");
            }
            line
        })
        .unwrap_or_default()
    });
    jstr(&mut env, &line)
}

#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_setTheme(_: JNIEnv, _: JClass, i: jint) {
    guard((), || {
        with_app(|a| a.ui.set_theme(i.max(0) as usize));
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_themeCount(_: JNIEnv, _: JClass) -> jint {
    Ui::theme_count() as jint
}

#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_themeName<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, i: jint) -> jstring {
    let name = Ui::theme_name(i.max(0) as usize);
    jstr(&mut env, name)
}

#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_panelWidth(_: JNIEnv, _: JClass) -> jint {
    W as jint
}

#[no_mangle]
pub extern "system" fn Java_dev_fm1port_Native_panelHeight(_: JNIEnv, _: JClass) -> jint {
    H as jint
}
