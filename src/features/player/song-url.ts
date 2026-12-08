import { normalizeDurationMs } from '@/lib/format';
import { mobileApi } from '@/lib/kugou-api';
import { getSessionSnapshot } from '@/lib/kugou-api/session';
import { PlayerManager } from './PlayerManager';
import { readCache, writeCache } from '@/lib/offline-cache';
import { getCurrentAudioQuality } from '@/features/settings/store';
import { searchSongs } from '@/features/search/search-api';

import {
  AUDIO_QUALITIES,
  isAudioQuality,
  qualityFallbackChain,
  type AudioQuality,
} from './audio-quality';
import type { PlayerTrack } from './types';

/** 单曲直链的缓存键前缀（配合 hash 使用）。 */
const SOURCE_CACHE_PREFIX = 'songsource.';

type UnknownRecord = Record<string, unknown>;

function toRecord(value: unknown): UnknownRecord {
  return value && typeof value === 'object' ? (value as UnknownRecord) : {};
}

function toRecords(value: unknown): UnknownRecord[] {
  return Array.isArray(value) ? value.map(toRecord) : [];
}

function collectUrls(value: unknown): string[] {
  if (typeof value === 'string' && value.trim()) {
    return [value.trim()];
  }

  if (Array.isArray(value)) {
    return value.filter((item): item is string => typeof item === 'string' && item.trim().length > 0);
  }

  return [];
}

/**
 * 「这首歌放不了」的原因。
 *
 * 为什么必须是结构化字段，而不是让调用方去匹配 message：VIP 到手后值不值得重试
 * 完全取决于原因 —— 「缺 VIP」重新解析就可能成功，「无版权」领多少天 VIP 也没用。
 * 靠中文文案判断的话，哪天改一句提示语，自愈逻辑就会静默失效（而且不会报错）。
 */
export type PlaybackUnavailableReason =
  /** 服务端明确说无版权（status 3）—— 与账号身份无关，重试没有意义。 */
  | 'copyright'
  /** 缺 VIP，或服务端没给出更明确的原因 —— 领到 VIP 后值得重新解析一次。 */
  | 'vip'
  /** 本地文件地址缺失 —— 与账号无关。 */
  | 'local-missing';

export class PlaybackUnavailableError extends Error {
  readonly reason: PlaybackUnavailableReason;

  constructor(message: string, reason: PlaybackUnavailableReason) {
    super(message);
    this.reason = reason;
  }
}

type ResolvedSongSourceX = 0;
export type ResolvedSongSource = {
  uri: string;
  durationMs: number;
  /** 实际拿到地址的音质档位；调用方可用于显示「正在以 FLAC 播放」。 */
  quality: AudioQuality;
  /** 文件扩展名（mp3 / flac / m4a…），下载时用来决定文件名后缀。 */
  extName: string;
};

/** 播放列表里可用的音质候选：某一档位对应的 hash 可能与原曲不同。 */
type QualityCandidate = {
  hash: string;
  quality: AudioQuality;
};

/**
 * 从 `/privilege/lite` 的返回里提取「这个账号在这首歌上真正能听的音质」。
 *
 * 结构：`body.data[]`，每一项还可能带 `relate_goods[]`（关联的不同音质版本）。
 * `level === 0` 表示无权限；`quality` 必须是已知档位。
 */
function extractPrivilegedQualities(body: unknown): QualityCandidate[] {
  const candidates = new Map<AudioQuality, QualityCandidate>();

  for (const item of toRecords(toRecord(body).data)) {
    const goods = [item, ...toRecords(item.relate_goods)];

    for (const good of goods) {
      const hash = typeof good.hash === 'string' ? good.hash : '';
      const quality = good.quality;
      // level === 0 → 该账号没有这一档的权限
      if (!hash || Number(good.level ?? 0) === 0 || !isAudioQuality(quality)) {
        continue;
      }
      if (!candidates.has(quality)) {
        candidates.set(quality, { hash, quality });
      }
    }
  }

  return [...candidates.values()];
}

/**
 * 计算本次要尝试的音质候选列表。
 *
 * 优先尝试「降级链 ∩ 账号特权」—— 命中时可以用上该音质专属的 hash；
 * 特权接口失败或没有交集时，退化为「用原 hash 把整条降级链试一遍」，
 * 这样至少不会因为特权接口异常而完全播不了。
 */
