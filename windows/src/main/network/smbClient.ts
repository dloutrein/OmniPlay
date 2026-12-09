import SMB2 from "smb2";
import { classifyExtension } from "../../shared/types.js";
import type { MediaItem, MediaMetadata, NetworkShare } from "../../shared/types.js";
import { runPool } from "../library/pool.js";
import { portOf, uncPath } from "./smbRawClient.js";
import { folderModifiedAt, readdirWithStats, type SmbEntry } from "./smbListing.js";
import { loadSourceIndex, needsFullScan, saveSourceIndex, unchangedFolder, type SourceIndex } from "../library/scanIndex.js";

const MAX_DEPTH = 10;

function createClient(share: NetworkShare): SMB2 {
  return new SMB2({
    share: uncPath(share),
    domain: share.domain || "WORKGROUP",
    username: share.username,
    password: share.password,
    port: portOf(share)
  });
}

/** Runs [fn] with one connection to the share, closed after. */
export async function withShareClient<T>(share: NetworkShare, fn: (client: SMB2) => Promise<T>): Promise<T> {
  const client = createClient(share);
  try {
    return await fn(client);
  } finally {
    client.close();
  }
}

function joinSmbPath(...parts: string[]): string {
  return parts.filter(Boolean).join("\\");
}

/** Confirms the share is reachable and the credentials work by listing its root. */
export async function testShareConnection(share: NetworkShare): Promise<{ ok: boolean; error?: string }> {
  const client = createClient(share);
  try {
    await readdir(client, share.subPath);
    return { ok: true };
  } catch (err) {
    return { ok: false, error: (err as Error).message };
  } finally {
    client.close();
  }
}

function readdir(client: SMB2, path: string): Promise<string[]> {
  return new Promise((resolve, reject) => {
    client.readdir(path, (err, files) => (err ? reject(err) : resolve(files)));
  });
}

/** Folders listed at the same time on one share (one SMB session, requests multiplexed). */
const SMB_CONCURRENCY = 4;


/**
 * Scans an SMB share for media files, listing several folders at once and handing each folder's
 * media to `onBatch` as soon as it's read, so the library fills in while the scan runs. Each
 * listing carries sizes, dates and which entries are folders. Folders unchanged since the last
 * scan (same modified time) come from the scan index instead of being listed again, unless
 * `full`. Throws if the share itself can't be reached, so callers keep what the library has.
 */
