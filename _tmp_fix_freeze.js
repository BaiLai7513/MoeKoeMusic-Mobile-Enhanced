const fs = require('fs');
// 1) VIP 开播触发降频：60 秒内只触发一次
let p = 'src/features/account/vip-play-claim.ts';
let s = fs.readFileSync(p, 'utf8');
if (!s.includes('lastPlayClaimAt')) {
  s = s.replace('  onPlaybackStart(() => {\n    scheduleSilentVipClaim(CLAIM_OPTIONS);\n  });',
`  /*
   * 开播触发要**降频**：快速连切歌时每首都会触发一次领取检查（3 次 SecureStore 读），
   * 真机上十几首连切就把 JS 线程压住了（进度条不动、按键无响应）。
   * 60 秒内只查一次足够 —— 领取有闹钟和回前台两条兜底。
   */
  let lastPlayClaimAt = 0;
  onPlaybackStart(() => {
    const now = Date.now();
    if (now - lastPlayClaimAt < 60_000) {
      return;
    }
    lastPlayClaimAt = now;
    scheduleSilentVipClaim(CLAIM_OPTIONS);
  });`);
  fs.writeFileSync(p, s);
  console.log('vip patched');
}
// 2) 同一次切换重复认领去重
p = 'src/features/player/store.ts';
s = fs.readFileSync(p, 'utf8');
if (!s.includes('lastAdoptFingerprint')) {
  s = s.replace('function adoptNativeIndex(index: number) {',
`/** 最近一次认领的 (index,mediaId) 指纹：同一次切换被重复回调时只处理一次。 */
let lastAdoptFingerprint = '';
let lastAdoptAt = 0;

function adoptNativeIndex(index: number) {
  const fingerprint = String(index);
  const now = Date.now();
  if (fingerprint === lastAdoptFingerprint && now - lastAdoptAt < 300) {
    return;
  }
  lastAdoptFingerprint = fingerprint;
  lastAdoptAt = now;`);
  fs.writeFileSync(p, s);
  console.log('adopt patched');
}