function buildCandidates(
  privileged: QualityCandidate[],
  chain: AudioQuality[],
  fallbackHash: string
): QualityCandidate[] {
  if (privileged.length) {
    const byQuality = new Map(privileged.map((item) => [item.quality, item]));
    const matched = chain
      .map((quality) => byQuality.get(quality))
      .filter((item): item is QualityCandidate => Boolean(item));

    /*
     * 目标档位特权里没有时（真机案例：某首歌账号只有 FLAC、没有 HQ），
     * 不能退回「用原 hash 把整条链硬试一遍」—— 原 hash 只对应某一档位，
     * 拿它去请求别的档位必然 status=3，最后被判成「无版权」，连能播的 FLAC 也放不了。
     * 正确做法：把特权里**实际可用**的档位按音质从高到低补上，至少能出声。
     */
    const spare = [...AUDIO_QUALITIES]
      .reverse()
      .map((quality) => byQuality.get(quality))
      .filter((item): item is QualityCandidate => Boolean(item))
      .filter((item) => !matched.some((picked) => picked.quality === item.quality));

    const ordered = [...matched, ...spare];
    if (ordered.length) {
      return ordered;
    }
  }

  return chain.map((quality) => ({ hash: fallbackHash, quality }));
}

/**
 * 查询「当前账号在这首歌上真正能听」的音质档位，**从高到低**排列。
 *
 * 用途：下载面板先探测再列选项 —— 只列出真正可下的档位，
 * 用户就不会出现「选了母带却被告知降级为高品」这种挫败感。
 *
 * 查询失败时返回**空数组**（而不是全部档位）：调用方据此回退到「列出全部」，
 * 这样网络异常时功能仍可用。
 */
export async function fetchAvailableQualities(track: PlayerTrack): Promise<AudioQuality[]> {
  try {
    const response = await mobileApi.privilege_lite({
      hash: track.hash,
      album_id: String(track.albumId ?? 0),
    });

    const available = extractPrivilegedQualities(response.body).map((item) => item.quality);
    return [...new Set(available)].sort(
      (a, b) => AUDIO_QUALITIES.indexOf(b) - AUDIO_QUALITIES.indexOf(a)
    );
  } catch (error) {
    console.warn('[songurl] 查询可用音质失败，调用方应回退到全部档位:', error);
    return [];
  }
}

/**
 * 解析歌曲真实播放地址。
 *
 * ## 为什么不是「请求一次 /song/url 就完事」
 *
 * 原实现只请求一次、不指定音质（服务端默认 128）、且传了 `free_part: 1`
 * （→ `IsFreePart: 1`，服务端只返回试听片段），任一档拿不到就直接报「无版权」。
 * 结果是大量**官方客户端能正常播放**的歌在这里被判为不可播。
 *
 * 现在按官方客户端/桌面端的做法：
 * 1. 先查 `/privilege/lite` 拿到该账号在这首歌上**真正可用**的音质及各档 hash
 * 2. 由设置里的目标音质生成降级链（目标 → … → 128）
 * 3. 逐档请求 `/song/url`，跳过 `status !== 1`、`extName === 'mp4'`、无 url 的结果
 * 4. 第一个成功的即采用 —— 「高音质优先，拿不到就降级」
 */
/**
 * 由响应里的体积/时长反推**实际**音质（参考 md3Music 的实现）。
 *
 * 服务端会「静默降质」：请求 flac 也可能返回一条 320 的链接，而 status 依然是 1。
 * 如果直接把请求档位当成实际音质，UI 就会谎报（例如没 Hi-Res 音源也显示 Hi-Res）。
 * 用 `fileSize * 8 / timeLength` 反算码率最稳（这两个字段一定存在，单位恒为 bps），
 * 拿不到才退回 `bitRate`（口径可能是 bps 也可能是 kbps）。
 */
