//! The front panel for a touch screen: upstream's panel drawing and hit-testing (fm1-live's
//! panel.rs, shared with its web page), driven by pointers instead of a mouse.
//!
//! Coordinates are the panel's own (`W` x `H`); the app scales its view to them. Each pointer
//! grabs what it touched first and keeps it until it lifts:
//! - a key or a button is held down; on a key, sliding to another key moves the note there
//!   (glissando) and sliding up or down on it is aftertouch; where it was touched is the velocity
//!   (low on the key is hard), as in upstream's window;
//! - an encoder turns a click per `DRAG_PER_CLICK` of drag, up or right is clockwise;
//! - the MASTER pot follows a vertical drag.

use crate::engine::Cmd;
use crate::panel::{self, Ctl, ENCS};
use std::collections::HashMap;
use std::sync::mpsc::Sender;

pub const W: usize = panel::W;
pub const H: usize = panel::H;
/// Panel units of drag per encoder click (upstream's mouse uses 8; a finger is coarser).
const DRAG_PER_CLICK: f32 = 14.0;
/// Pot units per panel unit of drag.
const POT_PER_UNIT: f32 = 4.0;
/// Frames an encoder's glow lasts after it turned.
const GLOW_FRAMES: u32 = 10;

#[derive(Clone, Copy, Debug)]
enum Grab {
    Key { id: u8, vel: u8 },
    Btn(u8),
    Enc { i: usize, acc: f32, x: f32, y: f32 },
    Pot { y: f32 },
}

pub struct Ui {
    tx: Sender<Cmd>,
    theme: usize,
    base: Vec<u32>,
    buf: Vec<u32>,
    lcd: Vec<u16>,
    leds: [f32; 41],
    down: [bool; 41],
    /// how many pointers hold each key or button
    held: [u8; 41],
    enc_clicks: [i32; 7],
    turning: [u32; 8],
    pot: u16,
    grabs: HashMap<i32, Grab>,
    drawn_seq: u64,
    dirty: bool,
}

impl Ui {
    pub fn new(tx: Sender<Cmd>, theme: usize) -> Ui {
        let theme = theme.min(panel::THEMES.len() - 1);
        Ui {
            tx,
            theme,
            base: Vec::new(),
            buf: vec![0; W * H],
            lcd: vec![0; 240 * 240],
            leds: [0.0; 41],
            down: [false; 41],
            held: [0; 41],
            enc_clicks: [0; 7],
            turning: [0; 8],
            // upstream's default: most of the way up
            pot: 900,
            grabs: HashMap::new(),
            drawn_seq: 0,
            dirty: true,
        }
    }

    /// The pot's starting value goes to the machine too.
    pub fn init_machine(&self) {
        let _ = self.tx.send(Cmd::Pot(self.pot));
    }

    pub fn theme_count() -> usize {
        panel::THEMES.len()
    }

