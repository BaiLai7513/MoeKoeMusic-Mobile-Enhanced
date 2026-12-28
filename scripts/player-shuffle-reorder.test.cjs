/* global __dirname */
// Fixed pseudo-random queue-order contract tests.
// Run: node --test scripts/player-shuffle-reorder.test.cjs
// This test deliberately fails with a clear message until queue-order.ts lands.
'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');
const modulePath = path.join(root, 'src/features/player/queue-order.ts');
function loadQueueOrder() {
  assert.ok(fs.existsSync(modulePath), 'missing queue-order.ts: fixed shuffle helpers not implemented');
  const source = fs.readFileSync(modulePath, 'utf8');
  const js = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const exports = {};
  new Function('exports', js)(exports);
  for (const name of ['shuffleQueueHashes', 'restoreQueueHashes', 'remapByHashes']) {
    assert.equal(typeof exports[name], 'function', `missing helper export ${name}`);
  }
  return exports;
}

const base = ['a', 'b', 'c', 'd', 'e', 'f'];

test('shuffleQueueHashes creates a deterministic full permutation and anchors current hash', () => {
  const { shuffleQueueHashes } = loadQueueOrder();
  const first = shuffleQueueHashes(base, 'd', 12345);
  const sameSeed = shuffleQueueHashes(base, 'd', 12345);
  const otherSeed = shuffleQueueHashes(base, 'd', 12346);

  assert.deepEqual(first, sameSeed, 'same seed must preserve the same within-session order');
  assert.equal(first.length, base.length);
  assert.equal(new Set(first).size, base.length);
  assert.deepEqual([...first].sort(), [...base].sort());
  assert.equal(first[base.indexOf('d')], 'd', 'current item stays in its canonical slot');
  assert.notDeepEqual(first, otherSeed, 'a new shuffle seed should usually produce a new order');
});

test('restoreQueueHashes restores the exact base song-list order', () => {
  const { restoreQueueHashes } = loadQueueOrder();
  assert.deepEqual(restoreQueueHashes(base, 'd'), base);
  assert.deepEqual(restoreQueueHashes(base, 'a'), base);
});

test('remapByHashes follows media identity and retains exact Track objects', () => {
  const { remapByHashes } = loadQueueOrder();
  const tracks = base.map((hash) => ({ hash, opaque: Symbol(hash) }));
  const desired = ['d', 'a', 'f', 'b', 'c', 'e'];
  const mapped = remapByHashes(tracks, desired);

  assert.deepEqual(mapped.map((track) => track.hash), desired);
  for (let i = 0; i < desired.length; i += 1) {
    assert.equal(mapped[i], tracks[base.indexOf(desired[i])]);
  }
});

test('shuffle rejects a missing current hash instead of silently selecting a different song', () => {
  const { shuffleQueueHashes } = loadQueueOrder();
  assert.throws(() => shuffleQueueHashes(base, 'missing', 7));
});

test('remap rejects duplicate, missing, or extra IDs instead of corrupting URI mapping', () => {
  const { remapByHashes } = loadQueueOrder();
  const tracks = base.map((hash) => ({ hash }));
  assert.throws(() => remapByHashes(tracks, ['a', 'a', 'c', 'd', 'e', 'f']));
  assert.throws(() => remapByHashes(tracks, ['a', 'b', 'c', 'd', 'e']));
  assert.throws(() => remapByHashes(tracks, ['a', 'b', 'c', 'd', 'e', 'missing']));
});
