/* global __dirname */
// Run with node --test scripts/player-stability.test.cjs.
// Real JS store + PlayerManager; mocked RN/Media3 boundary.
// Covers: play/pause intent vs slow source resolution, queue-jump pause semantics,
// aborted resolves not counted as failures, and foreground retry of a terminal failure.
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

const flush = async (n = 12) => {
  for (let i = 0; i < n; i += 1) {
    await new Promise((resolve) => setImmediate(resolve));
  }
};

function fixture(options = {}) {
  const calls = [];
  const listeners = {};
  const appStateListeners = [];
  const tracks = ['A', 'B', 'C'].map((hash) => ({ hash, title: hash, durationMs: 1000 }));

  const PlaybackUnavailableError = class extends Error {
    constructor(message = 'x', reason = 'vip') {
      super(message);
      this.reason = reason;
    }
  };
  const state = {
    epoch: 1,
    jsOwnsWork: true,
    targets: [],
    failureId: 0,
    playWhenReady: true,
    playing: false,
    buffering: false,
    durationMs: 0,
    positionMs: 0,
    mediaId: 'A',
    index: 0,
    nextIndex: 2,
    previousIndex: 1,
    error: null,
    mode: 'sequence',
    terminal: false,
    shuffleActive: false,
    queueComplete: true,
  };
  const native = { async getState() { return { ...state }; } };
  for (const name of [
    'claimRetry', 'finishFailure', 'skip', 'setPlaybackMode', 'replaceItem', 'setPlaylist',
    'setRate', 'setVolume', 'seekToIndex', 'resume', 'pause', 'appendItems', 'removeItem', 'stop', 'seekTo',
  ]) {
    native[name] = async (...args) => {
      calls.push([name, ...args]);
      return true;
    };
  }
  // 路线 A Phase 2：原生 switchMode 的 mock（返回顺序并可同步 state 供后续 getState 使用）。
  native.switchMode = async (mode) => {
    calls.push(['switchMode', mode]);
    const result = typeof options.switchModeResult === 'function'
      ? options.switchModeResult(mode, state)
      : options.switchModeResult;
    if (!result) return null;
    if (result.ok) {
      if (Array.isArray(result.order) && result.order.length) {
        if (typeof result.index === 'number' && result.index >= 0) state.index = result.index;
        state.mediaId = result.order[state.index] ?? state.mediaId;
      }
      if (typeof result.shuffleActive === 'boolean') state.shuffleActive = result.shuffleActive;
      if (typeof result.queueComplete === 'boolean') state.queueComplete = result.queueComplete;
      if (result.mode) state.mode = result.mode;
    }
    return result;
  };
  // 路线 A Phase 3：原生 playIndex mock（默认成功；可用 setPlayIndexResult 覆盖）。
  native.playIndex = async (index, autoPlay, retry) => {
    calls.push(['playIndex', index, autoPlay, retry]);
    const configured = options.playIndexResult;
    if (configured !== undefined) {
      return typeof configured === 'function' ? configured(index, autoPlay, retry, state) : configured;
    }
    return { ok: true, index };
  };
  const rn = {
    Platform: { OS: 'test' },
    NativeModules: { MoeKoePlayer: native },
    AppState: {
      currentState: options.initialAppState || 'background',
      addEventListener(name, fn) {
        appStateListeners.push(fn);
        return { remove() {} };
      },
    },
    DeviceEventEmitter: {
      addListener(name, fn) {
        listeners[name] = fn;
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
      resolveSongSource: (t, resolveOptions) =>
        options.resolveSource
          ? options.resolveSource(t, PlaybackUnavailableError, resolveOptions)
          : Promise.resolve({ uri: t.hash, durationMs: 1000 }),
      syncNativeResolver: async () => undefined,
      PlaybackUnavailableError,
    },
  });
  return {
    store,
    state,
    tracks,
    calls,
    emit(patch) {
      Object.assign(state, patch);
      listeners['MoeKoePlayer:state']?.({ ...state });
    },
    foreground() {
      for (const fn of appStateListeners) fn('active');
    },
    setSwitchModeResult(value) {
      options.switchModeResult = value;
    },
    setPlayIndexResult(value) {
      options.playIndexResult = value;
    },
  };
}

