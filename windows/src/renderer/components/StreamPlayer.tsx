import { useEffect, useRef, useState } from "react";
import type { EmbeddedSubtitleTrack, EmbeddedSubtitlesEvent, MediaItem, SubtitleTrack } from "../../shared/types.js";
import { displayTitle } from "./CinemaHome.js";
import { markFinished } from "../lib/nextEpisode.js";

/** A subtitle file next to the video (a <track>), or a track inside it (a live TextTrack). */
type PlayerSubtitle =
  | (SubtitleTrack & { key: string; url: string })
  | (EmbeddedSubtitleTrack & { key: string; live: TextTrack });

/** What the menu and the remembered choice need of a track. */
interface SubtitleChoice {
  label: string;
  language: string;
}

const SUBTITLE_PREF_KEY = "omniplay.subtitles";

/** The subtitles last chosen: "off", or a language code / label to pick again next time. */
function subtitlePreference(): string | null {
  try {
    return localStorage.getItem(SUBTITLE_PREF_KEY);
  } catch {
    return null;
  }
}

function saveSubtitlePreference(track: SubtitleChoice | null) {
  try {
    localStorage.setItem(SUBTITLE_PREF_KEY, track ? track.language || track.label : "off");
  } catch {
    // just not remembered
  }
}

/** The track to show at start: the one in the language chosen last time (off otherwise). */
function initialSubtitle(tracks: SubtitleChoice[]): number {
  const pref = subtitlePreference();
  if (!pref || pref === "off") return -1;
  const matching = tracks.filter((t) => (t.language || t.label) === pref);
  // Prefer full subtitles over "Forced" (signs only) when both exist.
  const best = matching.find((t) => !/forced/i.test(t.label)) ?? matching[0];
  return best ? tracks.indexOf(best) : -1;
}

function formatPosition(ms: number): string {
  const s = Math.floor(ms / 1000);
  const pad = (n: number) => String(n).padStart(2, "0");
  return s >= 3600 ? `${Math.floor(s / 3600)}:${pad(Math.floor(s / 60) % 60)}:${pad(s % 60)}` : `${Math.floor(s / 60)}:${pad(s % 60)}`;
}

/**
 * The in-app player for library video/audio (on this PC or a share). Picks up where it was left
 * off — here or on another device, through the file's shared metadata — and saves the position
 * every 10 s and on close.
 */
