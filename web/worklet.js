// SLOOP's firmware core (sloop.wasm) running in an AudioWorklet: it renders audio and runs the UI between blocks.
// The page sends panel events and receives the screen, the key lights and the flash image (to keep in IndexedDB).
class Sloop extends AudioWorkletProcessor {
  constructor(opts) {
    super();
    const { wasm, flash } = opts.processorOptions;
    const x = (this.x = new WebAssembly.Instance(new WebAssembly.Module(wasm), {}).exports);
    this.mem = () => x.memory.buffer;
    const fp = x.sloop_flash_ptr();
    new Uint8Array(this.mem(), fp, 0x100000).fill(0xff);
    if (flash && flash.byteLength === 0x100000) new Uint8Array(this.mem(), fp, 0x100000).set(new Uint8Array(flash));
    x.sloop_init(0);
    this.audio = x.sloop_web_audio(); this.screen = x.sloop_web_screen();
    this.leds = x.sloop_web_leds(); this.midi = x.sloop_web_midi(); this.fp = fp;
    this.sx = []; this.sxBuf = x.sloop_web_sysex(); this.q = []; this.rev = -1; this.writes = x.sloop_flash_writes(); this.saveAt = 0; this.frame = 0;
    this.dkey = new Uint32Array(27); this.dbtn = new Uint32Array(14);   // UI pass of each press (a release waits one pass)
    this.port.onmessage = (e) => { if (e.data.flush) this.flushNow(); else this.q.push(e.data); };
    this.port.postMessage({ ready: true, ids: Array.from({ length: 14 }, (_, i) => x.sloop_button_id(i)) });
  }
  drain() {
    const x = this.x, q = this.q;
    while (q.length) {
      const e = q[0], passes = x.sloop_ui_passes();
      if (e.t === 'key' && !e.v && this.dkey[e.id] === passes) break;
      if (e.t === 'btn' && !e.v && this.dbtn[e.id] === passes) break;
      q.shift();
      if (e.t === 'key') { if (e.v) this.dkey[e.id] = passes; x.sloop_key(e.id, e.v); }
      else if (e.t === 'btn') { if (e.v) this.dbtn[e.id] = passes; x.sloop_button(e.id, e.v); }
      else if (e.t === 'knob') x.sloop_knob(e.id, e.v);
      else if (e.t === 'master') x.sloop_master(e.v);
      else if (e.t === 'preset') {
        const x = this.x, pp = x.sloop_web_preset(), m = this.mem();
        new Uint8Array(m, pp, 16).fill(0);
        new TextEncoder().encodeInto(e.name.replace(/[^\x20-\x7e]/g, '?').slice(0, 12), new Uint8Array(m, pp, 15));
        new Int16Array(m, pp + 16, 72).set(e.params.slice(0, 72));
        if (e.notes) { new Uint8Array(m, pp + 16 + 144, 16).set(e.notes); new Uint8Array(m, pp + 16 + 160, 16).set(e.flags || []); }
        this.port.postMessage({ preset: x.sloop_web_preset_put(-1, e.engine, Math.min(e.params.length, 72), e.notes ? 1 : 0), name: e.name });
      }
      else if (e.t === 'sysex') this.sx.push(e.data);
      else if (e.t === 'midi') { new Uint8Array(this.mem(), this.midi, 256).set(e.b); x.sloop_midi(this.midi, e.b.length); }
    }
  }
  flushNow() {
    this.x.sloop_flush();
    this.writes = this.x.sloop_flash_writes();
    this.port.postMessage({ flash: new Uint8Array(this.mem(), this.fp, 0x100000).slice().buffer }, []);
  }
  // the editor's SysEx: one frame at a time into the firmware (as the device's one buffer), the replies and pushes out
  pumpSysex() {
    const x = this.x;
    if (this.sx.length) {
      const f = this.sx[0];
      if (f.length <= 640) {
        new Uint8Array(this.mem(), this.sxBuf, f.length).set(f);
        const rc = x.sloop_sysex_in(this.sxBuf, f.length);
        if (rc === 1) return;                                  // not handled yet: next block
      }
      this.sx.shift();
    }
  }
  outSysex() {
    const n = this.x.sloop_sysex_out(this.sxBuf, 4096);
    if (!n) return;
    const b = new Uint8Array(this.mem(), this.sxBuf, n).slice();
    for (let i = 0, s = 0; i < n; i++) if (b[i] === 0xf7) { this.port.postMessage({ sysex: b.slice(s, i + 1) }); s = i + 1; }
  }
  process(_in, out) {
    const x = this.x, l = out[0][0], r = out[0][1] || l, n = l.length;
    this.drain();
    for (let o = 0; o < n; o += 32) {                          // the firmware's block: the editor is served between blocks
      const k = Math.min(32, n - o);
      this.pumpSysex();
      x.sloop_render(this.audio, k);
      const a = new Float32Array(this.mem(), this.audio, k * 2);
      for (let i = 0; i < k; i++) { l[o + i] = a[2 * i]; r[o + i] = a[2 * i + 1]; }
      this.outSysex();
    }
    if ((this.frame += n) >= 1470) {                          // ~30 Hz
      this.frame = 0;
      const rev = x.sloop_screen(this.screen);
      const lights = new Uint8Array(this.mem(), this.leds, 41);
      x.sloop_leds(this.leds);
      const m = { leds: lights.slice() };
      if (rev !== this.rev) { this.rev = rev; m.screen = new Uint16Array(this.mem(), this.screen, 57600).slice(); }
      this.port.postMessage(m);
      const w = x.sloop_flash_writes();                       // the project changed: save it a moment after the last write
      if (w !== this.writes) { this.writes = w; this.saveAt = currentTime + 1.5; }
      if (this.saveAt && currentTime >= this.saveAt) { this.saveAt = 0; this.flushNow(); }
    }
    return true;
  }
}
registerProcessor('sloop', Sloop);
