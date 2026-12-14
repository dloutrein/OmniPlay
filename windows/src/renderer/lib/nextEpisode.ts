import type { MediaItem } from "../../shared/types.js";
import { episodeInfo, episodeInfoOf } from "../components/CinemaHome.js";
import { searchKey } from "../../shared/episodes.js";

/**
 * The episode after [item] in the library: the same show's next number, else the first of a
 * later season; a local copy when there are several. Null for anything that isn't an episode.
 */
export function nextEpisode(items: MediaItem[], item: MediaItem): MediaItem | null {
  const ep = episodeInfo(item);
  if (!ep) return null;
  const show = searchKey(ep.show);
  let best: { item: MediaItem; season: number; episode: number } | null = null;
  for (const i of items) {
    if (i.kind !== "video") continue;
    const e = episodeInfo(i);
    if (!e || searchKey(e.show) !== show) continue;
    if (!(e.season > ep.season || (e.season === ep.season && e.episode > ep.episode))) continue;
    const better =
      !best ||
      e.season < best.season ||
      (e.season === best.season && e.episode < best.episode) ||
      (e.season === best.season && e.episode === best.episode && i.source.type === "local" && best.item.source.type !== "local");
    if (better) best = { item: i, season: e.season, episode: e.episode };
  }
  return best?.item ?? null;
}

export interface FinishedEntry {
  name: string;
  at: number;
}

const KEY = "finished.items";

/** Videos watched to the end (or nearly), newest first — for Home's "Next up". */
export function finishedItems(): FinishedEntry[] {
  try {
    const list = JSON.parse(localStorage.getItem(KEY) ?? "[]") as FinishedEntry[];
    return Array.isArray(list) ? list : [];
  } catch {
    return [];
  }
}

export function markFinished(item: MediaItem): void {
  if (!episodeInfoOf(item.name)) return;
  const next = [{ name: item.name, at: Date.now() }, ...finishedItems().filter((f) => f.name !== item.name)].slice(0, 40);
  try {
    localStorage.setItem(KEY, JSON.stringify(next));
  } catch {
    // not remembered; fine
  }
}
