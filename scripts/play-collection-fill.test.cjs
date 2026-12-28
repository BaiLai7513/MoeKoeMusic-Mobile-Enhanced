/* global __dirname */
// Run with node --test scripts/play-collection-fill.test.cjs.
// Pure JS test for src/features/player/play-collection.ts with a mocked store:
// parallel page prefetch overlapped with first-track resolve, ordered appends,
// dedupe, last-page stop, failure retention + foreground resume, and cancellation.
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
const track = (hash) => ({ hash, title: hash });

function createHarness(options = {}) {
  let queueGeneration = 0;
  let foregroundListener = null;
  const appendCalls = [];
  const playCalls = [];
  let appendResult = true;

  const store = {
    isCurrentQueueGeneration: (generation) => generation === queueGeneration,
    onAppForeground: (listener) => {
      foregroundListener = listener;
      return () => {
        foregroundListener = null;
      };
    },
    playerActions: {
      playTracks: async (tracks, startIndex, complete) => {
        playCalls.push({ hashes: tracks.map((item) => item.hash), startIndex, complete });
        // 与真实 store 一致：generation 在进入 loadTrackAt 之前就同步递增，晚到的旧 playTracks 不会再改它。
        queueGeneration += 1;
        const generation = queueGeneration;
        if (options.beforePlayReturn) {
          await options.beforePlayReturn(playCalls.length);
        }
        return generation;
      },
      appendTracks: async (fresh, generation, complete) => {
        appendCalls.push({ hashes: fresh.map((item) => item.hash), generation, complete });
        return appendResult;
      },
    },
  };

  const mod = load('play-collection', { './store': store });
  return {
    mod,
    appendCalls,
    playCalls,
    setAppendResult(value) {
      appendResult = value;
    },
    bumpQueue() {
      queueGeneration += 1;
    },
    foreground() {
      foregroundListener?.();
    },
  };
}

test('prefetches remaining pages in parallel while the first track resolves, then appends in page order', async () => {
  let releasePlay;
  const playGate = new Promise((resolve) => {
    releasePlay = resolve;
  });
  const started = [];
  const gates = new Map();
  const loadPage = (page) => {
    started.push(page);
    return new Promise((resolve) => {
      gates.set(page, resolve);
    });
  };
  const h = createHarness({ beforePlayReturn: () => playGate });

  const promise = h.mod.playCollection({
    tracks: [track('A1')],
    loadedPage: 1,
    hasMore: true,
    loadPage,
  });
  await flush();

  // 首批分页在首曲解析 / 建队列尚未完成时就已经并发发出。
  assert.deepEqual([...started].sort((a, b) => a - b), [2, 3, 4, 5, 6, 7]);
  assert.equal(h.appendCalls.length, 0);

  for (const page of [2, 3, 4, 5, 6, 7]) {
    gates.get(page)({ tracks: [track(`P${page}`)], hasMore: page < 7 });
  }
  releasePlay();
  await promise;
  await flush();

  assert.deepEqual(
    h.appendCalls.map((call) => call.hashes),
    [['P2'], ['P3'], ['P4'], ['P5'], ['P6'], ['P7']]
  );
  assert.deepEqual(
    h.appendCalls.map((call) => call.complete),
    [false, false, false, false, false, true]
  );
  assert.equal(h.playCalls.length, 1);
  assert.deepEqual(h.playCalls[0], { hashes: ['A1'], startIndex: 0, complete: false });
});

test('dedupes overlapping hashes and stops at the last page (hasMore=false) even if later pages were prefetched', async () => {
  const h = createHarness();
  const pages = {
    2: { tracks: [track('A1'), track('B1')], hasMore: true },
    3: { tracks: [track('B1'), track('C1')], hasMore: false },
    4: { tracks: [track('D1')], hasMore: true },
    5: { tracks: [track('E1')], hasMore: true },
    6: { tracks: [track('F1')], hasMore: true },
    7: { tracks: [track('G1')], hasMore: true },
  };

  await h.mod.playCollection({
    tracks: [track('A1')],
    loadedPage: 1,
    hasMore: true,
    loadPage: async (page) => pages[page] || { tracks: [], hasMore: false },
  });
  await flush();

  // A1 已在初始队列、B1 在第 2/3 页重复出现：只追加新曲目且顺序与页序一致。
  assert.deepEqual(
    h.appendCalls.map((call) => call.hashes),
    [['B1'], ['C1']]
  );
  assert.deepEqual(
    h.appendCalls.map((call) => call.complete),
    [false, true]
  );
});

