import { isCurrentQueueGeneration, onAppForeground, playerActions } from './store';
import type { PlayerTrack } from './types';

type CollectionPage = {
  tracks: PlayerTrack[];
  hasMore: boolean;
};

type PlayCollectionOptions = {
  /** 列表当前已加载出来的曲目（第 1..loadedPage 页）。 */
  tracks: PlayerTrack[];
  /** 起始播放下标（相对 tracks），缺省从头播。 */
  startIndex?: number;
  /** tracks 覆盖到的最后一页页码。 */
  loadedPage: number;
  /** 是否还有后续分页。 */
  hasMore: boolean;
  /** 按页拉取曲目，与列表分页共用同一口径（同 pagesize、同排序）。 */
  loadPage: (page: number) => Promise<CollectionPage>;
};

// 后台补齐的兜底上限，防止接口 hasMore 口径异常时无限翻页；
// 80 页 × 50 首/页 = 4000 首，已超出酷狗歌单容量上限。
const MAX_FILL_PAGES = 80;

/**
 * 每批并行拉取的页数。
 *
 * 逐页串行时，一个 300 首的歌单（6 页）后台补齐要 5 个网络往返；锁屏/切后台时
 * JS 可能被系统冻结，补齐一停，队列就停在已入队的前几十首（播到末尾会回第一首循环）。
 * 改成一批 6 页并行、并与首曲解析/建队列同时启动后：
 * - ≤350 首（≤7 页）的集合，剩余分页在首曲解析的同时就拉完，开播时队列基本已完整；
 * - 更大的集合 1~2 个往返补完；
 * - 失败/被冻结中断时保留进度，回前台自动续补。
 */
const FILL_BATCH_SIZE = 6;

/** 单页失败后的静默重试等待；仍失败则保留进度（前台稍后自动再试，回前台也会续补）。 */
const FILL_RETRY_DELAY_MS = 1000;

/** 连续失败后的前台自动重试上限（指数退避：2s、4s、6s）。 */
const MAX_FILL_AUTO_RETRIES = 3;

let fillToken = 0;

type PrefetchedPage = Promise<{ ok: true; page: CollectionPage } | { ok: false }>;

type FillJob = {
  token: number;
  generation: number;
  /** 已入队过的 hash：既防接口窗口重叠，也保证用户手动从队列移除的歌不会被补齐重新加回。 */
  seen: Set<string>;
  /** 已成功处理到的最后一页；下一页从 nextPage + 1 开始。 */
  nextPage: number;
  /** 已处理的页数（含空页/重复页），用于 MAX_FILL_PAGES 兜底。 */
  fetchedPages: number;
  /** 连续「没有新曲目」的页数；达到 2 视为接口在重复返回旧数据。 */
  dryPages: number;
  /** 失败后已自动重试的次数。 */
  autoRetries: number;
  /** 与首曲解析并行预取的第一批分页（page → 已捕获拒绝的 Promise）。 */
  prefetched: Map<number, PrefetchedPage>;
  loadPage: (page: number) => Promise<CollectionPage>;
  running: boolean;
};

/** 当前进行中的补齐任务；完成后清空。失败/冻结中断时保留，回前台续补。 */
let activeFill: FillJob | null = null;

function isFillCurrent(job: FillJob): boolean {
  return job.token === fillToken && activeFill === job && isCurrentQueueGeneration(job.generation);
}

/**
 * 播放“分页集合”（歌单/榜单/专辑/云盘）：先用已加载的曲目立刻开播，
 * 同时并行批量把剩余分页拉全并追加到播放队列，使“播放全部”是真正的全部曲目。
 * 顺序与列表一致；用户中途另起新队列（播别的歌单/插播/清空）时自动停止补齐。
 */
export async function playCollection(options: PlayCollectionOptions): Promise<void> {
  const { tracks, startIndex = 0, loadedPage, hasMore, loadPage } = options;

  // 新的一次「播放全部」：旧的后台补齐任务立刻作废。
  const token = ++fillToken;
  activeFill = null;

  /*
   * 与首曲解析并行：先把第一批分页请求发出去。
   * 预取失败不在这里抛：交给 continueFill 的单页重试 / 回前台续补兜底；
   * 用「已捕获拒绝」的 Promise 包一层，避免未处理拒绝告警。
   */
  const prefetched = new Map<number, PrefetchedPage>();
  if (hasMore) {
    for (let k = 0; k < FILL_BATCH_SIZE; k += 1) {
      const page = loadedPage + 1 + k;
      prefetched.set(
        page,
        loadPage(page).then(
          (value) => ({ ok: true as const, page: value }),
          () => ({ ok: false as const })
        )
      );
    }
  }

  const generation = await playerActions.playTracks(tracks, startIndex, !hasMore);
  // 等待期间又点了另一次「播放全部」：本次已过期，不能再覆盖 activeFill / 启动补齐，
  // 否则新队列的续补会被旧 job 顶掉（回前台也救不回来）。
  if (token !== fillToken) {
    prefetched.clear();
    return;
  }
  if (generation === null || !hasMore) {
    // 不消费预取结果也要保证它们已被处理（上面已捕获拒绝）。
    prefetched.clear();
    return;
  }

  const job: FillJob = {
    token,
    generation,
    seen: new Set(tracks.map((track) => track.hash)),
    nextPage: loadedPage,
    fetchedPages: 0,
    dryPages: 0,
    autoRetries: 0,
    prefetched,
    loadPage,
    running: false,
  };
  activeFill = job;
  void continueFill(job);
}