function qualityFromBitrate(body: Record<string, unknown>, extName: string): AudioQuality {
  const fileSize = Number(body.fileSize ?? body.file_size ?? 0);
  const timeLength = Number(body.timeLength ?? body.time_length ?? 0);
  let bps = fileSize > 0 && timeLength > 0 ? (fileSize * 8) / timeLength : 0;
  if (!(bps > 0)) {
    bps = Number(body.bitRate ?? body.bit_rate ?? 0);
    if (bps > 0 && bps < 1000) {
      bps *= 1000;
    }
  }
  if (!(bps > 0)) {
    return '128';
  }

  const kbps = bps / 1000;
  const ext = (extName || '').toLowerCase();
  // 有损容器不可能是无损档位，用它兜住码率异常的情况
  if (['ogg', 'mp3', 'aac', 'm4a', 'wma'].includes(ext)) {
    return kbps <= 200 ? '128' : '320';
  }
  if (kbps <= 200) {
    return '128';
  }
  if (kbps <= 500) {
    return '320';
  }
  // CD 规格 FLAC 约 1411kbps；Hi-Res 通常 >1500kbps
  return kbps > 1500 ? 'high' : 'flac';
}

/**
 * 原生解析的熔断状态。
 *
 * 原生解析当前在部分账号上会被服务端拒（`token api error 20018`），每次失败还要
 * 走 500ms+1500ms 两次退避 —— 如果不熔断，前台每首歌都会白等 ~2 秒再回落到 JS。
 * 连续失败 3 次就停用 10 分钟，期间直接走 JS，后台兜底仍由原生负责（那边不阻塞前台）。
 */
let nativeResolveFailures = 0;
let nativeResolveDisabledUntil = 0;

/** 走原生解析（Kotlin）；不可用、被熔断或失败返回 null。 */
async function tryResolveViaNative(
  track: PlayerTrack,
  target: AudioQuality
): Promise<ResolvedSongSource | null> {
  if (Date.now() < nativeResolveDisabledUntil) {
    return null;
  }
  try {
    const result = await PlayerManager.resolveUrl(
      track.hash,
      track.albumAudioId ?? null,
      target
    );
    if (!result?.uri) {
      nativeResolveFailures += 1;
      if (nativeResolveFailures >= 3) {
        nativeResolveFailures = 0;
        nativeResolveDisabledUntil = Date.now() + 10 * 60 * 1000;
        console.warn('[songurl] 原生解析连续失败，暂停使用 10 分钟（回落 JS 解析）');
      }
      return null;
    }
    nativeResolveFailures = 0;
    const extName = result.extName || 'mp3';
    const seconds = result.durationMs > 0 ? result.durationMs / 1000 : 0;
    // 与 JS 路径同一套反推：服务端会静默降质，按体积/时长算实际档位
    const quality = qualityFromBitrate(
      { fileSize: result.fileSize, timeLength: seconds },
      extName
    );
    return {
      uri: result.uri,
      durationMs: result.durationMs > 0 ? result.durationMs : (track.durationMs ?? 0),
      quality,
      extName,
    };
  } catch {
    return null;
  }
}

let nativeSessionSynced = false;

/** 把登录态与音质同步给原生解析器（会话只同步一次，音质每次都更新）。 */
function syncNativeResolver(quality: AudioQuality): void {
  void PlayerManager.setPreferredQuality(quality);
  if (nativeSessionSynced) {
    return;
  }
  nativeSessionSynced = true;

  const snapshot = getSessionSnapshot();
  const map: Record<string, string> = {};
  // KUGOU_API_MID 是 api 层实际使用的设备 mid（request.js 从 cookie 里读它）
  for (const key of [
    'token',
    'userid',
    'KUGOU_API_MID',
    'mid',
    'dfid',
    'uuid',
    'vip_token',
    'vip_type',
  ]) {
    const value = snapshot[key];
    if (typeof value === 'string' && value) {
      map[key] = value;
    }
  }
  console.log(`[songurl] 同步原生解析会话：${Object.keys(map).join(',') || '（无）'}`);
  void PlayerManager.setResolverSession(map);
}

/** `/v6/priv_url` 请求体里的 qualities 顺序，响应 url 数组按它对齐。 */
const PRIV_URL_QUALITIES = [
  '128',
  '320',
  'flac',
  'high',
  'multitrack',
  'viper_atmos',
  'viper_tape',
  'viper_clear',
  'super',
] as const;

/**
 * 用 `/v6/priv_url` 一次拿到所有音质的直链，按降级链挑第一个可用的。
 * 失败/无数据返回 null，由调用方回落到逐档流程。
 */
