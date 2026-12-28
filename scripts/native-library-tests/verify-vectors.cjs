'use strict';

/**
 * NativeLibrary 请求构造对照脚本（不联网、不打印真实凭据）。
 *
 * 用真实 `api/module/*.js` + 真实 `api/util/helper.js` 的签名函数，按 `api/util/request.js`
 * 的默认参数/头部/签名顺序构造出「JS 实际会发出的请求」，输出固定向量。
 * 这些向量与 `Runner.kt` 里的期望值一一对应；改动 `NativeLibrary.kt` 的请求构造后，
 * 重跑本脚本并更新 Runner.kt 即可对照（node scripts/native-library-tests/verify-vectors.cjs）。
 *
 * 注意：本脚本只用于对照，不参与 App 构建；测试凭据均为假值。
 */

process.env.platform = 'lite';

const path = require('node:path');

const repoRoot = path.resolve(__dirname, '..', '..');
const helper = require(path.join(repoRoot, 'api', 'util', 'helper.js'));
const { liteAppid, liteClientver } = require(path.join(repoRoot, 'api', 'util', 'config.json'));

const SESSION = Object.freeze({
  token: 'test-token-abc',
  userid: '10001',
  KUGOU_API_MID: 'test-mid-xyz',
  mid: 'legacy-mid',
  dfid: 'test-dfid',
  uuid: 'test-uuid',
});

const NOW_SECONDS = 1700000000;

// 固定模块内 `Math.floor(Date.now() / 1000)`（playlist_tracks_add 的 last_time）。
Date.now = () => NOW_SECONDS * 1000;

/** 与 `api/util/request.js` 的 createRequest 同口径（lite，无 encryptKey/clearDefaultParams/代理）。 */
function emulateRequest(options) {
  const cookie = options.cookie || {};
  const dfid = cookie.dfid || '-';
  const mid = `${cookie.KUGOU_API_MID}`;
  const uuid = '-';
  const token = cookie.token || '';
  const userid = cookie.userid || 0;
  const clienttime = NOW_SECONDS;

  const headers = {
    dfid,
    clienttime,
    mid,
    'kg-rc': '1',
    'kg-thash': '5d816a0',
    'kg-rec': 1,
    'kg-rf': 'B9EDA08A64250DEFFBCADDEE00F8F25F',
  };

  const defaultParams = {
    dfid,
    mid,
    uuid,
    appid: liteAppid,
    clientver: liteClientver,
    clienttime,
  };
  if (token) defaultParams.token = token;
  if (userid && userid !== 0) defaultParams.userid = userid;

  const params = Object.assign({}, defaultParams, options.params || {});
  headers.clienttime = params.clienttime;

  const data =
    typeof options.data === 'object' ? JSON.stringify(options.data) : options.data || '';

  if (!params.signature && !options.notSignature) {
    params.signature = helper.signatureAndroidParams(params, data);
  }

  const finalHeaders = Object.assign(
    { 'User-Agent': 'Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi' },
    options.headers || {},
    { dfid, clienttime: params.clienttime, mid },
    headers
  );

  return {
    method: String(options.method || 'GET').toUpperCase(),
    baseURL: options.baseURL || 'https://gateway.kugou.com',
    path: options.url,
    // axios 1.20 buildURL 的 encode：encodeURIComponent + 还原 `:` `$` `,`，空格 `+`。
    url: `${options.baseURL || 'https://gateway.kugou.com'}${options.url}?${Object.entries(params)
      .map(([key, value]) => `${axiosEncode(key)}=${axiosEncode(value)}`)
      .join('&')}`,
    query: params,
    body: data || null,
    headers: finalHeaders,
  };
}

function axiosEncode(value) {
  return encodeURIComponent(String(value))
    .replace(/%3A/gi, ':')
    .replace(/%24/g, '$')
    .replace(/%2C/gi, ',')
    .replace(/%20/g, '+');
}

function callModule(name, invokeParams) {
  let captured = null;
  const moduleFn = require(path.join(repoRoot, 'api', 'module', `${name}.js`));
  // 与 src/lib/kugou-api/index.ts 的 invokeModule 一致：cookie 为会话快照。
  moduleFn({ ...invokeParams, cookie: { ...SESSION } }, (options) => {
    captured = options;
    return Promise.resolve({ status: 200, body: {}, cookie: [] });
  });
  if (!captured) throw new Error(`module ${name} did not call useAxios`);
  return captured;
}

// 与 src/features/library/library-api.ts 的 addTracksToPlaylist 同口径。
function addData(artist, title, hash, albumId, albumAudioId) {
  const name = `${artist} - ${title}`.replace(/[,|]/g, ' ');
  return [name, hash, albumId ?? '', albumAudioId ?? ''].join('|');
}

const vectors = {};

// 1) user_playlist({ page: 1, pagesize: 200 })
vectors.user_playlist = emulateRequest(
  callModule('user_playlist', { page: 1, pagesize: 200 })
);

// 2) playlist_tracks_add({ listid, data }) —— 加到「我喜欢」
const likeData = addData('Artist', 'Title', 'ABCDEF0123456789ABCDEF0123456789', '111', '222');
vectors.playlist_tracks_add_like = emulateRequest(
  callModule('playlist_tracks_add', { listid: '123456', data: likeData })
);

// 2b) playlist_tracks_add —— 专辑 ID 缺省（空串 → 0）
const plainData = addData('A,B|C', 'T|X,Y', 'HASH0001', null, null);
vectors.playlist_tracks_add_plain = emulateRequest(
  callModule('playlist_tracks_add', { listid: '654321', data: plainData })
);

// 3) playlist_tracks_del({ listid, fileids: '987654321' })
vectors.playlist_tracks_del = emulateRequest(
  callModule('playlist_tracks_del', { listid: '123456', fileids: '987654321' })
);

// 4) playlist_track_all({ id: gid, page: 1, pagesize: 300 })
vectors.playlist_track_all_p1 = emulateRequest(
  callModule('playlist_track_all', { id: 'GID_ABC', page: 1, pagesize: 300 })
);

// 4b) playlist_track_all page 2
vectors.playlist_track_all_p2 = emulateRequest(
  callModule('playlist_track_all', { id: 'GID_ABC', page: 2, pagesize: 300 })
);

process.stdout.write(`${JSON.stringify(vectors, null, 2)}\n`);