export default function StreamPlayer({
  item,
  url,
  onClose,
  next,
  onPlayNext
}: {
  item: MediaItem;
  url: string;
  onClose: () => void;
  /** The next episode: offered (and started after a countdown) when this one ends. */
  next?: MediaItem | null;
  onPlayNext?: (item: MediaItem) => void;
}) {
  const mediaRef = useRef<HTMLVideoElement & HTMLAudioElement>(null);
  const [ended, setEnded] = useState(false);
  const [upNext, setUpNext] = useState<number | null>(null);
  const [resumedAt, setResumedAt] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);
  // Subtitle files found next to the video (or in a "Subs" folder), as <track>s; then the ones
  // stored inside it (MKV…), as live text tracks whose cues are added while the file is read.
  const [subtitles, setSubtitles] = useState<PlayerSubtitle[]>([]);
  const [subtitle, setSubtitle] = useState(-1);
  // Still looking for (or reading) the subtitles inside the file.
  const [findingEmbedded, setFindingEmbedded] = useState(false);
  // Chosen in the menu: tracks arriving later don't change it.
  const pickedSubtitle = useRef(false);

  useEffect(() => {
    if (item.kind !== "video") return;
    let cancelled = false;
    const urls: string[] = [];
    let all: PlayerSubtitle[] = [];
    let embeddedKey: string | null = null;
    let live: TextTrack[] = [];
    // Events that came before the reply naming their reading.
    const early: EmbeddedSubtitlesEvent[] = [];
    pickedSubtitle.current = false;
    setSubtitles([]);
    setSubtitle(-1);
    const publish = (list: PlayerSubtitle[]) => {
      all = list;
      setSubtitles(list);
      if (!pickedSubtitle.current) setSubtitle(initialSubtitle(list));
    };
    const addCues = (cues: EmbeddedSubtitlesEvent["cues"]) =>
      cues.forEach((list, i) => {
        const track = live[i];
        if (!track) return;
        for (const c of list) {
          try {
            track.addCue(new VTTCue(c.start, c.end, c.text));
          } catch {
            // a cue the browser won't take (bad times): skipped
          }
        }
      });
    const onEvent = (event: EmbeddedSubtitlesEvent) => {
      if (cancelled) return;
      if (embeddedKey == null) {
        early.push(event);
        return;
      }
      if (event.key !== embeddedKey) return;
      addCues(event.cues);
      if (event.done) setFindingEmbedded(false);
    };
    const unsubscribe = window.api.onEmbeddedSubtitles(onEvent);
    setFindingEmbedded(true);
    // Files next to the video first (quick), then the tracks inside it, listed from its header at
    // once; their text keeps coming while ffmpeg reads the file.
    void window.api
      .findSubtitles(item)
      .then((tracks) => {
        if (cancelled || tracks.length === 0) return;
        const files = tracks.map((t, i) => ({ ...t, key: `file-${i}`, url: URL.createObjectURL(new Blob([t.vtt], { type: "text/vtt" })) }));
        urls.push(...files.map((t) => t.url));
        publish([...all, ...files]);
      })
      .catch(() => {})
      .then(() => (cancelled ? null : window.api.startEmbeddedSubtitles(item)))
      .then((found) => {
        if (cancelled) {
          if (found && !found.done) window.api.stopEmbeddedSubtitles(found.key);
          return;
        }
        const m = mediaRef.current;
        if (!found || found.tracks.length === 0 || !m) {
          setFindingEmbedded(false);
          if (found && !found.done) window.api.stopEmbeddedSubtitles(found.key);
          return;
        }
        embeddedKey = found.key;
        live = found.tracks.map((t) => {
          const track = m.addTextTrack("subtitles", t.label, t.language);
          track.mode = "hidden";
          return track;
        });
        addCues(found.cues);
        early.splice(0).forEach(onEvent);
        publish([...all, ...found.tracks.map((t, i) => ({ ...t, key: `embedded-${i}`, live: live[i] }))]);
        if (found.done) setFindingEmbedded(false);
      })
      .catch(() => {
        if (!cancelled) setFindingEmbedded(false);
      });
    return () => {
      cancelled = true;
      unsubscribe();
      if (embeddedKey) window.api.stopEmbeddedSubtitles(embeddedKey);
      urls.forEach((u) => URL.revokeObjectURL(u));
      live.forEach((t) => (t.mode = "disabled"));
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [item.id]);

  // Only the chosen track shows. <track> files stay disabled otherwise (not loaded); live tracks
  // stay hidden (still taking cues).
  useEffect(() => {
    const m = mediaRef.current;
    if (!m) return;
    const chosen = subtitles[subtitle];
    const apply = () => {
      for (let i = 0; i < m.textTracks.length; i++) {
        const t = m.textTracks[i];
        const isLive = subtitles.some((s) => "live" in s && s.live === t);
        const isChosen = !!chosen && ("live" in chosen ? chosen.live === t : t.id === chosen.key);
        t.mode = isChosen ? "showing" : isLive ? "hidden" : "disabled";
      }
    };
    apply();
    // A track element's TextTrack can appear a moment after it's rendered.
    m.textTracks.addEventListener("addtrack", apply);
    return () => m.textTracks.removeEventListener("addtrack", apply);
  }, [subtitle, subtitles]);

  function save(ended = false) {
    const m = mediaRef.current;
    if (!m || !isFinite(m.currentTime)) return;
    const duration = isFinite(m.duration) ? m.duration * 1000 : 0;
    void window.api.saveResume(item.id, m.currentTime * 1000, duration, ended || m.ended).catch(() => {});
  }

  useEffect(() => {
    let cancelled = false;
    void window.api.getResume(item.id).then((at) => {
      const m = mediaRef.current;
      if (cancelled || !m || at == null) return;
      const seek = () => {
        m.currentTime = at / 1000;
        setResumedAt(at);
      };
      if (m.readyState >= 1) seek();
      else m.addEventListener("loadedmetadata", seek, { once: true });
    });
    const timer = setInterval(() => {
      if (mediaRef.current && !mediaRef.current.paused) save();
    }, 10_000);
    return () => {
      cancelled = true;
      clearInterval(timer);
      // Closed in the credits (last 5%): counts as watched too.
      const m = mediaRef.current;
      if (m && !m.ended && isFinite(m.duration) && m.duration > 0 && m.currentTime >= m.duration * 0.95) markFinished(item);
      save();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [item.id]);

  // "Up next" countdown: the next episode starts at 0 (Cancel stops it).
  useEffect(() => {
    if (upNext == null || !next) return;
    if (upNext <= 0) {
      onPlayNext?.(next);
      return;
    }
    const t = setTimeout(() => setUpNext((n) => (n == null ? null : n - 1)), 1000);
    return () => clearTimeout(t);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [upNext]);

  useEffect(() => {
    if (resumedAt == null) return;
    const t = setTimeout(() => setResumedAt(null), 8000);
    return () => clearTimeout(t);
  }, [resumedAt]);

  const common = {
    ref: mediaRef,
    className: "player-media",
    src: url,
    controls: true,
    autoPlay: true,
    onPause: () => save(),
    onEnded: () => {
      save(true);
      markFinished(item);
      setEnded(true);
      if (next && onPlayNext) setUpNext(10);
    },
    onError: () =>
      setError("This file can't be played here (its format isn't supported by the built-in player).")
  };

  return (
    <div className="player-overlay" onClick={onClose}>
      <div className="player-panel" onClick={(e) => e.stopPropagation()}>
        <div className="player-header">
          <span className="player-title">{item.title ?? item.name}</span>
          <div className="player-actions">
            {(subtitles.length > 0 || (findingEmbedded && item.kind === "video")) && (
              <label className="subtitle-picker" title="Subtitles in this video, or in files next to it">
                <span>Subtitles</span>
                <select
                  value={subtitle}
                  onChange={(e) => {
                    const index = Number(e.target.value);
                    pickedSubtitle.current = true;
                    setSubtitle(index);
                    saveSubtitlePreference(subtitles[index] ?? null);
                  }}
                >
                  <option value={-1}>Off</option>
                  {subtitles.map((t, i) => (
                    <option key={t.key} value={i} title={t.fileName}>
                      {t.label}
                    </option>
                  ))}
                  {findingEmbedded && (
                    <option value={-2} disabled>
                      {subtitles.some((s) => "live" in s) ? "Still reading the file…" : "Looking for more…"}
                    </option>
                  )}
                </select>
              </label>
            )}
            <button className="btn btn-small" onClick={onClose}>
              Close
            </button>
          </div>
        </div>
        {item.kind === "audio" ? (
          <audio {...common} />
        ) : (
          <video {...common}>
            {subtitles.map((t) =>
              "url" in t ? <track key={t.key} id={t.key} kind="subtitles" src={t.url} label={t.label} srcLang={t.language || undefined} /> : null
            )}
          </video>
        )}
        {ended && upNext != null && next && (
          <div className="up-next" role="dialog" aria-label="Up next">
            <span className="up-next-eyebrow">Up next · {upNext}s</span>
            <span className="up-next-title">{displayTitle(next)}</span>
            <div className="up-next-actions">
              <button className="btn btn-primary" autoFocus onClick={() => onPlayNext?.(next)}>
                Play now
              </button>
              <button className="btn" onClick={() => setUpNext(null)}>
                Cancel
              </button>
            </div>
          </div>
        )}
        {resumedAt != null && (
          <div className="resume-note">
            Resumed at {formatPosition(resumedAt)}
            <button
              className="link-button"
              onClick={() => {
                if (mediaRef.current) mediaRef.current.currentTime = 0;
                setResumedAt(null);
                void window.api.saveResume(item.id, 0, 0, true);
              }}
            >
              Start over
            </button>
          </div>
        )}
        {error && (
          <p className="error">
            {error}{" "}
            {item.source.type === "local" && (
              <button className="link-button" onClick={() => void window.api.openItem(item).then(onClose)}>
                Open in your default player
              </button>
            )}
          </p>
        )}
      </div>
    </div>
  );
}