test('pausing while a slow source resolve is in flight keeps the new track paused (setPlaylist autoPlay=false)', async () => {
  let release;
  const h = fixture({
    resolveSource: async (t) => {
      await new Promise((resolve) => {
        release = resolve;
      });
      return { uri: t.hash, durationMs: 1000 };
    },
  });
  const pending = h.store.playerActions.playTracks(h.tracks);
  await flush();
  assert.equal(h.store.usePlayer().loading, true);

  h.store.playerActions.pause();
  await flush();
  release();
  await pending;
  await flush();

  const setPlaylist = h.calls.find(([op]) => op === 'setPlaylist');
  assert.ok(setPlaylist, 'playlist must be installed');
  assert.equal(setPlaylist[3], false, 'autoPlay must be false when the user paused during loading');
  assert.ok(h.calls.some(([op]) => op === 'pause'));
  assert.equal(h.store.usePlayer().loading, false);
});

test('toggle() during loading records pause intent and does not auto-play when resolved', async () => {
  let release;
  const h = fixture({
    resolveSource: async (t) => {
      await new Promise((resolve) => {
        release = resolve;
      });
      return { uri: t.hash, durationMs: 1000 };
    },
  });
  const pending = h.store.playerActions.playTracks(h.tracks);
  await flush();
  h.store.playerActions.toggle();
  await flush();
  release();
  await pending;
  await flush();

  const setPlaylist = h.calls.find(([op]) => op === 'setPlaylist');
  assert.equal(setPlaylist[3], false);
});

test('a native pause (notification/headset) during loading also suppresses auto-play', async () => {
  let slow = false;
  let release;
  const h = fixture({
    resolveSource: async (t) => {
      if (slow) {
        await new Promise((resolve) => {
          release = resolve;
        });
      }
      return { uri: t.hash, durationMs: 1000 };
    },
  });
  // First play installs the native state listener and starts playback.
  await h.store.playerActions.playTracks([h.tracks[0]]);
  await flush();
  h.emit({ playing: true, playWhenReady: true });

  slow = true;
  const pending = h.store.playerActions.playTracks([h.tracks[0], h.tracks[1]]);
  await flush();
  // Notification pause while the new queue's first URL is still resolving.
  h.emit({ playing: false, playWhenReady: false });
  await flush();
  release();
  await pending;
  await flush();

  const setPlaylist = h.calls.filter(([op]) => op === 'setPlaylist').at(-1);
  assert.equal(setPlaylist[3], false, 'native playWhenReady true->false during loading must suppress autoPlay');
});

test('tapping a song while paused starts playback; queue jump while paused preserves pause', async () => {
  const h = fixture();
  await h.store.playerActions.playTracks(h.tracks);
  await flush();
  h.emit({ playing: true, playWhenReady: true });
  h.emit({ playing: false, playWhenReady: false });
  await flush();
  h.calls.length = 0;

  // Tap a song in the current queue while paused -> explicit play intent.
  await h.store.playerActions.playTrackNow(h.tracks[1]);
  await flush();
  assert.deepEqual(h.calls.find(([op]) => op === 'seekToIndex').slice(1, 3), [1, true]);

  // Native reports playing, then paused again; tapping a queue item (jumpTo) preserves pause.
  h.emit({ playing: true, playWhenReady: true });
  h.emit({ playing: false, playWhenReady: false });
  await flush();
  h.calls.length = 0;
  await h.store.playerActions.jumpTo(2);
  await flush();
  assert.deepEqual(h.calls.find(([op]) => op === 'seekToIndex').slice(1, 3), [2, false]);
});

test('an aborted resolve is not reported as a failure and does not install a playlist', async () => {
  const h = fixture({
    resolveSource: async (_t, ErrorClass) => {
      throw new ErrorClass('已取消', 'aborted');
    },
  });
  await h.store.playerActions.playTracks([h.tracks[0]]);
  await flush();
  assert.equal(h.store.usePlayer().error, '');
  assert.equal(h.store.usePlayer().loading, false);
  assert.equal(h.calls.filter(([op]) => op === 'setPlaylist').length, 0);
});

