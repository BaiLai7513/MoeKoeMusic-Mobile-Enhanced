import { useSyncExternalStore } from 'react';

import { invalidatePlaylistCover, primePlaylistCover } from '@/components/ui/playlist-cover';
import { isLoggedIn } from '@/features/account/user-api';
import type { PlayerTrack } from '@/features/player/types';
import { bootstrapMobileApi } from '@/lib/kugou-api';
import { readCache, writeCache } from '@/lib/offline-cache';
import {
  addTracksToPlaylist,
  collectPlaylist as collectPlaylistRequest,
  createPlaylist,
  deletePlaylist as deletePlaylistRemote,
  fetchLibraryPlaylists,
  fetchPlaylistTrackRefs,
  isPlaylistDeletable,
  isPlaylistUncollectable,
  removeTracksFromPlaylist,
  type LibraryPlaylist,
} from './library-api';

/** 歌单列表的离线缓存键：断网时至少能列出自己的歌单。 */
const LIBRARY_CACHE_KEY = 'library.playlists';

export type LibraryStatus = 'idle' | 'loading' | 'ready' | 'error';

export type LibraryState = {
  status: LibraryStatus;
  playlists: LibraryPlaylist[];
  /** 已喜欢歌曲 hash -> 在"我喜欢"歌单里的 fileid('' 表示刚加入、fileid 待后台刷新)。 */
  liked: Record<string, string>;
  likedReady: boolean;
  error: string;
};

const INITIAL_STATE: LibraryState = {
  status: 'idle',
  playlists: [],
  liked: {},
  likedReady: false,
  error: '',
};

let state = INITIAL_STATE;
const listeners = new Set<() => void>();

function setState(partial: Partial<LibraryState>) {
  state = { ...state, ...partial };
  for (const listener of listeners) {
    listener();
  }
}

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

function getLikePlaylist(): LibraryPlaylist | null {
  return state.playlists.find((item) => item.isLike) ?? null;
}

function bumpCount(listid: string, delta: number) {
  const playlists = state.playlists.map((item) =>
    item.listid === listid ? { ...item, count: Math.max(0, item.count + delta) } : item
  );
  setState({ playlists });
  // 数量变化也要落缓存：否则断网重进「我的」页时，缓存里的旧 count
  // 会把刚加/刚移除的数量“复活”，和内存里的歌单列表对不上。
  void writeCache(LIBRARY_CACHE_KEY, playlists);
}

let refreshPromise: Promise<void> | null = null;
let likedPromise: Promise<void> | null = null;

/**
 * 已经乐观更新、但服务端还没确认的曲目（hash）。
 *
 * 加「喜欢」之后会立刻后台刷新映射，而服务端此刻往往还没把这首歌算进「我喜欢」；
 * 直接用服务端结果覆盖，红心就会弹回未填充 —— 用户看到的现象是「第一次点没生效，
 * 再点一次才好」。这里把未确认的改动记录下来，在刷新结果里补回去。
 */
const pendingLikes = new Set<string>();
const pendingUnlikes = new Set<string>();

async function refreshLikedMap(): Promise<void> {
  if (!likedPromise) {
    likedPromise = (async () => {
      const like = getLikePlaylist();
      if (!like) {
        setState({ liked: {}, likedReady: true });
        return;
      }

      const refs = await fetchPlaylistTrackRefs(like.gid);
      const liked: Record<string, string> = {};
      for (const ref of refs) {
        liked[ref.hash] = ref.fileid;
      }

      const serverHashes = new Set(refs.map((ref) => ref.hash));
      // 服务端确认了就清掉 pending，没确认就保住乐观状态（否则红心会弹回去）
      for (const hash of [...pendingLikes]) {
        if (serverHashes.has(hash)) {
          pendingLikes.delete(hash);
        } else {
          liked[hash] = liked[hash] ?? '';
        }
      }
      for (const hash of [...pendingUnlikes]) {
        if (serverHashes.has(hash)) {
          delete liked[hash];
        } else {
          pendingUnlikes.delete(hash);
        }
      }

      setState({ liked, likedReady: true });
    })().finally(() => {
      likedPromise = null;
    });
  }

  return likedPromise;
}

