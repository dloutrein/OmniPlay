import { spawn, type ChildProcess } from "node:child_process";
import { stat } from "node:fs/promises";
import type { Readable } from "node:stream";
import type { WebContents } from "electron";
import type { EmbeddedSubtitleTrack, EmbeddedSubtitles, EmbeddedSubtitlesEvent, MediaItem } from "../../shared/types.js";
import { languageFromCode, parseSubtitles, type SubtitleCue } from "../../shared/subtitles.js";
import { IPC } from "../../shared/ipc.js";
import { ffmpegPath } from "../cast/transcode.js";
import { getSettings } from "../settings.js";
import { relPathFromMediaPath } from "../network/smbClient.js";
import { ensureStreamServer, registerStream, unregisterStream } from "../network/streamServer.js";
import { log } from "../log.js";

// Subtitles stored inside the video file (most MKVs carry several), for the in-app player. The
// tracks are listed from the file's header straight away (a fraction of a second); their text is
// then read by the bundled ffmpeg in one pass over the whole file, one pipe per track, and sent to
// the player as it comes. Subtitles sit in the file next to the moment they're shown, so the start
// of the video has its subtitles almost at once, even while the rest of a big file (or one on a
// share) is still being read.

/** Text subtitle formats ffmpeg can turn into WebVTT (picture ones like PGS/VobSub can't be). */
const TEXT_CODECS = new Set(["subrip", "srt", "ass", "ssa", "webvtt", "mov_text", "text"]);
/** New cues are sent to the player at most this often. */
const SEND_EVERY_MS = 300;
/** Reading the header gives up after this long (a share that doesn't answer). */
const PROBE_TIMEOUT_MS = 30_000;

interface EmbeddedStream {
  /** Its position among the file's subtitle streams (ffmpeg's "0:s:N"). */
  index: number;
  language: string;
  codec: string;
  title?: string;
  forced: boolean;
  hearingImpaired: boolean;
}

/** One reading of a file, shared by every player that opens it while it runs; kept once done. */
interface Job {
  key: string;
  tracks: EmbeddedSubtitleTrack[];
  cues: SubtitleCue[][];
  done: boolean;
  proc: ChildProcess | null;
  streamToken: string | null;
  subscribers: Set<WebContents>;
  /** Cues read but not sent yet, per track. */
  pending: SubtitleCue[][];
  sendTimer: NodeJS.Timeout | null;
}

const jobs = new Map<string, Job>();
/** Listing in progress, so two quick opens don't read the header twice. */
const starting = new Map<string, Promise<Job | null>>();

/**
 * The file's subtitle tracks and whatever text is read already; the rest follows as
 * IPC.subtitlesEmbeddedProgress events to `sender` (until stopEmbeddedSubtitles).
 */
export async function startEmbeddedSubtitles(item: MediaItem, sender: WebContents): Promise<EmbeddedSubtitles | null> {
  if (item.kind !== "video" || !ffmpegPath()) return null;
  const key = await jobKey(item);
  if (!key) return null;
  let job: Job | null | undefined = jobs.get(key);
  if (!job) {
    let pending = starting.get(key);
    if (!pending) {
      pending = createJob(item, key).finally(() => starting.delete(key));
      starting.set(key, pending);
    }
    job = await pending;
  }
  if (!job) return null;
  if (!job.done) {
    job.subscribers.add(sender);
    sender.once("destroyed", () => unsubscribe(job, sender));
  }
  return { key, tracks: job.tracks, cues: job.cues.map((c) => [...c]), done: job.done };
}

/** The player closed: stops the reading when nobody else is waiting for it. */
export function stopEmbeddedSubtitles(key: string, sender: WebContents): void {
  const job = jobs.get(key);
  if (job) unsubscribe(job, sender);
}

/** Stops every reading (the app is quitting). */
export function stopAllEmbeddedSubtitles(): void {
  for (const job of jobs.values()) if (!job.done) abort(job);
}

function unsubscribe(job: Job, sender: WebContents): void {
  job.subscribers.delete(sender);
  // Half-read: dropped, so the next open reads the file again from the start.
  if (!job.done && job.subscribers.size === 0) abort(job);
}

function abort(job: Job): void {
  job.proc?.kill("SIGKILL");
  finish(job);
  jobs.delete(job.key);
}

async function jobKey(item: MediaItem): Promise<string | null> {
  if (item.source.type !== "local") return `${item.path}|${item.sizeBytes}`;
  try {
    const s = await stat(item.path);
    return `${item.path}|${s.size}|${s.mtimeMs}`;
  } catch {
    return null;
  }
}

