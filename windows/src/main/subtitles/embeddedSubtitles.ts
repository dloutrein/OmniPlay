import { spawn } from "node:child_process";
import { mkdtemp, readFile, rm, stat } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import type { MediaItem, SubtitleTrack } from "../../shared/types.js";
import { languageFromCode } from "../../shared/subtitles.js";
import { ffmpegPath } from "../cast/transcode.js";
import { getSettings } from "../settings.js";
import { relPathFromMediaPath } from "../network/smbClient.js";
import { ensureStreamServer, registerStream, unregisterStream } from "../network/streamServer.js";
import { log } from "../log.js";

// Subtitles stored inside the video file (most MKVs carry several), pulled out by the bundled
// ffmpeg as WebVTT for the in-app player. Subtitles are spread through the whole file, so this
// reads all of it: a couple of seconds for a file on this PC, longer from a share — which is why
// the player asks for these separately and adds them to its menu when they're ready.

/** Gives up after this long (a big file on a slow share). */
const TIMEOUT_MS = 120_000;

/** Text subtitle formats ffmpeg can turn into WebVTT (picture ones like PGS/VobSub can't be). */
const TEXT_CODECS = new Set(["subrip", "srt", "ass", "ssa", "webvtt", "mov_text", "text"]);

interface EmbeddedStream {
  /** Its position among the file's subtitle streams (ffmpeg's "0:s:N"). */
  index: number;
  language: string;
  codec: string;
  title?: string;
  forced: boolean;
  hearingImpaired: boolean;
}

/** One extraction per file (keyed by path, size and date), shared by every player that opens it. */
const cache = new Map<string, Promise<SubtitleTrack[]>>();

export async function findEmbeddedSubtitles(item: MediaItem): Promise<SubtitleTrack[]> {
  if (item.kind !== "video" || !ffmpegPath()) return [];
  let key = `${item.path}|${item.sizeBytes}`;
  if (item.source.type === "local") {
    try {
      const s = await stat(item.path);
      key = `${item.path}|${s.size}|${s.mtimeMs}`;
    } catch {
      return [];
    }
  }
  let job = cache.get(key);
  if (!job) {
    job = extract(item).catch((err) => {
      log("subtitles", `${item.name}: embedded subtitles: ${(err as Error).message ?? err}`);
      cache.delete(key);
      return [];
    });
    cache.set(key, job);
  }
  return job;
}

async function extract(item: MediaItem): Promise<SubtitleTrack[]> {
  let token: string | null = null;
  let input = item.path;
  if (item.source.type === "network") {
    const source = item.source;
    const share = getSettings().networkShares.find((s) => s.id === source.shareId);
    if (!share) return [];
    const port = await ensureStreamServer();
    token = registerStream(share, relPathFromMediaPath(share, item.path), item.extension);
    input = `http://127.0.0.1:${port}/stream/${token}`;
  }
  const dir = await mkdtemp(path.join(tmpdir(), "omniplay-subs-"));
  try {
    const streams = (await listStreams(input)).filter((s) => TEXT_CODECS.has(s.codec));
    if (streams.length === 0) return [];
    // One pass over the file for every track: each one to its own WebVTT file.
    const args = ["-hide_banner", "-nostdin", "-loglevel", "error", "-y", "-i", input];
    for (const s of streams) args.push("-map", `0:s:${s.index}`, "-c:s", "webvtt", "-f", "webvtt", path.join(dir, `${s.index}.vtt`));
    await run(args);
    const tracks: SubtitleTrack[] = [];
    for (const s of streams) {
      const vtt = await readFile(path.join(dir, `${s.index}.vtt`), "utf8").catch(() => "");
      if (vtt.includes("-->")) tracks.push({ label: label(s), language: languageFromCode(s.language)?.code ?? "", fileName: `Track ${s.index + 1} in the video file`, vtt });
    }
    if (tracks.length) log("subtitles", `${item.name}: embedded ${tracks.map((t) => t.label).join(", ")}`);
    return tracks;
  } finally {
    if (token) unregisterStream(token);
    await rm(dir, { recursive: true, force: true }).catch(() => {});
  }
}

/** The title the file gives the track ("Français canadien", "English SDH"), else its language. */
function label(s: EmbeddedStream): string {
  let text = s.title?.trim() || languageFromCode(s.language)?.name || languageName(s.language) || `Subtitles ${s.index + 1}`;
  if (s.forced && !/forced/i.test(text)) text += " (Forced)";
  if (s.hearingImpaired && !/sdh|hearing|\bcc\b/i.test(text)) text += " (SDH)";
  return text;
}

function languageName(code: string): string | undefined {
  if (!code || code === "und") return undefined;
  try {
    const name = new Intl.DisplayNames(["en"], { type: "language" }).of(code);
    return name && name.toLowerCase() !== code.toLowerCase() ? name : code.toUpperCase();
  } catch {
    return code.toUpperCase();
  }
}

/** The file's subtitle streams, from ffmpeg's header dump. */
async function listStreams(input: string): Promise<EmbeddedStream[]> {
  const text = await run(["-hide_banner", "-nostdin", "-i", input], true);
  const streams: EmbeddedStream[] = [];
  let current: EmbeddedStream | null = null;
  for (const line of text.split(/\r?\n/)) {
    const m = /^\s*Stream #\d+:\d+(?:\[[^\]]*])?(?:\(([a-z]{2,3})\))?[^:]*: (\w+): ([a-z0-9_]+)(.*)$/i.exec(line);
    if (m) {
      current = null;
      if (m[2] !== "Subtitle") continue;
      current = {
        index: streams.length,
        language: m[1] ?? "",
        codec: m[3].toLowerCase(),
        forced: /\(forced\)/i.test(m[4]),
        hearingImpaired: /\(hearing impaired\)/i.test(m[4])
      };
      streams.push(current);
      continue;
    }
    const t = /^\s+title\s*:\s*(.+)$/i.exec(line);
    if (t && current && current.title === undefined) current.title = t[1].trim();
  }
  return streams;
}

/** Runs ffmpeg; resolves with its stderr. `probe`: a header dump, which ffmpeg ends with an error. */
function run(args: string[], probe = false): Promise<string> {
  return new Promise((resolve, reject) => {
    const ff = spawn(ffmpegPath()!, args, { windowsHide: true });
    let text = "";
    const timer = setTimeout(() => {
      ff.kill("SIGKILL");
      reject(new Error(`gave up after ${TIMEOUT_MS / 1000} s`));
    }, TIMEOUT_MS);
    ff.stderr.on("data", (d: Buffer) => (text += d.toString()));
    ff.on("error", (err) => {
      clearTimeout(timer);
      reject(err);
    });
    ff.on("close", (code) => {
      clearTimeout(timer);
      if (probe || code === 0) resolve(text);
      else reject(new Error(text.trim().split(/\r?\n/).pop() || `ffmpeg exited with ${code}`));
    });
  });
}
