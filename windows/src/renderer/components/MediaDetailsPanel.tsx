import { IconButton } from "./Icon.js";
import FetchOptionsDialog from "./FetchOptionsDialog.js";
import type { FetchCandidate, FetchSources, SearchGroup } from "../../shared/types.js";
import FetchResultsDialog from "./FetchResultsDialog.js";
import { artSrc } from "../lib/artwork.js";
import { useRef, useState } from "react";
import type { MediaItem } from "../../shared/types.js";
import { KIND_ICON, formatDuration, formatSize } from "../lib/format.js";

function snapshot(title: string, year: string, tags: string[], artworkUrl: string | undefined, season = "", episode = ""): string {
  return JSON.stringify([title, year, tags, artworkUrl ?? "", season, episode]);
}

/** Both season and episode set (numbers) = an episode of a show; otherwise neither. */
function seasonEpisode(season: string, episode: string): { season: number | null; episode: number | null } {
  const s = parseInt(season, 10);
  const e = parseInt(episode, 10);
  return Number.isFinite(s) && Number.isFinite(e) ? { season: s, episode: e } : { season: null, episode: null };
}

export default function MediaDetailsPanel({
  item,
  allTags,
  onOpen,
  onDownload,
  onCopy,
  onCast,
  onClose,
  onItemUpdated
}: {
  item: MediaItem;
  allTags: string[];
  onOpen: () => void;
  onDownload?: () => void;
  onCopy?: () => void;
  onCast?: () => void;
  onClose: () => void;
  onItemUpdated: (item: MediaItem) => void;
}) {
  const [editing, setEditing] = useState(false);
  const [title, setTitle] = useState(item.title ?? "");
  const [year, setYear] = useState(item.year ?? "");
  const [tags, setTags] = useState<string[]>(item.tags ?? []);
  const [tagInput, setTagInput] = useState("");
  const [artworkUrl, setArtworkUrl] = useState(item.artworkUrl);
  const [season, setSeason] = useState(item.season != null ? String(item.season) : "");
  const [episode, setEpisode] = useState(item.episode != null ? String(item.episode) : "");
  const [saving, setSaving] = useState(false);
  const [pickingImage, setPickingImage] = useState(false);
  const [clearing, setClearing] = useState(false);
  const [fetching, setFetching] = useState(false);
  const [fetchNote, setFetchNote] = useState<string | null>(null);
  const [askingFetch, setAskingFetch] = useState(false);
  // What was last saved (opening, Fetch or Apply): Apply is greyed out until the fields differ.
  const [applied, setApplied] = useState("");

  // Fetch's results: every search's hits, picked from (null while searching).
  const [results, setResults] = useState<SearchGroup[] | null>(null);
  const [showingResults, setShowingResults] = useState(false);
  const searchRun = useRef(0);

  /** Runs every search (by what's typed here; nothing typed: by the file name) and lists the results to pick from. */
  async function fetchInfo(sources: FetchSources) {
    const run = ++searchRun.current;
    setFetching(true);
    setFetchNote(null);
    setResults(null);
    setShowingResults(true);
    try {
      const groups = await window.api.searchMetadata(item.id, { title, year, ...seasonEpisode(season, episode) }, sources);
      if (run === searchRun.current) setResults(groups);
    } catch (err) {
      if (run === searchRun.current) setResults([{ source: "Fetch", query: "", results: [], error: (err as Error).message }]);
    } finally {
      if (run === searchRun.current) setFetching(false);
    }
  }

  /** A result picked: fills the fields (Apply or Save keeps it). */
  function pick(c: FetchCandidate) {
    if (c.artworkUrl) setArtworkUrl(c.artworkUrl);
    if (c.year) setYear(c.year);
    if (seasonEpisode(season, episode).season == null && c.title) setTitle(c.title);
    setShowingResults(false);
    setFetchNote("Picked. Apply or Save to keep it.");
  }

  function startEdit() {
    setTitle(item.title ?? "");
    setYear(item.year ?? "");
    setTags(item.tags ?? []);
    setTagInput("");
    setArtworkUrl(item.artworkUrl);
    setSeason(item.season != null ? String(item.season) : "");
    setEpisode(item.episode != null ? String(item.episode) : "");
    setApplied(
      snapshot(item.title ?? "", item.year ?? "", item.tags ?? [], item.artworkUrl, item.season != null ? String(item.season) : "", item.episode != null ? String(item.episode) : "")
    );
    setEditing(true);
  }

  async function chooseImage() {
    setPickingImage(true);
    try {
      const picked = await window.api.pickImageFile();
      if (picked) setArtworkUrl(picked);
    } finally {
      setPickingImage(false);
    }
  }

  function addTag(raw: string) {
    const tag = raw.trim();
    if (!tag || tags.includes(tag)) {
      setTagInput("");
      return;
    }
    setTags([...tags, tag]);
    setTagInput("");
  }

  function removeTag(tag: string) {
    setTags(tags.filter((t) => t !== tag));
  }

  /** Save closes the editor; Apply ([keepOpen]) saves and keeps it open. */
  async function save(keepOpen = false) {
    setSaving(true);
    try {
      const updated = await window.api.updateItemMetadata(item.id, { title, year, tags, artworkUrl, ...seasonEpisode(season, episode) });
      const fresh = updated.find((i) => i.id === item.id);
      if (fresh) onItemUpdated(fresh);
      if (keepOpen) {
        setFetchNote("Applied.");
        setApplied(snapshot(title, year, tags, artworkUrl, season, episode));
      }
      else setEditing(false);
    } finally {
      setSaving(false);
    }
  }

  async function clearInfo() {
    setClearing(true);
    try {
      const updated = await window.api.clearItemMetadata(item.id);
      const fresh = updated.find((i) => i.id === item.id);
      if (fresh) {
        onItemUpdated(fresh);
        setTitle("");
        setYear("");
        setTags([]);
        setArtworkUrl(undefined);
      }
    } finally {
      setClearing(false);
    }
  }

  const suggestions = allTags.filter((t) => !tags.includes(t));

  return (
    <div className="player-overlay" onClick={onClose}>
      <div className="details-panel media-details-panel" onClick={(e) => e.stopPropagation()}>
        <div className="details-header">
          <span className="player-title">{item.title || item.name}</span>
          <IconButton icon="close" label="Close" className="btn-small" onClick={onClose} />
        </div>
        <div className="details-body">
          {(editing ? artworkUrl : item.artworkUrl) ? (
            <img className="details-artwork" src={artSrc(editing ? artworkUrl : item.artworkUrl)} alt="" />
          ) : (
            <div className="details-artwork-placeholder">{KIND_ICON[item.kind]}</div>
          )}
          {editing ? (
            <div className="details-edit-form">
              <div className="form-actions">
                <button className="btn btn-small" onClick={() => void chooseImage()} disabled={pickingImage}>
                  {pickingImage ? "Choosing…" : "Choose image…"}
                </button>
                <button className="btn btn-small" onClick={() => setAskingFetch(true)} disabled={fetching}>
                  {fetching ? "Fetching…" : "Fetch"}
                </button>
              </div>
              {fetchNote && <p className="hint-inline">{fetchNote}</p>}
              {showingResults && (
                <FetchResultsDialog
                  groups={results}
                  onPick={pick}
                  onCancel={() => {
                    searchRun.current++;
                    setFetching(false);
                    setShowingResults(false);
                  }}
                />
              )}
              {askingFetch && (
                <FetchOptionsDialog
                  onCancel={() => setAskingFetch(false)}
                  onStart={(o) => {
                    setAskingFetch(false);
                    void fetchInfo(o.sources);
                  }}
                />
              )}
              <div className="title-row">
                <input
                  className="text-input"
                  placeholder="Title (automatic)"
                  value={title}
                  onChange={(e) => setTitle(e.target.value)}
                />
                {/* Back to an automatic title: Save/Apply, and the next Fetch names it again. */}
                <button type="button" className="btn btn-small" onClick={() => setTitle("")} disabled={!title}>
                  Reset title
                </button>
              </div>
              <input className="text-input" placeholder="Year" value={year} onChange={(e) => setYear(e.target.value)} />
              {/* Both set: an episode of a show (the title is the show's name), shown "Title · S01E02". */}
              <div className="title-row">
                <input
                  className="text-input"
                  placeholder="Season"
                  inputMode="numeric"
                  value={season}
                  onChange={(e) => setSeason(e.target.value.replace(/\D/g, "").slice(0, 3))}
                />
                <input
                  className="text-input"
                  placeholder="Episode"
                  inputMode="numeric"
                  value={episode}
                  onChange={(e) => setEpisode(e.target.value.replace(/\D/g, "").slice(0, 4))}
                />
              </div>
              <div className="tag-chip-row">
                {tags.map((tag) => (
                  <span key={tag} className="tag-chip">
                    {tag}
                    <button type="button" onClick={() => removeTag(tag)} aria-label={`Remove tag ${tag}`}>
                      ×
                    </button>
                  </span>
                ))}
              </div>
              <input
                className="text-input"
                list="tag-suggestions"
                placeholder="Add tag, press Enter"
                value={tagInput}
                onChange={(e) => setTagInput(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Enter") {
                    e.preventDefault();
                    addTag(tagInput);
                  }
                }}
              />
              <datalist id="tag-suggestions">
                {suggestions.map((t) => (
                  <option key={t} value={t} />
                ))}
              </datalist>
            </div>
          ) : (
            <dl className="details-meta">
              {!item.infoFetched && (
                <p className="hint">No info fetched yet — run "Fetch" or edit manually below.</p>
              )}
              {item.infoFetched && !item.artworkUrl && (
                <p className="hint">No artwork found online — add it yourself below.</p>
              )}
              <dt>Year</dt>
              <dd>{item.year || "—"}</dd>
              <dt>Length</dt>
              <dd>{formatDuration(item.durationSeconds)}</dd>
              <dt>Size</dt>
              <dd>{formatSize(item.sizeBytes)}</dd>
              <dt>Format</dt>
              <dd>{item.extension.toUpperCase()}</dd>
              {item.tags && item.tags.length > 0 && (
                <>
                  <dt>Tags</dt>
                  <dd>
                    <div className="tag-chip-row">
                      {item.tags.map((tag) => (
                        <span key={tag} className="tag-chip">
                          {tag}
                        </span>
                      ))}
                    </div>
                  </dd>
                </>
              )}
            </dl>
          )}
        </div>
        <div className="form-actions">
          {editing ? (
            <>
              <button className="btn btn-primary" onClick={() => void save()} disabled={saving || clearing}>
                {saving ? "Saving…" : "Save"}
              </button>
              <button
                className="btn"
                onClick={() => void save(true)}
                disabled={saving || clearing || snapshot(title, year, tags, artworkUrl, season, episode) === applied}
                title="Saves and keeps this open"
              >
                Apply
              </button>
              <button className="btn btn-small" onClick={() => setEditing(false)} disabled={saving || clearing}>
                Cancel
              </button>
              <button
                className="btn btn-small"
                onClick={() => void clearInfo()}
                disabled={saving || clearing}
                title="Wipes title/year/tags/artwork and marks this item as not yet checked."
              >
                {clearing ? "Clearing…" : "Clear info"}
              </button>
            </>
          ) : (
            <>
              <IconButton icon="play" label={item.source.type === "network" ? "Play" : "Open"} className="btn-primary" onClick={onOpen} />
              {onDownload && item.source.type === "network" && <IconButton icon="download" label="Download to this computer" onClick={onDownload} />}
              {onCast && item.kind !== "other" && <IconButton icon="cast" label="Cast to a TV" onClick={onCast} />}
              {onCopy && (
                <button className="btn" onClick={onCopy} title="Copy to a folder on this computer or a network share">
                  Copy to…
                </button>
              )}
              <IconButton icon="edit" label="Edit info and artwork" onClick={startEdit} />
            </>
          )}
        </div>
      </div>
    </div>
  );
}
