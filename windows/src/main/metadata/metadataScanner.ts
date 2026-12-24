import { promises as fs } from "node:fs";
import { pathToFileURL } from "node:url";
import { ALL_FETCH_SOURCES, DEFAULT_FRAME_AT, orderedSources } from "../../shared/types.js";
import type { FetchSources, MediaItem, MediaMetadata, NetworkShare, ScanLogEntry, ScanProgressEvent } from "../../shared/types.js";
import { fetchAlbumArtFromMusicBrainz, fetchArtworkFromTmdb, fetchMetadataFromItunes, guessTitle, fetchTvFromTmdb, searchItunesShow } from "../artwork/artworkFetcher.js";
import { episodeCode, episodeOf, type EpisodeInfo } from "../../shared/episodes.js";
import { ShowLookup } from "../artwork/showInfo.js";
import { readNetworkSidecar, relPathFromMediaPath, writeNetworkSidecar } from "../network/smbClient.js";
import { ensureStreamServer, registerStream, unregisterStream } from "../network/streamServer.js";
import { probeDurationSeconds } from "./durationProbe.js";
import { extractVideoThumbnail } from "./thumbnailExtractor.js";

const CONCURRENCY = 2;

/**
 * An episode: most precise search first — "Show S01E02", then "Show Season 1", then "Show" — on
 * each source in the Settings order, until there's artwork. Titled "Show S01E02"; when the
 * season/episode were set in edit info the title stays the show's name (shown with the code).
 */
async function buildEpisodeMetadata(
  item: MediaItem,
  ep: EpisodeInfo,
  guessedYear: string | undefined,
  networkShares: NetworkShare[],
  signal: AbortSignal | undefined,
  tmdbApiKey: string,
  log: (entry: ScanLogEntry) => void,
  sources: FetchSources,
  shows: ShowLookup
): Promise<MediaMetadata> {
  const code = episodeCode(ep.season, ep.episode);
  const queries = [`${ep.show} ${code}`, `${ep.show} Season ${ep.season}`, ep.show];
  const manual = item.season != null && item.episode != null;
  let durationSeconds: number | null = null;
  try {
    durationSeconds = await probeDuration(item, networkShares);
  } catch {
    // not needed for artwork
  }
  const metadata: MediaMetadata = {
    title: manual ? item.title?.trim() || ep.show : `${ep.show} ${code}`,
    year: undefined,
    durationSeconds: durationSeconds ?? undefined,
    infoFetched: true,
    ...(manual ? { season: item.season, episode: item.episode } : {})
  };
  for (const source of orderedSources(sources)) {
    if (signal?.aborted || metadata.artworkUrl) break;
    if (source === "itunes") {
      for (const [i, q] of queries.entries()) {
        if (metadata.artworkUrl) break;
        try {
          const r = await searchItunesShow(q, i === 0, signal);
          log({ step: "iTunes", result: r ? "found" : "not-found", detail: `"${q}"` });
          if (r) {
            metadata.artworkUrl = r.artworkUrl;
            metadata.year = metadata.year || r.year;
          }
        } catch (err) {
          log({ step: "iTunes", result: "error", detail: (err as Error).message });
        }
      }
    } else if (source === "tmdb") {
      if (!tmdbApiKey) {
        log({ step: "TMDb", result: "not-found", detail: "no API key configured in Settings" });
        continue;
      }
      for (const q of queries) {
        if (metadata.artworkUrl) break;
        try {
          const tv = await fetchTvFromTmdb(tmdbApiKey, q, guessedYear, signal);
          log({ step: "TMDb", result: tv.artworkUrl ? "found" : "not-found", detail: `"${q}"` });
          if (tv.artworkUrl) metadata.artworkUrl = tv.artworkUrl;
          metadata.year = metadata.year || tv.year;
        } catch (err) {
          log({ step: "TMDb", result: "error", detail: (err as Error).message });
        }
      }
    } else if (source === "frame") {
      try {
        const thumb = await extractThumbnail(item, networkShares, sources.frameAt ?? DEFAULT_FRAME_AT);
        log({ step: "Video frame", result: thumb ? "found" : "not-found" });
        metadata.artworkUrl = thumb ?? undefined;
      } catch (err) {
        log({ step: "Video frame", result: "error", detail: (err as Error).message });
      }
    }
  }
  // The episode's own name and description, and its show's, from TMDb (looked up even when another
  // source gave the artwork). They go into the sidecar file, where the TV's show screen reads them.
  if (tmdbApiKey && sources.tmdb && !signal?.aborted) {
    try {
      const found = await shows.episode(ep.show, guessedYear, ep.season, ep.episode);
      if (found) {
        metadata.show = found.show;
        if (found.details.name) metadata.episodeTitle = found.details.name;
        if (found.details.overview) metadata.overview = found.details.overview;
        if (found.details.stillUrl) metadata.stillUrl = found.details.stillUrl;
      }
      log({ step: "TMDb", result: metadata.episodeTitle ? "found" : "not-found", detail: `episode name ${code}` });
      log({ step: "TMDb", result: metadata.overview ? "found" : "not-found", detail: `description ${code}` });
    } catch (err) {
      log({ step: "TMDb", result: "error", detail: `episode name: ${(err as Error).message}` });
    }
  }
  // An episode keeps no stale year from an earlier wrong match ("" clears it).
  if (!metadata.year) metadata.year = guessedYear ?? "";
  if (item.titleEdited && item.title?.trim()) {
    metadata.title = item.title.trim();
    metadata.titleEdited = true;
  }
  return metadata;
}