test('returning to foreground retries a terminal background failure once and resumes playback', async () => {
  let resolveCalls = 0;
  const h = fixture({
    resolveSource: async (t) => {
      resolveCalls += 1;
      return { uri: t.hash, durationMs: 1000 };
    },
  });
  await h.store.playerActions.playTracks([h.tracks[0]]);
  await flush();
  assert.equal(resolveCalls, 1);

  // Background failure: native marked the current item terminal, paused, epoch advanced.
  h.state.epoch = 5;
  h.state.mediaId = 'A';
  h.state.index = 0;
  h.state.terminal = true;
  h.state.error = '这首歌暂时无法播放';
  h.state.playWhenReady = false;
  h.state.playing = false;

  h.foreground();
  await new Promise((resolve) => setTimeout(resolve, 350));
  await flush(16);

  assert.equal(resolveCalls, 2, 'resume must retry the terminal source once');
  assert.deepEqual(h.calls.filter(([op]) => op === 'seekToIndex').at(-1).slice(1, 3), [0, true]);
  // One retry only: no playlist rebuild, error cleared by adopting the retried item.
  assert.equal(h.calls.filter(([op]) => op === 'setPlaylist').length, 1);
  assert.equal(h.store.usePlayer().track.hash, 'A');
  assert.equal(h.store.usePlayer().error, '');
});

test('a failed track switch stops stale native playback and keeps the error visible', async () => {
  let fail = false;
  const h = fixture({
    resolveSource: async (t) => {
      if (fail) throw new Error('no source');
      return { uri: t.hash, durationMs: 1000 };
    },
  });
  await h.store.playerActions.playTracks(h.tracks); await flush();
  h.emit({ playing: true, playWhenReady: true }); await flush();
  h.calls.length = 0;
  fail = true;
  await h.store.playerActions.playTracks([h.tracks[2]]); await flush();
  assert.ok(h.calls.some(([op]) => op === 'stop'), 'must stop the old native timeline on failed rebuild');
  assert.match(h.store.usePlayer().error, /解析失败/);
  // A late native 'stopped/empty' snapshot must not swallow the failure message.
  h.emit({ mediaId: null, index: 0, playing: false, playWhenReady: false, error: null, targets: [] });
  await flush();
  assert.match(h.store.usePlayer().error, /解析失败/);
  assert.equal(h.store.usePlayer().playing, false);
});

test('a duplicate hash in the queue replaces its own slot, not always the first', async () => {
  const dup = { hash: 'A', title: 'A2', durationMs: 1000 };
  const tracks = [{ hash: 'A', title: 'A', durationMs: 1000 }, dup, { hash: 'C', title: 'C', durationMs: 1000 }];
  const h = fixture();
  await h.store.playerActions.playTracks(tracks); await flush();
  h.calls.length = 0;
  // Native reaches the duplicate slot, which is still a pending placeholder.
  h.emit({ index: 1, mediaId: 'A', pendingSource: true, playWhenReady: true });
  await flush(16);
  const replaced = h.calls.filter(([op]) => op === 'replaceItem');
  assert.ok(replaced.length >= 1, 'duplicate slot must be resolved');
  assert.equal(replaced.at(-1)[1], 1, 'replaceItem must target slot 1, not indexOf(hash)=0');
});

test('nativeOwnsWork: JS stops prefetching and pending recovery (native scheduler owns it)', async () => {
  let resolved = 0;
  const h = fixture({
    resolveSource: async (t) => {
      resolved += 1;
      return { uri: t.hash, durationMs: 1000 };
    },
  });
  await h.store.playerActions.playTracks(h.tracks);
  await flush();
  assert.equal(resolved, 1);
  h.state.nativeOwnsWork = true;
  h.calls.length = 0;
  // Native reports a pending current plus prefetch targets: it will resolve them itself now.
  h.emit({ index: 1, mediaId: 'B', pendingSource: true, playWhenReady: true, targets: [{ index: 2, hash: 'C' }] });
  await flush(16);
  assert.equal(resolved, 1, 'nativeOwnsWork: JS must not run its old prefetch/recover chain');
  assert.equal(h.calls.filter(([op]) => op === 'replaceItem').length, 0);
  assert.equal(h.calls.filter(([op]) => op === 'claimRetry').length, 0);
  assert.equal(h.store.usePlayer().index, 1);
  assert.equal(h.store.usePlayer().track.hash, 'B');
});