async function tryResolveViaPrivUrl(
  track: PlayerTrack,
  chain: AudioQuality[]
): Promise<ResolvedSongSource | null> {
  try {
    const response = await mobileApi.song_url_new({
      hash: track.hash,
      album_audio_id: track.albumAudioId,
    });
    const raw = toRecord(response.body);
    const body = raw.data ? toRecord(raw.data) : raw;

    const urls = Array.isArray(body.url)
      ? body.url.map((item) => String(item ?? ''))
      : typeof body.url === 'string'
        ? [body.url]
        : [];
    if (!urls.length) {
      return null;
    }

    for (const quality of chain) {
      const index = PRIV_URL_QUALITIES.indexOf(quality as (typeof PRIV_URL_QUALITIES)[number]);
      if (index < 0 || index >= urls.length) {
        continue;
      }
      const uri = urls[index];
      if (!uri) {
        continue;
      }
      const extName = String(body.extName ?? '').toLowerCase() || 'mp3';
      return {
        uri,
        durationMs: normalizeDurationMs(body.timeLength) || track.durationMs || 0,
        // 以码率反推的实际音质为准，不用请求档位
        quality: qualityFromBitrate(body, extName),
        extName,
      };
    }
    return null;
  } catch (error) {
    console.log('[songurl] priv_url 失败，回落到逐档解析:', error);
    return null;
  }
}

