// Main-thread side of the background AI worker.
// Uses several CPU threads when the page allows it, and falls back to one thread automatically.

class AI {
  constructor() { this.w = null; this.seq = 0; this.cb = new Map(); this.ready = null; this.threads = 1; this.models = {}; }

  async _start(threads) {
    if (this.w) { this.w.terminate(); this._failAll('restarted'); }
    const [ortSrc, wasm, workerSrc] = await Promise.all([
      fetch('./lib/ort.wasm.bundle.min.mjs').then((r) => r.text()),
      fetch('./lib/ort-wasm-simd-threaded.wasm').then((r) => r.arrayBuffer()),
      fetch('./ai-worker.js').then((r) => r.text()),
    ]);
    const ortURL = URL.createObjectURL(new Blob([ortSrc], { type: 'text/javascript' }));
    this.w = new Worker(URL.createObjectURL(new Blob([workerSrc], { type: 'text/javascript' })), { type: 'module' });
    this.w.onmessage = (e) => {
      const m = e.data, c = this.cb.get(m.id); if (!c) return;
      this.cb.delete(m.id);
      if (m.error) c.rej(new Error(m.error)); else c.res(m);
    };
    this.w.onerror = (e) => { this._failAll('AI worker error: ' + (e.message || 'unknown')); };
    this.models = {};
    await this._call('init', { ortURL, wasm, threads }, [wasm]);
    this.threads = threads;
  }

  _failAll(msg) { for (const c of this.cb.values()) c.rej(new Error(msg)); this.cb.clear(); }

  _call(type, payload = {}, transfer = []) {
    return new Promise((res, rej) => {
      const id = ++this.seq; this.cb.set(id, { res, rej });
      this.w.postMessage(Object.assign({ type, id }, payload), transfer);
    });
  }

  ensure() {
    if (!this.ready) {
      const t = self.crossOriginIsolated ? Math.min(4, navigator.hardwareConcurrency || 2) : 1;
      this.ready = this._start(t).catch(() => this._start(1));
    }
    return this.ready;
  }

  async load(name, url) {
    await this.ensure();
    if (this.models[name]) return this.models[name];
    const get = async () => (await fetch(url)).arrayBuffer();
    try {
      this.models[name] = await this._call('load', { name, buf: await get() });
    } catch (e) {
      if (this.threads <= 1) throw e;
      // Multi-threading didn't work here: restart single-threaded (still off the main thread).
      console.warn('AI: falling back to 1 thread', e);
      this.ready = this._start(1); await this.ready;
      this.models[name] = await this._call('load', { name, buf: await get() });
    }
    return this.models[name];
  }

  async run(name, feeds) { return this._call('run', { name, feeds }); }

  async release(name) { if (this.models[name]) { delete this.models[name]; await this._call('release', { name }); } }
}

export const ai = new AI();