test('nativeOwnsWork: transient error is left to native; terminal failure triggers one JS recovery attempt', async () => {
  let resolved = 0;
  const h = fixture({
    resolveSource: async (t) => {
      resolved += 1;
      return { uri: t.hash, durationMs: 1000 };
    },
  });
  await h.store.playerActions.playTracks([h.tracks[0]]);
  await flush();
  h.state.nativeOwnsWork = true;
  h.calls.length = 0;

  // Transient error: native refresh() retries by itself; JS must not claimRetry/recover.
  h.emit({ epoch: 2, error: '这首歌播放失败，请重试或手动切歌', playWhenReady: true, playing: false });
  await flush(16);
  assert.equal(h.calls.filter(([op]) => op === 'claimRetry').length, 0);
  assert.equal(resolved, 1);
  assert.match(h.store.usePlayer().error, /播放失败/);

  // Terminal failure: JS gets exactly one VIP-aware diagnosis/retry attempt (deduped across events).
  const terminal = { epoch: 4, terminal: true, error: '这首歌暂时无法播放，请重试或手动切歌', playWhenReady: false, playing: false };
  h.emit({ ...terminal });
  h.emit({ ...terminal });
  await new Promise((resolve) => setTimeout(resolve, 350));
  await flush(16);

  assert.equal(resolved, 2);
  assert.deepEqual(h.calls.filter(([op]) => op === 'seekToIndex').at(-1).slice(1, 3), [0, true]);
  assert.equal(h.store.usePlayer().error, '');
});

test('nativeOwnsWork: setMode delegates shuffle planning to native switchMode and adopts its order', async () => {
  const h = fixture();
  await h.store.playerActions.playTracks(h.tracks);
  await flush();
  h.state.nativeOwnsWork = true;
  h.state.shuffleActive = false;
  h.state.queueComplete = true;
  h.emit({});
  h.calls.length = 0;

  const order = ['A', 'C', 'B'];
  h.setSwitchModeResult({ ok: true, mode: 'shuffle', order, base: ['A', 'B', 'C'], index: 0, shuffleActive: true, queueComplete: true });
  const ok = await h.store.playerActions.setMode('shuffle');
  await flush();
  assert.equal(ok, true);
  assert.deepEqual(h.calls.filter(([op]) => op === 'switchMode').map(([, m]) => m), ['shuffle']);
  assert.equal(h.calls.filter(([op]) => op === 'reorderItems').length, 0, 'JS must not plan/reorder shuffle itself');
  let p = h.store.usePlayer();
  assert.deepEqual(p.queue.map((t) => t.hash), order);
  assert.equal(p.index, 0);
  assert.equal(p.track.hash, 'A');
  assert.equal(p.mode, 'shuffle');
  assert.equal(p.error, '');

  // shuffle -> sequence: native returns base order; JS restores metadata order from it.
  h.calls.length = 0;
  h.setSwitchModeResult({ ok: true, mode: 'sequence', order: ['A', 'B', 'C'], base: ['A', 'B', 'C'], index: 0, shuffleActive: false, queueComplete: true });
  const restored = await h.store.playerActions.setMode('sequence');
  await flush();
  assert.equal(restored, true);
  assert.deepEqual(h.calls.filter(([op]) => op === 'switchMode').map(([, m]) => m), ['sequence']);
  assert.equal(h.calls.filter(([op]) => op === 'reorderItems').length, 0);
  p = h.store.usePlayer();
  assert.deepEqual(p.queue.map((t) => t.hash), ['A', 'B', 'C']);
  assert.equal(p.index, 0);
  assert.equal(p.mode, 'sequence');
  assert.equal(h.state.shuffleActive, false);
});