async function refreshLibrary(): Promise<void> {
  if (!refreshPromise) {
    refreshPromise = (async () => {
      // 登录态存在 session 里,读取前先确保水合完成
      await bootstrapMobileApi();
      if (!isLoggedIn()) {
        setState({ ...INITIAL_STATE });
        return;
      }

      setState({ status: state.status === 'ready' ? 'ready' : 'loading', error: '' });
      try {
        const playlists = await fetchLibraryPlaylists();
        setState({ status: 'ready', playlists, error: '' });
        // 记下最后一次成功的歌单列表，供离线展示
        void writeCache(LIBRARY_CACHE_KEY, playlists);
        void refreshLikedMap().catch(() => undefined);
      } catch (error) {
        // 断网兜底：用上次缓存的歌单列表。
        // 只有当前没有任何数据时才去读缓存，避免把用户刚改过的状态覆盖回旧的。
        const cached = state.playlists.length
          ? null
          : await readCache<LibraryPlaylist[]>(LIBRARY_CACHE_KEY);

        if (cached?.length) {
          setState({ status: 'ready', playlists: cached, error: '' });
          return;
        }

        setState({
          status: state.status === 'ready' ? 'ready' : 'error',
          error: error instanceof Error ? error.message : '歌单加载失败',
        });
        throw error;
      }
    })().finally(() => {
      refreshPromise = null;
    });
  }

  return refreshPromise;
}

/**
 * 刚加入「我喜欢」后服务端索引有延迟（实测约 1~2 秒）：立刻刷新的映射里可能还没有
 * 这首歌的 fileid。这里在 2.2 秒后补刷一次，保证随后点「取消喜欢」能拿到 fileid。
 * 每个 hash 只排一次；服务端已回填（liked[hash] 非空）或 pending 已清时不再刷。
 */
const likedRetryTimers = new Map<string, ReturnType<typeof setTimeout>>();

function scheduleLikedRefreshRetry(hash: string): void {
  if (likedRetryTimers.has(hash)) {
    return;
  }
  const timer = setTimeout(() => {
    likedRetryTimers.delete(hash);
    if (pendingLikes.has(hash) && !state.liked[hash]) {
      void refreshLikedMap().catch(() => undefined);
    }
  }, 2200);
  likedRetryTimers.set(hash, timer);
}

async function ensureLibrary(): Promise<void> {
  if (state.status === 'ready') {
    return;
  }
  await refreshLibrary();
}

async function ensureLikedReady(): Promise<void> {
  await ensureLibrary();
  if (!state.likedReady) {
    await refreshLikedMap();
  }
}

/**
 * 真正执行「从云端歌单删歌」的公共逻辑。
 *
 * 普通自建歌单与「我喜欢」共用同一个云端接口（见 library-api 的注释），
 * 差别只在状态同步：如果删的正是「我喜欢」，还要把 liked 映射一起清掉，
 * 否则列表里那颗红心会继续亮着，用户会以为没取消成功。
 *
 * 只处理带 fileid 的曲目：fileid 是「这首歌在这个歌单里的实例 ID」，
 * 接口只认它，不能拿 hash 顶替。
 */
async function removeTracksFromList(listid: string, tracks: PlayerTrack[]): Promise<void> {
  const removable = tracks.filter(
    (track): track is PlayerTrack & { fileid: string } => Boolean(track.fileid)
  );
  if (!removable.length) {
    throw new Error('缺少歌曲信息，无法移除');
  }

  await removeTracksFromPlaylist(
    listid,
    removable.map((track) => track.fileid)
  );
  bumpCount(listid, -removable.length);

  const like = getLikePlaylist();
  if (like?.listid === listid) {
    /*
     * 服务端删歌约 1~2 秒后才生效：这期间若有刷新映射，旧结果会把歌加回 liked
     * （红心重新亮起）。和单曲取消喜欢一样记进 pendingUnlikes，刷新时压住。
     */
    for (const track of removable) {
      pendingUnlikes.add(track.hash);
      pendingLikes.delete(track.hash);
    }
    const liked = { ...state.liked };
    for (const track of removable) {
      delete liked[track.hash];
    }
    setState({ liked });
  }
}

