import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { cp, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { resolve, join } from 'node:path';
import { createInterface } from 'node:readline';
import { test } from 'node:test';
import { pathToFileURL } from 'node:url';
import { deflateSync, crc32 } from 'node:zlib';

const desktopRoot = resolve(process.env.GESTALTER_DESKTOP ?? '../theadoc-desktop');
const olymp = resolve(process.env.OLYMP_BINARY ?? '../olymp.theadoc/target/debug/olymp');
const credentials = { name: 'mobile.e2e', password: 'a guest learns café 🙂', device: 'theadoc-desktop host' };
const desktopNote = '87ec3044-2ae0-445a-9b0f-b903eb515024';
const disposalKeyPrefix = 'Disposable Queue note';

function png() {
  const width = 420, height = 256;
  const rows = Buffer.alloc(height * (width * 3 + 1));
  // A deterministic incompressible image covers more than one Olymp chunk.
  let x = 7133;
  for (let i = 0; i < rows.length; i++) {
    x ^= x << 13;
    x ^= x >>> 17;
    x ^= x << 5;
    if (i % (width * 3 + 1)) rows[i] = x & 255;
  }
  const chunk = (type, bytes) => {
    const data = Buffer.concat([Buffer.from(type), bytes]);
    const length = Buffer.alloc(4);
    length.writeUInt32BE(bytes.length);
    const checksum = Buffer.alloc(4);
    checksum.writeUInt32BE(crc32(data));
    return Buffer.concat([length, data, checksum]);
  };
  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header[8] = 8;
  header[9] = 2;
  return Buffer.concat([Buffer.from('89504e470d0a1a0a', 'hex'), chunk('IHDR', header),
    chunk('IDAT', deflateSync(rows)), chunk('IEND', Buffer.alloc(0))]);
}

async function ready(child) {
  const lines = createInterface({ input: child.stdout });
  const [line] = await once(lines, 'line');
  lines.close();
  return line;
}

async function stop(child, signal) {
  if (child.exitCode !== null || child.signalCode !== null) return;
  const ended = once(child, 'exit');
  child.kill(signal);
  return ended;
}

// Starts Olymp on a free loopback port and returns its origin.
async function service(spawned, directory) {
  const server = spawned(olymp, [], {
    stdio: ['ignore', 'pipe', 'inherit'],
    env: { ...process.env, OLYMP_DATA: directory, OLYMP_LISTEN: '127.0.0.1:0', OLYMP_SIGNUP: 'open' },
  });
  const line = await ready(server);
  return { server, origin: 'http://' + /listening on (\S+)/.exec(line)[1] };
}

const eventually = async (check, what) => {
  for (let i = 0; i < 150; i++) {
    const value = await check();
    if (value) return value;
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  assert.fail('Timed out waiting for ' + what);
};

test('Olymp 2.0 relay: mobile, desktop projection and fresh-device recovery', { timeout: 120000 }, async () => {
  const temp = await mkdtemp(join(tmpdir(), 'theadoc-mobile-proof-'));
  const processes = new Set();
  const spawned = (cmd, args, config) => {
    const child = spawn(cmd, args, config);
    processes.add(child);
    return child;
  };
  const originalFetch = globalThis.fetch;
  const replicas = [];
  let disposeDesktop;
  try {
    const runtime = join(temp, 'sdk');
    const imagePath = join(temp, 'proof.png');
    const pixels = png();
    const unknownOtherBytes = Buffer.from('opaque academic attachment alongside the PNG');
    await mkdir(runtime);
    await writeFile(imagePath, pixels);
    const unpack = spawned('tar', ['-xzf', 'vendor/thia-olymp-2.0.0.tgz', '--strip-components=2',
      '-C', runtime, 'package/web'], { stdio: 'inherit' });
    assert.equal((await once(unpack, 'exit'))[0], 0);
    await writeFile(join(runtime, 'package.json'), '{"type":"module"}');
    const sdk = await import(pathToFileURL(join(runtime, 'client.js')));
    const wasm = await readFile(join(runtime, 'opaque/opaque_bg.wasm'));
    const data = join(temp, 'olymp');
    let { server, origin } = await service(spawned, data);
    // Desktop's HTTP calls use relative /v1 paths behind its app scheme.
    globalThis.fetch = (url, options) => originalFetch(new URL(url, origin), options);

    async function mobile(stage, at = origin) {
      const child = spawned('java', ['-Djava.library.path=native/target/debug',
        '-cp', 'build/host:vendor/gson-2.11.0.jar', 'thia.gestalter.core.MobilePeer',
        stage, join(temp, 'mobile'), imagePath, at], { stdio: ['ignore', 'pipe', 'inherit'] });
      const exited = once(child, 'exit');
      let result;
      for await (const line of createInterface({ input: child.stdout })) {
        const event = JSON.parse(line);
        if (!('result' in event)) continue;
        result = event.result;
        if (stage === 'offline') child.kill('SIGKILL');
      }
      const [code, signal] = await exited;
      if (stage === 'offline') assert.equal(signal, 'SIGKILL');
      else assert.equal(code, 0, 'Mobile peer exited during ' + stage);
      assert.ok(result, 'Mobile peer did not complete ' + stage);
      return result;
    }

    // An SDK replica with an in-memory store, standing in for another device.
    function peer(active, state, chunks = new Map()) {
      let tail = Promise.resolve();
      const store = {
        scope: JSON.stringify([active.origin, active.account.id]),
        state: async () => structuredClone(state),
        save: async next => { state = structuredClone(next); },
        chunk: async id => chunks.get(id)?.slice(),
        saveChunk: async (id, bytes) => chunks.set(id, bytes.slice()),
        lock: work => {
          const next = tail.then(work);
          tail = next.catch(() => {});
          return next;
        },
      };
      const replica = new sdk.Replica(active, store);
      replicas.push(replica);
      return Object.assign(replica, { snapshot: () => [structuredClone(state), new Map(chunks)] });
    }
    const session = async (at = origin) => sdk.signIn(at, { ...credentials, wasm });

    assert.equal(await mobile('enroll'), 'No other device online');

    // The exact desktop projection and SQLite service. The host shim replaces Electron IPC,
    // remembered-session storage and the app-scheme proxy only.
    const desktopSession = await session();
    const backend = spawned(process.env.GESTALTER_PYTHON ?? 'python3.14',
      ['-B', join(desktopRoot, 'backend/service.py')], {
        stdio: ['pipe', 'pipe', 'inherit'], env: { ...process.env, XDG_DATA_HOME: join(temp, 'desktop') },
      });
    const jsonLines = createInterface({ input: backend.stdout });
    const responses = new Map();
    let nextId = 0;
    jsonLines.on('line', line => {
      const message = JSON.parse(line);
      if (message.ready) return;
      const reply = responses.get(message.id);
      if (!reply) return;
      responses.delete(message.id);
      if (message.error) reply.reject(new Error(message.error));
      else reply.accept(message.result);
    });
    globalThis.window = {
      gestalter: {
        serviceOrigin: async () => origin,
        call: (method, ...args) => new Promise((accept, reject) => {
          const id = ++nextId;
          responses.set(id, { accept, reject });
          backend.stdin.write(JSON.stringify({ id, method, args }) + '\n');
        }),
      },
      dispatchEvent() {},
    };
    globalThis.addEventListener = (event, callback) => { if (event === 'pagehide') disposeDesktop = callback; };
    globalThis.testDesktopSession = desktopSession;
    await writeFile(join(runtime, 'remembered.js'), 'export const remembered = {read: () => globalThis.testDesktopSession};');
    const desktopSource = (await readFile(join(desktopRoot, 'src/entities/workspace/olymp.js'), 'utf8'))
      .replace("const runtime = '/olymp/';", "const runtime = './';")
      .replace("runtime + 'browser.js'", "runtime + 'remembered.js'");
    await writeFile(join(runtime, 'desktop.mjs'), desktopSource);
    const desktop = await import(pathToFileURL(join(runtime, 'desktop.mjs')));
    await eventually(async () => await desktop.status() === 'No other device online', 'desktop to join the relay');
    assert.deepEqual((await desktop.devices()).map(d => [d.device, d.current, d.online]),
      [['theadoc-mobile renewed', false, false], ['theadoc-desktop host', true, true]]);

    // Another desktop-side writer, including a specialist record that the mobile editor never shows.
    const authoring = peer(await session());
    authoring.start();
    const academic = {
      kind: 'desktop-academic-appendix', id: 'citation/β',
      citation: { authors: ['Ada Chen'], locators: ['§3', null], year: 2026, restricted: false },
      attachments: ['scan', 'transcription'], extension: '\ud800 \u0000',
    };
    const academicKey = sdk.recordKey(academic);
    const academicOp = await authoring.put(academicKey, academic, [pixels, unknownOtherBytes]);
    const related = [{ kind: 'artifact', id: 'name:637572766520736b65746368626f6f6b' }];
    const desktopValue = { kind: 'note', id: desktopNote, text: 'Desktop note', related,
      title: 'Desktop title', tags: ['desktop-tag'], aliases: ['desktop alias'], extra: 'Desktop extra' };
    await authoring.put(sdk.recordKey(desktopValue), desktopValue);
    // Artifact v3: the thumbnail's bytes are the artifact's first file.
    const linkedArtifact = { ...related[0], name: 'Curve Sketchbook', primaryUrl: 'https://example.org/curves',
      urls: { archive: 'https://web.archive.org/web/2026/https://example.org/curves' },
      thumbnail: { id: 'f0c7a1d2-5b3e-4c8f-9a6d-2e1b0c9d8a7f', mediaType: 'image/png' } };
    await authoring.put(sdk.recordKey(linkedArtifact), linkedArtifact, [pixels]);
    assert.equal(await authoring.sync(), 1);
    const originalUnknown = (await authoring.records()).find(h => h.id === academicOp);
    authoring.close();
    const desktopShown = await eventually(() => desktop.call('getNote', [desktopNote]), 'the desktop note');
    assert.equal(desktopShown.text, 'Desktop note');
    const relatedArtifact = await eventually(async () => {
      const [ref] = (await desktop.call('getNote', [desktopNote])).related;
      return ref.thumbnail && ref;
    }, 'the artifact thumbnail on desktop');
    assert.equal(relatedArtifact.primaryUrl, linkedArtifact.primaryUrl);
    const thumbnailShown = await desktop.call('getImage', [linkedArtifact.thumbnail.id]);
    assert.deepEqual(Buffer.from(thumbnailShown.split(',')[1], 'base64'), pixels);

    // Offline capture survives SIGKILL and restart; an interrupted transfer stays invisible.
    const capturedKey = await mobile('offline');
    const capturedId = JSON.parse(capturedKey.substring('gestalt/'.length))[1];
    await mobile('restart');
    assert.equal(await mobile('interrupted'), 'Offline');
    assert.equal(await mobile('sync'), 'In sync with 1 device');
    const captured = await eventually(() => desktop.call('getNote', [capturedId]), 'the mobile capture');
    const shown = await desktop.call('getImage', [captured.attachments[0].id]);
    assert.match(shown, /^data:image\/png;base64,/);
    assert.deepEqual(Buffer.from(shown.split(',')[1], 'base64'), pixels);
    const disposable = (await desktop.call('listNotes', [])).find(n => n.title === disposalKeyPrefix);
    assert.ok(disposable);
    assert.equal(await mobile('queue-crud'), 'In sync with 1 device');
    const mobileEdit = await eventually(async () => {
      const note = await desktop.call('getNote', [desktopNote]);
      return note?.text === 'Updated from Queue' && note;
    }, 'the Queue edit');
    for (const field of ['title', 'aliases', 'extra']) assert.deepEqual(mobileEdit[field], desktopValue[field]);
    assert.equal(mobileEdit.related[0].relation, 'cited in');
    assert.equal(await desktop.call('getNote', [disposable.id]), null);
    disposeDesktop();
    disposeDesktop = null;

    // With desktop gone, the phone alone restores a fresh device, records it never shows included.
    const recovered = peer(await session());
    recovered.start();
    const serving = mobile('serve');
    await eventually(() => recovered.peers().length === 1, 'the phone to join');
    assert.equal(await recovered.sync(), 1);
    assert.equal(await serving, 'In sync with 1 device');
    const heads = await recovered.records();
    const preserved = heads.find(h => h.id === academicOp);
    assert.deepEqual(preserved, originalUnknown);
    assert.deepEqual(Buffer.from(await recovered.attachment(preserved.files[0])), pixels);
    assert.deepEqual(Buffer.from(await recovered.attachment(preserved.files[1])), unknownOtherBytes);
    const edited = heads.find(h => h.key === sdk.recordKey(desktopValue));
    assert.deepEqual(edited.value, { ...desktopValue, text: 'Updated from Queue', tags: ['desktop-tag', 'no-queue'],
      related: [{ ...related[0], relation: 'cited in' }] });
    assert.equal(heads.find(h => h.key === sdk.recordKey({ kind: 'note', id: disposable.id })).deleted, true);
    const artifactHead = heads.find(h => h.key === sdk.recordKey(linkedArtifact));
    assert.deepEqual(artifactHead.value, linkedArtifact);
    assert.deepEqual(Buffer.from(await recovered.attachment(artifactHead.files[0])), pixels);
    const [recoveredState, recoveredChunks] = recovered.snapshot();
    recovered.close();

    assert.equal(await mobile('switch'), 'No other device online');

    // A service move keeps accounts; the new origin's replica fills from a device online there.
    await stop(server);
    const movedData = join(temp, 'olymp-moved');
    await cp(data, movedData, { recursive: true });
    ({ server, origin } = await service(spawned, movedData));
    const there = await session(origin);
    peer(there, recoveredState, recoveredChunks).start();
    await mobile('move-origin', origin);
    console.log('Offline SIGKILL/reopen, interrupted transfer, desktop image and Queue CRUD, revocation, account deletion, fresh-device recovery of opaque records and an origin move passed over the relay.');
  } finally {
    disposeDesktop?.();
    replicas.forEach(replica => replica.close());
    globalThis.fetch = originalFetch;
    await Promise.all([...processes].map(child => stop(child)));
    await rm(temp, { recursive: true, force: true });
  }
});