test('nativeOwnsWork: incomplete-queue shuffle is rejected by native and surfaces the existing message', async () => {
  const h = fixture();
  await h.store.playerActions.playTracks(h.tracks, 0, false);
  await flush();
  h.state.nativeOwnsWork = true;
  h.state.queueComplete = false;
  h.state.shuffleActive = false;
  h.emit({});
  h.calls.length = 0;
  h.setSwitchModeResult({ ok: false, mode: 'shuffle', reason: 'incomplete' });
  const ok = await h.store.playerActions.setMode('shuffle');
  await flush();
  assert.equal(ok, false);
  assert.match(h.store.usePlayer().error, /随机模式需先加载完整播放列表/);
  assert.deepEqual(h.store.usePlayer().queue.map((t) => t.hash), ['A', 'B', 'C']);
  assert.equal(h.store.usePlayer().mode, 'sequence');
});

test('nativeOwnsWork: single keeps native order and only updates mode', async () => {
  const h = fixture();
  await h.store.playerActions.playTracks(h.tracks);
  await flush();
  h.state.nativeOwnsWork = true;
  h.emit({});
  h.calls.length = 0;
  h.setSwitchModeResult({ ok: true, mode: 'single', index: 0, shuffleActive: false, queueComplete: true });
  const ok = await h.store.playerActions.setMode('single');
  await flush();
  assert.equal(ok, true);
  assert.deepEqual(h.store.usePlayer().queue.map((t) => t.hash), ['A', 'B', 'C']);
  assert.equal(h.store.usePlayer().mode, 'single');
  assert.equal(h.calls.filter(([op]) => op === 'reorderItems').length, 0);
});

test('nativeOwnsWork: snapshot shuffleActive drives the JS removal guard', async () => {
  const h = fixture();
  await h.store.playerActions.playTracks(h.tracks);
  await flush();
  h.state.nativeOwnsWork = true;
  h.emit({ shuffleActive: true, queueComplete: true });
  await flush();
  h.calls.length = 0;
  h.store.playerActions.removeAt(1);
  await flush();
  assert.match(h.store.usePlayer().error, /随机播放期间暂不支持删除队列曲目/);
  assert.equal(h.calls.filter(([op]) => op === 'removeItem').length, 0);
});

test('nativeOwnsWork: queue jump delegates to native playIndex and adopts without JS resolution', async () => {
  let resolved = 0;
  const h = fixture({ resolveSource: async (t) => { resolved += 1; return { uri: t.hash, durationMs: 1000 }; } });
  await h.store.playerActions.playTracks(h.tracks);
  await flush();
  assert.equal(resolved, 1);
  h.state.nativeOwnsWork = true;
  h.emit({});
  h.calls.length = 0;
  await h.store.playerActions.jumpTo(2);
  await flush(16);
  assert.deepEqual(h.calls.filter(([op]) => op === 'playIndex'), [['playIndex', 2, true, false]]);
  assert.equal(resolved, 1, 'must not call JS resolveSongSource for a native-handled jump');
  assert.equal(h.calls.filter(([op]) => op === 'replaceItem').length, 0);
  assert.equal(h.calls.filter(([op]) => op === 'seekToIndex').length, 0, 'native playIndex does the seek itself');
  assert.equal(h.store.usePlayer().index, 2);
  assert.equal(h.store.usePlayer().track.hash, 'C');
  assert.equal(h.store.usePlayer().loading, false);
});

test('nativeOwnsWork: playIndex failure falls back to a native-owned rebuild (pending timeline)', async () => {
  let resolved = 0;
  const h = fixture({ resolveSource: async (t) => { resolved += 1; return { uri: t.hash, durationMs: 1000 }; } });
  await h.store.playerActions.playTracks(h.tracks);
  await flush();
  h.state.nativeOwnsWork = true;
  h.emit({});
  h.calls.length = 0;
  h.setPlayIndexResult({ ok: false, reason: 'failed', index: 2 });
  await h.store.playerActions.jumpTo(2);
  await flush(20);
  assert.deepEqual(h.calls.filter(([op]) => op === 'playIndex').map(([, i]) => i), [2]);
  assert.equal(resolved, 1, 'fallback rebuild is native-owned too: no JS resolveSongSource');
  const setPlaylist = h.calls.filter(([op]) => op === 'setPlaylist');
  assert.equal(setPlaylist.length, 1);
  assert.ok(setPlaylist[0][1].every((it) => it.url.startsWith('moekoe-pending://')), 'fallback rebuild dispatches a pending timeline');
  assert.equal(setPlaylist[0][2], 2, 'startIndex');
  assert.equal(setPlaylist[0][3], true, 'autoPlay carries wantPlay=true');
  assert.equal(h.store.usePlayer().track.hash, 'C');
  assert.equal(h.store.usePlayer().loading, false);
});