/** 回前台续补：补齐可能因后台冻结 / 断网失败停在某一页，回到前台继续拉。 */
function resumeActiveFill(): void {
  const job = activeFill;
  if (!job) {
    return;
  }
  if (!isFillCurrent(job)) {
    activeFill = null;
    return;
  }
  void continueFill(job);
}

// 页面导入本模块（playCollection 的调用方）即注册；没有补齐任务时是空操作。
onAppForeground(resumeActiveFill);

async function fetchPageWithRetry(job: FillJob, page: number): Promise<CollectionPage> {
  // 第一批可能已经在与首曲解析并行时预取到了。
  const seeded = job.prefetched.get(page);
  job.prefetched.delete(page);
  if (seeded) {
    const early = await seeded;
    if (early.ok) {
      return early.page;
    }
    // 预取失败：走下面的常规重试。
  }
  try {
    return await job.loadPage(page);
  } catch (error) {
    // 单页失败先静默重试一次；仍失败则抛给 continueFill 保留进度。
    await new Promise((resolve) => setTimeout(resolve, FILL_RETRY_DELAY_MS));
    if (!isFillCurrent(job)) {
      throw error;
    }
    return job.loadPage(page);
  }
}

async function continueFill(job: FillJob): Promise<void> {
  if (job.running) {
    return;
  }
  job.running = true;
  try {
    while (job.fetchedPages < MAX_FILL_PAGES) {
      if (!isFillCurrent(job)) {
        return;
      }

      // 并行拉这一批（仍按页序处理，队列顺序与列表一致）。
      const count = Math.min(FILL_BATCH_SIZE, MAX_FILL_PAGES - job.fetchedPages);
      const pages = Array.from({ length: count }, (_, k) => job.nextPage + 1 + k);
      const settled = await Promise.allSettled(pages.map((page) => fetchPageWithRetry(job, page)));
      if (!isFillCurrent(job)) {
        return;
      }

      for (let k = 0; k < pages.length; k += 1) {
        const page = pages[k];
        const settledResult = settled[k];
        if (settledResult.status === 'rejected') {
          // 这一页重试后仍失败：保留 job（nextPage 停在上一页），前台稍后自动再试（有上限），
          // 回前台也会续补。
          if (job.autoRetries < MAX_FILL_AUTO_RETRIES) {
            job.autoRetries += 1;
            setTimeout(() => {
              if (isFillCurrent(job)) {
                void continueFill(job);
              }
            }, 2000 * job.autoRetries);
          }
          return;
        }

        job.fetchedPages += 1;
        job.nextPage = page;
        job.autoRetries = 0;
        const result = settledResult.value;

        if (!result.tracks.length) {
          // 空页：确实没有更多可补（hasMore 为 false 时视为已到末尾）。
          if (!result.hasMore && activeFill === job) {
            activeFill = null;
          }
          return;
        }

        const fresh = result.tracks.filter((track) => track.hash && !job.seen.has(track.hash));
        for (const track of fresh) {
          job.seen.add(track.hash);
        }

        if (fresh.length) {
          job.dryPages = 0;
          if (!(await playerActions.appendTracks(fresh, job.generation, !result.hasMore))) {
            // 队列已替换 / 随机模式等：停止补齐（与旧行为一致）。
            if (activeFill === job) {
              activeFill = null;
            }
            return;
          }
        } else {
          job.dryPages += 1;
          if (job.dryPages >= 2) {
            if (activeFill === job) {
              activeFill = null;
            }
            return;
          }
        }

        if (!result.hasMore) {
          // 最后一页已追加（completeAfterAppend 已把 queueComplete 置真）。
          if (activeFill === job) {
            activeFill = null;
          }
          return;
        }
      }
    }
  } finally {
    job.running = false;
  }
}