/**
 * Fills in title/year/length/cover art for every video/audio item that hasn't been checked yet
 * (item.infoFetched), local or network, limited to whatever `items` the caller passes in — the
 * caller decides the scope (e.g. just the folder the user is currently browsing). For each
 * candidate, first checks for a ".metadata.json" sidecar next to the file — written there by a
 * previous run on this device or any other device that scanned the same share — and uses it
 * directly if present, skipping the iTunes lookup and duration probe entirely. Only items with no
 * sidecar and no match do a real fetch. Every attempt — success or total failure — is written back
 * as a sidecar (local fs, or uploaded to the network share) marked infoFetched so it's there next
 * time, on any device, and so a failed attempt doesn't get silently retried forever or look
 * identical to "never checked": the UI uses infoFetched to show "no info found — add it yourself"
 * rather than nothing at all. Pass `force: true` to re-fetch every item in scope regardless of
 * infoFetched or any cached sidecar, overriding whatever was found before — the user's manual
 * override for a stuck "no match" result. Bounded concurrency, lower than typical — each
 * un-cached item opens a real (hidden) browser window to read its duration, which is heavier than
 * a plain HTTP request.
 *
 * `onProgress`, if given, is called with a live event per item (started, then done/cached/error)
 * as the scan runs — this is what drives the progress dialog's log, including the per-step
 * reason an item came up with nothing (no match on iTunes, no match on TMDb/MusicBrainz either,
 * not a video so no frame to fall back to, or an outright error like a network failure). `signal`,
 * if given, stops the scan from picking up any further items once aborted (the user's Cancel
 * button) and is passed into the underlying HTTP requests so an in-flight one aborts quickly too
 * — whatever was already found for earlier items is kept, not thrown away. `tmdbApiKey`, if set,
 * enables the TMDb fallback for video (movies/TV); without one that step is simply skipped.
 */
export async function scanMetadataForLibrary(
  items: MediaItem[],
  networkShares: NetworkShare[],
  force = false,
  options?: { signal?: AbortSignal; onProgress?: (event: ScanProgressEvent) => void; tmdbApiKey?: string; sources?: FetchSources }
): Promise<Map<string, MediaMetadata>> {
  const { signal, onProgress, tmdbApiKey = "", sources = ALL_FETCH_SOURCES } = options ?? {};
  const candidates = items.filter(
    (item) => (item.kind === "video" || item.kind === "audio") && (force || !item.infoFetched)
  );
  const found = new Map<string, MediaMetadata>();
  const shows = new ShowLookup(tmdbApiKey, signal);

  let cursor = 0;
  async function worker(): Promise<void> {
    while (cursor < candidates.length && !signal?.aborted) {
      const item = candidates[cursor++];
      onProgress?.({ itemId: item.id, itemName: item.name, status: "started" });
      try {
        const cached = await readSidecar(item, networkShares).catch(() => null);
        // A sidecar already marked infoFetched is a fully-resolved result from a previous attempt
        // (on this device or another) — use it as-is, success or not, unless the caller asked to
        // force a fresh fetch anyway. One with only tags (e.g. the user tagged this item before
        // ever running a fetch on it) isn't resolved: fall through to a real fetch below, carrying
        // the existing tags forward so they aren't lost.
        if (!force && cached?.infoFetched) {
          found.set(item.id, cached);
          onProgress?.({ itemId: item.id, itemName: item.name, status: "cached" });
          continue;
        }
        const log: ScanLogEntry[] = [];
        const metadata = await buildMetadata(item, networkShares, signal, tmdbApiKey, (entry) => log.push(entry), sources, shows);
        if (cached?.tags?.length) metadata.tags = cached.tags;
        found.set(item.id, metadata);
        await writeSidecar(item, metadata, networkShares).catch(() => {
          // Best-effort: a read-only share or a transient SMB error shouldn't lose the metadata
          // we already found — it's still applied to the app's own database below.
        });
        onProgress?.({ itemId: item.id, itemName: item.name, status: "done", log });
      } catch (err) {
        onProgress?.({ itemId: item.id, itemName: item.name, status: "error", error: (err as Error).message });
      }
    }
  }

  // Cancel returns straight away with what was found so far: lookups already under way (a slow
  // site, a frame read over the network) finish in the background instead of holding it up.
  const done = Promise.all(Array.from({ length: Math.min(CONCURRENCY, candidates.length) }, worker));
  const aborted = new Promise<void>((resolve) => {
    if (signal?.aborted) resolve();
    signal?.addEventListener("abort", () => resolve(), { once: true });
  });
  await Promise.race([done, aborted]);
  return new Map(found);
}

