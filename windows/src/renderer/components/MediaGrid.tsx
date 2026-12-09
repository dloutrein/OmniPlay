import { useState } from "react";
import { artSrc } from "../lib/artwork.js";
import type { MediaItem } from "../../shared/types.js";
import { formatSize } from "../lib/format.js";
import MediaDetailsPanel from "./MediaDetailsPanel.js";
import { displayTitle } from "./CinemaHome.js";
import { episodeInfoOf } from "../../shared/episodes.js";

/** A stable, muted colour pair for files without artwork (same as Home's posters). */
function placeholder(seed: string): string {
  let h = 0;
  for (let i = 0; i < seed.length; i++) h = (h * 31 + seed.charCodeAt(i)) >>> 0;
  const hue = h % 360;
  return `linear-gradient(160deg, hsl(${hue} 32% 30%), hsl(${(hue + 30) % 360} 40% 9%))`;
}

/** An episode (set in edit info, or by its file name): "S01E02 · Episode name"; else its title. */
function cardName(item: MediaItem): string {
  const isEpisode = (item.season != null && item.episode != null) || (item.kind === "video" && episodeInfoOf(item.name) != null);
  return isEpisode ? displayTitle(item) : item.title || item.name;
}

export default function MediaGrid({
  items,
  allTags,
  onOpen,
  onDownload,
  onCopy,
  onCast,
  onItemUpdated,
}: {
  items: MediaItem[];
  allTags: string[];
  onOpen: (item: MediaItem) => void;
  onDownload?: (item: MediaItem) => void;
  onCopy?: (item: MediaItem) => void;
  onCast?: (item: MediaItem) => void;
  onItemUpdated: (item: MediaItem) => void;
}) {
  const [selected, setSelected] = useState<MediaItem | null>(null);

  if (items.length === 0) {
    return <div className="empty-state">No media found yet. Try a scan.</div>;
  }

  return (
    <>
      <div className="media-grid">
        {items.map((item) => (
          <button
            key={item.id}
            className={`media-card kind-${item.kind}${item.unconfirmed ? " unconfirmed" : ""}`}
            onClick={() => setSelected(item)}
            onContextMenu={(e) => {
              // Long press (touch) or right-click: edit info too.
              e.preventDefault();
              setSelected(item);
            }}
            title={item.path}
          >
            <div
              className="media-card-art"
              style={
                item.artworkUrl
                  ? undefined
                  : { background: placeholder(item.title || item.name) }
              }
            >
              {item.artworkUrl ? (
                <img
                  className="media-card-artwork"
                  src={artSrc(item.artworkUrl)}
                  alt=""
                  loading="lazy"
                />
              ) : (
                <span className="media-card-fallback">
                  {(item.title || item.name).replace(/\.[^.]+$/, "")}
                </span>
              )}
            </div>
            <div className="media-card-name">{cardName(item)}</div>
            <div className="media-card-meta">
              {item.year ? `${item.year} · ` : ""}
              {item.extension.toUpperCase()} · {formatSize(item.sizeBytes)}
            </div>
          </button>
        ))}
      </div>
      {selected && (
        <MediaDetailsPanel
          item={selected}
          allTags={allTags}
          onClose={() => setSelected(null)}
          onOpen={() => {
            onOpen(selected);
            setSelected(null);
          }}
          onDownload={
            onDownload
              ? () => {
                  onDownload(selected);
                  setSelected(null);
                }
              : undefined
          }
          onCopy={
            onCopy
              ? () => {
                  onCopy(selected);
                  setSelected(null);
                }
              : undefined
          }
          onCast={
            onCast
              ? () => {
                  onCast(selected);
                  setSelected(null);
                }
              : undefined
          }
          onItemUpdated={(updated) => {
            setSelected(updated);
            onItemUpdated(updated);
          }}
        />
      )}
    </>
  );
}