async function resolveSongSourceRaw(
  track: PlayerTrack,
  options?: { quality?: AudioQuality }
): Promise<ResolvedSongSource> {
  // 本地文件：地址现成的，跳过全部在线解析（也不该受音质设置影响）
  if (track.source === 'local') {
    if (!track.localUri) {
      throw new PlaybackUnavailableError('本地文件地址缺失，可能已被删除或移动', 'local-missing');
    }
    return {
      uri: track.localUri,
      durationMs: track.durationMs ?? 0,
      quality: '128',
      extName: guessExtension(track.localUri),
    };
  }

  const target = options?.quality ?? getCurrentAudioQuality();
  const chain = qualityFallbackChain(target);

  /*
   * 把登录态与目标音质同步给原生。
   *
   * 原生在「播放出错且 JS 没响应（后台被冻结）」时会自己用这份会话去解析直链并原地重播，
   * 这是后台切歌不再卡住的关键。会话只在第一次解析时同步一次，音质每次解析前更新。
   */
  syncNativeResolver(target);

  /*
   * 其次 `/v6/priv_url`（api 里的 `song_url_new`）：**一次请求带回全部音质的直链**。
   *
   * 参考 md3Music 的做法 —— 它用这个接口取 `qualities[9]` 数组，再按需挑档，
   * 比「逐档请求 /song/url」少了 2–3 次往返：切歌更快、请求更少、失败面更小。
   * 请求体里没有 quality 字段，响应 `data.url` 是与 `qualities` 一一对应的数组
   * （也可能是单个字符串），空档位向下回退。
   * 拿不到就完全回落到原来的「快速通道 + 特权逐档」流程，行为不变。
   */
  const privUrlSource = await tryResolveViaPrivUrl(track, chain);
  if (privUrlSource) {
    void writeCache(SOURCE_CACHE_PREFIX + track.hash, privUrlSource);
    console.log(`[songurl] ${track.title} → ${privUrlSource.quality} 解析成功（priv_url 一次拿全）`);
    return privUrlSource;
  }

  /*
   * 快速通道：**特权接口与「用原 hash 直接取目标音质」并行发起**。
   *
   * 大多数歌的原 hash 在目标音质上就能直接出地址，这条路只要一次往返
   * （150–300ms）；而「特权 → 逐档」是两次串行往返。切歌时那几百毫秒的等待
   * 主要就耗在这里，所以先让两条路同时跑，谁先有结果用谁。
   * 快速通道失败（status≠1 / mp4 / 无 url）时完全回落到原来的流程，行为不变。
   */
  const speculative = (async (): Promise<ResolvedSongSource | null> => {
    try {
      const response = await mobileApi.song_url({ hash: track.hash, quality: target });
      const body = toRecord(response.body);
      if (Number(body.status ?? 0) !== 1) {
        return null;
      }
      if (String(body.extName ?? '').toLowerCase() === 'mp4') {
        return null;
      }
      const urls = [
        ...collectUrls(body.url),
        ...collectUrls(body.backupUrl),
        ...collectUrls(body.backup_url),
      ];
      if (!urls.length) {
        return null;
      }
      const speculativeExt = String(body.extName ?? '').toLowerCase() || 'mp3';
      return {
        uri: urls[0],
        durationMs: normalizeDurationMs(body.timeLength) || track.durationMs || 0,
        quality: qualityFromBitrate(body, speculativeExt),
        extName: speculativeExt,
      };
    } catch {
      return null;
    }
  })();

  let privileged: QualityCandidate[] = [];
  const privilegedPromise = (async (): Promise<QualityCandidate[]> => {
    try {
      /*
       * 只传 hash，**不要传 album_id**。
       *
       * 这是对齐桌面版（能正常播放的参照实现）的调用方式：
       *   De("/privilege/lite", { hash: u })
       * 我们之前多传了 album_id，反而可能让服务端按另一版本去匹配。
       */
      const response = await mobileApi.privilege_lite({ hash: track.hash });
      return extractPrivilegedQualities(response.body);
    } catch (error) {
      // 特权接口失败不该导致整首歌播不了，退化为用原 hash 逐档尝试
      console.warn('[player] 查询歌曲特权失败，改为逐档尝试:', error);
      return [];
    }
  })();

  const fastSource = await speculative;
  if (fastSource) {
    // 快速通道命中也写回缓存，供离线重放与 hash 复用
    void writeCache(SOURCE_CACHE_PREFIX + track.hash, fastSource);
    console.log(`[songurl] ${track.title} → ${fastSource.quality} 解析成功（快速通道）`);
    return fastSource;
  }

  privileged = await privilegedPromise;

  const candidates = buildCandidates(privileged, chain, track.hash);
  let lastStatus = 0;

  // 直链解析是「放不了」类问题的第一现场，保留一条精简诊断日志：
  // 能一眼看出是特权没拿到、还是逐档都失败、还是被 mp4/空 url 挡掉。
  console.log(
    `[songurl] ${track.title} 目标=${target} 降级链=[${chain.join('>')}] 特权档位=[${
      privileged.map((item) => item.quality).join(',') || '无'
    }] 候选=${candidates.length}`
  );

  for (const candidate of candidates) {
    try {
      /*
       * 只传 hash + quality，**不要传 album_id / album_audio_id**。
       *
       * 对齐桌面版：De("/song/url", { hash: V.hash, quality: V.quality })
       *
       * 实测证据：DAMIDAMI 这首歌的 /privilege/lite 明确返回可用档位
       * [128,320,flac,high]，但带上 album_id/album_audio_id 请求 /song/url 时
       * 三档全部返回 status=3（被判无版权）。这两个 ID 来自歌单解析，
       * 指向的可能是另一个版本，与 hash 不匹配时服务端就会拒绝。
       * 各档位自己的 hash 本身已足够定位资源。
       */
      const response = await mobileApi.song_url({
        hash: candidate.hash,
        quality: candidate.quality,
      });

      const body = toRecord(response.body);
      const status = Number(body.status ?? 0);
      lastStatus = status;

      if (status !== 1) {
        console.log(`[songurl] ${candidate.quality} status=${status}，降级下一档`);
        continue;
      }
      // mp4 是视频轨，音频播放器放不了，换下一档
      if (String(body.extName ?? '').toLowerCase() === 'mp4') {
        console.log(`[songurl] ${candidate.quality} 返回 mp4，降级下一档`);
        continue;
      }

      const urls = [
        ...collectUrls(body.url),
        ...collectUrls(body.backupUrl),
        ...collectUrls(body.backup_url),
      ];
      if (!urls.length) {
        console.log(`[songurl] ${candidate.quality} 无 url，降级下一档`);
        continue;
      }

      const resolvedExt = String(body.extName ?? '').toLowerCase() || 'mp3';
      // 服务端可能静默降质：以码率反推的实际档位为准
      const actualQuality = qualityFromBitrate(body, resolvedExt);
      console.log(
        `[songurl] ${track.title} → ${candidate.quality} 解析成功${
          actualQuality === candidate.quality ? '' : `（实际 ${actualQuality}）`
        }`
      );
      const resolved: ResolvedSongSource = {
        uri: urls[0],
        durationMs: normalizeDurationMs(body.timeLength) || track.durationMs || 0,
        quality: actualQuality,
        extName: resolvedExt,
      };

      // 记下直链供离线重放。
      // 播放缓存的键是**歌曲 hash**，所以即使这条 URL 之后过期，
      // 只要音频已进缓存，CacheDataSource 仍能从本地读出内容。
      void writeCache(SOURCE_CACHE_PREFIX + track.hash, resolved);

      return resolved;
    } catch (error) {
      // 单档失败继续试下一档；全部失败后由下面的统一错误兜底
      console.log(`[songurl] ${candidate.quality} 请求异常，降级下一档:`, error);
      continue;
    }
  }

  console.warn(`[songurl] ${track.title} 全部档位均失败，最后 status=${lastStatus}`);

  /*
   * status 3 = 无版权：服务端已经明确说这首歌放不了，这里**不再走缓存直链兜底**。
   *
   * 之前会先拿上次解析出的直链去「离线重放」，结果是：直链要么 404、要么只放出一段
   * 静音，失败发生在原生 ExoPlayer 那一侧 —— 真正的原因（无版权）被吞掉，
   * 日志里只剩一句「连续多首播放失败」，用户看到的就是「歌卡住/放不了、也不知道为什么」。
   * 直接按无版权失败，播放器那边才能记下 `[play] ⏭ 无法播放（无版权），自动跳过` 并跳过。
   */
  if (lastStatus === 3) {
    console.warn(`[songurl] ${track.title} 无版权（status=3），不再尝试缓存直链`);
    throw new PlaybackUnavailableError('这首歌暂无版权，无法播放', 'copyright');
  }

  /*
   * 原生解析**兜底**（JS 各档都失败后才用）。
   *
   * 1.0.5 是原生优先 → 「我喜欢」里雲雀/夏夜の蝉鸣被解析成另一首歌；
   * 改成 JS 优先后这两首正常。原生只保留兜底能力，兼顾后台 JS 冻结的场景。
   */
  const nativeFallback = await tryResolveViaNative(track, target);
  if (nativeFallback) {
    void writeCache(SOURCE_CACHE_PREFIX + track.hash, nativeFallback);
    console.log(`[songurl] ${track.title} → ${nativeFallback.quality} 解析成功（原生兜底）`);
    return nativeFallback;
  }

  // 离线兜底：改用上次解析出的直链。
  //
  // 这不是「假装成功」——播放缓存的键是歌曲 hash，只要这首歌之前播过、
  // 音频已落盘，CacheDataSource 就会直接从本地读出来，根本不需要这个 URL 可达。
  // 如果这首歌没缓存过，后续仍会正常报错，与不兜底时的结果一致。
  // 按需求：在线为准，不再回放旧直链（离线听用下载的本地文件）
  throw new PlaybackUnavailableError('这首歌需要 VIP 或暂不可播放', 'vip');
}

