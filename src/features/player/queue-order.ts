import type { PlayerTrack } from './types';

/** Deterministic, one-cycle permutation. Keep the current hash at its existing slot. */
export function shuffleQueueHashes(baseHashes: readonly string[], currentHash: string, seed: number): string[] {
  if (!Number.isSafeInteger(seed) || seed < 0) throw new Error('seed must be a non-negative safe integer');
  if (!baseHashes.length || baseHashes.some((hash) => !hash) || new Set(baseHashes).size !== baseHashes.length) {
    throw new Error('base order must contain unique, non-empty ids');
  }
  const currentIndex = baseHashes.indexOf(currentHash);
  if (currentIndex < 0) throw new Error('current id is outside base order');
  let state = seed >>> 0;
  const random = () => {
    state = (state + 0x6D2B79F5) | 0;
    let t = state;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
  const ids = [...baseHashes];
  const indexes = ids.map((_, index) => index).filter((index) => index !== currentIndex);
  const tail = indexes.map((index) => ids[index]);
  for (let i = tail.length - 1; i > 0; i -= 1) {
    const j = Math.floor(random() * (i + 1));
    [tail[i], tail[j]] = [tail[j], tail[i]];
  }
  indexes.forEach((index, i) => { ids[index] = tail[i]; });
  return ids;
}

/** Closing shuffle restores the caller's canonical list; caller maps current ID to its new index. */
export function restoreQueueHashes(baseHashes: readonly string[], currentHash: string): string[] {
  if (!baseHashes.includes(currentHash) || new Set(baseHashes).size !== baseHashes.length) {
    throw new Error('current id/base order mismatch');
  }
  return [...baseHashes];
}

/** Return the same track objects in identity order; reject missing/duplicate IDs. */
export function remapByHashes<T extends Pick<PlayerTrack, 'hash'>>(tracks: readonly T[], desiredHashes: readonly string[]): T[] {
  if (tracks.length !== desiredHashes.length || new Set(desiredHashes).size !== desiredHashes.length) {
    throw new Error('desired order is not a complete unique permutation');
  }
  const map = new Map(tracks.map((track) => [track.hash, track]));
  if (map.size !== tracks.length || desiredHashes.some((hash) => !map.has(hash))) {
    throw new Error('desired order does not match track identities');
  }
  return desiredHashes.map((hash) => map.get(hash)!);
}