test('keeps progress when a page fails and resumes from the failed page on foreground', async () => {
  const h = createHarness();
  let page3Calls = 0;
  let failPage3 = true;
  const loadPage = async (page) => {
    if (page === 2) return { tracks: [track('B1')], hasMore: true };
    if (page === 3) {
      page3Calls += 1;
      if (failPage3) throw new Error('network down');
      return { tracks: [track('C1')], hasMore: false };
    }
    return { tracks: [], hasMore: false };
  };

  await h.mod.playCollection({
    tracks: [track('A1')],
    loadedPage: 1,
    hasMore: true,
    loadPage,
  });

  // 首批里第 2 页成功、第 3 页失败（预取 1 次 + 立即重试 1 次 + 1s 后再试 1 次）。
  await new Promise((resolve) => setTimeout(resolve, 1300));
  await flush();
  assert.deepEqual(
    h.appendCalls.map((call) => call.hashes),
    [['B1']],
    'page 2 is appended; page 3 failure keeps the fill resumable'
  );
  assert.equal(page3Calls, 3);

  // 网络恢复后回前台：从前一页（2）之后续补，补上第 3 页并收尾。
  failPage3 = false;
  h.foreground();
  await flush();
  assert.deepEqual(
    h.appendCalls.map((call) => call.hashes),
    [['B1'], ['C1']]
  );
  assert.deepEqual(
    h.appendCalls.map((call) => call.complete),
    [false, true]
  );
  assert.equal(page3Calls, 4);
});

test('starting a new playCollection cancels the previous fill; hasMore=false starts no fill', async () => {
  const h = createHarness();
  const resolvers = [];
  const oldLoadPage = (page) =>
    new Promise((resolve) => {
      resolvers.push(() => resolve({ tracks: [track(`OLD${page}`)], hasMore: false }));
    });

  const first = h.mod.playCollection({
    tracks: [track('A1')],
    loadedPage: 1,
    hasMore: true,
    loadPage: oldLoadPage,
  });
  await flush();

  let newPageCalls = 0;
  await h.mod.playCollection({
    tracks: [track('X1')],
    loadedPage: 1,
    hasMore: false,
    loadPage: async () => {
      newPageCalls += 1;
      return { tracks: [], hasMore: false };
    },
  });

  // 旧任务的分页请求在新队列建立后才返回：必须全部作废，不能往新队列里追加。
  for (const resolve of resolvers) resolve();
  await first;
  await flush();

  assert.equal(h.appendCalls.length, 0);
  assert.equal(newPageCalls, 0);
  assert.equal(h.playCalls.length, 2);
  assert.equal(h.playCalls[1].complete, true);
});

test('a late old playTracks completion cannot overwrite the new fill (token guard)', async () => {
  let releaseOld; const oldGate = new Promise((resolve) => { releaseOld = resolve; });
  let releaseNew; const newPage = new Promise((resolve) => { releaseNew = () => resolve({ tracks: [track('NEW2')], hasMore: false }); });
  const h = createHarness({ beforePlayReturn: (call) => (call === 1 ? oldGate : Promise.resolve()) });
  const first = h.mod.playCollection({
    tracks: [track('OLD1')], loadedPage: 1, hasMore: true,
    loadPage: async () => ({ tracks: [track('OLDPAGE')], hasMore: false }),
  });
  await flush();
  const second = h.mod.playCollection({
    tracks: [track('NEW1')], loadedPage: 1, hasMore: true,
    loadPage: async (page) => (page === 2 ? newPage : { tracks: [], hasMore: false }),
  });
  await second; await flush();
  // 旧的 playTracks 此时才返回：它已经过期，不能覆盖 activeFill 或往新队列追加。
  releaseOld(); await first; await flush();
  assert.equal(h.appendCalls.length, 0, 'stale playCollection must not append after losing the token');
  // 新队列自己的补齐任务仍然存活，能正常续补完。
  releaseNew(); await flush();
  assert.deepEqual(h.appendCalls.map((call) => call.hashes), [['NEW2']]);
});