async function createJob(item: MediaItem, key: string): Promise<Job | null> {
  let token: string | null = null;
  let input = item.path;
  if (item.source.type === "network") {
    const source = item.source;
    const share = getSettings().networkShares.find((s) => s.id === source.shareId);
    if (!share) return null;
    const port = await ensureStreamServer();
    token = registerStream(share, relPathFromMediaPath(share, item.path), item.extension);
    input = `http://127.0.0.1:${port}/stream/${token}`;
  }
  let streams: EmbeddedStream[];
  try {
    streams = (await listStreams(input)).filter((s) => TEXT_CODECS.has(s.codec));
  } catch (err) {
    log("subtitles", `${item.name}: couldn't read its subtitle tracks: ${(err as Error).message ?? err}`);
    streams = [];
  }
  const job: Job = {
    key,
    tracks: streams.map((s) => ({
      label: label(s),
      language: languageFromCode(s.language)?.code ?? "",
      fileName: `Track ${s.index + 1} in the video file`
    })),
    cues: streams.map(() => []),
    done: streams.length === 0,
    proc: null,
    streamToken: token,
    subscribers: new Set(),
    pending: streams.map(() => []),
    sendTimer: null
  };
  jobs.set(key, job);
  if (job.done) {
    if (token) unregisterStream(token);
    return job;
  }
  read(job, input, streams, item.name);
  return job;
}

/** One pass over the file: each track to its own pipe (fd 3, 4…), parsed as it arrives. */
function read(job: Job, input: string, streams: EmbeddedStream[], name: string): void {
  const args = ["-hide_banner", "-nostdin", "-loglevel", "error", "-i", input];
  streams.forEach((s, i) => args.push("-map", `0:s:${s.index}`, "-c:s", "webvtt", "-flush_packets", "1", "-f", "webvtt", `pipe:${3 + i}`));
  const proc = spawn(ffmpegPath()!, args, { stdio: ["ignore", "ignore", "pipe", ...streams.map(() => "pipe" as const)], windowsHide: true });
  job.proc = proc;
  let errors = "";
  proc.stderr?.on("data", (d: Buffer) => (errors += d.toString()));
  const started = Date.now();
  streams.forEach((_, i) => {
    let buffer = "";
    const out = proc.stdio[3 + i] as Readable | null;
    out?.setEncoding("utf8");
    // Stopped mid-read (player closed): the pipe just breaks.
    out?.on("error", () => {});
    out?.on("data", (chunk: string) => {
      buffer += chunk.replace(/\r\n/g, "\n");
      // Only whole cues (each ends with a blank line); the rest waits for the next chunk.
      const cut = buffer.lastIndexOf("\n\n");
      if (cut < 0) return;
      const ready = buffer.slice(0, cut);
      buffer = buffer.slice(cut + 2);
      add(job, i, parseSubtitles(ready, "vtt"));
    });
    out?.on("end", () => {
      if (buffer.trim()) add(job, i, parseSubtitles(buffer, "vtt"));
      buffer = "";
    });
  });
  proc.on("error", (err) => {
    log("subtitles", `${name}: embedded subtitles: ${err.message}`);
    finish(job);
  });
  proc.on("close", (code) => {
    if (job.done) return; // stopped
    if (code !== 0 && errors.trim()) log("subtitles", `${name}: embedded subtitles: ${errors.trim().split(/\r?\n/).pop()}`);
    const counts = job.tracks.map((t, i) => `${t.label} ${job.cues[i].length}`).join(", ");
    log("subtitles", `${name}: embedded subtitles read in ${((Date.now() - started) / 1000).toFixed(1)} s (${counts})`);
    finish(job);
  });
}

function add(job: Job, track: number, cues: SubtitleCue[]): void {
  if (cues.length === 0 || job.done) return;
  job.cues[track].push(...cues);
  job.pending[track].push(...cues);
  if (!job.sendTimer) job.sendTimer = setTimeout(() => flush(job), SEND_EVERY_MS);
}

/** Sends what's new since last time to every player waiting for it. */
function flush(job: Job, done = false): void {
  if (job.sendTimer) clearTimeout(job.sendTimer);
  job.sendTimer = null;
  const event: EmbeddedSubtitlesEvent = { key: job.key, cues: job.pending, done };
  job.pending = job.tracks.map(() => []);
  for (const wc of job.subscribers) if (!wc.isDestroyed()) wc.send(IPC.subtitlesEmbeddedProgress, event);
}

function finish(job: Job): void {
  if (job.done) return;
  job.done = true;
  job.proc = null;
  if (job.streamToken) unregisterStream(job.streamToken);
  job.streamToken = null;
  flush(job, true);
  job.subscribers.clear();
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

/** The file's subtitle streams, from ffmpeg's header dump (which ends with an "error": no output). */
function listStreams(input: string): Promise<EmbeddedStream[]> {
  return new Promise((resolve, reject) => {
    const ff = spawn(ffmpegPath()!, ["-hide_banner", "-nostdin", "-i", input], { windowsHide: true });
    let text = "";
    const timer = setTimeout(() => {
      ff.kill("SIGKILL");
      reject(new Error(`no answer after ${PROBE_TIMEOUT_MS / 1000} s`));
    }, PROBE_TIMEOUT_MS);
    ff.stderr.on("data", (d: Buffer) => (text += d.toString()));
    ff.on("error", (err) => {
      clearTimeout(timer);
      reject(err);
    });
    ff.on("close", () => {
      clearTimeout(timer);
      resolve(parseStreams(text));
    });
  });
}

function parseStreams(text: string): EmbeddedStream[] {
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