test('nativeOwnsWork: an aborted playIndex result stops the switch instead of rebuilding', async () => {
  const h = fixture();
  await h.store.playerActions.playTracks(h.tracks);
  await flush();
  h.state.nativeOwnsWork = true;
  h.emit({});
  h.calls.length = 0;
  h.setPlayIndexResult({ ok: false, reason: 'aborted', index: 1 });
  await h.store.playerActions.jumpTo(1);
  await flush(16);
  assert.equal(h.calls.filter(([op]) => op === 'setPlaylist').length, 0, 'must not rebuild on a superseded switch');
  assert.equal(h.store.usePlayer().loading, false);
});

test('nativeOwnsWork: retry from the error state passes retry=true to native playIndex', async () => {
  const h = fixture();
  await h.store.playerActions.playTracks(h.tracks);
  await flush();
  h.state.nativeOwnsWork = true;
  h.emit({ error: '播放失败，请重试', playWhenReady: true, playing: false });
  await flush(16);
  h.calls.length = 0;
  h.store.playerActions.toggle();
  await flush(20);
  assert.deepEqual(h.calls.filter(([op]) => op === 'playIndex'), [['playIndex', 0, true, true]]);
  assert.equal(h.store.usePlayer().loading, false);
  assert.equal(h.store.usePlayer().error, '');
});

test('nativeOwnsWork: playTracks rebuild hands a pending timeline to native instead of JS pre-resolving', async () => {
  let resolved = 0;
  const h = fixture({ resolveSource: async (t) => { resolved += 1; return { uri: t.hash, durationMs: 1000 }; } });
  h.state.nativeOwnsWork = true; // 首启：还没有快照，probe 会从 getState 拿到
  await h.store.playerActions.playTracks(h.tracks);
  await flush(16);
  assert.equal(resolved, 0, 'native-owned rebuild must not call JS resolveSongSource');
  const call = h.calls.find(([op]) => op === 'setPlaylist');
  assert.ok(call, 'setPlaylist must be dispatched');
  const items = call[1];
  assert.equal(items.length, 3);
  assert.ok(items.every((it) => it.url.startsWith('moekoe-pending://')), 'current track is delivered as pending too');
  assert.equal(call[2], 0, 'startIndex');
  assert.equal(call[3], true, 'autoPlay');
  assert.equal(call[4], true, 'queueComplete');
  assert.equal(call[5], true, 'newQueue');
  assert.equal(h.store.usePlayer().loading, false);
  assert.equal(h.store.usePlayer().track.hash, 'A');
  assert.equal(h.store.usePlayer().index, 0);
});

test('nativeOwnsWork: a native-owned rebuild that reaches terminal failure gets the JS one-shot recovery', async () => {
  let resolved = 0;
  const h = fixture({ resolveSource: async (t) => { resolved += 1; return { uri: t.hash, durationMs: 1000 }; } });
  h.state.nativeOwnsWork = true;
  await h.store.playerActions.playTracks(h.tracks);
  await flush(16);
  assert.equal(resolved, 0);
  // 原生解析失败 -> terminal 快照
  h.state.epoch = 7;
  h.state.mediaId = 'A';
  h.state.index = 0;
  h.state.terminal = true;
  h.state.error = '这首歌暂时无法播放';
  h.state.playWhenReady = false;
  h.state.playing = false;
  h.emit({});
  await new Promise((resolve) => setTimeout(resolve, 350));
  await flush(16);
  assert.equal(resolved, 1, 'terminal failure triggers exactly one JS chain attempt');
  assert.equal(h.calls.filter(([op]) => op === 'replaceItem').length, 1);
  assert.deepEqual(h.calls.filter(([op]) => op === 'seekToIndex').at(-1).slice(1, 3), [0, true]);
  assert.equal(h.store.usePlayer().error, '');
});