export const libraryActions = {
  refresh: refreshLibrary,
  ensure: ensureLibrary,

  reset() {
    setState({ ...INITIAL_STATE });
  },

  /** 加入/移出"我喜欢"。未登录或没有"我喜欢"歌单时抛错。 */
  async toggleLike(track: PlayerTrack): Promise<'liked' | 'unliked'> {
    if (!isLoggedIn()) {
      throw new Error('请先登录');
    }

    await ensureLikedReady();
    const like = getLikePlaylist();
    if (!like) {
      throw new Error('没有找到"我喜欢"歌单');
    }

    const existing = state.liked[track.hash];
    if (existing !== undefined) {
      let fileid = existing;
      if (!fileid) {
        // 刚加入还没拿到 fileid，强制刷新一次映射
        await refreshLikedMap();
        fileid = state.liked[track.hash] ?? '';
      }
      if (!fileid) {
        // 服务端索引有延迟（新加的歌约 1~2 秒才进 playlist_track_all）：等一会儿再刷一次。
        await new Promise<void>((resolve) => setTimeout(resolve, 1400));
        await refreshLikedMap();
        fileid = state.liked[track.hash] ?? '';
      }
      if (!fileid) {
        throw new Error('暂时无法移出，请稍后再试');
      }

      await removeTracksFromPlaylist(like.listid, [fileid]);
      // 记下「刚取消」，避免紧接着的后台刷新又把它加回来
      pendingUnlikes.add(track.hash);
      pendingLikes.delete(track.hash);
      const liked = { ...state.liked };
      delete liked[track.hash];
      setState({ liked });
      bumpCount(like.listid, -1);
      return 'unliked';
    }

    await addTracksToPlaylist(like.listid, [track]);
    // 服务端索引有延迟：记成待确认，刷新映射时不会被覆盖掉（否则红心会弹回去）
    pendingLikes.add(track.hash);
    pendingUnlikes.delete(track.hash);
    setState({ liked: { ...state.liked, [track.hash]: '' } });
    bumpCount(like.listid, 1);
    // 后台补拉真实 fileid，供后续"取消喜欢"使用；服务端索引有延迟时再补刷一次。
    void refreshLikedMap().catch(() => undefined);
    scheduleLikedRefreshRetry(track.hash);
    return 'liked';
  },

  /** 收藏一个别人的歌单（不是创建）；成功后刷新「我的」歌单列表。 */
  async collectPlaylist(input: {
    name: string;
    listid: string;
    createUserid: string;
  }): Promise<void> {
    if (!isLoggedIn()) {
      throw new Error('请先登录');
    }

    await collectPlaylistRequest(input);
    // 收藏会改变「我的 → 收藏的歌单」，重拉一次让列表立刻可见
    await libraryActions.refresh();
  },

  /** 收藏歌曲到指定歌单。 */
  async addToPlaylist(playlist: LibraryPlaylist, tracks: PlayerTrack[]): Promise<void> {
    if (!isLoggedIn()) {
      throw new Error('请先登录');
    }

    await addTracksToPlaylist(playlist.listid, tracks);
    /*
     * 加歌之后封面可能从「没有」变成「第一首歌的专辑封面」：
     * - 原本是空歌单：刚加进去的第一首就是封面，直接写进缓存，立刻可见（不再请求一次）；
     * - 原本已有歌：第一首没变，但为稳妥起见仍然失效一次，让卡片按需重取。
     */
    if (playlist.count === 0 && tracks[0]?.coverUrl) {
      primePlaylistCover(playlist.gid, tracks[0].coverUrl);
    } else {
      invalidatePlaylistCover(playlist.gid);
    }
    bumpCount(playlist.listid, tracks.length);
    if (playlist.isLike) {
      const liked = { ...state.liked };
      for (const track of tracks) {
        if (liked[track.hash] === undefined) {
          liked[track.hash] = '';
        }
        // 同样是「服务端还没索引」的乐观更新，刷新映射时要保住
        pendingLikes.add(track.hash);
        pendingUnlikes.delete(track.hash);
      }
      setState({ liked });
      void refreshLikedMap().catch(() => undefined);
      for (const track of tracks) {
        scheduleLikedRefreshRetry(track.hash);
      }
    }
  },

  /** 从歌单移除歌曲(需要 track.fileid)。 */
  async removeFromPlaylist(listid: string, tracks: PlayerTrack[]): Promise<void> {
    await removeTracksFromList(listid, tracks);
    // 删掉的可能是第一首，封面会跟着变；这里拿不到 gid，整体失效一次最省事
    invalidatePlaylistCover();
  },

  /**
   * 批量取消喜欢（「我喜欢」页的批量移除）。
   *
   * 语义上这是「取消收藏」，不是把歌从自建歌单里删掉；但底层没有独立的取消喜欢接口，
   * 「我喜欢」本身就是账号下的一个云端歌单，所以仍然调用同一个删歌接口，
   * 只是 listid 固定取「我喜欢」歌单，并同步 liked 映射（见 removeTracksFromList）。
   * 这与现有的单曲 toggleLike 取消分支完全一致，不会出现两套状态。
   */
  async removeLikedTracks(tracks: PlayerTrack[]): Promise<void> {
    if (!isLoggedIn()) {
      throw new Error('请先登录');
    }

    const like = getLikePlaylist();
    if (!like) {
      throw new Error('没有找到"我喜欢"歌单');
    }

    await removeTracksFromList(like.listid, tracks);
  },

  /** 创建歌单并刷新列表，返回新歌单 listid。 */
  async createPlaylist(name: string): Promise<string> {
    if (!isLoggedIn()) {
      throw new Error('请先登录');
    }

    const listid = await createPlaylist(name);
    await refreshLibrary();
    return listid;
  },

  /**
   * 删除自己创建的歌单，或取消收藏别人/官方的歌单。
   *
   * 为什么要先本地挡一次：删除接口对「默认收藏」这类普通自建歌单是真删，
   * 对收藏来的歌单只做取消收藏，对「我喜欢」这类收藏歌单会拒绝/造成灾难。
   * 入口已经按 isPlaylistDeletable / isPlaylistUncollectable 过滤；
   * 这里再挡一道，避免别处调用时误删。
   *
   * 成功后**不重新拉列表**：直接把这条从内存 state 里摘掉并同步离线缓存。
   * 「我的」页读的就是这份 state，所以列表立刻消失；再打一次网络请求只会
   * 让「删完还看得见」的窗口更长，断网时甚至会把刚删掉的歌单从缓存里复活。
   */
  async removePlaylist(playlist: LibraryPlaylist): Promise<void> {
    if (!isLoggedIn()) {
      throw new Error('请先登录');
    }
    if (!isPlaylistDeletable(playlist) && !isPlaylistUncollectable(playlist)) {
      throw new Error('这个歌单不能删除');
    }

    await deletePlaylistRemote(playlist.listid);

    const playlists = state.playlists.filter((item) => item.listid !== playlist.listid);
    setState({ playlists });
    // 缓存与内存同源，否则断网重进「我的」页又会被旧缓存拉回来
    void writeCache(LIBRARY_CACHE_KEY, playlists);
  },
};

export function useLibrary(): LibraryState {
  return useSyncExternalStore(subscribe, () => state, () => INITIAL_STATE);
}

export function useIsLiked(hash: string | undefined): boolean {
  return useSyncExternalStore(
    subscribe,
    () => (hash ? state.liked[hash] !== undefined : false),
    () => false
  );
}

export type { LibraryPlaylist };
