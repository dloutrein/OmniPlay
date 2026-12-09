/**
 * External subtitle files for a video: which files next to it (or in a subfolder such as "Subs/")
 * belong to it, what to call them, and turning SRT / WebVTT / ASS / SSA into WebVTT for the
 * player. Pure functions: the folder listing and file reading are done by the caller.
 *
 * The Android app (SubtitleFinder.kt) and the Samsung TV app (subtitles.js) follow the same rules.
 */

export const SUBTITLE_EXTENSIONS = ["srt", "vtt", "ass", "ssa"];
const VIDEO_EXTENSIONS = ["mp4", "mkv", "avi", "mov", "webm", "m4v", "wmv", "flv", "mpg", "mpeg", "ts", "m2ts"];

/** Subtitle files bigger than this aren't subtitles (or aren't worth loading). */
export const MAX_SUBTITLE_BYTES = 5 * 1024 * 1024;
/** How deep below the video's folder to look ("Subs/" = 1, "Subs/Episode 1/" = 2). */
const MAX_DEPTH = 2;
/** Subfolders listed at most, so a video in a big folder of other movies doesn't list them all. */
const MAX_FOLDERS = 40;

export interface SubtitleDirEntry {
  name: string;
  isDirectory: boolean;
  size?: number;
}

export interface SubtitleFile {
  /** Path relative to the video's folder, "/"-separated ("Movie.en.srt", "Subs/2_English.srt"). */
  relPath: string;
  name: string;
  extension: string;
  /** Shown in the player's subtitle menu ("English", "French (Forced)", "Subs 2"). */
  label: string;
  /** ISO 639-1 code when the name says which language, else "". */
  language: string;
  size?: number;
}

const LANGUAGES: Array<[code: string, name: string, tokens: string[]]> = [
  ["en", "English", ["en", "eng", "english", "anglais"]],
  ["fr", "French", ["fr", "fre", "fra", "french", "francais", "français", "vf", "vff", "vfq", "vostfr", "fr-ca", "frc"]],
  ["es", "Spanish", ["es", "spa", "esp", "spanish", "espanol", "español", "castellano", "latino"]],
  ["de", "German", ["de", "ger", "deu", "german", "deutsch"]],
  ["it", "Italian", ["ita", "italian", "italiano"]],
  ["pt", "Portuguese", ["pt", "por", "portuguese", "portugues", "português", "pt-br", "ptbr", "pob", "brazilian"]],
  ["nl", "Dutch", ["nl", "dut", "nld", "dutch", "nederlands"]],
  ["ja", "Japanese", ["ja", "jpn", "jap", "japanese"]],
  ["zh", "Chinese", ["zh", "chi", "zho", "chs", "cht", "chinese"]],
  ["ko", "Korean", ["ko", "kor", "korean"]],
  ["ru", "Russian", ["ru", "rus", "russian"]],
  ["ar", "Arabic", ["ar", "ara", "arabic"]],
  ["pl", "Polish", ["pl", "pol", "polish"]],
  ["sv", "Swedish", ["sv", "swe", "swedish"]],
  ["da", "Danish", ["da", "dan", "danish"]],
  ["nb", "Norwegian", ["nor", "nob", "norwegian"]],
  ["fi", "Finnish", ["fi", "fin", "finnish"]],
  ["tr", "Turkish", ["tr", "tur", "turkish"]],
  ["el", "Greek", ["el", "gre", "ell", "greek"]],
  ["he", "Hebrew", ["he", "heb", "hebrew"]],
  ["hu", "Hungarian", ["hu", "hun", "hungarian"]],
  ["cs", "Czech", ["cs", "cze", "ces", "czech"]],
  ["ro", "Romanian", ["ro", "rum", "ron", "romanian"]]
];
const LANGUAGE_BY_TOKEN = new Map<string, { code: string; name: string }>();
for (const [code, name, tokens] of LANGUAGES) for (const t of tokens) LANGUAGE_BY_TOKEN.set(t, { code, name });

/** A language from its code in a video file ("fre", "eng", "pt"…); undefined when not in the list. */
export function languageFromCode(code: string): { code: string; name: string } | undefined {
  return LANGUAGE_BY_TOKEN.get(code.toLowerCase());
}

/** A folder that only holds subtitles: "Subs", "Subtitles", "Sous-titres", "ST", "VOSTFR"… */
const SUBS_FOLDER = /^(subs?|subtitles?|subtitulos|sous[ ._-]?titres?|st|srt|vostfr|captions?)$/i;
const EPISODE = /(?:^|[^a-z0-9])s(\d{1,2})[ ._-]?e(\d{1,3})(?![0-9])|(?:^|[^a-z0-9])(\d{1,2})x(\d{2,3})(?![0-9])/i;

