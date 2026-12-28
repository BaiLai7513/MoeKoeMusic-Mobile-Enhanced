/* global __dirname */
// Route A end-to-end flow tests: real JS store + PlayerManager against a *stateful* native simulator
// implementing the Phase 1–3b contract (pending timeline → async native resolution / terminal,
// playIndex, skip, switchMode, replaceItem/seekToIndex, pause/resume/stop).
// Run: node --test scripts/player-native-flow.test.cjs
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');

function load(name, deps) {
  const src = fs.readFileSync(path.join(root, 'src/features/player', name + '.ts'), 'utf8');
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

const flush = async (n = 16) => {
  for (let i = 0; i < n; i += 1) await new Promise((resolve) => setImmediate(resolve));
};
const wait = (ms = 20) => new Promise((resolve) => setTimeout(resolve, ms));
const settle = async (ms = 20) => {
  await wait(ms);
  await flush(16);
};

function createHarness(options = {}) {
  const calls = [];
  const listeners = [];
  const tracks = options.tracks || ['A', 'B', 'C'].map((hash) => ({ hash, title: hash, durationMs: 1000 }));
  class E extends Error {
    constructor(message = 'x', reason = 'vip') {
      super(message);
      this.reason = reason;
    }
  }

  // ---------------- stateful native simulator ----------------
  const entries = [];
  const st = {
    epoch: 0,
    index: 0,
    playing: false,
    playWhenReady: false,
    terminal: false,
    errorText: null,
    failureId: 0,
    mode: 'sequence',
    shuffleActive: false,
    shuffleSeed: 0,
    queueComplete: true,
  };
  let baseOrder = [];
  let resolveToken = 0;
  let mode = 'sequence';

  const cur = () => entries[st.index];

  function snapshot() {
    const e = cur();
    const n = entries.length;
    return {
      playing: st.playing,
      buffering: Boolean(e?.pending) && st.playWhenReady && !st.terminal,
      positionMs: 0,
      durationMs: 0,
      mode,
      mediaId: e ? e.mediaId : null,
      index: n ? st.index : 0,
      nextIndex: n ? (st.index + 1) % n : -1,
      previousIndex: n ? (st.index - 1 + n) % n : -1,
      error: st.terminal ? st.errorText : null,
      epoch: st.epoch,
      jsOwnsWork: true,
      nativeOwnsWork: true,
      playWhenReady: st.playWhenReady,
      pendingSource: Boolean(e?.pending) && !st.terminal,
      terminal: st.terminal,
      failureId: st.failureId,
      targets: [],
      shuffleActive: st.shuffleActive,
      queueComplete: st.queueComplete,
    };
  }

  function emitState() {
    const snap = snapshot();
    for (const fn of listeners) fn({ ...snap });
  }

  function resolveOutcome(entry) {
    if (options.resolveEntry) return options.resolveEntry(entry);
    return { ok: true, uri: `https://cdn.example/${entry.mediaId}` };
  }

  function scheduleResolve(index) {
    const token = ++resolveToken;
    setImmediate(() => {
      if (token !== resolveToken) return;
      const e = entries[index];
      if (!e || !e.pending) return;
      const out = resolveOutcome(e);
      if (out && out.ok) {
        e.pending = false;
        e.url = out.uri;
        if (index === st.index) {
          st.terminal = false;
          st.errorText = null;
          st.playing = st.playWhenReady;
        }
        emitState();
      } else if (index === st.index) {
        st.terminal = true;
        st.failureId += 1;
        st.errorText = '这首歌暂时无法播放，请重试或手动切歌';
        st.playWhenReady = false;
        st.playing = false;
        emitState();
      }
    });
  }

  function reorderEntries(ids) {
    const byId = new Map(entries.map((e) => [e.mediaId, e]));
    const curId = cur()?.mediaId;
    entries.length = 0;
    for (const id of ids) entries.push(byId.get(id));
    st.index = Math.max(0, ids.indexOf(curId));
  }

  const sim = {};

  const native = {
    getState: async () => snapshot(),
    setPlaylist: async (items, startIndex, autoPlay, complete, newQueue) => {
      calls.push(['setPlaylist', items, startIndex, autoPlay, complete, newQueue]);
      entries.length = 0;
      for (const it of items) {
        entries.push({
          mediaId: it.mediaId,
          title: it.title,
          url: it.url,
          pending: String(it.url).startsWith('moekoe-pending://'),
        });
      }
      resolveToken++;
      st.epoch += 1;
      st.index = Math.max(0, Math.min(entries.length - 1, Math.trunc(startIndex)));
      st.terminal = false;
      st.errorText = null;
      st.playWhenReady = Boolean(autoPlay);
      st.playing = false;
      st.failureId = 0;
      st.queueComplete = complete;
      const hashes = entries.map((e) => e.mediaId);
      const sameSet = baseOrder.length === hashes.length && baseOrder.every((h) => hashes.includes(h));
      if (newQueue || !st.shuffleActive || !sameSet) baseOrder = hashes.slice();
      if (newQueue) st.shuffleSeed = 0;
      if (newQueue || !sameSet) st.shuffleActive = false;
      emitState();
      if (cur()?.pending) scheduleResolve(st.index);
      return true;
    },
    playIndex: async (index, autoPlay, retry) => {
      calls.push(['playIndex', index, autoPlay, retry]);
      const e = entries[index];
      if (!e) return { ok: false, reason: 'bad-index', index };
      if (!retry && !e.pending) {
        st.index = index;
        st.terminal = false;
        st.errorText = null;
        st.playWhenReady = Boolean(autoPlay);
        st.playing = Boolean(autoPlay);
        emitState();
        return { ok: true, index };
      }
      const out = resolveOutcome(e);
      if (out && out.ok) {
        e.pending = false;
        e.url = out.uri;
        st.index = index;
        st.terminal = false;
        st.errorText = null;
        st.playWhenReady = Boolean(autoPlay);
        st.playing = Boolean(autoPlay);
        emitState();
        return { ok: true, index };
      }
      return { ok: false, reason: 'failed', index };
    },
    skip: async (step) => {
      calls.push(['skip', step]);
      if (!entries.length) return true;
      st.index = (st.index + step + entries.length) % entries.length;
      st.terminal = false;
      st.errorText = null;
      st.playing = false;
      emitState();
      if (entries[st.index].pending) scheduleResolve(st.index);
      else {
        st.playing = st.playWhenReady;
        emitState();
      }
      return true;
    },
    switchMode: async (target) => {
      calls.push(['switchMode', target]);
      const currentHash = cur()?.mediaId;
      if (!currentHash) return { ok: false, mode: target, reason: 'stale' };
      if (mode === target) return { ok: true, mode: target, index: st.index, shuffleActive: st.shuffleActive, queueComplete: st.queueComplete };
      if (target === 'shuffle') {
        if (st.shuffleActive) {
          mode = 'shuffle';
          emitState();
          return { ok: true, mode: 'shuffle', index: st.index, shuffleActive: true, queueComplete: st.queueComplete };
        }
        if (!st.queueComplete) return { ok: false, mode: 'shuffle', reason: 'incomplete' };
        const ids = queueOrder.shuffleQueueHashes(baseOrder, currentHash, ++st.shuffleSeed);
        reorderEntries(ids);
        st.shuffleActive = true;
        mode = 'shuffle';
        emitState();
        return { ok: true, mode: 'shuffle', order: ids, base: baseOrder.slice(), index: st.index, shuffleActive: true, queueComplete: st.queueComplete };
      }
      if (target === 'sequence') {
        if (st.shuffleActive) {
          reorderEntries(baseOrder.slice());
          st.shuffleActive = false;
          mode = 'sequence';
          emitState();
          return { ok: true, mode: 'sequence', order: baseOrder.slice(), base: baseOrder.slice(), index: st.index, shuffleActive: false, queueComplete: st.queueComplete };
        }
        mode = 'sequence';
        emitState();
        return { ok: true, mode: 'sequence', index: st.index, shuffleActive: false, queueComplete: st.queueComplete };
      }
      if (target === 'single') {
        mode = 'single';
        emitState();
        return { ok: true, mode: 'single', index: st.index, shuffleActive: st.shuffleActive, queueComplete: st.queueComplete };
      }
      return { ok: false, mode: target, reason: 'bad-mode' };
    },
    setPlaybackMode: async (repeatMode, shuffleEnabled, m) => {
      calls.push(['setPlaybackMode', repeatMode, shuffleEnabled, m]);
      mode = m;
      if (m === 'sequence') st.shuffleActive = false;
      else if (m === 'shuffle') st.shuffleActive = true;
      emitState();
      return true;
    },
    appendItems: async (items, completeAfter) => {
      calls.push(['appendItems', items, completeAfter]);
      for (const it of items) {
        entries.push({ mediaId: it.mediaId, title: it.title, url: it.url, pending: String(it.url).startsWith('moekoe-pending://') });
      }
      baseOrder.push(...items.map((it) => it.mediaId));
      st.queueComplete = Boolean(completeAfter);
      return true;
    },
    removeItem: async (index, hash) => {
      calls.push(['removeItem', index, hash]);
      entries.splice(index, 1);
      baseOrder = baseOrder.filter((h) => h !== hash);
      emitState();
      return true;
    },
    replaceItem: async (index, url, metadata, epoch) => {
      calls.push(['replaceItem', index, url, metadata, epoch]);
      if (epoch !== st.epoch) return false;
      const e = entries[index];
      if (!e) return false;
      e.pending = false;
      e.url = url;
      if (index === st.index) {
        st.terminal = false;
        st.errorText = null;
      }
      emitState();
      return true;
    },
    seekToIndex: async (index, autoPlay) => {
      calls.push(['seekToIndex', index, autoPlay]);
      st.index = index;
      if (autoPlay) {
        st.playWhenReady = true;
        st.playing = true;
      }
      st.terminal = false;
      st.errorText = null;
      emitState();
      return true;
    },
    pause: async () => {
      calls.push(['pause']);
      st.playWhenReady = false;
      st.playing = false;
      emitState();
      return true;
    },
    resume: async () => {
      calls.push(['resume']);
      st.playWhenReady = true;
      if (cur() && !cur().pending) st.playing = true;
      emitState();
      return true;
    },
    stop: async () => {
      calls.push(['stop']);
      entries.length = 0;
      st.playing = false;
      st.playWhenReady = false;
      st.terminal = false;
      st.errorText = null;
      st.epoch += 1;
      baseOrder = [];
      st.shuffleActive = false;
      st.queueComplete = true;
      emitState();
      return true;
    },
    setRate: async (rate) => {
      calls.push(['setRate', rate]);
      return true;
    },
    setVolume: async (v) => {
      calls.push(['setVolume', v]);
      return true;
    },
    seekTo: async (ms) => {
      calls.push(['seekTo', ms]);
      return true;
    },
    claimRetry: async () => false,
    finishFailure: async () => true,
    setPreferredQuality: async () => true,
    setResolverSession: async () => true,
    sleepTimer: async () => true,
    fetchLyrics: async () => null,
  };

  // simulator-only helpers for tests
  sim.advance = () => {
    st.index = (st.index + 1) % entries.length;
    st.playing = false;
    st.terminal = false;
    st.errorText = null;
    emitState();
    if (entries[st.index].pending) scheduleResolve(st.index);
    else {
      st.playing = st.playWhenReady;
      emitState();
    }
  };

  const rn = {
    Platform: { OS: 'test' },
    NativeModules: { MoeKoePlayer: native },
    AppState: {
      currentState: 'background',
      addEventListener() {
        return { remove() {} };
      },
    },
    DeviceEventEmitter: {
      addListener(name, fn) {
        listeners.push(fn);
        return { remove() {} };
      },
    },
  };
  const manager = load('PlayerManager', { 'react-native': rn, '@/lib/format': { sizedImage() {} } });
  const queueOrder = load('queue-order', {});
  const store = load('store', {
    './PlayerManager': manager,
    './queue-order': queueOrder,
    'react-native': rn,
    react: { useSyncExternalStore: (_, get) => get() },
    '@/features/settings/store': { getCurrentPlaybackRate: () => 1, getCurrentAudioQuality: () => '320' },
    './lyrics': { loadLyricLines: async () => [] },
    './song-url': {
      resolveSongSource: (t, opts) =>
        options.resolveSource ? options.resolveSource(t, E, opts) : Promise.resolve({ uri: `https://js/${t.hash}`, durationMs: 1000 }),
      syncNativeResolver: async () => undefined,
      PlaybackUnavailableError: E,
    },
  });
  return { store, sim, tracks, calls };
}

test('flow: play playlist → jump pending → next → shuffle → sequence → single → pause/resume → clear', async () => {
  const h = createHarness();
  await h.store.playerActions.playTracks(h.tracks);
  await settle();
  let p = h.store.usePlayer();
  assert.equal(p.track.hash, 'A');
  assert.equal(p.playing, true);
  assert.equal(p.loading, false);
  assert.equal(p.error, '');

  // jump into a slot that was delivered as a pending placeholder: native playIndex resolves + plays it.
  await h.store.playerActions.jumpTo(2);
  await settle();
  p = h.store.usePlayer();
  assert.equal(p.track.hash, 'C');
  assert.equal(p.playing, true);
  assert.equal(p.index, 2);
  assert.equal(h.calls.filter(([op]) => op === 'playIndex').length, 1);

  // relative next wraps to an already-resolved slot.
  h.store.playerActions.next();
  await settle();
  p = h.store.usePlayer();
  assert.equal(p.track.hash, 'A');
  assert.equal(p.playing, true);

  // fixed shuffle delegated to native; metadata order follows the returned hash order.
  const ok = await h.store.playerActions.setMode('shuffle');
  await settle();
  assert.equal(ok, true);
  p = h.store.usePlayer();
  const shuffled = p.queue.map((t) => t.hash);
  assert.equal(p.mode, 'shuffle');
  assert.equal(p.playing, true);
  assert.equal(p.track.hash, 'A');
  assert.equal(shuffled[0], 'A');
  assert.equal(new Set(shuffled).size, 3);
  assert.deepEqual(shuffled.slice().sort(), ['A', 'B', 'C']);

  // sequence restores canonical order.
  const restored = await h.store.playerActions.setMode('sequence');
  await settle();
  assert.equal(restored, true);
  p = h.store.usePlayer();
  assert.deepEqual(p.queue.map((t) => t.hash), ['A', 'B', 'C']);
  assert.equal(p.mode, 'sequence');
  assert.equal(p.playing, true);

  // single keeps order/mode; playback state stays intact.
  await h.store.playerActions.setMode('single');
  await settle();
  p = h.store.usePlayer();
  assert.equal(p.mode, 'single');
  assert.deepEqual(p.queue.map((t) => t.hash), ['A', 'B', 'C']);
  assert.equal(p.playing, true);

  // pause / resume through native.
  h.store.playerActions.toggle();
  await settle();
  assert.equal(h.store.usePlayer().playing, false);
  assert.ok(h.calls.some(([op]) => op === 'pause'));
  h.store.playerActions.toggle();
  await settle();
  assert.equal(h.store.usePlayer().playing, true);

  // clearQueue resets mirror and stops native.
  h.store.playerActions.clearQueue();
  await settle();
  p = h.store.usePlayer();
  assert.equal(p.track, null);
  assert.equal(p.queue.length, 0);
  assert.ok(h.calls.some(([op]) => op === 'stop'));
});

test('flow: native auto-advance onto a pending slot adopts the index and resolves it', async () => {
  const h = createHarness();
  await h.store.playerActions.playTracks(h.tracks);
  await settle();
  assert.equal(h.store.usePlayer().track.hash, 'A');
  assert.equal(h.store.usePlayer().playing, true);

  h.sim.advance();
  await settle();
  let p = h.store.usePlayer();
  assert.equal(p.index, 1);
  assert.equal(p.track.hash, 'B');
  assert.equal(p.playing, true);
  assert.equal(p.loading, false);

  h.sim.advance();
  await settle();
  p = h.store.usePlayer();
  assert.equal(p.index, 2);
  assert.equal(p.track.hash, 'C');
  assert.equal(p.playing, true);
});

test('flow: VIP-blocked rebuild → terminal → JS notify → claim → retry via native playIndex', async () => {
  let blocked = true;
  let hooks = 0;
  const h = createHarness({
    resolveEntry: (e) => (blocked && e.mediaId === 'B' ? { ok: false } : { ok: true, uri: `https://cdn.example/${e.mediaId}` }),
    resolveSource: async (t, E) => {
      if (blocked && t.hash === 'B') throw new E('vip', 'vip');
      return { uri: `https://js/${t.hash}`, durationMs: 1000 };
    },
  });
  h.store.onVipBlockedPlayback(() => hooks++);
  await h.store.playerActions.playTracks(h.tracks.slice(0, 2));
  await settle();
  assert.equal(h.store.usePlayer().track.hash, 'A');

  await h.store.playerActions.jumpTo(1); // B: playIndex fails -> rebuild -> native terminal
  await settle();
  await wait(320);
  await flush(16);
  let p = h.store.usePlayer();
  assert.equal(p.track.hash, 'B');
  assert.equal(p.playing, false);
  assert.equal(hooks, 1, 'VIP claim hook fires from the JS terminal recovery');
  assert.match(p.error, /VIP/);

  blocked = false;
  assert.equal(h.store.retryVipBlockedTrack(), true);
  await settle();
  p = h.store.usePlayer();
  assert.equal(p.track.hash, 'B');
  assert.equal(p.playing, true);
  assert.equal(p.error, '');
  assert.deepEqual(h.calls.filter(([op]) => op === 'playIndex').at(-1), ['playIndex', 1, true, true]);
});

test('flow: terminal failure recovers through the JS one-shot chain (replaceItem + seekToIndex)', async () => {
  let jsResolved = 0;
  const h = createHarness({
    resolveEntry: (e) => (e.mediaId === 'B' ? { ok: false } : { ok: true, uri: `https://cdn.example/${e.mediaId}` }),
    resolveSource: async (t) => {
      jsResolved += 1;
      return { uri: `https://js/${t.hash}`, durationMs: 1000 };
    },
  });
  await h.store.playerActions.playTracks(h.tracks.slice(0, 2));
  await settle();
  await h.store.playerActions.jumpTo(1);
  await settle();
  await wait(320);
  await flush(20);

  const p = h.store.usePlayer();
  assert.equal(p.track.hash, 'B');
  assert.equal(p.playing, true);
  assert.equal(p.error, '');
  assert.equal(jsResolved, 1, 'exactly one JS chain attempt for the terminal recovery');
  assert.ok(h.calls.some(([op]) => op === 'replaceItem'));
  assert.deepEqual(h.calls.filter(([op]) => op === 'seekToIndex').at(-1).slice(1, 3), [1, true]);
});

test('flow: rapid switch while the first pending resolve is still scheduled settles on the latest target', async () => {
  const h = createHarness();
  await h.store.playerActions.playTracks(h.tracks);
  // Jump to C before A's scheduled native resolution fires.
  await h.store.playerActions.jumpTo(2);
  await settle(30);
  const p = h.store.usePlayer();
  assert.equal(p.track.hash, 'C');
  assert.equal(p.index, 2);
  assert.equal(p.playing, true);
  assert.equal(p.error, '');
  assert.equal(h.calls.filter(([op]) => op === 'playIndex').length, 1);
});

test('flow: after a terminal failure, next adopts the pending track paused and play resumes it', async () => {
  const h = createHarness({
    resolveEntry: (e) => (e.mediaId === 'B' ? { ok: false } : { ok: true, uri: `https://cdn.example/${e.mediaId}` }),
    resolveSource: async () => {
      throw new Error('js chain fails in this scenario');
    },
  });
  await h.store.playerActions.playTracks(h.tracks);
  await settle();
  await h.store.playerActions.jumpTo(1); // B terminal
  await settle();
  await wait(320);
  await flush(16);
  let p = h.store.usePlayer();
  assert.equal(p.track.hash, 'B');
  assert.equal(p.playing, false);
  assert.ok(p.error);

  h.store.playerActions.next(); // relative skip lands on C (pending), playWhenReady stayed false
  await settle();
  p = h.store.usePlayer();
  assert.equal(p.track.hash, 'C');
  assert.equal(p.playing, false, 'skip after a terminal pause keeps playWhenReady=false');
  assert.equal(p.error, '');

  h.store.playerActions.toggle();
  await settle();
  p = h.store.usePlayer();
  assert.equal(p.playing, true);
  assert.equal(p.error, '');
});