test('nativeOwnsWork: VIP-blocked native rebuild still notifies the claim flow and can be retried', async () => {
  let blocked = true;
  let resolved = 0;
  let hooks = 0;
  const h = fixture({
    resolveSource: async (t, E) => {
      resolved += 1;
      if (blocked) throw new E('vip', 'vip');
      return { uri: t.hash, durationMs: 1000 };
    },
  });
  h.state.nativeOwnsWork = true;
  h.store.onVipBlockedPlayback(() => hooks++);
  await h.store.playerActions.playTracks(h.tracks);
  await flush(16);
  assert.equal(resolved, 0);
  h.state.epoch = 3;
  h.state.terminal = true;
  h.state.error = '这首歌暂时无法播放';
  h.state.playWhenReady = false;
  h.state.playing = false;
  h.emit({});
  await new Promise((resolve) => setTimeout(resolve, 350));
  await flush(16);
  assert.equal(resolved, 1);
  assert.equal(hooks, 1, 'VIP claim hook must fire from the JS terminal recovery');
  assert.match(h.store.usePlayer().error, /VIP/);
  blocked = false;
  assert.equal(h.store.retryVipBlockedTrack(), true);
  await flush(16);
  assert.deepEqual(h.calls.filter(([op]) => op === 'playIndex').at(-1), ['playIndex', 0, true, true], 'VIP retry uses native playIndex(retry=true)');
  assert.equal(h.store.usePlayer().error, '');
});

test('nativeOwnsWork: playTrackNow inserts after current and rebuilds a pending native timeline', async () => {
  const h = fixture();
  h.state.nativeOwnsWork = true;
  await h.store.playerActions.playTracks(h.tracks);
  await flush(16);
  h.calls.length = 0;
  const extra = { hash: 'D', title: 'D', durationMs: 1000 };
  await h.store.playerActions.playTrackNow(extra);
  await flush(16);
  const call = h.calls.find(([op]) => op === 'setPlaylist');
  assert.ok(call, 'insert must rebuild via native setPlaylist');
  const items = call[1];
  assert.deepEqual(items.map((it) => it.mediaId), ['A', 'D', 'B', 'C']);
  assert.equal(call[2], 1, 'startIndex = inserted slot');
  assert.equal(call[3], true, 'autoPlay');
  assert.equal(call[5], false, 'insert is not a brand-new queue');
  assert.equal(h.store.usePlayer().queue.length, 4);
  assert.equal(h.store.usePlayer().track.hash, 'D');
  assert.equal(h.store.usePlayer().index, 1);
});

test('nativeOwnsWork: appendTracks passes completeness to native and keeps shuffle gated until complete', async () => {
  const h = fixture();
  h.state.nativeOwnsWork = true;
  h.state.queueComplete = false; // mirrors native after setPlaylist(complete=false)
  const gen = await h.store.playerActions.playTracks(h.tracks, 0, false);
  await flush(16);
  h.calls.length = 0;
  const ok = await h.store.playerActions.appendTracks([{ hash: 'D', title: 'D', durationMs: 1000 }], gen, false);
  assert.equal(ok, true);
  const app = h.calls.find(([op]) => op === 'appendItems');
  assert.ok(app);
  assert.equal(app[2], false, 'completeAfterAppend=false');
  assert.deepEqual(app[1].map((it) => it.mediaId), ['D']);
  assert.equal(h.store.usePlayer().queue.length, 4);
  assert.equal(h.store.usePlayer().queue[3].hash, 'D');
  h.calls.length = 0;
  h.setSwitchModeResult({ ok: false, mode: 'shuffle', reason: 'incomplete' });
  const shuffled = await h.store.playerActions.setMode('shuffle');
  assert.equal(shuffled, false);
  assert.match(h.store.usePlayer().error, /随机模式需先加载完整播放列表/);
});

