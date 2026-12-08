// Background AI worker: runs ONNX models off the main thread so the 3D view never freezes.
// Loaded from a blob URL; everything it needs (ORT library, wasm binary, model bytes) is passed in,
// so it never has to fetch anything itself.

let ort = null;
const sessions = {};

self.onmessage = async (e) => {
  const m = e.data;
  try {
    if (m.type === 'init') {
      ort = await import(m.ortURL);
      ort.env.logLevel = 'error';
      ort.env.wasm.wasmBinary = m.wasm;
      ort.env.wasm.numThreads = m.threads;
      ort.env.wasm.proxy = false;
      reply(m.id, { ok: true });
    } else if (m.type === 'load') {
      if (!sessions[m.name]) {
        sessions[m.name] = await ort.InferenceSession.create(m.buf, { executionProviders: ['wasm'], graphOptimizationLevel: 'all' });
      }
      const s = sessions[m.name];
      reply(m.id, { inputNames: s.inputNames, outputNames: s.outputNames });
    } else if (m.type === 'run') {
      const s = sessions[m.name];
      if (!s) throw new Error('model not loaded: ' + m.name);
      const feeds = {};
      for (const k in m.feeds) feeds[k] = new ort.Tensor('float32', m.feeds[k].data, m.feeds[k].dims);
      const t0 = performance.now();
      const out = await s.run(feeds);
      const outputs = {};
      for (const k of s.outputNames) outputs[k] = { data: out[k].data, dims: out[k].dims };
      reply(m.id, { outputs, ms: performance.now() - t0 });
    } else if (m.type === 'release') {
      if (sessions[m.name]) { try { await sessions[m.name].release(); } catch {} delete sessions[m.name]; }
      reply(m.id, { ok: true });
    }
  } catch (err) {
    self.postMessage({ id: m.id, error: String((err && err.message) || err) });
  }
};

function reply(id, data) { self.postMessage(Object.assign({ id }, data)); }
