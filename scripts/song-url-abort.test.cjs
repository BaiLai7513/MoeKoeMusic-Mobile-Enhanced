/* global __dirname */
// Run with node --test scripts/song-url-abort.test.cjs.
// Pure JS tests for src/features/player/song-url.ts with mocked API/native deps:
// priority forwarding, aborted/timeout checkpoints, no JS fallback after abort, normal priv_url path.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');

function loadFile(rel, deps) {
  const src = fs.readFileSync(path.join(root, rel), 'utf8');
  const js = ts.transpileModule(src, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const exports = {};
  new Function('exports', 'require', js)(exports, (id) => {
    assert.ok(id in deps, id);
    return deps[id];
  });
  return exports;
}

function loadSongUrl(overrides = {}) {
  const calls = { resolveUrl: [], song_url_new: 0, song_url: 0, privilege_lite: 0 };
  const mobileApi = {
    async song_url_new() {
      calls.song_url_new += 1;
      return {
        status: 200,
        headers: {},
        cookie: [],
        body: { data: { url: ['http://cdn.example/priv.mp3'], extName: 'mp3', timeLength: 120 } },
      };
    },
    async song_url() {
      calls.song_url += 1;
      return { status: 200, headers: {}, cookie: [], body: { status: 0 } };
    },
    async privilege_lite() {
      calls.privilege_lite += 1;
      return { status: 200, headers: {}, cookie: [], body: { data: [] } };
    },
  };
  const audioQuality = loadFile('src/features/player/audio-quality.ts', {});
  let resolveUrlImpl = async () => null;
  const deps = {
    '@/lib/format': {
      normalizeDurationMs: (value) => {
        const n = Number(value);
        if (!Number.isFinite(n)) return 0;
        return n > 1000 ? n : n * 1000;
      },
    },
    '@/lib/kugou-api': { mobileApi },
    '@/lib/kugou-api/session': { getSessionSnapshot: () => ({}) },
    './PlayerManager': {
      PlayerManager: {
        resolveUrl: async (...args) => {
          calls.resolveUrl.push(args);
          return resolveUrlImpl(...args);
        },
        setPreferredQuality: async () => true,
        setResolverSession: async () => true,
      },
    },
    '@/lib/offline-cache': { readCache: async () => null, writeCache: async () => undefined },
    '@/features/settings/store': { getCurrentAudioQuality: () => '320' },
    '@/features/search/search-api': { searchSongs: async () => ({ tracks: [], hasMore: false }) },
    './audio-quality': audioQuality,
  };
  Object.assign(deps, overrides.deps || {});
  if (overrides.resolveUrl) resolveUrlImpl = overrides.resolveUrl;
  if (overrides.mobileApi) Object.assign(mobileApi, overrides.mobileApi);
  const mod = loadFile('src/features/player/song-url.ts', deps);
  return { mod, calls };
}

const track = { hash: 'H1', title: 'T', artist: 'A', albumAudioId: '42', durationMs: 0 };

test('native-first resolve forwards the priority flag and returns the native source', async () => {
  const h = loadSongUrl({
    resolveUrl: async () => ({
      uri: 'http://cdn.example/a.flac',
      quality: 'flac',
      extName: 'flac',
      durationMs: 120000,
      fileSize: 20_000_000,
    }),
  });
  const source = await h.mod.resolveSongSource(track, { priority: true });
  assert.equal(source.uri, 'http://cdn.example/a.flac');
  assert.equal(source.quality, 'flac');
  assert.deepEqual(h.calls.resolveUrl[0], ['H1', '42', '320', true]);
  assert.equal(h.calls.song_url_new, 0);
});

test('prefetch resolves pass priority=false and never cancel each other', async () => {
  const h = loadSongUrl({
    resolveUrl: async () => ({
      uri: 'http://cdn.example/p.mp3',
      quality: '320',
      extName: 'mp3',
      durationMs: 1000,
      fileSize: 1,
    }),
  });
  await h.mod.resolveSongSource(track, { priority: false });
  assert.equal(h.calls.resolveUrl[0][3], false);
});

test('a native { aborted: true } stops the chain without falling back to JS APIs', async () => {
  const h = loadSongUrl({ resolveUrl: async () => ({ aborted: true }) });
  await assert.rejects(
    () => h.mod.resolveSongSource(track, { priority: true }),
    (error) => error.reason === 'aborted'
  );
  assert.equal(h.calls.song_url_new, 0);
  assert.equal(h.calls.song_url, 0);
  assert.equal(h.calls.privilege_lite, 0);
});

test('a native risk block stops the chain without falling back to JS APIs', async () => {
  const h = loadSongUrl({ resolveUrl: async () => ({ risk: true }) });
  await assert.rejects(
    () => h.mod.resolveSongSource(track, { priority: true }),
    (error) => error.reason === 'risk'
  );
  assert.equal(h.calls.song_url_new, 0);
  assert.equal(h.calls.song_url, 0);
});

test('shouldAbort short-circuits before any network work', async () => {
  const h = loadSongUrl({ resolveUrl: async () => ({ uri: 'http://x/y.mp3', quality: '320', extName: 'mp3', durationMs: 1, fileSize: 1 }) });
  await assert.rejects(
    () => h.mod.resolveSongSource(track, { priority: true, shouldAbort: () => true }),
    (error) => error.reason === 'aborted'
  );
  assert.equal(h.calls.resolveUrl.length, 0);
  assert.equal(h.calls.song_url_new, 0);
});

test('the overall deadline turns into a timeout error instead of endless fallback', async () => {
  const h = loadSongUrl({ resolveUrl: async () => null });
  await assert.rejects(
    () => h.mod.resolveSongSource(track, { priority: true, deadlineMs: -1 }),
    (error) => error.reason === 'timeout'
  );
  assert.equal(h.calls.resolveUrl.length, 0);
  assert.equal(h.calls.song_url_new, 0);
});

test('abort after a failed native resolve skips the JS fallback chain', async () => {
  let aborted = false;
  const h = loadSongUrl({
    resolveUrl: async () => {
      aborted = true;
      return null;
    },
  });
  await assert.rejects(
    () => h.mod.resolveSongSource(track, { priority: true, shouldAbort: () => aborted }),
    (error) => error.reason === 'aborted'
  );
  assert.equal(h.calls.song_url_new, 0);
  assert.equal(h.calls.song_url, 0);
});

test('normal fallback still resolves through priv_url when native returns null', async () => {
  const h = loadSongUrl({ resolveUrl: async () => null });
  const source = await h.mod.resolveSongSource(track, { priority: true });
  assert.equal(source.uri, 'http://cdn.example/priv.mp3');
  assert.equal(h.calls.resolveUrl.length, 1);
  assert.equal(h.calls.song_url_new, 1);
});
