import { searchKey } from "../../shared/episodes.js";
import type { SharedShow } from "../../shared/types.js";

/** What TMDb says about one episode. */
export interface EpisodeDetails {
  name?: string;
  overview?: string;
  stillUrl?: string;
}

interface TvSearchHit {
  id: number;
  name?: string;
  original_name?: string;
}

interface TvDetails {
  overview?: string;
  genres?: { name?: string }[];
  first_air_date?: string;
  backdrop_path?: string | null;
}

interface TvSeason {
  episodes?: { episode_number: number; name?: string; overview?: string; still_path?: string | null }[];
}

const API = "https://api.themoviedb.org/3";
const IMAGES = "https://image.tmdb.org/t/p";
/** TMDb's stand-in when an episode has no name in that language: "Episode 3", "Épisode 3"... */
const GENERIC_EPISODE_NAME = /^\p{L}+\.?\s*\d+$/u;
const TRAILING_YEAR = /^(.*\S)[\s([]+((?:19|20)\d{2})[)\]]?$/;

/** This PC's language as "fr-CA", then "fr", then English. */
function languagesOf(locale: string): string[] {
  const { language, region } = new Intl.Locale(locale);
  const regional = region ? `${language}-${region}` : language;
  return [...new Set([regional, language, "en-US"])].filter((l) => l !== "en");
}

/**
 * Descriptions, genres and pictures of TV shows and their episodes, from TMDb, in this PC's
 * language (English for whatever isn't translated). One of these per Fetch run: a show and each of
 * its seasons are asked for once, however many episodes are fetched. Same rules as Android.
 */
export class ShowLookup {
  private readonly languages: string[];
  private readonly asked = new Map<string, Promise<unknown>>();

  constructor(
    private readonly apiKey: string,
    private readonly signal?: AbortSignal,
    locale: string = Intl.DateTimeFormat().resolvedOptions().locale
  ) {
    this.languages = languagesOf(locale);
  }

  /** The show and this episode of it; null when TMDb doesn't know the show. */
  async episode(show: string, year: string | undefined, season: number, episode: number): Promise<{ show: SharedShow; details: EpisodeDetails } | null> {
    const info = await this.once(`show|${searchKey(show)}|${year ?? ""}`, () => this.fetchShow(show, year));
    if (!info) return null;
    const episodes = await this.once(`season|${info.tmdbId}|${season}`, () => this.fetchSeason(info.tmdbId, season));
    return { show: info, details: episodes.get(episode) ?? {} };
  }

  /** Runs [ask] once per [key]; a failure isn't kept, so the next episode tries again. */
  private once<T>(key: string, ask: () => Promise<T>): Promise<T> {
    let answer = this.asked.get(key) as Promise<T> | undefined;
    if (!answer) {
      answer = ask();
      this.asked.set(key, answer);
      answer.catch(() => this.asked.delete(key));
    }
    return answer;
  }

  private async fetchShow(show: string, year: string | undefined): Promise<SharedShow | null> {
    const id = await this.findShow(show, year);
    if (id == null) return null;
    const info: SharedShow = { tmdbId: id, genres: [] };
    for (const language of this.languages) {
      const d = await this.request<TvDetails>(`/tv/${id}`, { language });
      if (!d) break;
      info.year ||= d.first_air_date?.slice(0, 4) || undefined;
      if (!info.genres.length) info.genres = (d.genres ?? []).flatMap((g) => (g.name ? [g.name] : []));
      info.overview ||= d.overview?.trim() || undefined;
      info.backdropUrl ||= d.backdrop_path ? `${IMAGES}/w1280${d.backdrop_path}` : undefined;
      if (info.overview && info.genres.length) break;
    }
    return info;
  }

  /** The show's TMDb id: the result with exactly this name, else the first one. */
  private async findShow(show: string, year: string | undefined): Promise<number | undefined> {
    // "Doctor Who 2005": the year narrows the search, it isn't part of the name.
    const dated = TRAILING_YEAR.exec(show.trim());
    const name = dated ? dated[1] : show.trim();
    const from = dated ? dated[2] : year;
    const search = async (query: string, more: Record<string, string> = {}) =>
      (await this.request<{ results?: TvSearchHit[] }>("/search/tv", { query, ...more }))?.results ?? [];
    let hits = from ? await search(name, { first_air_date_year: from }) : [];
    if (!hits.length) hits = await search(name);
    if (!hits.length && dated) hits = await search(show.trim());
    const wanted = searchKey(name);
    return (hits.find((h) => [h.name, h.original_name].some((n) => n && searchKey(n) === wanted)) ?? hits[0])?.id;
  }

  private async fetchSeason(id: number, season: number): Promise<Map<number, EpisodeDetails>> {
    const found = new Map<number, EpisodeDetails>();
    for (const language of this.languages) {
      const s = await this.request<TvSeason>(`/tv/${id}/season/${season}`, { language });
      if (!s) break;
      for (const e of s.episodes ?? []) {
        const had = found.get(e.episode_number);
        const name = e.name?.trim();
        found.set(e.episode_number, {
          name: had?.name ?? (name && !GENERIC_EPISODE_NAME.test(name) ? name : undefined),
          overview: had?.overview ?? (e.overview?.trim() || undefined),
          stillUrl: had?.stillUrl ?? (e.still_path ? `${IMAGES}/w500${e.still_path}` : undefined)
        });
      }
      if ([...found.values()].every((e) => e.name && e.overview)) break;
    }
    return found;
  }

  /** Null when TMDb has no such page (404). */
  private async request<T>(path: string, params: Record<string, string>): Promise<T | null> {
    const res = await fetch(`${API}${path}?${new URLSearchParams({ api_key: this.apiKey, ...params })}`, { signal: this.signal });
    if (res.status === 404) return null;
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    return (await res.json()) as T;
  }
}