    pub fn theme_name(i: usize) -> &'static str {
        panel::THEMES[i.min(panel::THEMES.len() - 1)].1
    }

    pub fn set_theme(&mut self, i: usize) {
        let i = i.min(panel::THEMES.len() - 1);
        if i != self.theme {
            self.theme = i;
            self.base.clear();
            self.dirty = true;
        }
    }

    fn press(&mut self, id: u8, down: bool) {
        let i = id as usize;
        if i >= self.held.len() {
            return;
        }
        if down {
            self.held[i] += 1;
            if self.held[i] == 1 {
                self.down[i] = true;
                let _ = self.tx.send(Cmd::Key { id, down: true });
            }
        } else if self.held[i] > 0 {
            self.held[i] -= 1;
            if self.held[i] == 0 {
                self.down[i] = false;
                let _ = self.tx.send(Cmd::Key { id, down: false });
            }
        }
        self.dirty = true;
    }

    fn turn(&mut self, i: usize, clicks: i32) {
        self.enc_clicks[i] += clicks;
        self.turning[i] = GLOW_FRAMES;
        let _ = self.tx.send(Cmd::Enc { enc: ENCS[i].1, clicks });
        self.dirty = true;
    }

    pub fn touch_down(&mut self, pid: i32, x: f32, y: f32) {
        self.touch_up(pid);
        let grab = match panel::hit(x, y) {
            Some(Ctl::Key(id)) => {
                let vel = panel::key_vel(id, y);
                let _ = self.tx.send(Cmd::KeyVel(vel));
                self.press(id, true);
                Grab::Key { id, vel }
            }
            Some(Ctl::Btn(id)) => {
                self.press(id, true);
                Grab::Btn(id)
            }
            Some(Ctl::Enc(i)) => Grab::Enc { i, acc: 0.0, x, y },
            Some(Ctl::Pot) => Grab::Pot { y },
            None => return,
        };
        self.grabs.insert(pid, grab);
    }

    pub fn touch_move(&mut self, pid: i32, x: f32, y: f32) {
        let Some(grab) = self.grabs.get(&pid).copied() else { return };
        let next = match grab {
            Grab::Key { id, vel } => match panel::hit(x, y) {
                Some(Ctl::Key(k)) if k != id => {
                    let v = panel::key_vel(k, y);
                    let _ = self.tx.send(Cmd::KeyVel(v));
                    self.press(id, false);
                    self.press(k, true);
                    Grab::Key { id: k, vel: v }
                }
                Some(Ctl::Key(_)) => {
                    let v = panel::key_vel(id, y);
                    if v.abs_diff(vel) >= 4 {
                        let _ = self.tx.send(Cmd::Pressure { id, vel: v });
                        Grab::Key { id, vel: v }
                    } else {
                        grab
                    }
                }
                _ => grab,
            },
            Grab::Btn(_) => grab,
            Grab::Enc { i, mut acc, x: x0, y: y0 } => {
                acc += (y0 - y) + (x - x0);
                while acc >= DRAG_PER_CLICK {
                    acc -= DRAG_PER_CLICK;
                    self.turn(i, 1);
                }
                while acc <= -DRAG_PER_CLICK {
                    acc += DRAG_PER_CLICK;
                    self.turn(i, -1);
                }
                Grab::Enc { i, acc, x, y }
            }
            Grab::Pot { y: y0 } => {
                let v = (self.pot as f32 + (y0 - y) * POT_PER_UNIT).clamp(0.0, 1023.0) as u16;
                if v != self.pot {
                    self.pot = v;
                    self.turning[7] = GLOW_FRAMES;
                    self.dirty = true;
                    let _ = self.tx.send(Cmd::Pot(v));
                }
                Grab::Pot { y }
            }
        };
        self.grabs.insert(pid, next);
    }

    pub fn touch_up(&mut self, pid: i32) {
        match self.grabs.remove(&pid) {
            Some(Grab::Key { id, .. }) | Some(Grab::Btn(id)) => self.press(id, false),
            _ => {}
        }
    }

    /// Every pointer lifted (the gesture was cancelled, the app lost focus).
    pub fn release_all(&mut self) {
        let ids: Vec<i32> = self.grabs.keys().copied().collect();
        for pid in ids {
            self.touch_up(pid);
        }
    }

    /// Draw the panel into `out` (W*H RGBA bytes, as an Android ARGB_8888 bitmap holds them) when
    /// the machine's display or the panel changed since the last draw. Returns whether it drew.
    pub fn draw(&mut self, display: &crate::engine::Display, out: &mut [u8]) -> bool {
        let glowing = self.turning.iter().any(|&t| t > 0);
        if display.seq == self.drawn_seq && !self.dirty && !glowing {
            return false;
        }
        self.drawn_seq = display.seq;
        self.dirty = false;
        self.lcd.copy_from_slice(&display.lcd);
        self.leds = display.leds;
        let theme = &panel::THEMES[self.theme].2;
        if self.base.is_empty() {
            self.base = panel::base(theme);
        }
        let st = panel::State {
            lcd: &self.lcd,
            enc_clicks: &self.enc_clicks,
            pot: self.pot,
            down: &self.down,
            leds: &self.leds,
            turning: &self.turning,
        };
        panel::draw(&mut self.buf, &self.base, &st, theme);
        for t in self.turning.iter_mut() {
            *t = t.saturating_sub(1);
        }
        // 0RGB words -> R G B A bytes
        for (p, o) in self.buf.iter().zip(out.chunks_exact_mut(4)) {
            o[0] = (p >> 16) as u8;
            o[1] = (p >> 8) as u8;
            o[2] = *p as u8;
            o[3] = 0xff;
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc;

    fn centre_of_key(id: u8) -> (f32, f32) {
        let k = panel::keys().into_iter().find(|k| k.0 == id).unwrap();
        ((k.1 + k.3 / 2) as f32, (k.2 + k.4 / 2) as f32)
    }

    #[test]
    fn a_key_is_held_while_touched_and_glides() {
        let (tx, rx) = mpsc::channel();
        let mut ui = Ui::new(tx, 0);
        let (x, y) = centre_of_key(14);
        ui.touch_down(7, x, y);
        let (x2, y2) = centre_of_key(16);
        ui.touch_move(7, x2, y2);
        ui.touch_up(7);
        let got: Vec<String> = rx.try_iter().map(|c| format!("{c:?}")).collect();
        assert_eq!(got.len(), 6, "{got:?}");
        assert!(got[1].contains("id: 14, down: true") && got[3].contains("id: 14, down: false"));
        assert!(got[4].contains("id: 16, down: true") && got[5].contains("id: 16, down: false"));
    }

    #[test]
    fn two_fingers_on_one_key_release_it_once() {
        let (tx, rx) = mpsc::channel();
        let mut ui = Ui::new(tx, 0);
        let (x, y) = centre_of_key(20);
        ui.touch_down(1, x, y);
        ui.touch_down(2, x, y);
        ui.touch_up(1);
        assert!(ui.down[20]);
        ui.touch_up(2);
        let keys = rx.try_iter().filter(|c| matches!(c, Cmd::Key { .. })).count();
        assert_eq!(keys, 2);
    }

    #[test]
    fn dragging_an_encoder_turns_it() {
        let (tx, rx) = mpsc::channel();
        let mut ui = Ui::new(tx, 0);
        let (_, enc, cx, cy, _) = ENCS[3];
        ui.touch_down(0, cx, cy);
        ui.touch_move(0, cx, cy - DRAG_PER_CLICK * 3.0 - 1.0);
        let clicks: i32 = rx.try_iter().map(|c| if let Cmd::Enc { enc: e, clicks } = c { assert_eq!(e, enc); clicks } else { 0 }).sum();
        assert_eq!(clicks, 3);
    }

    #[test]
    fn the_panel_draws() {
        let (tx, _rx) = mpsc::channel();
        let mut ui = Ui::new(tx, 0);
        let d = crate::engine::Display { lcd: vec![0xffff; 240 * 240], leds: [0.0; 41], seq: 1 };
        let mut out = vec![0u8; W * H * 4];
        assert!(ui.draw(&d, &mut out));
        assert!(!ui.draw(&d, &mut out), "nothing changed");
        assert!(out.chunks(4).any(|p| p == [255, 255, 255, 255]));
    }
}