async function buildMetadata(
  item: MediaItem,
  networkShares: NetworkShare[],
  signal: AbortSignal | undefined,
  tmdbApiKey: string,
  log: (entry: ScanLogEntry) => void,
  sources: FetchSources,
  shows: ShowLookup
): Promise<MediaMetadata> {
  const guessed = guessTitle(item.name);
  // A title/year the item already has — from a previous fetch or a manual edit — is a better
  // search term than re-guessing from the filename every time, and (the actual point of this)
  // must survive a re-fetch unchanged: re-deriving from the filename on every "Force" run is how
  // a manual correction used to get silently overwritten back to a worse guess.
  // Episodes always search for their show and are titled "Show S01E01" (an earlier fetch may have
  // stored a wrong movie title for them).
  // An episode (season/episode set in edit info, or in the file name) is looked up as a show.
  const ep = item.kind === "video" ? episodeOf(item) : null;
  if (ep) return buildEpisodeMetadata(item, ep, guessed.year, networkShares, signal, tmdbApiKey, log, sources, shows);
  const isEpisode = false;
  const existingTitle = item.title?.trim() || undefined;
  const existingYear = isEpisode ? undefined : item.year?.trim() || undefined;

  let durationSeconds: number | null = null;
  try {
    durationSeconds = await probeDuration(item, networkShares);
    log({ step: "Duration", result: durationSeconds != null ? "found" : "not-found" });
  } catch (err) {
    log({ step: "Duration", result: "error", detail: (err as Error).message });
  }

  const metadata: MediaMetadata = {
    title: existingTitle,
    year: existingYear,
    durationSeconds: durationSeconds ?? undefined,
    artworkUrl: undefined,
    infoFetched: true
  };

  // Each source in the order set in Settings (and switched on there / in Fetch's popup), while
  // something is still missing: iTunes (video and music), TMDb (video, needs a free API key),
  // MusicBrainz + the Cover Art Archive (music), a frame from the video itself.
  for (const source of orderedSources(sources)) {
    if (signal?.aborted) break;
    if (metadata.artworkUrl && metadata.year) break;
    if (source === "itunes") {
      try {
        const itunes = await fetchMetadataFromItunes(item, signal, existingTitle, existingYear);
        log({ step: "iTunes", result: itunes ? "found" : "not-found" });
        if (itunes) {
          metadata.title = metadata.title || itunes.title;
          metadata.year = metadata.year || itunes.year;
          metadata.artworkUrl = metadata.artworkUrl || itunes.artworkUrl;
        }
      } catch (err) {
        log({ step: "iTunes", result: "error", detail: (err as Error).message });
      }
    } else if (source === "tmdb" && item.kind === "video") {
      if (tmdbApiKey) {
        try {
          const tmdb = isEpisode
            ? await fetchTvFromTmdb(tmdbApiKey, guessed.title, guessed.year, signal)
            : await fetchArtworkFromTmdb(tmdbApiKey, metadata.title ?? guessed.title, metadata.year ?? guessed.year, signal);
          log({ step: "TMDb", result: tmdb.artworkUrl || tmdb.year ? "found" : "not-found" });
          if (!metadata.artworkUrl) metadata.artworkUrl = tmdb.artworkUrl;
          if (!metadata.year) metadata.year = tmdb.year;
        } catch (err) {
          log({ step: "TMDb", result: "error", detail: (err as Error).message });
        }
      } else {
        log({ step: "TMDb", result: "not-found", detail: "no API key configured in Settings" });
      }
    } else if (source === "musicbrainz" && item.kind === "audio" && !metadata.artworkUrl) {
      try {
        const albumArt = await fetchAlbumArtFromMusicBrainz(metadata.title ?? guessed.title, signal);
        log({ step: "Album art", result: albumArt.artworkUrl ? "found" : "not-found" });
        if (!metadata.artworkUrl) metadata.artworkUrl = albumArt.artworkUrl;
      } catch (err) {
        log({ step: "Album art", result: "error", detail: (err as Error).message });
      }
    } else if (source === "frame" && item.kind === "video" && !metadata.artworkUrl) {
      try {
        const thumb = await extractThumbnail(item, networkShares, sources.frameAt ?? DEFAULT_FRAME_AT);
        log({ step: "Video frame", result: thumb ? "found" : "not-found" });
        metadata.artworkUrl = thumb ?? undefined;
      } catch (err) {
        log({ step: "Video frame", result: "error", detail: (err as Error).message });
      }
    }
  }

  if (!metadata.title) metadata.title = isEpisode ? `${guessed.title} ${guessed.episode}` : guessed.title;
  if (!metadata.year) metadata.year = guessed.year;
  // An episode keeps no stale year from an earlier wrong match ("" clears it).
  if (isEpisode && !metadata.year) metadata.year = "";

  // A title typed by hand stays, episodes included (the lookup only adds artwork and the rest).
  if (item.titleEdited && item.title?.trim()) {
    metadata.title = item.title.trim();
    metadata.titleEdited = true;
  }
  return metadata;
}

