import { useEffect, useState } from "react";
import type { MediaItem } from "../../shared/types.js";
import { useMediaUrl } from "../lib/useMediaUrl.js";

/**
 * Pictures shown in the app, full screen: ← → (or the side buttons) for the other pictures in the
 * same folder; Esc or a click on the backdrop closes. Copy puts the picture on the clipboard (to
 * paste into another app); Delete removes its file after asking (a local one goes to the Recycle Bin).
 */
export default function ImageViewer({
  images,
  start,
  onClose,
}: {
  images: MediaItem[];
  start: number;
  onClose: () => void;
}) {
  // Its own copy, so a deleted picture drops out at once.
  const [list, setList] = useState(images);
  const [index, setIndex] = useState(
    Math.min(Math.max(start, 0), images.length - 1),
  );
  const [confirming, setConfirming] = useState(false);
  const [status, setStatus] = useState<string | null>(null);
  const item = list[index] ?? null;
  const url = useMediaUrl(item);
  const go = (delta: number) => {
    setConfirming(false);
    setStatus(null);
    setIndex((i) => Math.min(Math.max(i + delta, 0), list.length - 1));
  };

  async function copy() {
    if (!item) return;
    try {
      await window.api.copyImage(item);
      setStatus("Copied — paste it into another app");
    } catch (err) {
      setStatus((err as Error).message);
    }
  }

  async function remove() {
    if (!item) return;
    setConfirming(false);
    try {
      await window.api.deleteItem(item);
      const rest = list.filter((i) => i.id !== item.id);
      if (rest.length === 0) return onClose();
      setList(rest);
      setIndex((i) => Math.min(i, rest.length - 1));
      setStatus(`Deleted ${item.name}`);
    } catch (err) {
      setStatus(`Couldn't delete: ${(err as Error).message}`);
    }
  }
  useEffect(() => {
    function onKey(e: KeyboardEvent) {
      if (e.key === "Escape") onClose();
      else if (e.key === "ArrowLeft") go(-1);
      else if (e.key === "ArrowRight") go(1);
      else if (e.key === "Delete") setConfirming(true);
      else return;
      e.preventDefault();
    }
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [list.length]); // eslint-disable-line react-hooks/exhaustive-deps
  if (!item) return null;
  return (
    <div
      className="image-viewer"
      onClick={onClose}
      role="dialog"
      aria-label={item.name}
    >
      {url ? (
        <img src={url} alt={item.name} onClick={(e) => e.stopPropagation()} />
      ) : (
        <div className="image-viewer-loading">Loading…</div>
      )}
      {index > 0 && (
        <button
          className="image-viewer-nav prev"
          aria-label="Previous"
          onClick={(e) => (e.stopPropagation(), go(-1))}
        >
          ‹
        </button>
      )}
      {index < list.length - 1 && (
        <button
          className="image-viewer-nav next"
          aria-label="Next"
          onClick={(e) => (e.stopPropagation(), go(1))}
        >
          ›
        </button>
      )}
      <div className="image-viewer-actions" onClick={(e) => e.stopPropagation()}>
        <button onClick={() => void copy()}>Copy</button>
        <button onClick={() => setConfirming(true)}>Delete</button>
        <button aria-label="Close" onClick={onClose}>
          ✕
        </button>
      </div>
      {confirming && (
        <div className="image-viewer-confirm" onClick={(e) => e.stopPropagation()}>
          <span>
            Delete {item.name}?{" "}
            {item.source.type === "local" ? "It goes to the Recycle Bin." : "It's removed from the share for good."}
          </span>
          <button className="danger" onClick={() => void remove()}>
            Delete
          </button>
          <button onClick={() => setConfirming(false)}>Cancel</button>
        </div>
      )}
      <div className="image-viewer-caption">
        {status ?? item.name}
        {!status && list.length > 1 && ` · ${index + 1}/${list.length}`}
      </div>
    </div>
  );
}
