// Which subtitle files go with a video, their labels, and SRT/ASS -> WebVTT (compiled to
// dist-electron by `npm test`).
import { test } from "node:test";
import assert from "node:assert/strict";
import { decodeSubtitleBytes, findSubtitleFiles, parseSubtitles, toWebVtt } from "../dist-electron/shared/subtitles.js";

/** A folder tree as nested objects: a string value is a file, an object is a folder. */
function lister(tree) {
  return async (rel) => {
    let node = tree;
    for (const part of rel.split("/").filter(Boolean)) {
      node = node[part];
      if (typeof node !== "object") throw new Error(`no folder ${rel}`);
    }
    return Object.entries(node).map(([name, v]) => ({ name, isDirectory: typeof v === "object" }));
  };
}

const found = async (video, tree) => (await findSubtitleFiles(video, lister(tree))).map((f) => [f.relPath, f.label, f.language]);

test("same folder: files named after the video, with their language", async () => {
  const tree = {
    "Movie.2019.1080p.mkv": "",
    "Movie.2019.1080p.srt": "",
    "Movie.2019.1080p.en.srt": "",
    "Movie.2019.1080p.fr.forced.srt": "",
    "Movie 2019 1080p.FRENCH.ass": "",
    "Other.Movie.mkv": "",
    "Other.Movie.srt": "",
    "notes.txt": ""
  };
  assert.deepEqual(await found("Movie.2019.1080p.mkv", tree), [
    ["Movie.2019.1080p.en.srt", "English", "en"],
    ["Movie 2019 1080p.FRENCH.ass", "French", "fr"],
    ["Movie.2019.1080p.fr.forced.srt", "French (Forced)", "fr"],
    ["Movie.2019.1080p.srt", "Subtitles", ""]
  ]);
});

test("video name ending in a bracket: no stray ']' label", async () => {
  const video = "The.Odyssey.2026.1080p.BluRay.x264.AAC5.1-[YTS.GG - YTS.BZ].mp4";
  const tree = {
    [video]: "",
    "The.Odyssey.2026.1080p.BluRay.x264.AAC5.1-[YTS.GG - YTS.BZ].srt": "",
    "The.Odyssey.2026.1080p.BluRay.x264.AAC5.1-[YTS.GG - YTS.BZ].en.srt": "",
    "The.Odyssey.2026.1080p.BluRay.x264.AAC5.1-[YTS.GG - YTS.BZ].(Commentary).srt": ""
  };
  assert.deepEqual(await found(video, tree), [
    ["The.Odyssey.2026.1080p.BluRay.x264.AAC5.1-[YTS.GG - YTS.BZ].(Commentary).srt", "(Commentary)", ""],
    ["The.Odyssey.2026.1080p.BluRay.x264.AAC5.1-[YTS.GG - YTS.BZ].en.srt", "English", "en"],
    ["The.Odyssey.2026.1080p.BluRay.x264.AAC5.1-[YTS.GG - YTS.BZ].srt", "Subtitles", ""]
  ]);
});

test("Subs subfolder: everything in it when the video is alone in its folder", async () => {
  const tree = {
    "The.Film.2020.mkv": "",
    "Sample.mkv": "",
    Subs: { "2_English.srt": "", "3_English.srt": "", "4_French.srt": "", "idx.sub": "" },
    Extras: { "Making.of.mkv": "", "Making.of.srt": "" }
  };
  assert.deepEqual(await found("The.Film.2020.mkv", tree), [
    ["Subs/2_English.srt", "English", "en"],
    ["Subs/3_English.srt", "English 2", "en"],
    ["Subs/4_French.srt", "French", "fr"]
  ]);
});

test("season folder: per-episode subfolders and episode numbers pick the right files", async () => {
  const tree = {
    "Show.S01E01.mkv": "",
    "Show.S01E02.mkv": "",
    "Show.S01E02.en.srt": "",
    "Show.S01E01.fr.srt": "",
    Subs: {
      "Show.S01E01": { "2_English.srt": "" },
      "Show.S01E02": { "2_English.srt": "", "5_Spanish.srt": "" },
      "S01E02.French.srt": "",
      "S01E01.French.srt": "",
      "English.srt": ""
    }
  };
  assert.deepEqual(await found("Show.S01E02.mkv", tree), [
    ["Show.S01E02.en.srt", "English", "en"],
    ["Subs/S01E02.French.srt", "French", "fr"],
    ["Subs/Show.S01E02/2_English.srt", "English 2", "en"],
    ["Subs/Show.S01E02/5_Spanish.srt", "Spanish", "es"]
  ]);
});

test("a video among other movies' folders doesn't list or take their subtitles", async () => {
  let listings = 0;
  const tree = { "Loose.Movie.mkv": "", "Another.mkv": "" };
  for (let i = 0; i < 100; i++) tree[`Movie ${i}`] = { [`Movie.${i}.mkv`]: "", [`Movie.${i}.srt`]: "" };
  const list = lister(tree);
  const files = await findSubtitleFiles("Loose.Movie.mkv", async (rel) => (listings++, list(rel)));
  assert.deepEqual(files, []);
  assert.equal(listings, 1);
});

test("SRT to WebVTT: times, styling kept, position codes and font tags dropped", () => {
  const srt = "1\r\n00:00:01,500 --> 00:00:03,000\r\n{\\an8}<i>Hello</i> & <font color=\"#fff\">bye</font>\r\n\r\n2\r\n00:01:02,05 --> 00:01:04,000\r\nTwo\r\nlines\r\n\r\n";
  assert.equal(
    toWebVtt(srt, "srt"),
    "WEBVTT\n\n00:00:01.500 --> 00:00:03.000\n<i>Hello</i> &amp; bye\n\n00:01:02.050 --> 00:01:04.000\nTwo\nlines\n"
  );
});

test("ASS to cues: Format order, override tags, \\N, italics, drawings skipped", () => {
  const ass = [
    "[Script Info]", "Title: x", "", "[V4+ Styles]", "Format: Name, Fontname", "Style: Default,Arial", "",
    "[Events]",
    "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text",
    "Dialogue: 0,0:00:02.50,0:00:04.00,Default,,0,0,0,,{\\i1}Hi, there{\\i0}\\Nsecond",
    "Comment: 0,0:00:05.00,0:00:06.00,Default,,0,0,0,,ignored",
    "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,{\\p1}m 0 0 l 10 10{\\p0}",
    "Dialogue: 0,0:00:00.00,0:00:01.00,Default,,0,0,0,,First"
  ].join("\n");
  assert.deepEqual(parseSubtitles(ass, "ass"), [
    { start: 0, end: 1, text: "First" },
    { start: 2.5, end: 4, text: "<i>Hi, there\nsecond</i>" }
  ]);
});

test("decoding: UTF-8, BOMs, and Windows-1252 for older files", () => {
  assert.equal(decodeSubtitleBytes(new Uint8Array([0xef, 0xbb, 0xbf, 0xc3, 0xa9])), "é");
  assert.equal(decodeSubtitleBytes(new Uint8Array([0xc3, 0xa9, 0x74, 0xc3, 0xa9])), "été");
  assert.equal(decodeSubtitleBytes(new Uint8Array([0xe9, 0x74, 0xe9, 0x20, 0x80])), "été €");
  assert.equal(decodeSubtitleBytes(new Uint8Array([0x93, 0x4f, 0x6b, 0x94, 0x85, 0x9c])), "\u201cOk\u201d\u2026\u0153");
  assert.equal(decodeSubtitleBytes(new Uint8Array([0xff, 0xfe, 0xe9, 0x00])), "é");
});
