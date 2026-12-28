/* global __dirname */
// Focused JS regression tests for native resolver session synchronization.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('typescript');
const root = path.resolve(__dirname, '..');
const source = fs.readFileSync(path.join(root, 'src/features/player/song-url.ts'), 'utf8');
const js = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
const flush = () => new Promise((resolve) => setImmediate(resolve));

function fixture(initialSession = {}) {
  let session = { ...initialSession };
  const resolverCalls = [];
  const qualityCalls = [];
  let release;
  const player = {
    setPreferredQuality(q) { qualityCalls.push(q); return Promise.resolve(true); },
    setResolverSession(value) {
      const copy = { ...value };
      resolverCalls.push(copy);
      if (release) {
        const pending = release;
        release = null;
        return new Promise((resolve) => { pending(); resolve(true); });
      }
      return Promise.resolve(true);
    },
  };
  const deps = {
    '@/lib/format': { normalizeDurationMs: (x) => x },
    '@/lib/kugou-api': { mobileApi: {} },
    '@/lib/kugou-api/session': { getSessionSnapshot: () => ({ ...session }) },
    './PlayerManager': { PlayerManager: player },
    '@/lib/offline-cache': { readCache: async () => null, writeCache: async () => {} },
    '@/features/settings/store': { getCurrentAudioQuality: () => '320' },
    '@/features/search/search-api': { searchSongs: async () => ({ tracks: [] }) },
    './audio-quality': { AUDIO_QUALITIES: ['128', '320', 'flac'], isAudioQuality: (x) => true, qualityFallbackChain: () => ['320'] },
  };
  const exports = {};
  new Function('exports', 'require', js)(exports, (id) => {
    assert.ok(id in deps, `unexpected import ${id}`);
    return deps[id];
  });
  return { exports, resolverCalls, qualityCalls, setSession(next) { session = { ...next }; }, holdNextCall() { return new Promise((resolve) => { release = resolve; }); } };
}

test('empty first session is sent but never memoized as valid; later token gets synced', async () => {
  const f = fixture();
  f.exports.syncNativeResolver('320');
  await flush();
  assert.deepEqual(f.resolverCalls, [{}]);
  f.setSession({ token: 'credential-A', userid: '42' });
  f.exports.syncNativeResolver('320');
  await flush();
  assert.deepEqual(f.resolverCalls[1], { token: 'credential-A', userid: '42' });
  assert.equal(JSON.stringify(f.resolverCalls).includes('credential-A'), true);
  assert.equal(JSON.stringify(f.qualityCalls).includes('credential-A'), false);
});

test('changed token starts a new generation and is sent as full session', async () => {
  const f = fixture({ token: 'credential-A', userid: '42', vip_token: 'vip-A' });
  f.exports.syncNativeResolver('320');
  await flush();
  f.setSession({ token: 'credential-B', userid: '42', vip_token: 'vip-B' });
  f.exports.syncNativeResolver('320');
  await flush();
  assert.deepEqual(f.resolverCalls[1], { token: 'credential-B', userid: '42', vip_token: 'vip-B' });
});

test('logout queues an empty native session and next session follows the clear', async () => {
  const f = fixture({ token: 'credential-A', userid: '42', dfid: 'device-id' });
  f.exports.syncNativeResolver('320');
  await flush();
  await f.exports.clearNativeResolverSession();
  assert.deepEqual(f.resolverCalls[1], {});
  f.setSession({ token: 'credential-B', userid: '43', dfid: 'device-id' });
  f.exports.syncNativeResolver('320');
  await flush();
  assert.deepEqual(f.resolverCalls[2], { token: 'credential-B', userid: '43', dfid: 'device-id' });
});

test('queued older generation cannot overwrite a newer session', async () => {
  const f = fixture();
  f.exports.syncNativeResolver('320');
  f.setSession({ token: 'credential-A', userid: '42' });
  f.exports.syncNativeResolver('320');
  f.setSession({ token: 'credential-B', userid: '42' });
  f.exports.syncNativeResolver('320');
  await flush();
  assert.deepEqual(f.resolverCalls, [{ token: 'credential-B', userid: '42' }]);
});

test('session synchronization emits no credential-bearing log message', async () => {
  const f = fixture({ token: 'secret-token', userid: '42', vip_token: 'secret-vip' });
  const prior = console.log;
  const logs = [];
  console.log = (...args) => logs.push(args.join(' '));
  try {
    f.exports.syncNativeResolver('320');
    await flush();
  } finally { console.log = prior; }
  assert.equal(logs.join(' ').includes('secret-token'), false);
  assert.equal(logs.join(' ').includes('secret-vip'), false);
});
