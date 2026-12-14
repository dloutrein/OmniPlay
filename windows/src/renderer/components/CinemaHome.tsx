import { useEffect, useMemo, useRef, useState } from "react";
import { useMediaUrl } from "../lib/useMediaUrl.js";
import {
  continueListening,
  playEpisode,
  playStation,
  useAudio,
} from "../lib/audio.js";
import {
  episodeInfoOf,
  episodeLabel,
  episodeOf,
  searchKey,
  type EpisodeInfo,
} from "../../shared/episodes.js";
import { artSrc } from "../lib/artwork.js";
import type { MediaItem, TvChannel, TvProgram } from "../../shared/types.js";
import { recentChannels, recordRecentChannel } from "../lib/recentChannels.js";
import { finishedItems, nextEpisode } from "../lib/nextEpisode.js";

export interface ResumeEntry {
  itemId: string;
  positionMs: number;
  durationMs: number;
  at: number;
}

/** The episode an item is (season/episode set in edit info, else its file name); null for a movie. */
export function episodeInfo(item: MediaItem): EpisodeInfo | null {
  return episodeOf(item);
}

export { episodeInfoOf };

/** "Dune.Part.Two.2024.2160p.WEB-DL.mkv" -> { title: "Dune Part Two", year: "2024" }. */
function cleanName(item: MediaItem): { title: string; year?: string } {
  const base = item.name.replace(/\.[^.]+$/, "").replace(/[._]+/g, " ");
  const year = /\b(19\d{2}|20\d{2})\b/.exec(base);
  const cut = base.search(
    /[([]?\b(19\d{2}|20\d{2}|2160p|1080p|720p|480p|x26[45]|h ?26[45]|hevc|web|webrip|web-dl|bluray|brrip|hdtv)\b/i,
  );
  const title = (cut > 0 ? base.slice(0, cut) : base)
    .replace(/[\s([-]+$/, "")
    .trim();
  // A year at the very start ("1967 Astérix le Gaulois") is the year, not part of the title.
  const clean = (title || base.trim()).replace(/^(19|20)\d{2}\s+(?=\S)/, "");
  return { title: clean || title || base.trim(), year: year?.[1] };
}

export function displayTitle(item: MediaItem): string {
  // Season/episode set in edit info: "S01E02 · Episode name".
  if (item.season != null && item.episode != null) {
    const e = episodeOf(item);
    if (e) return episodeLabel(item, e);
  }
  if (item.titleEdited && item.title) return item.title;
  const ep = episodeInfo(item);
  if (ep) return episodeLabel(item, ep);
  return item.title || cleanName(item).title;
}

function displayYear(item: MediaItem): string | undefined {
  return item.year || (episodeInfo(item) ? undefined : cleanName(item).year);
}

/** A stable, muted color pair for items without artwork, so the wall isn't uniformly grey. */
function placeholder(seed: string): string {
  let h = 0;
  for (let i = 0; i < seed.length; i++) h = (h * 31 + seed.charCodeAt(i)) >>> 0;
  const hue = h % 360;
  return `linear-gradient(160deg, hsl(${hue} 32% 30%), hsl(${(hue + 30) % 360} 40% 9%))`;
}

function formatLeft(entry: ResumeEntry): string {
  if (entry.durationMs > 0) {
    const left = Math.max(
      0,
      Math.round((entry.durationMs - entry.positionMs) / 60000),
    );
    return left >= 60
      ? `${Math.floor(left / 60)} h ${left % 60} min left`
      : `${left} min left`;
  }
  const at = Math.round(entry.positionMs / 60000);
  return `Stopped at ${at} min`;
}

/** A picture as a tile: the picture itself (loaded once it scrolls into view). */
function ImagePoster({
  item,
  onClick,
  onEdit,
}: {
  item: MediaItem;
  onClick: () => void;
  onEdit: () => void;
}) {
  const ref = useRef<HTMLButtonElement>(null);
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    const io = new IntersectionObserver((entries) => {
      if (entries.some((e) => e.isIntersecting)) {
        setVisible(true);
        io.disconnect();
      }
    });
    io.observe(el);
    return () => io.disconnect();
  }, []);
  const url = useMediaUrl(visible && !item.artworkUrl ? item : null);
  const src = item.artworkUrl ? artSrc(item.artworkUrl) : (url ?? undefined);
  const label = item.title || item.name.replace(/\.[^.]+$/, "");
  return (
    <button
      ref={ref}
      className="cine-poster is-image"
      onClick={onClick}
      onContextMenu={(e) => {
        e.preventDefault();
        onEdit();
      }}
      title={label}
    >
      <div
        className="cine-poster-art"
        style={src ? undefined : { background: placeholder(label) }}
      >
        {src && <img src={src} alt="" loading="lazy" />}
      </div>
      <span className="cine-poster-label">{label}</span>
    </button>
  );
}

/**
 * Shows, Movies, Music and Images show a random pick: shuffled once per app start (so a row
 * doesn't jump around while a scan fills the library in), different the next time.
 */
const SESSION_SEED = Math.random().toString(36);

function shuffleKey(key: string): number {
  let h = 2166136261;
  for (const ch of SESSION_SEED + "|" + key)
    h = Math.imul(h ^ ch.charCodeAt(0), 16777619);
  return h >>> 0;
}

/** A podcast episode or radio station on Home: square art, title, a line under it. */
function AudioTile({
  title,
  sub,
  art,
  progress,
  onClick,
}: {
  title: string;
  sub: string;
  art?: string;
  progress?: number;
  onClick: () => void;
}) {
  return (
    <button className="cine-poster is-audio" onClick={onClick} title={title}>
      <div
        className="cine-poster-art"
        style={art ? undefined : { background: placeholder(title) }}
      >
        <span className="cine-badge" aria-hidden="true">
          ♪
        </span>
        {art && <img src={art} alt="" loading="lazy" />}
        {!art && <span className="cine-poster-fallback">{title}</span>}
        {progress != null && (
          <span className="cine-progress">
            <i
              style={{
                width: `${Math.min(100, Math.max(3, progress * 100))}%`,
              }}
            />
          </span>
        )}
      </div>
      <span className="cine-poster-label">{title}</span>
      <span className="cine-poster-sub">{sub}</span>
    </button>
  );
}

function Poster({
  item,
  label,
  sub,
  progress,
  group,
  onClick,
  onEdit,
}: {
  item: MediaItem;
  label: string;
  sub?: string;
  progress?: number;
  /** A show (opens its episodes) rather than a file (plays): drawn as a stack with a badge. */
  group?: number;
  onClick: () => void;
  /** Right-click: this file's details / edit info. */
  onEdit?: () => void;
}) {
  return (
    <button
      className={`cine-poster${group != null ? " is-group" : ""}`}
      onClick={onClick}
      onContextMenu={
        onEdit
          ? (e) => {
              e.preventDefault();
              onEdit();
            }
          : undefined
      }
      title={label}
    >
      <div
        className="cine-poster-art"
        style={item.artworkUrl ? undefined : { background: placeholder(label) }}
      >
        <span className="cine-badge" aria-hidden="true">
          {group != null ? `📂 ${group}` : "▶"}
        </span>
        {item.artworkUrl && (
          <img src={artSrc(item.artworkUrl)} alt="" loading="lazy" />
        )}
        {!item.artworkUrl && (
          <span className="cine-poster-fallback">{label}</span>
        )}
        {progress != null && (
          <span
            className="cine-progress"
            aria-label={`${Math.round(progress * 100)}% watched`}
          >
            <i
              style={{
                width: `${Math.min(100, Math.max(3, progress * 100))}%`,
              }}
            />
          </span>
        )}
      </div>
      {item.artworkUrl && <span className="cine-poster-label">{label}</span>}
      {sub && <span className="cine-poster-sub">{sub}</span>}
    </button>
  );
}

function Row({
  title,
  children,
}: {
  title: string;
  children: React.ReactNode;
}) {
  const track = useRef<HTMLDivElement>(null);
  const scroll = (dir: number) =>
    track.current?.scrollBy({
      left: dir * track.current.clientWidth * 0.85,
      behavior: "smooth",
    });
  return (
    <section className="cine-row">
      <div className="cine-row-head">
        <h2>{title}</h2>
        <div className="cine-row-arrows">
          <button
            className="cine-arrow"
            onClick={() => scroll(-1)}
            aria-label={`Scroll ${title} left`}
          >
            ‹
          </button>
          <button
            className="cine-arrow"
            onClick={() => scroll(1)}
            aria-label={`Scroll ${title} right`}
          >
            ›
          </button>
        </div>
      </div>
      <div className="cine-row-track" ref={track}>
        {children}
      </div>
    </section>
  );
}

function hhmm(ms: number): string {
  return new Date(ms).toLocaleTimeString([], {
    hour: "2-digit",
    minute: "2-digit",
  });
}

/** What's on now on the last three channels you watched; a card starts that channel. */
function OnNowRow({
  onWatch,
  onOpenGuide,
}: {
  onWatch: (c: { id: number; name: string }) => void;
  onOpenGuide: () => void;
}) {
  const [cards, setCards] = useState<
    { channel: TvChannel; program: TvProgram | null }[]
  >([]);
  const [now, setNow] = useState(Date.now());
  useEffect(() => {
    const recent = recentChannels();
    if (recent.length === 0) return;
    let alive = true;
    void (async () => {
      try {
        const list = await window.api.getTvChannels();
        if (!list.ok || !alive) return;
        const byId = new Map(list.value.map((c) => [c.id, c]));
        const channels = recent
          .map((r) => byId.get(r.id))
          .filter((c): c is TvChannel => !!c);
        if (channels.length === 0) return;
        setCards(channels.map((channel) => ({ channel, program: null })));
        const t = Date.now();
        const guide = await window.api.getTvGuide(
          channels.map((c) => c.id),
          t - 4 * 3600_000,
          t + 3600_000,
        );
        if (!guide.ok || !alive) return;
        setCards(
          channels.map((channel) => ({
            channel,
            program:
              guide.value.find(
                (p) => p.channelId === channel.id && p.start <= t && p.end > t,
              ) ?? null,
          })),
        );
      } catch {
        // no TV row, then
      }
    })();
    const tick = window.setInterval(() => setNow(Date.now()), 30_000);
    return () => {
      alive = false;
      window.clearInterval(tick);
    };
  }, []);
  if (cards.length === 0) return null;
  return (
    <section className="cine-row">
      <div className="cine-row-head">
        <h2>On now</h2>
        <button className="cine-link" onClick={onOpenGuide}>
          TV ›
        </button>
      </div>
      <div className="cine-row-track cine-live-track">
        {cards.map(({ channel, program }) => {
          const progress = program
            ? (now - program.start) / Math.max(1, program.end - program.start)
            : null;
          const art = program?.imageUrl ?? null;
          return (
            <button
              key={channel.id}
              className="cine-live"
              title={`Watch ${channel.name}`}
              onClick={() => {
                recordRecentChannel(channel);
                onWatch({ id: channel.id, name: channel.name });
              }}
            >
              <div
                className="cine-live-art"
                style={
                  art ? undefined : { background: placeholder(channel.name) }
                }
              >
                {art ? (
                  <img src={art} alt="" loading="lazy" />
                ) : channel.logoUrl ? (
                  <img
                    className="cine-live-logo"
                    src={channel.logoUrl}
                    alt=""
                  />
                ) : null}
                <span className="cine-live-pill">● LIVE</span>
                {progress != null && (
                  <span className="cine-progress">
                    <i
                      style={{
                        width: `${Math.min(100, Math.max(3, progress * 100))}%`,
                      }}
                    />
                  </span>
                )}
              </div>
              <span className="cine-poster-label">
                {program?.title ?? channel.name}
              </span>
              <span className="cine-poster-sub">
                {channel.number} · {channel.name}
                {program ? ` · until ${hhmm(program.end)}` : ""}
              </span>
            </button>
          );
        })}
      </div>
    </section>
  );
}

/**
 * The Library's home in the Cinema style: rows of posters — On now (TV), Continue watching, Next up,
 * Recently added, Shows, Movies, Music.
 * A poster opens its details (play, cast, copy, edit); the hero's button plays right away.
 */
export default function CinemaHome({
  items,
  resume,
  onPlay,
  onDetails,
  onShowSearch,
  onBrowseFolders,
  onOpenFolderOf,
  onViewImage,
  onWatchChannel,
  onOpenGuide,
}: {
  items: MediaItem[];
  resume: ResumeEntry[];
  onPlay: (item: MediaItem) => void;
  onDetails: (item: MediaItem) => void;
  onShowSearch: (query: string) => void;
  onBrowseFolders: () => void;
  /** A music folder tile: open the folder this song is in. */
  onOpenFolderOf?: (item: MediaItem) => void;
  /** A picture: show it in the app. */
  onViewImage?: (item: MediaItem) => void;
  onWatchChannel: (channel: { id: number; name: string }) => void;
  onOpenGuide: () => void;
}) {
  // Audio: podcast episodes to continue, and the saved radio stations.
  const { state: audio } = useAudio();
  const listening = continueListening(audio);
  const rows = useMemo(() => {
    const finished = finishedItems();
    const byId = new Map(items.map((i) => [i.id, i]));
    // One entry per file: the same file in two places (same name and size) shows once, the local copy.
    const fileKey = (i: MediaItem) => `${i.name.toLowerCase()}|${i.sizeBytes}`;
    const distinct = new Map<string, MediaItem>();
    for (const i of items) {
      const prev = distinct.get(fileKey(i));
      if (!prev || (prev.source.type !== "local" && i.source.type === "local"))
        distinct.set(fileKey(i), i);
    }
    const files = [...distinct.values()];
    const seen = new Set<string>();
    const continuing = resume
      .map((r) => ({ entry: r, item: byId.get(r.itemId) }))
      .filter((x): x is { entry: ResumeEntry; item: MediaItem } => !!x.item)
      .filter((x) => !seen.has(fileKey(x.item)) && !!seen.add(fileKey(x.item)));
    const videos = files.filter((i) => i.kind === "video");
    // For each show you recently finished an episode of: the next one you have (unless started).
    const inProgress = new Set(continuing.map((c) => fileKey(c.item)));
    const doneShows = new Set<string>();
    const nextUp: MediaItem[] = [];
    for (const f of finished) {
      const done = episodeInfoOf(f.name);
      if (!done || doneShows.has(searchKey(done.show))) continue;
      doneShows.add(searchKey(done.show));
      const fake = { ...videos[0], name: f.name, kind: "video" } as MediaItem;
      const next = videos.length > 0 ? nextEpisode(videos, fake) : null;
      if (next && !inProgress.has(fileKey(next))) nextUp.push(next);
    }
    const recent = [...videos]
      .sort((a, b) => b.modifiedAt - a.modifiedAt)
      .slice(0, 24);

    // One tile per show: its newest episode stands in for it.
    const shows = new Map<string, { item: MediaItem; count: number }>();
    const movies: MediaItem[] = [];
    for (const v of videos) {
      const ep = episodeInfo(v);
      if (!ep) {
        movies.push(v);
        continue;
      }
      const key = searchKey(ep.show);
      const prev = shows.get(key);
      if (!prev) shows.set(key, { item: v, count: 1 });
      else {
        prev.count++;
        if (v.modifiedAt > prev.item.modifiedAt) prev.item = v;
      }
    }
    movies.sort((a, b) => shuffleKey(a.id) - shuffleKey(b.id));
    // Music: one tile per folder of songs (a song in it stands in for the art).
    const folders = new Map<
      string,
      { name: string; cover: MediaItem; count: number }
    >();
    for (const song of files.filter((i) => i.kind === "audio")) {
      const dir = song.path.replace(/[\\/][^\\/]*$/, "");
      const prev = folders.get(dir);
      const name = dir.split(/[\\/]/).filter(Boolean).pop() ?? "Music";
      if (!prev) folders.set(dir, { name, cover: song, count: 1 });
      else {
        prev.count++;
        if (
          (!prev.cover.artworkUrl && song.artworkUrl) ||
          (!!song.artworkUrl === !!prev.cover.artworkUrl &&
            song.modifiedAt > prev.cover.modifiedAt)
        )
          prev.cover = song;
      }
    }
    const music = [...folders.entries()]
      .sort(([a], [b]) => shuffleKey(a) - shuffleKey(b))
      .map(([, f]) => f)
      .slice(0, 24);
    const images = files
      .filter((i) => i.kind === "image")
      .sort((a, b) => shuffleKey(a.id) - shuffleKey(b.id))
      .slice(0, 24);
    return {
      continuing,
      nextUp,
      recent,
      shows: [...shows.entries()]
        .sort(([a], [b]) => shuffleKey(a) - shuffleKey(b))
        .map(([, s]) => s),
      movies,
      music,
      images,
    };
  }, [items, resume]);

  if (
    rows.recent.length === 0 &&
    rows.continuing.length === 0 &&
    rows.music.length === 0 &&
    rows.images.length === 0 &&
    listening.length === 0 &&
    audio.stations.length === 0
  ) {
    return (
      <div className="cine-empty">
        <OnNowRow onWatch={onWatchChannel} onOpenGuide={onOpenGuide} />
        <p>
          No videos yet. Add a folder or a network share in Settings; it's
          scanned automatically.
        </p>
        <button className="btn" onClick={onBrowseFolders}>
          Browse folders
        </button>
      </div>
    );
  }

  return (
    <div className="cine-home">
      {/* What's on TV first, then the rows (no big featured title). */}
      <OnNowRow onWatch={onWatchChannel} onOpenGuide={onOpenGuide} />

      {rows.continuing.length > 0 && (
        <Row title="Continue watching">
          {rows.continuing.map(({ entry, item }) => (
            <Poster
              key={item.id}
              item={item}
              label={displayTitle(item)}
              sub={formatLeft(entry)}
              progress={
                entry.durationMs > 0 ? entry.positionMs / entry.durationMs : 0.5
              }
              onEdit={() => onDetails(item)}
              onClick={() => onPlay(item)}
            />
          ))}
        </Row>
      )}
      {listening.length > 0 && (
        <Row title="Continue listening">
          {listening.map((p) => (
            <AudioTile
              key={p.episode.id}
              title={p.episode.title}
              sub={
                p.durationMs > 0
                  ? `${Math.round(Math.max(0, p.durationMs - p.positionMs) / 60000)} min left`
                  : p.episode.podcastTitle
              }
              art={p.episode.artwork}
              progress={
                p.durationMs > 0 ? p.positionMs / p.durationMs : undefined
              }
              onClick={() => playEpisode(p.episode)}
            />
          ))}
        </Row>
      )}
      {rows.nextUp.length > 0 && (
        <Row title="Next up">
          {rows.nextUp.map((item) => (
            <Poster
              key={item.id}
              item={item}
              label={displayTitle(item)}
              sub="Next episode"
              onEdit={() => onDetails(item)}
              onClick={() => onPlay(item)}
            />
          ))}
        </Row>
      )}
      {rows.recent.length > 0 && (
        <Row title="Recently added">
          {rows.recent.map((item) => (
            <Poster
              key={item.id}
              item={item}
              label={displayTitle(item)}
              sub={displayYear(item)}
              onEdit={() => onDetails(item)}
              onClick={() => onDetails(item)}
            />
          ))}
        </Row>
      )}
      {rows.shows.length > 0 && (
        <Row title="Shows">
          {rows.shows.map(({ item, count }) => {
            const show = episodeInfo(item)!.show;
            return (
              <Poster
                key={show}
                item={item}
                label={show}
                sub={`Show · ${count} episode${count === 1 ? "" : "s"}`}
                group={count}
                onClick={() => onShowSearch(show)}
              />
            );
          })}
        </Row>
      )}
      {rows.movies.length > 0 && (
        <Row title="Movies">
          {rows.movies.map((item) => (
            <Poster
              key={item.id}
              item={item}
              label={displayTitle(item)}
              sub={displayYear(item)}
              onEdit={() => onDetails(item)}
              onClick={() => onDetails(item)}
            />
          ))}
        </Row>
      )}
      {rows.music.length > 0 && (
        <Row title="Music">
          {rows.music.map(({ name, cover, count }) => (
            <Poster
              key={cover.path}
              item={cover}
              label={name}
              sub={`${count} song${count === 1 ? "" : "s"}`}
              group={count}
              onClick={() => onOpenFolderOf?.(cover)}
            />
          ))}
        </Row>
      )}
      {audio.stations.length > 0 && (
        <Row title="Radio">
          {/* A random pick each start, like the other rows below Recently added. */}
          {[...audio.stations]
            .sort(
              (a, b) =>
                shuffleKey(`radio|${a.id}`) - shuffleKey(`radio|${b.id}`),
            )
            .map((st) => (
              <AudioTile
                key={st.id}
                title={st.name}
                sub={st.country ?? "Radio"}
                art={st.favicon}
                onClick={() => playStation(st)}
              />
            ))}
        </Row>
      )}
      {rows.images.length > 0 && (
        <Row title="Images">
          {rows.images.map((item) => (
            <ImagePoster
              key={item.id}
              item={item}
              onEdit={() => onDetails(item)}
              onClick={() => onViewImage?.(item)}
            />
          ))}
        </Row>
      )}
    </div>
  );
}
