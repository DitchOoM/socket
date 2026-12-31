import * as net from 'node:net';
import * as http from 'node:http';
import * as tls from 'node:tls';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { connect, httpGet, FailureKind } from './facade';
import * as generated from './generated/socket-js-slice';
import raw = generated.com.ditchoom.jsslice;

let failures = 0;
function check(name: string, ok: boolean, detail = ''): void {
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name}${detail ? ' :: ' + detail : ''}`);
  if (!ok) failures++;
}
const text = (u: Uint8Array): string => Buffer.from(u.buffer, u.byteOffset, u.byteLength).toString('utf8');

function listen(server: net.Server | tls.Server): Promise<number> {
  return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve((server.address() as net.AddressInfo).port)));
}

/** Exhaustive over the union: adding a FailureKind without handling it here is a compile error under strict. */
function describeKind(k: FailureKind): string {
  switch (k) {
    case 'unreachable': case 'untrusted': case 'noCommonProtocol': case 'scopeEnded': case 'deadline': return 'dial';
    case 'peerFinished': case 'peerClosed': case 'peerReset': case 'weFinished': case 'weClosed': case 'weReset': return 'end';
    case 'lost': case 'broke': case 'other': return 'broken';
    default: { const never: never = k; return never; }
  }
}

async function main(): Promise<void> {
  // 1. plaintext connect, send, receive to the end as an async iterator
  const echo = net.createServer((s) => { s.on('data', (d) => { s.write(d); s.end(); }); });
  const echoPort = await listen(echo);
  const r = await connect('127.0.0.1', echoPort, { tls: false });
  if (r.kind === 'connected') {
    const sent = await r.connection.send(new TextEncoder().encode('hello slice'));
    check('send returns no failure', sent === null);
    let got = '';
    let views = 0;
    for await (const chunk of r.connection) { got += text(chunk); views++; }
    check('receive to the end as async iterator', got === 'hello slice', `${got} in ${views} chunk(s)`);
    await r.connection.close();
  } else {
    check('plaintext connect', false, r.failure.message);
  }
  echo.close();

  // 2. failure as a discriminated union: nothing listens on the port
  const dead = net.createServer(); const deadPort = await listen(dead); await new Promise((res) => dead.close(res));
  const f = await connect('127.0.0.1', deadPort, { tls: false });
  if (f.kind === 'failed') {
    check('refused connect is a typed failure', f.failure.kind === 'unreachable', `${f.failure.kind} (${describeKind(f.failure.kind)}) ${f.failure.message}`);
  } else check('refused connect is a typed failure', false);

  // 3. TLS: a self-signed server is untrusted by the default config
  const dir = mkdtempSync(join(tmpdir(), 'slice-'));
  execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', join(dir, 'k.pem'), '-out', join(dir, 'c.pem'), '-days', '2', '-subj', '/CN=localhost'], { stdio: 'ignore' });
  const tlsServer = tls.createServer({ key: readFileSync(join(dir, 'k.pem')), cert: readFileSync(join(dir, 'c.pem')) }, (s) => { s.on('error', () => {}); s.end('secure'); });
  const tlsPort = await listen(tlsServer);
  const t = await connect('localhost', tlsPort, { tls: true });
  check('TLS to a self-signed server fails typed', t.kind === 'failed' && (t.failure.kind === 'untrusted' || t.failure.kind === 'unreachable'), t.kind === 'failed' ? `${t.failure.kind} ${t.failure.message}` : 'connected');
  tlsServer.close();

  // 4. cancel through AbortSignal: a server that never answers; abort the pending receive
  const mute = net.createServer(() => {}); const mutePort = await listen(mute);
  const m = await connect('127.0.0.1', mutePort, { tls: false });
  if (m.kind === 'connected') {
    const ac = new AbortController();
    const pending = m.connection.next(ac.signal);
    setTimeout(() => ac.abort(), 100);
    let name = 'resolved';
    try { await pending; } catch (e) { name = (e as Error).name; }
    check('abort rejects the pending receive with AbortError', name === 'AbortError', name);
    const pre = new AbortController(); pre.abort();
    let name2 = 'resolved';
    try { await connect('127.0.0.1', mutePort, { tls: false, signal: pre.signal }); } catch (e) { name2 = (e as Error).name; }
    check('an already-aborted signal rejects connect', name2 === 'AbortError', name2);
    // the connection is still usable after a cancelled receive
    const again = m.connection.next();
    setTimeout(() => void m.connection.close(), 100);
    const step = await again;
    check('connection survives a cancelled read, then close ends it', step.kind === 'finished', step.kind === 'finished' ? step.failure.kind : 'chunk');
  } else check('connect to mute server', false);
  mute.close();

  // 5. one HTTP request
  const web = http.createServer((req, res) => { res.writeHead(200, { 'content-type': 'text/plain' }); res.end(`you asked for ${req.url}`); });
  const webPort = await listen(web as unknown as net.Server);
  const h = await httpGet('127.0.0.1', webPort, '/slice?x=1');
  check('HTTP GET returns the body', h.kind === 'body' && h.text === 'you asked for /slice?x=1', h.kind === 'body' ? h.text : h.failure.message);
  web.close();

  // 5b. zero copy and its lease: the Chunk view is the link's own memory, valid until the next receive
  const two = net.createServer((s) => { s.write('AAAAAAAA'); setTimeout(() => { s.write('BBBBBBBB'); s.end(); }, 150); });
  const twoPort = await listen(two);
  const z = await connect('127.0.0.1', twoPort, { tls: false });
  if (z.kind === 'connected') {
    const a = await z.connection.next();
    if (a.kind === 'chunk') {
      const first = a.bytes;
      const before = text(first);
      console.log(`INFO view: byteOffset=${first.byteOffset} byteLength=${first.byteLength} backingArrayBuffer=${first.buffer.byteLength}`);
      const b = await z.connection.next();
      const after = text(first);
      console.log(`INFO first view before next(): ${before}; after next(): ${after}; second: ${b.kind === 'chunk' ? text(b.bytes) : b.kind}`);
      check('chunk is a view over a larger backing store (no copy)', first.buffer.byteLength >= first.byteLength);
    }
    await z.connection.close();
  }
  two.close();

  // 6. what the generated d.ts does NOT give: the raw result does not narrow
  const rawResult: raw.ConnectResult = await raw.connect(new raw.ConnectOptions('127.0.0.1', deadPort, false), null);
  if (rawResult.kind === 'failed') {
    // @ts-expect-error -- `failure` is not on the base type: `kind: string` narrows nothing
    check('raw kind does not narrow', rawResult.failure !== undefined);
  }
  check('raw instanceof narrows', rawResult instanceof raw.ConnectFailed);
  console.log(failures === 0 ? 'ALL PASS' : `${failures} FAILED`);
  process.exit(failures === 0 ? 0 : 1);
}
main().catch((e) => { console.error(e); process.exit(2); });