export async function scanNetworkShare(
  share: NetworkShare,
  onBatch: (items: MediaItem[]) => void = () => undefined,
  excluded: ReadonlySet<string> = new Set(),
  full = false,
  /** Files the library has no info for yet: their shared info file (from another device) is read. */
  needsInfo: (id: string) => boolean = () => false
): Promise<{ complete: boolean; seenIds: Set<string> }> {
  const client = createClient(share);
  // A file without info that has a ".metadata.json" next to it (written by another device's
  // Fetch or edit) gets that info straight away, without fetching anything.
  const withSharedInfo = async (items: MediaItem[], names: Set<string>, dir: string): Promise<MediaItem[]> =>
    Promise.all(
      items.map(async (item) => {
        if (!needsInfo(item.id) || !names.has(`${item.name}.metadata.json`.toLowerCase())) return item;
        try {
          const meta = JSON.parse((await readFile(client, joinSmbPath(dir, `${item.name}.metadata.json`))).toString("utf8")) as MediaMetadata;
          return {
            ...item,
            title: meta.title,
            year: meta.year,
            artworkUrl: meta.artworkUrl,
            tags: meta.tags,
            durationSeconds: meta.durationSeconds,
            infoFetched: meta.infoFetched,
            titleEdited: meta.titleEdited,
            episodeTitle: meta.episodeTitle
          };
        } catch {
          return item;
        }
      })
    );
  const seenIds = new Set<string>();
  const key = `share-${share.id}`;
  const previous = await loadSourceIndex(key);
  const readAll = needsFullScan(previous, full);
  const index: SourceIndex = { fullAt: readAll ? Date.now() : previous!.fullAt, folders: {} };
  const isExcluded = (dir: string) => excluded.has(`network:${share.id}:${dir.replace(/\\/g, "/").replace(/^\/+/, "")}`);
  try {
    // The root listing goes first and alone: it opens the session (this client can't connect
    // from several requests at once) and tells us whether the share is reachable at all.
    const rootEntries = await readdirWithStats(client, share.subPath);
    type Task = { dir: string; depth: number; entries?: SmbEntry[]; modifiedAt?: number };
    await runPool<Task>([{ dir: share.subPath, depth: 0, entries: rootEntries }], SMB_CONCURRENCY, async (task, push) => {
      if (!task.entries) {
        // Unchanged since the last scan? Its listing is reused (its subfolders are still checked).
        const modifiedAt = task.modifiedAt ?? (await folderModifiedAt(client, task.dir).catch(() => 0));
        const cached = readAll ? null : unchangedFolder(previous, task.dir, modifiedAt);
        if (cached) {
          index.folders[task.dir] = cached;
          for (const item of cached.files) seenIds.add(item.id);
          if (cached.files.length > 0) onBatch(cached.files);
          for (const sub of cached.subfolders) if (!isExcluded(sub) && task.depth + 1 <= MAX_DEPTH) push({ dir: sub, depth: task.depth + 1 });
          return;
          // (An unchanged folder has no new shared info files: a new one would have changed its time.)
        }
        task.modifiedAt = modifiedAt;
        task.entries = (await readdirWithStats(client, task.dir).catch(() => null)) ?? undefined;
        if (!task.entries) return;
      }
      const batch: MediaItem[] = [];
      const subfolders: string[] = [];
      for (const entry of task.entries) {
        const name = entry.name;
        const entryPath = joinSmbPath(task.dir, name);
        if (entry.isDirectory) {
          if (name.startsWith(".") || task.depth + 1 > MAX_DEPTH) continue;
          subfolders.push(entryPath);
          if (isExcluded(entryPath)) continue;
          push({ dir: entryPath, depth: task.depth + 1, modifiedAt: entry.modifiedAt });
          continue;
        }
        const ext = name.includes(".") ? name.split(".").pop()! : "";
        const kind = classifyExtension(ext);
        if (kind === "other") continue;
        const mediaPath = `smb://${share.host}/${share.share}/${entryPath.replace(/\\/g, "/")}`;
        seenIds.add(mediaPath);
        batch.push({
          // Stable (not random) so a rescan's items line up by id with what was there before —
          // db.ts relies on that to carry forward fetched artwork/info across rescans.
          id: mediaPath,
          name,
          path: mediaPath,
          kind,
          extension: ext.toLowerCase(),
          sizeBytes: entry.size,
          modifiedAt: entry.modifiedAt,
          source: { type: "network", shareId: share.id }
        });
      }
      // The root is always listed; others are kept with the time their parent reported.
      // The index keeps the plain listing only, so it can never undo a later edit.
      if (task.depth > 0 || task.modifiedAt) index.folders[task.dir] = { modifiedAt: task.modifiedAt ?? 0, files: batch, subfolders };
      if (batch.length > 0) {
        const names = new Set(task.entries.map((e) => e.name.toLowerCase()));
        onBatch(await withSharedInfo(batch, names, task.dir));
      }
    });
  } finally {
    client.close();
  }
  await saveSourceIndex(key, index);
  return { complete: true, seenIds };
}

/** Recovers the share-relative path (forward-slashed) that a scanned item's `smb://` path encodes. */
export function relPathFromMediaPath(share: NetworkShare, mediaPath: string): string {
  const prefix = `smb://${share.host}/${share.share}/`;
  return mediaPath.startsWith(prefix) ? mediaPath.slice(prefix.length) : mediaPath;
}

function writeFile(client: SMB2, path: string, data: string): Promise<void> {
  return new Promise((resolve, reject) => {
    client.writeFile(path, data, (err) => (err ? reject(err) : resolve()));
  });
}

export function readFile(client: SMB2, path: string): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    client.readFile(path, (err, data) => (err ? reject(err) : resolve(data)));
  });
}

function sidecarSmbPath(relPath: string): string {
  return `${relPath}.metadata.json`.replace(/\//g, "\\");
}

/**
 * Writes a metadata sidecar JSON file next to a media file on the share (same directory, same
 * base name, ".metadata.json" appended) so the metadata travels with the file rather than living
 * only in this app's local database — any other device browsing this same share (or this device,
 * after wiping its own local database) picks it up via readNetworkSidecar instead of re-fetching.
 */
export async function writeNetworkSidecar(
  share: NetworkShare,
  relPath: string,
  metadata: MediaMetadata
): Promise<void> {
  const client = createClient(share);
  try {
    await writeFile(client, sidecarSmbPath(relPath), JSON.stringify(metadata, null, 2));
  } finally {
    client.close();
  }
}

/** Reads a previously-written metadata sidecar from the share, if one exists; null otherwise. */
export async function readNetworkSidecar(share: NetworkShare, relPath: string): Promise<MediaMetadata | null> {
  const client = createClient(share);
  try {
    const buf = await readFile(client, sidecarSmbPath(relPath));
    return JSON.parse(buf.toString("utf8")) as MediaMetadata;
  } catch {
    return null;
  } finally {
    client.close();
  }
}