/** 从本地地址里猜扩展名，仅用于展示与下载命名。 */
function guessExtension(uri: string): string {
  const match = /\.([a-z0-9]{2,5})(?:[?#]|$)/i.exec(uri);
  return match ? match[1].toLowerCase() : 'mp3';
}


/** 对照日志：解析时长 vs 列表时长，并打印同名搜索结果的 hash（用于定位「喜欢列表 hash 错」）。 */
export async function resolveSongSource(
  track: PlayerTrack,
  options?: { quality?: AudioQuality }
): Promise<ResolvedSongSource> {
  const source = await resolveSongSourceRaw(track, options);
  const expected = track.durationMs ?? 0;
  if (expected > 5000 && source.durationMs > 5000 && Math.abs(source.durationMs - expected) > 8000) {
    console.warn(
      `[diag] 解析时长不符：${track.title} 接口 ${Math.round(expected / 1000)}s / 音频 ${Math.round(
        source.durationMs / 1000
      )}s（列表 hash=${track.hash.slice(0, 10)}）`
    );
    try {
      const page = await searchSongs(track.title, 1);
      const hit = page.tracks.slice(0, 5).map(
        (item) => `${item.hash.slice(0, 10)}=${Math.round((item.durationMs ?? 0) / 1000)}s`
      );
      console.warn(`[diag] 同名搜索结果：${hit.join(' | ')}`);
    } catch (error) {
      console.warn('[diag] 搜索对照失败:', error);
    }
  }
  return source;
}