function extensionOf(name: string): string {
  const dot = name.lastIndexOf(".");
  return dot > 0 ? name.slice(dot + 1).toLowerCase() : "";
}

function baseOf(name: string): string {
  const dot = name.lastIndexOf(".");
  return dot > 0 ? name.slice(0, dot) : name;
}

/** Lowercase, with dots/underscores/dashes/brackets as single spaces, for comparing names. */
function norm(s: string): string {
  return s.toLowerCase().replace(/[._\-()[\]{}]+/g, " ").replace(/\s+/g, " ").trim();
}

function episodeTag(s: string): string | null {
  const m = EPISODE.exec(s);
  if (!m) return null;
  const season = Number(m[1] ?? m[3]);
  const episode = Number(m[2] ?? m[4]);
  return `${season}x${episode}`;
}

export function isSubtitleName(name: string): boolean {
  return !name.startsWith(".") && SUBTITLE_EXTENSIONS.includes(extensionOf(name));
}

function isVideoName(name: string): boolean {
  return VIDEO_EXTENSIONS.includes(extensionOf(name));
}

interface Candidate {
  relPath: string;
  name: string;
  /** Folder names between the video's folder and the file. */
  dirs: string[];
  size?: number;
}

/**
 * Finds the subtitle files that go with [videoName], given a way to list a folder relative to the
 * video's folder ("" = the video's folder itself, "Subs" = its subfolder). Looks in the video's
 * folder and up to two levels of subfolders, skipping subfolders that hold videos of their own
 * (another movie's folder). A file goes with the video when its name starts with the video's name,
 * it sits in a folder named after the video, it has the same episode number (S01E02 / 1x02), or the
 * video is the only one in its folder. Listing failures below the video's folder are ignored.
 */
export async function findSubtitleFiles(
  videoName: string,
  list: (relDir: string) => Promise<SubtitleDirEntry[]>
): Promise<SubtitleFile[]> {
  const root = await list("");
  const videoBase = norm(baseOf(videoName));
  const videoEpisode = episodeTag(videoName);
  // Torrent "sample" / "trailer" clips don't count as other videos.
  const onlyVideo = root.filter((e) => !e.isDirectory && isVideoName(e.name) && !/\b(sample|trailer)\b/.test(norm(e.name))).length <= 1;
  const candidates: Candidate[] = [];
  let listed = 0;

  const relatesToVideo = (folder: string) => {
    const n = norm(folder);
    return n.startsWith(videoBase) || (videoEpisode != null && episodeTag(folder) === videoEpisode);
  };

  async function visit(entries: SubtitleDirEntry[], dirs: string[], insideSubs: boolean): Promise<void> {
    const prefix = dirs.length ? dirs.join("/") + "/" : "";
    for (const e of entries) {
      if (!e.isDirectory && isSubtitleName(e.name) && (e.size == null || e.size <= MAX_SUBTITLE_BYTES)) {
        candidates.push({ relPath: prefix + e.name, name: e.name, dirs, size: e.size });
      }
    }
    if (dirs.length >= MAX_DEPTH) return;
    const folders = entries.filter((e) => e.isDirectory && !e.name.startsWith("."));
    for (const f of folders) {
      // Which subfolders are worth listing: subtitle folders, folders named after this video, and,
      // when this is the only video around (or already inside a subtitle folder), any of them.
      const worth = SUBS_FOLDER.test(f.name.trim()) || relatesToVideo(f.name) || insideSubs || (onlyVideo && folders.length <= 10);
      if (!worth || listed >= MAX_FOLDERS) continue;
      listed++;
      const rel = prefix + f.name;
      let children: SubtitleDirEntry[];
      try {
        children = await list(rel);
      } catch {
        continue;
      }
      if (children.some((c) => !c.isDirectory && isVideoName(c.name))) continue; // another title's folder
      await visit(children, [...dirs, f.name], insideSubs || SUBS_FOLDER.test(f.name.trim()));
    }
  }

  await visit(root, [], false);

  const matches = candidates.filter((c) => {
    const fileBase = norm(baseOf(c.name));
    const tags = [episodeTag(c.name), ...c.dirs.map(episodeTag)].filter((t): t is string => t != null);
    if (videoEpisode && tags.length > 0 && !tags.includes(videoEpisode)) return false;
    if (fileBase.startsWith(videoBase)) return true;
    if (c.dirs.some((d) => norm(d).startsWith(videoBase))) return true;
    if (videoEpisode && tags.includes(videoEpisode)) return true;
    return onlyVideo;
  });

  const files = matches.map((c) => describe(c, videoName));
  // Next to the video first, then by name; same labels numbered.
  files.sort((a, b) => depth(a.relPath) - depth(b.relPath) || a.label.localeCompare(b.label, undefined, { numeric: true }) || a.relPath.localeCompare(b.relPath, undefined, { numeric: true }));
  const seen = new Map<string, number>();
  for (const f of files) {
    const n = (seen.get(f.label) ?? 0) + 1;
    seen.set(f.label, n);
    if (n > 1) f.label = `${f.label} ${n}`;
  }
  return files;
}

