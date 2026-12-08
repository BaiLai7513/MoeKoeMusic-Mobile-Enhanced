const fs = require('fs');
const p = 'src/features/local/local-music.ts';
let s = fs.readFileSync(p, 'utf8');
if (!s.includes('localHashKey')) {
  const helper = [
    '/**',
    ' * 本地曲目的 hash：不能直接用媒体库 _ID。',
    ' * 不同存储卷（内置 / SD 卡）的 _ID 会重复，实测出现过两个不同文件都是 local:1000，',
    ' * 导致按 hash 缓存的直链/歌词串到另一首。改用「路径(或 URI)+体积」做 FNV-1a。',
    ' */',
    'function localHashKey(row: LocalAudioRow): string {',
    '  const seed = `${row.path ?? row.uri}|${row.size}`;',
    '  let hash = 0x811c9dc5;',
    '  for (let i = 0; i < seed.length; i += 1) {',
    '    hash ^= seed.charCodeAt(i);',
    '    hash = Math.imul(hash, 0x01000193) >>> 0;',
    '  }',
    '  return `${LOCAL_HASH_PREFIX}${hash.toString(16).padStart(8, \'0\')}`;',
    '}',
    '',
    'function toPlayerTrack(row: LocalAudioRow): PlayerTrack {',
  ].join('\n');
  s = s.replace('function toPlayerTrack(row: LocalAudioRow): PlayerTrack {', helper);
  s = s.replace('    hash: `${LOCAL_HASH_PREFIX}${row.id}`,', '    hash: localHashKey(row),');
  fs.writeFileSync(p, s);
  console.log('patched');
} else {
  console.log('already patched');
}
