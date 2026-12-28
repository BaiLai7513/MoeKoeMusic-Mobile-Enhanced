import { prepareKugouApiRuntime, resetKugouApiRuntime } from './bootstrap';
import { ensureDeviceSessionValues, getRegisterDeviceParams } from './device';
import { generatedModuleNames, modules, type GeneratedModuleName } from './generated/modules';
import { clearSession, ensureSessionHydrated, getSessionSnapshot, mergeSessionCookies } from './session';
import { createMobileRequest } from './use-axios';
import type { CookieShape, MobileApiParams, MobileApiResult } from './types';

export { createQrMatrix, type QrMatrix } from './runtime';

type MobileApiClient = {
  [K in GeneratedModuleName]: (params?: MobileApiParams) => Promise<MobileApiResult>;
};

let bootstrapPromise: Promise<void> | null = null;

/**
 * 统一响应缓存（参考 md3Music 的 api 层缓存）。
 *
 * 只缓存**只读**接口，并且按接口给不同 TTL：直链/特权 10 分钟（签名链接会过期）、
 * 搜索 5 分钟、歌词 12 小时、歌单曲目 30 秒（加歌/删歌后会主动失效，这里只兜底跨端修改）。
 * 上限 512 条 / 16MB，按插入顺序淘汰（FIFO），键里带 userid 避免串号。
 */
const CACHE_TTLS: Record<string, number> = {
  song_url: 10 * 60 * 1000,
  song_url_new: 10 * 60 * 1000,
  privilege_lite: 10 * 60 * 1000,
  search_song: 5 * 60 * 1000,
  search_album: 5 * 60 * 1000,
  search_special: 5 * 60 * 1000,
  search_mv: 5 * 60 * 1000,
  search_mixed: 5 * 60 * 1000,
  lyric: 12 * 60 * 60 * 1000,
  playlist_track_all: 30 * 1000,
  album_song: 5 * 60 * 1000,
};

const MAX_CACHE_ENTRIES = 512;
const MAX_CACHE_BYTES = 16 * 1024 * 1024;
const responseCache = new Map<string, { at: number; bytes: number; value: MobileApiResult }>();
let cachedBytes = 0;

function makeCacheKey(name: string, params: MobileApiParams, userid: string): string {
  try {
    return `${userid}|${name}|${JSON.stringify(params)}`;
  } catch {
    return '';
  }
}

function readCacheEntry(key: string, ttl: number): MobileApiResult | null {
  const entry = responseCache.get(key);
  if (!entry) {
    return null;
  }
  if (Date.now() - entry.at > ttl) {
    responseCache.delete(key);
    cachedBytes -= entry.bytes;
    return null;
  }
  return entry.value;
}

function writeCacheEntry(key: string, value: MobileApiResult): void {
  let bytes = 0;
  try {
    bytes = JSON.stringify(value).length;
  } catch {
    return;
  }
  cachedBytes += bytes;
  responseCache.set(key, { at: Date.now(), bytes, value });
  while (responseCache.size > MAX_CACHE_ENTRIES || cachedBytes > MAX_CACHE_BYTES) {
    const oldest = responseCache.keys().next().value;
    if (oldest === undefined) {
      break;
    }
    const removed = responseCache.get(oldest);
    responseCache.delete(oldest);
    cachedBytes -= removed?.bytes ?? 0;
  }
}

/**
 * 让接口响应缓存失效。
 *
 * 歌单类接口会被写操作改变：加歌/删歌/喜欢之后若继续命中旧缓存，会出现
 * 「刚加的歌拿不到 fileid、取消喜欢失败」「已移除的歌被旧缓存复活」。
 * 所以写操作成功后显式清掉对应接口的缓存；调用时也可不传 name 清空全部。
 */
export function invalidateApiCache(name?: GeneratedModuleName): void {
  if (!name) {
    responseCache.clear();
    cachedBytes = 0;
    return;
  }
  const needle = `|${name}|`;
  for (const [key, entry] of [...responseCache.entries()]) {
    if (key.includes(needle)) {
      responseCache.delete(key);
      cachedBytes -= entry.bytes;
    }
  }
}

function parseCookieInput(cookie: MobileApiParams['cookie']): CookieShape {
  if (!cookie) {
    return {};
  }

  if (typeof cookie !== 'string') {
    return cookie;
  }

  return cookie
    .split(';')
    .map((segment) => segment.trim())
    .filter(Boolean)
    .reduce<CookieShape>((accumulator, segment) => {
      const equalsIndex = segment.indexOf('=');
      if (equalsIndex <= 0) return accumulator;

      const key = segment.slice(0, equalsIndex).trim();
      const value = segment.slice(equalsIndex + 1).trim();
      if (!key) return accumulator;

      accumulator[key] = value;
      return accumulator;
    }, {});
}

function isMobileApiResult(value: unknown): value is MobileApiResult {
  if (!value || typeof value !== 'object') {
    return false;
  }

  const candidate = value as Partial<MobileApiResult>;
  return typeof candidate.status === 'number' && Array.isArray(candidate.cookie);
}

async function invokeModule(name: GeneratedModuleName, params: MobileApiParams = {}): Promise<MobileApiResult> {
  await prepareKugouApiRuntime();
  await ensureSessionHydrated();

  const session = getSessionSnapshot();
  const mergedCookie = {
    ...session,
    ...parseCookieInput(params.cookie),
  };

  const ttl = CACHE_TTLS[name] ?? 0;
  const cacheKey = ttl ? makeCacheKey(name, params, String(session.userid ?? '')) : '';
  if (ttl && cacheKey) {
    const cached = readCacheEntry(cacheKey, ttl);
    if (cached) {
      return cached;
    }
  }

  try {
    const response = await Promise.resolve(modules[name]({ ...params, cookie: mergedCookie }, createMobileRequest));
    await mergeSessionCookies(response.cookie);
    // 只缓存成功响应（status 2xx），失败不缓存以免"死锁"在错误上
    if (ttl && cacheKey && response.status >= 200 && response.status < 300) {
      writeCacheEntry(cacheKey, response);
    }
    return response;
  } catch (error) {
    if (isMobileApiResult(error)) {
      await mergeSessionCookies(error.cookie);
    }

    throw error;
  }
}

const client = {} as MobileApiClient;

for (const name of generatedModuleNames) {
  client[name] = (params) => invokeModule(name, params);
}

export const mobileApi: MobileApiClient = client;

export async function bootstrapMobileApi(): Promise<void> {
  if (!bootstrapPromise) {
    bootstrapPromise = (async () => {
      await prepareKugouApiRuntime();
      await ensureDeviceSessionValues();

      if (!getSessionSnapshot().dfid) {
        await mobileApi.register_dev(await getRegisterDeviceParams());
      }

      if (!getSessionSnapshot().dfid) {
        throw new Error('register_dev did not return dfid');
      }
    })().catch((error) => {
      bootstrapPromise = null;
      throw error;
    });
  }

  await bootstrapPromise;
}

export function getApiSession(): Record<string, string> {
  return getSessionSnapshot();
}

export async function clearApiSession(): Promise<void> {
  bootstrapPromise = null;
  resetKugouApiRuntime();
  await clearSession();
  const { clearNativeResolverSession } = await import('@/features/player/song-url');
  await clearNativeResolverSession();
}
