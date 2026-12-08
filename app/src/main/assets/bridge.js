// Onyx Bubble bridge: runs quietly in Termux and passes questions + screenshots to Claude Code (your Max login).
// Listens only on this phone (127.0.0.1), never on the network.
const http = require('http');
const fs = require('fs');
const path = require('path');
const { spawn, execFile } = require('child_process');

const PORT = 8765;
const HOME = process.env.HOME;
const DIR = path.join(HOME, 'onyx-bubble');
const SHOTS = path.join(DIR, 'shots');
fs.mkdirSync(SHOTS, { recursive: true });

// Claude Code has no Android build, so it runs inside a small Ubuntu (proot-distro) in Termux.
// Our folder is shared into Ubuntu as /onyx so Claude can read the screenshots.
const UBUNTU = path.join(process.env.PREFIX || '/data/data/com.termux/files/usr', 'var/lib/proot-distro/installed-rootfs/ubuntu');
const useUbuntu = () => fs.existsSync(UBUNTU);
function claudeCmd(args) {
  if (!useUbuntu()) return { cmd: 'claude', args, cwd: DIR };
  return { cmd: 'proot-distro', cwd: DIR, args: ['login', 'ubuntu', '--bind', DIR + ':/onyx', '--work-dir', '/onyx', '--',
    '/root/.local/bin/claude', ...args] };
}
const inside = p => useUbuntu() ? p.replace(DIR, '/onyx') : p;

const SYSTEM = [
  'You are a helper inside a floating bubble on the user\'s Android phone.',
  'The user is looking at their screen right now. A screenshot of it is attached as an image file; read it first with the Read tool.',
  'Answer exactly what to do on this screen: which box, what to type, which button to tap.',
  'Be short and direct. Use plain words. No preamble.',
  'Never ask the user to share passwords or codes with you.'
].join(' ');

function send(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) });
  res.end(body);
}

function readBody(req) {
  return new Promise((ok, bad) => {
    const chunks = []; let size = 0;
    req.on('data', c => { size += c.length; if (size > 25e6) { bad(new Error('too big')); req.destroy(); } else chunks.push(c); });
    req.on('end', () => ok(Buffer.concat(chunks).toString('utf8')));
    req.on('error', bad);
  });
}

function cleanupShots() {
  try {
    const files = fs.readdirSync(SHOTS).map(f => path.join(SHOTS, f));
    const old = Date.now() - 60 * 60 * 1000;
    for (const f of files) { try { if (fs.statSync(f).mtimeMs < old) fs.unlinkSync(f); } catch (e) {} }
  } catch (e) {}
}

function ask({ question, image, session }) {
  return new Promise((ok) => {
    cleanupShots();
    let shot = '';
    if (image) {
      shot = path.join(SHOTS, 'screen-' + Date.now() + '.jpg');
      fs.writeFileSync(shot, Buffer.from(image, 'base64'));
    }
    const prompt = (shot ? `Screenshot of my screen: ${inside(shot)}\n\n` : '') + `My question: ${question}`;
    const args = ['-p', prompt, '--output-format', 'json', '--append-system-prompt', SYSTEM, '--allowedTools', 'Read'];
    if (session) args.push('--resume', session);
    const c = claudeCmd(args);
    const child = spawn(c.cmd, c.args, { cwd: c.cwd, env: process.env });
    let out = '', err = '';
    const timer = setTimeout(() => child.kill('SIGKILL'), 120000);
    child.stdout.on('data', d => out += d);
    child.stderr.on('data', d => err += d);
    child.on('error', e => { clearTimeout(timer); ok({ ok: false, error: 'Claude Code is not installed in Termux. ' + e.message }); });
    child.on('close', code => {
      clearTimeout(timer);
      try {
        const j = JSON.parse(out.trim().split('\n').pop());
        if (j.is_error) return ok({ ok: false, error: j.result || 'Claude returned an error', needsLogin: /log ?in|auth|credential/i.test(j.result || '') });
        ok({ ok: true, answer: j.result, session: j.session_id });
      } catch (e) {
        const msg = (err || out || 'No answer (exit ' + code + ')').trim().slice(-600);
        ok({ ok: false, error: msg, needsLogin: /log ?in|auth|credential|\/login/i.test(msg) });
      }
    });
  });
}

function status() {
  return new Promise(ok => {
    const c = claudeCmd(['--version']);
    execFile(c.cmd, c.args, { timeout: 30000, cwd: c.cwd }, (e, out) => {
      if (e) return ok({ ok: false, installed: false });
      ok({ ok: true, installed: true, version: String(out).trim() });
    });
  });
}

const server = http.createServer(async (req, res) => {
  try {
    if (req.method === 'GET' && req.url === '/ping') return send(res, 200, { ok: true });
    if (req.method === 'GET' && req.url === '/status') return send(res, 200, await status());
    if (req.method === 'POST' && req.url === '/ask') {
      const body = JSON.parse(await readBody(req) || '{}');
      if (!body.question) return send(res, 400, { ok: false, error: 'Empty question' });
      return send(res, 200, await ask(body));
    }
    send(res, 404, { ok: false, error: 'Not found' });
  } catch (e) {
    send(res, 500, { ok: false, error: String(e.message || e) });
  }
});

server.on('error', e => { if (e.code === 'EADDRINUSE') process.exit(0); throw e; });
server.listen(PORT, '127.0.0.1', () => console.log('Onyx Bubble bridge on 127.0.0.1:' + PORT));