test('nativeOwnsWork: removeAt(non-current) uses native removeItem; skip stays native-relative', async () => {
  const h = fixture();
  h.state.nativeOwnsWork = true;
  await h.store.playerActions.playTracks(h.tracks);
  await flush(16);
  h.calls.length = 0;
  h.store.playerActions.removeAt(2);
  await flush(16);
  assert.deepEqual(h.calls.filter(([op]) => op === 'removeItem').map(([, i, hash]) => [i, hash]), [[2, 'C']]);
  assert.deepEqual(h.store.usePlayer().queue.map((t) => t.hash), ['A', 'B']);
  h.calls.length = 0;
  h.store.playerActions.next();
  await flush(16);
  assert.deepEqual(h.calls.filter(([op]) => op === 'skip'), [['skip', 1]]);
  assert.equal(h.calls.filter(([op]) => op === 'setPlaylist').length, 0);
});

test('nativeOwnsWork: toggle pause pauses natively; clearQueue stops and resets the mirror', async () => {
  const h = fixture();
  h.state.nativeOwnsWork = true;
  await h.store.playerActions.playTracks(h.tracks);
  await flush(16);
  h.emit({ playing: true, playWhenReady: true });
  await flush(16);
  h.calls.length = 0;
  h.store.playerActions.toggle();
  await flush(16);
  assert.equal(h.calls.filter(([op]) => op === 'pause').length, 1);
  h.store.playerActions.clearQueue();
  await flush(16);
  assert.equal(h.calls.filter(([op]) => op === 'stop').length, 1);
  assert.equal(h.store.usePlayer().track, null);
  assert.equal(h.store.usePlayer().queue.length, 0);
});

test('terminal self-heal resumes at the failure position instead of restarting from 0', async () => {
  let resolved = 0;
  const h = fixture({ resolveSource: async (t) => { resolved += 1; return { uri: t.hash, durationMs: 1000 }; } });
  await h.store.playerActions.playTracks([h.tracks[0]]);
  await flush();
  h.state.nativeOwnsWork = true;
  h.emit({});
  h.state.epoch = 4;
  h.state.terminal = true;
  h.state.error = '这首歌暂时无法播放';
  h.state.playWhenReady = false;
  h.state.playing = false;
  h.state.positionMs = 42000;
  h.state.durationMs = 180000;
  h.emit({});
  await new Promise((r) => setTimeout(r, 350));
  await flush(16);

  assert.equal(resolved, 2);
  const ops = h.calls.filter(([op]) => op === 'seekToIndex' || op === 'seekTo' || op === 'resume').slice(-3);
  assert.deepEqual(ops, [['seekToIndex', 0, false], ['seekTo', 42000], ['resume']]);
  assert.equal(h.store.usePlayer().error, '');
  assert.equal(h.store.usePlayerProgress().positionMs, 42000);
});

test('terminal auto-retry is cooldown-limited and an explicit reload clears it', async () => {
  let resolved = 0;
  const h = fixture({ resolveSource: async (t) => { resolved += 1; return { uri: t.hash, durationMs: 1000 }; } });
  await h.store.playerActions.playTracks(h.tracks);
  await flush();
  h.state.nativeOwnsWork = true;
  h.emit({});

  const terminal = (epoch) => {
    h.state.epoch = epoch;
    h.state.terminal = true;
    h.state.error = '这首歌暂时无法播放';
    h.state.playWhenReady = false;
    h.state.playing = false;
    h.emit({});
  };

  terminal(4);
  await new Promise((r) => setTimeout(r, 350));
  await flush(16);
  assert.equal(resolved, 2, 'first terminal failure triggers the JS one-shot recovery');

  terminal(5);
  await new Promise((r) => setTimeout(r, 350));
  await flush(16);
  assert.equal(resolved, 2, 'cooldown blocks a repeated automatic recovery (no restart loop)');
  assert.match(h.store.usePlayer().error, /暂时无法播放/);

  // 用户主动重新加载（重建队列）→ 清冷却，可再次自愈一次
  await h.store.playerActions.playTracks(h.tracks.slice(0, 2));
  await flush(16);
  terminal(6);
  await new Promise((r) => setTimeout(r, 350));
  await flush(16);
  assert.equal(resolved, 3);
  assert.equal(h.store.usePlayer().error, '');
});