function depth(relPath: string): number {
  return relPath.split("/").length;
}

/** Label and language for one file, from what its name adds to the video's name. */
function describe(c: Candidate, videoName: string): SubtitleFile {
  const extension = extensionOf(c.name);
  let rest = baseOf(c.name);
  const videoBase = baseOf(videoName);
  if (norm(rest).startsWith(norm(videoBase))) {
    // "Movie.2019.en.forced" -> "en.forced": drop as many characters as the video's name has,
    // counting only letters and digits (the separators may differ).
    let i = 0;
    let need = norm(videoBase).replace(/ /g, "").length;
    while (i < rest.length && need > 0) {
      if (!/[._\-()[\]{}\s]/.test(rest[i])) need--;
      i++;
    }
    rest = rest.slice(i);
  }
  // Separators, and a bracket the video's name closed ("Movie-[GROUP].srt" leaves "]"), go too.
  rest = rest.replace(/^[\s._\-)\]}]+/, "").replace(/^\d{1,2}_/, ""); // "2_English" (common in Subs folders)
  const tokens = norm(rest).split(" ").filter(Boolean);
  let language: { code: string; name: string } | undefined;
  for (const t of tokens) {
    language = LANGUAGE_BY_TOKEN.get(t);
    if (language) break;
  }
  if (!language) {
    // "fr-ca" style tokens are split by norm(); try the raw pieces too.
    for (const t of rest.toLowerCase().split(/[\s._()[\]]+/)) {
      language = LANGUAGE_BY_TOKEN.get(t);
      if (language) break;
    }
  }
  const flags: string[] = [];
  if (tokens.includes("forced") || tokens.includes("force") || tokens.includes("forces")) flags.push("Forced");
  if (tokens.includes("sdh") || tokens.includes("hi") || tokens.includes("cc")) flags.push("SDH");
  let label: string;
  if (language) label = language.name;
  else if (rest.trim()) label = rest.replace(/[._]+/g, " ").replace(/\s+/g, " ").trim();
  else label = "Subtitles";
  if (flags.length) label += ` (${flags.join(", ")})`;
  return { relPath: c.relPath, name: c.name, extension, label, language: language?.code ?? "", size: c.size };
}

// --- Text ---------------------------------------------------------------------------------

/**
 * Subtitle bytes as text: UTF-8 / UTF-16 when they are (BOM or valid UTF-8), else Windows-1252
 * — most older .srt files, French ones especially, aren't UTF-8.
 */
export function decodeSubtitleBytes(bytes: Uint8Array): string {
  if (bytes.length >= 2 && bytes[0] === 0xff && bytes[1] === 0xfe) return new TextDecoder("utf-16le").decode(bytes.subarray(2));
  if (bytes.length >= 2 && bytes[0] === 0xfe && bytes[1] === 0xff) return new TextDecoder("utf-16be").decode(bytes.subarray(2));
  if (bytes.length >= 3 && bytes[0] === 0xef && bytes[1] === 0xbb && bytes[2] === 0xbf) return new TextDecoder("utf-8").decode(bytes.subarray(3));
  try {
    return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  } catch {
    // By hand: some Node versions decode "windows-1252" as plain Latin-1 (no € or curly quotes).
    let out = "";
    for (const b of bytes) out += String.fromCharCode(b >= 0x80 && b <= 0x9f ? CP1252_80_9F[b - 0x80] : b);
    return out;
  }
}

/** Windows-1252's characters for bytes 0x80-0x9F (unassigned ones kept as is). */
const CP1252_80_9F = [
  0x20ac, 0x81, 0x201a, 0x192, 0x201e, 0x2026, 0x2020, 0x2021, 0x2c6, 0x2030, 0x160, 0x2039, 0x152, 0x8d, 0x17d, 0x8f,
  0x90, 0x2018, 0x2019, 0x201c, 0x201d, 0x2022, 0x2013, 0x2014, 0x2dc, 0x2122, 0x161, 0x203a, 0x153, 0x9d, 0x17e, 0x178
];

export interface SubtitleCue {
  /** Seconds. */
  start: number;
  end: number;
  /** Plain lines (WebVTT's <i>/<b>/<u> kept). */
  text: string;
}