export async function extractThumbnail(item: MediaItem, networkShares: NetworkShare[], atSeconds: number): Promise<string | null> {
  const source = item.source;
  if (source.type === "local") {
    return extractVideoThumbnail(pathToFileURL(item.path).href, undefined, atSeconds);
  }
  const share = networkShares.find((s) => s.id === source.shareId);
  if (!share) return null;
  const relPath = relPathFromMediaPath(share, item.path);
  const port = await ensureStreamServer();
  const token = registerStream(share, relPath, item.extension);
  try {
    return await extractVideoThumbnail(`http://127.0.0.1:${port}/stream/${token}`, undefined, atSeconds);
  } finally {
    unregisterStream(token);
  }
}

async function probeDuration(item: MediaItem, networkShares: NetworkShare[]): Promise<number | null> {
  const source = item.source;
  if (source.type === "local") {
    return probeDurationSeconds(pathToFileURL(item.path).href);
  }
  const share = networkShares.find((s) => s.id === source.shareId);
  if (!share) return null;
  const relPath = relPathFromMediaPath(share, item.path);
  const port = await ensureStreamServer();
  const token = registerStream(share, relPath, item.extension);
  try {
    return await probeDurationSeconds(`http://127.0.0.1:${port}/stream/${token}`);
  } finally {
    unregisterStream(token);
  }
}

export async function readSidecar(item: MediaItem, networkShares: NetworkShare[]): Promise<MediaMetadata | null> {
  const source = item.source;
  if (source.type === "local") {
    try {
      const raw = await fs.readFile(`${item.path}.metadata.json`, "utf8");
      return JSON.parse(raw) as MediaMetadata;
    } catch {
      return null;
    }
  }
  const share = networkShares.find((s) => s.id === source.shareId);
  if (!share) return null;
  const relPath = relPathFromMediaPath(share, item.path);
  return readNetworkSidecar(share, relPath);
}

export async function writeSidecar(item: MediaItem, metadata: MediaMetadata, networkShares: NetworkShare[]): Promise<void> {
  // Keep a saved playback position unless this write sets one itself.
  if (!("resumePositionMs" in metadata)) {
    const existing = await readSidecar(item, networkShares).catch(() => null);
    if (existing?.resumePositionMs) {
      metadata = { ...metadata, resumePositionMs: existing.resumePositionMs, resumeUpdatedAt: existing.resumeUpdatedAt };
    }
  }
  await writeSidecarRaw(item, metadata, networkShares);
}

/** Sets (or, with null, removes) the shared playback position in the item's sidecar, keeping everything else. */
export async function writeResumeToSidecar(
  item: MediaItem,
  positionMs: number | null,
  at: number,
  networkShares: NetworkShare[]
): Promise<void> {
  const existing = (await readSidecar(item, networkShares).catch(() => null)) ?? {};
  if (positionMs == null && existing.resumePositionMs == null) return;
  const next: MediaMetadata = { ...existing };
  if (positionMs == null) {
    delete next.resumePositionMs;
    delete next.resumeUpdatedAt;
  } else {
    next.resumePositionMs = positionMs;
    next.resumeUpdatedAt = at;
  }
  await writeSidecarRaw(item, next, networkShares);
}

async function writeSidecarRaw(item: MediaItem, metadata: MediaMetadata, networkShares: NetworkShare[]): Promise<void> {
  const source = item.source;
  if (source.type === "local") {
    await fs.writeFile(`${item.path}.metadata.json`, JSON.stringify(metadata, null, 2), "utf8");
    return;
  }
  const share = networkShares.find((s) => s.id === source.shareId);
  if (!share) return;
  const relPath = relPathFromMediaPath(share, item.path);
  await writeNetworkSidecar(share, relPath, metadata);
}
