import type { MediaItem } from "./types.js";

export interface EpisodeInfo {
  show: string;
  season: number;
  episode: number;
}

const EPISODE = /^(.*?)[\s._-]+S(\d{1,2})[\s._-]?E(\d{1,3})/i;
/** "Show 1x05" */
const EPISODE_X = /^(.*?)[\s._-]+(\d{1,2})x(\d{2,3})\b/i;
/** Anime-style "[Group] Show - 05 [1080p]" (season 1). */
const EPISODE_DASH = /^(.*?)\s+-\s+(\d{1,4})(?:v\d)?(?:\s*[[(]|\s*$)/;
const GROUP_TAG = /^\s*\[[^\]]*]\s*/;

function clean(raw: string): string {
  return raw.replace(GROUP_TAG, "").replace(/[._]+/g, " ").replace(/\s+/g, " ").trim();
}

/** What a file name says: "The.Bear.S05E03", "Show 1x05", "[Group] Show - 05"; null for a movie. */
export function episodeInfoOf(name: string): EpisodeInfo | null {
  let m = EPISODE.exec(name);
  if (m && clean(m[1])) return { show: clean(m[1]), season: Number(m[2]), episode: Number(m[3]) };
  m = EPISODE_X.exec(name);
  if (m && clean(m[1])) return { show: clean(m[1]), season: Number(m[2]), episode: Number(m[3]) };
  m = EPISODE_DASH.exec(name.replace(/\.[^.]+$/, ""));
  if (m && clean(m[1])) return { show: clean(m[1]), season: 1, episode: Number(m[2]) };
  return null;
}

/** The episode an item is: season/episode set in edit info (the show is its title), else its file name. */
export function episodeOf(item: MediaItem): EpisodeInfo | null {
  if (item.season != null && item.episode != null) {
    const show = item.title?.trim() || episodeInfoOf(item.name)?.show || item.name.replace(/\.[^.]+$/, "").replace(/[._]+/g, " ").trim();
    return { show, season: item.season, episode: item.episode };
  }
  return episodeInfoOf(item.name);
}

/**
 * Text as a search compares it: lower case, no accents, every run of dots, dashes, colons and
 * other punctuation a single space ("The.Lord.of.the.Rings - The Rings of Power" →
 * "the lord of the rings the rings of power"). Same rules as Android.
 */
export function searchKey(text: string): string {
  return text
    .normalize("NFD")
    .replace(/\p{M}+/gu, "")
    .toLowerCase()
    .replace(/[^\p{L}\p{N}]+/gu, " ")
    .trim();
}

export function episodeCode(season: number, episode: number): string {
  return `S${String(season).padStart(2, "0")}E${String(episode).padStart(2, "0")}`;
}

/** Where an episode's name stops in a release name: year, quality, source, codec, audio, language... */
const RELEASE_NOISE = new RegExp(
  String.raw`[([]?\b(19\d{2}|20\d{2}|2160p|1080p|720p|576p|480p|4k|uhd|hdr\d*|x26[45]|h ?26[45]|hevc|avc|av1|10 ?bits?|` +
    String.raw`web|webrip|web-?dl|bluray|blu-ray|bdrip|brrip|dvdrip|hdtv|remux|repack|proper|internal|amzn|nf|dsnp|hmax|atvp|` +
    String.raw`aac\d?|e?-?ac3|ddp?\d?|dts|atmos|truehd|multi|vff|vfq|vfi|vf2?|vostfr|subfrench|truefrench|french|english|eng)\b`,
  "i"
);
/** More episodes in the same file, right after the first: "E02", "-E02", "-02". */
const MORE_EPISODES = /^(?:-?E\d{1,3}\b|-\d{1,3}\b)+/i;

/**
 * The episode's name a file name carries after its S01E02 ("Show.S01E02.The.Pilot.1080p.mkv" →
 * "The Pilot"); null when there's none ("Show.S01E02.FRENCH.1080p.mkv"). Same rules as Android.
 */
export function episodeNameOf(name: string): string | null {
  const base = name.replace(/\.[^.]+$/, "");
  const m = EPISODE.exec(base) ?? EPISODE_X.exec(base);
  if (!m) return null;
  const rest = base.slice(m.index + m[0].length).replace(MORE_EPISODES, "").replace(/[._]+/g, " ");
  const cut = rest.search(RELEASE_NOISE);
  const result = (cut >= 0 ? rest.slice(0, cut) : rest)
    .replace(/^[\s\-–:|]+/, "")
    .replace(/[\s\-–:|([]+$/, "")
    .replace(/\s+/g, " ");
  return result && !/^\d+$/.test(result) ? result : null;
}

/** An episode's card: "S01E02 · Its name" (TMDb's, else the file name's), or just "S01E02". */
export function episodeLabel(item: MediaItem, ep: EpisodeInfo): string {
  const code = episodeCode(ep.season, ep.episode);
  const name = item.episodeTitle?.trim() || episodeNameOf(item.name);
  return name ? `${code} · ${name}` : code;
}

/** Both are the same episode of a show (or neither is an episode): an episode name still applies. */
export function sameEpisode(a: MediaItem, b: MediaItem): boolean {
  const ea = episodeOf(a);
  const eb = episodeOf(b);
  return ea?.season === eb?.season && ea?.episode === eb?.episode;
}