const TIME = /(?:(\d+):)?(\d{1,2}):(\d{1,2})[,.](\d{1,3})/;

function seconds(s: string): number | null {
  const m = TIME.exec(s);
  if (!m) return null;
  return Number(m[1] ?? 0) * 3600 + Number(m[2]) * 60 + Number(m[3]) + Number(m[4].padEnd(3, "0")) / 1000;
}

/** SRT and WebVTT: blocks with a "start --> end" line, then the text. */
function parseTimedBlocks(text: string): SubtitleCue[] {
  const cues: SubtitleCue[] = [];
  const lines = text.replace(/\r\n?/g, "\n").split("\n");
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const arrow = line.indexOf("-->");
    if (arrow < 0) continue;
    const start = seconds(line.slice(0, arrow));
    const end = seconds(line.slice(arrow + 3));
    if (start == null || end == null) continue;
    const body: string[] = [];
    while (i + 1 < lines.length && lines[i + 1].trim() !== "") {
      if (lines[i + 1].includes("-->") && seconds(lines[i + 1]) != null) break; // a cue with no text, then the next
      body.push(lines[++i]);
    }
    const cleaned = cleanSrtText(body.join("\n"));
    if (cleaned) cues.push({ start, end, text: cleaned });
  }
  return cues;
}

function cleanSrtText(s: string): string {
  return s
    .replace(/\{\\[^}]*\}/g, "") // {\an8} position codes
    .replace(/<\/?font[^>]*>/gi, "")
    .replace(/<(\/?)([ibu])\s*>/gi, (_m, close: string, tag: string) => `\u0001${close}${tag.toLowerCase()}\u0002`)
    .replace(/<[^>]*>/g, "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/\u0001/g, "<")
    .replace(/\u0002/g, ">")
    .split("\n")
    .map((l) => l.trim())
    .filter((l) => l !== "")
    .join("\n")
    .replace(/-->/g, "->");
}

/** ASS / SSA: the [Events] section's Dialogue lines. */
function parseAss(text: string): SubtitleCue[] {
  const cues: SubtitleCue[] = [];
  let inEvents = false;
  let format = ["layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text"];
  for (const raw of text.replace(/\r\n?/g, "\n").split("\n")) {
    const line = raw.trim();
    if (line.startsWith("[")) {
      inEvents = line.toLowerCase() === "[events]";
      continue;
    }
    if (!inEvents) continue;
    if (/^format\s*:/i.test(line)) {
      format = line.slice(line.indexOf(":") + 1).split(",").map((f) => f.trim().toLowerCase());
      continue;
    }
    if (!/^dialogue\s*:/i.test(line)) continue;
    const parts = line.slice(line.indexOf(":") + 1).split(",");
    const fields = parts.slice(0, format.length - 1).concat(parts.slice(format.length - 1).join(","));
    const get = (name: string) => (fields[format.indexOf(name)] ?? "").trim();
    const start = seconds(get("start"));
    const end = seconds(get("end"));
    let body = fields[format.indexOf("text")] ?? "";
    if (start == null || end == null) continue;
    if (/\{[^}]*\\p[1-9]/.test(body)) continue; // vector drawings, not text
    const italic = /\{[^}]*\\i1/.test(body);
    body = body
      .replace(/\{[^}]*\}/g, "")
      .replace(/\\N/gi, "\n")
      .replace(/\\h/g, " ")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .split("\n")
      .map((l) => l.trim())
      .filter((l) => l !== "")
      .join("\n")
      .replace(/-->/g, "->");
    if (!body) continue;
    cues.push({ start, end, text: italic ? `<i>${body}</i>` : body });
  }
  return cues.sort((a, b) => a.start - b.start);
}

export function parseSubtitles(text: string, extension: string): SubtitleCue[] {
  const ext = extension.toLowerCase();
  if (ext === "ass" || ext === "ssa" || (/^\s*\[script info\]/i.test(text) && !text.includes("-->"))) return parseAss(text);
  return parseTimedBlocks(text);
}

function vttTime(t: number): string {
  const ms = Math.round(t * 1000);
  const pad = (n: number, w = 2) => String(n).padStart(w, "0");
  return `${pad(Math.floor(ms / 3600000))}:${pad(Math.floor(ms / 60000) % 60)}:${pad(Math.floor(ms / 1000) % 60)}.${pad(ms % 1000, 3)}`;
}

/** Any supported subtitle file's text as WebVTT (what a <track> element plays). */
export function toWebVtt(text: string, extension: string): string {
  const cues = parseSubtitles(text, extension);
  return "WEBVTT\n\n" + cues.map((c) => `${vttTime(c.start)} --> ${vttTime(c.end)}\n${c.text}`).join("\n\n") + "\n";
}
