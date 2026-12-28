/* global __dirname */
// Run with node --test scripts/player-transport.test.cjs. Real JS store/bridge,
// mocked RN/Media3 boundary; no device, network, or account required.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('typescript');
const root = path.resolve(__dirname, '..');
function load(name, deps) {
  const src = fs.readFileSync(path.join(root, 'src/features/player', name + '.ts'), 'utf8');
  const js = ts.transpileModule(src, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const exports = {};
  new Function('exports', 'require', js)(exports, (id) => { assert.ok(id in deps, id); return deps[id]; });
  return exports;
}
const flush = () => new Promise((resolve) => setImmediate(resolve));
function fixture(resolveSource = async t => ({ uri: t.hash, durationMs: 100 }), reorderResult = true) {
  class PlaybackUnavailableError extends Error { constructor(reason) { super(reason); this.reason = reason; } }
  const calls = [], listeners = {}, tracks = ['A', 'B', 'C'].map(hash => ({ hash, title: hash }));
  const state = { epoch: 1, jsOwnsWork: true, targets: [], failureId: 0, playWhenReady: true, playing: false, buffering: false, durationMs: 0, positionMs: 0, mediaId: 'A', index: 0, nextIndex: 2, previousIndex: 1, error: null, mode: 'sequence' };
  const native = { async getState() { return { ...state }; } };
  for (const name of ['claimRetry', 'finishFailure', 'skip', 'setPlaybackMode', 'replaceItem', 'setPlaylist', 'setRate', 'setVolume', 'seekToIndex', 'resume', 'pause', 'appendItems', 'removeItem']) {
    native[name] = async (...args) => { calls.push([name, ...args]); return true; };
  }
  native.reorderItems = async (ids, currentId, epoch, mode) => {
    calls.push(['reorderItems', [...ids], currentId, epoch, mode]);
    if (!reorderResult) return false;
    state.mode = mode;
    return true;
  };
  const rn = { Platform: { OS: 'test' }, NativeModules: { MoeKoePlayer: native }, AppState: { currentState: 'background', addEventListener() {} }, DeviceEventEmitter: { addListener(name, f) { listeners[name] = f; return { remove() {} }; } } };
  const manager = load('PlayerManager', { 'react-native': rn, '@/lib/format': { sizedImage() {} } });
  const queueOrder = load('queue-order', {});
  const store = load('store', { './PlayerManager': manager, './queue-order': queueOrder, 'react-native': rn, react: { useSyncExternalStore: (_, get) => get() }, '@/features/settings/store': { getCurrentPlaybackRate: () => 1 }, './lyrics': { loadLyricLines: async () => [] }, './song-url': { resolveSongSource: t => resolveSource(t, PlaybackUnavailableError), PlaybackUnavailableError } });
  return { store, state, tracks, calls, emit(x) { Object.assign(state, x); listeners['MoeKoePlayer:state']({ ...state }); } };
}
test('fixed shuffle uses identity reorder once and sequence restores canonical order', async () => {
  const {store, calls, tracks} = fixture(); await store.playerActions.playTracks(tracks);
  const prior = store.usePlayer().track.hash;
  const success = await store.playerActions.setMode('shuffle');
  await flush();
  assert.equal(success, true);
  const reorder = calls.find(([op]) => op === 'reorderItems');
  assert.ok(reorder, 'shuffle must use identity reorder');
  assert.equal(reorder[2], prior, 'current mediaId stays anchored');
  assert.equal(reorder[4], 'shuffle');
  assert.deepEqual(calls.filter(([op]) => op === 'setPlaybackMode').map(x => x.slice(1)), [[2,false,'sequence']]);
  assert.equal(calls.filter(([op]) => op === 'setPlaylist').length, 1);
  assert.equal(store.usePlayer().mode, 'shuffle');

  const shuffled = store.usePlayer().queue.map(track => track.hash);
  assert.deepEqual([...shuffled].sort(), tracks.map(track => track.hash).sort());
  assert.equal(shuffled[store.usePlayer().index], prior);
  const restored = await store.playerActions.setMode('sequence');
  await flush();
  assert.equal(restored, true);
  assert.deepEqual(store.usePlayer().queue.map(track => track.hash), tracks.map(track => track.hash));
  assert.equal(store.usePlayer().track.hash, prior);
  assert.equal(store.usePlayer().mode, 'sequence');
});

test('failed native reorder leaves mode and queue unchanged', async () => {
  const {store, calls, tracks} = fixture(undefined, false);
  await store.playerActions.playTracks(tracks);
  const before = store.usePlayer();
  const success = await store.playerActions.setMode('shuffle');
  assert.equal(success, false);
  assert.equal(store.usePlayer().mode, before.mode);
  assert.deepEqual(store.usePlayer().queue, before.queue);
  assert.equal(store.usePlayer().track.hash, before.track.hash);
  assert.equal(calls.filter(([op]) => op === 'setPlaylist').length, 1);
});
test('relative controls dispatch once; system/automatic index changes only update the UI and business hooks', async () => {
  const {store, calls, tracks, emit} = fixture(); let starts = 0;
  store.onPlaybackStart(() => starts++); await store.playerActions.playTracks(tracks); calls.length = 0;
  store.playerActions.next(); store.playerActions.previous(); await flush();
  assert.deepEqual(calls.filter(x=>x[0]==='skip'), [['skip',1],['skip',-1]]);
  assert.equal(store.usePlayer().index, 0);
  emit({ index: 2, mediaId: 'C', mode:'shuffle', playing:true }); await flush();
  assert.equal(store.usePlayer().track.hash, 'C'); assert.equal(store.usePlayer().mode,'shuffle'); assert.equal(starts,1);
  emit({ index:0, mediaId:'A' }); await flush(); assert.equal(starts,2);
  assert.ok(!calls.some(([op])=>['seekToIndex','resume','setPlaylist'].includes(op)));
  assert.equal(calls.filter(x=>x[0]==='skip').length,2);
});
test('VIP-blocked first track stays eligible for JS claim and retry', async () => {
  let blocked = true, notifications = 0;
  const { store, tracks, calls } = fixture(async (track, Unavailable) => {
    if (blocked) throw new Unavailable('vip');
    return { uri: track.hash, durationMs: 100 };
  });
  store.onVipBlockedPlayback(() => notifications++);
  await store.playerActions.playTracks([tracks[0]]);
  assert.equal(notifications, 1); assert.equal(calls.length, 0);
  blocked = false; assert.equal(store.retryVipBlockedTrack(), true); await flush();
  assert.equal(calls.filter(([op])=>op==='setPlaylist').length,1);
  assert.equal(store.retryVipBlockedTrack(), false);
});

test('local URIs enter the timeline directly, including appended pages', async () => {
  const {store, calls, tracks, emit} = fixture();
  const local = {hash:'local:8', title:'local', source:'local', localUri:'content://media/8'};
  const gen = await store.playerActions.playTracks([tracks[0], local]);
  assert.equal(calls.find(x => x[0] === 'setPlaylist')[1][1].url, local.localUri);
  await store.playerActions.appendTracks([{...local, hash:'local:9', localUri:'file:///music/9.mp3'}], gen);
  assert.equal(calls.find(x => x[0] === 'appendItems')[1][0].url, 'file:///music/9.mp3');
  emit({index:1, mediaId:local.hash, targets:[]}); await flush();
  assert.ok(!calls.some(x => x[0] === 'replaceItem'));
});

test('only issued Media3 targets resolve; hand-off discards an outstanding write', async () => {
  let finish; const seen=[];
  const {store, calls, tracks, emit} = fixture(async t => { seen.push(t.hash); if (t.hash === 'C') await new Promise(r => { finish=r; }); return {uri:t.hash}; });
  await store.playerActions.playTracks(tracks);
  const targets=[{index:2, hash:'C'}, {index:1, hash:'not-B'}];
  emit({targets}); emit({targets}); await flush();
  assert.deepEqual(seen,['A','C']);
  emit({jsOwnsWork:false, epoch:2, targets:[{index:1,hash:'B'}]}); finish(); await flush();
  assert.ok(!calls.some(x=>x[0]==='replaceItem'));
  emit({jsOwnsWork:true, epoch:3, targets:[{index:1,hash:'B'}]}); await flush();
  assert.deepEqual(seen,['A','C','B']);
  assert.equal(calls.find(x=>x[0]==='replaceItem').at(-1),3);
});

test('a repeated failure snapshot claims one retry; pause or native ownership never dispatches a skip', async () => {
  let n=0;
  const {store,calls,tracks,emit}=fixture(async t=>{ if (++n>1) throw Error('unavailable'); return {uri:t.hash}; });
  await store.playerActions.playTracks(tracks);
  emit({error:'expired', failureId:7}); emit({error:'expired'}); await flush();
  assert.deepEqual(calls.filter(x=>x[0]==='claimRetry'),[['claimRetry',1,7,0,'A']]);
  assert.deepEqual(calls.filter(x=>x[0]==='finishFailure'),[['finishFailure',1,7,0,'A','无法获取音频，请检查网络或手动切歌']]);
  emit({failureId:8, playWhenReady:false}); emit({failureId:9, playWhenReady:true, jsOwnsWork:false, epoch:2}); await flush();
  assert.equal(calls.filter(x=>x[0]==='claimRetry').length,1);
  assert.ok(!calls.some(x=>x[0]==='skip'));
});

test('slow shuffle placeholder joins prefetch and never seeks away from the selected song', async () => {
  let finish; const seen=[];
  const {store,calls,tracks,emit}=fixture(async t=>{ seen.push(t.hash); if(t.hash==='C') await new Promise(r=>{finish=r;}); return {uri:t.hash}; });
  await store.playerActions.playTracks(tracks);
  emit({targets:[{index:2,hash:'C'}]}); await flush();
  emit({index:2,mediaId:'C',mode:'shuffle',pendingSource:true,buffering:true,failureId:9});
  await new Promise(r=>setTimeout(r,250)); emit({});
  assert.equal(store.usePlayer().index,2); assert.equal(store.usePlayer().error,'');
  assert.deepEqual(seen,['A','C']); finish(); await flush();
  assert.deepEqual(calls.filter(x=>x[0]==='replaceItem').map(x=>x.slice(1,3)),[[2,'C']]);
  assert.ok(!calls.some(x=>['claimRetry','finishFailure','skip','seekToIndex','resume'].includes(x[0])));
});

test('late failure after another selection cannot pause or report an error on the new song', async () => {
  let fail;
  const {store,calls,tracks,emit}=fixture(async t=>{ if(t.hash==='C') await new Promise((_,rej)=>{fail=rej;}); return {uri:t.hash}; });
  await store.playerActions.playTracks(tracks);
  emit({index:2,mediaId:'C',pendingSource:true,buffering:true,failureId:1}); await flush();
  emit({index:1,mediaId:'B',pendingSource:false,buffering:false,playing:true});
  fail(Error('old source')); await flush();
  assert.equal(store.usePlayer().track.hash,'B'); assert.equal(store.usePlayer().error,'');
  assert.ok(!calls.some(x=>['finishFailure','pause','skip','seekToIndex'].includes(x[0])));
});

test('a retired prefetch cannot install a late URL outside the issued targets', async () => {
  let ready;
  const {store,calls,tracks,emit}=fixture(async t=>{ if(t.hash==='C') await new Promise(r=>{ready=r}); return {uri:t.hash}; });
  await store.playerActions.playTracks(tracks);
  emit({targets:[{index:2,hash:'C'}]}); await flush();
  emit({index:1,mediaId:'B',targets:[]}); ready(); await flush();
  assert.ok(!calls.some(x=>x[0]==='replaceItem'));
});

test('pending without a player error defers resolution while paused and resumes only once', async () => {
  const seen=[];
  const {store,calls,tracks,emit}=fixture(async t=>{seen.push(t.hash);return {uri:t.hash}});
  await store.playerActions.playTracks(tracks);
  emit({index:2,mediaId:'C',targets:[],pendingSource:true,playWhenReady:false}); await flush();
  assert.deepEqual(seen,['A']);
  emit({playWhenReady:true}); emit({}); await flush();
  assert.deepEqual(seen,['A','C']);
  assert.equal(calls.filter(x=>x[0]==='replaceItem').length,1);
  assert.ok(!calls.some(x=>['claimRetry','skip','resume','seekToIndex'].includes(x[0])));
});

test('selected pending VIP song keeps its claim hook and retries only that item', async () => {
  let blocked = true, hooks=0;
  const {store,calls,tracks,emit}=fixture(async (t,E)=>{ if(t.hash==='C' && blocked) throw new E('vip'); return {uri:t.hash}; });
  await store.playerActions.playTracks(tracks); store.onVipBlockedPlayback(()=>hooks++);
  emit({index:2,mediaId:'C',pendingSource:true,failureId:4}); await flush();
  assert.equal(hooks,1); assert.match(calls.find(x=>x[0]==='finishFailure').at(-1),/VIP/);
  emit({pendingSource:false,playWhenReady:false,error:'此曲需要 VIP 权益，请确认后重试'});
  blocked=false; assert.equal(store.retryVipBlockedTrack(),true); await flush();
  assert.deepEqual(calls.filter(x=>x[0]==='seekToIndex'),[['seekToIndex',2,true]]);
  assert.ok(!calls.some(x=>x[0]==='skip'));
});
