import assert from "node:assert/strict";
import { afterEach, test } from "node:test";
import { ShowLookup } from "../dist-electron/main/artwork/showInfo.js";

const realFetch = globalThis.fetch;
afterEach(() => {
  globalThis.fetch = realFetch;
});

/** Answers like TMDb from { "/path?language": body }; returns the list of requests made. */
function fakeTmdb(pages) {
  const asked = [];
  globalThis.fetch = async (url) => {
    const u = new URL(url);
    const path = u.pathname.replace("/3", "");
    const key = path + (u.searchParams.get("language") ? `?${u.searchParams.get("language")}` : "") + (u.searchParams.get("first_air_date_year") ? `#${u.searchParams.get("first_air_date_year")}` : "");
    asked.push(key);
    const body = pages[key];
    if (typeof body === "number") return new Response("{}", { status: body });
    return body ? Response.json(body) : new Response("{}", { status: 404 });
  };
  return asked;
}

const PAGES = {
  "/search/tv": { results: [{ id: 1, name: "The Bear Family" }, { id: 7, name: "The Béar" }] },
  "/tv/7?fr-CA": { overview: "", genres: [{ name: "Drame" }], first_air_date: "2022-06-23", backdrop_path: "/b.jpg" },
  "/tv/7?fr": { overview: "Un chef.", genres: [{ name: "Drame" }] },
  "/tv/7/season/1?fr-CA": { episodes: [{ episode_number: 1, name: "Épisode 1", overview: "", still_path: "/1.jpg" }] },
  "/tv/7/season/1?fr": { episodes: [{ episode_number: 1, name: "Le début", overview: "" }] },
  "/tv/7/season/1?en-US": { episodes: [{ episode_number: 1, name: "The start", overview: "It starts." }, { episode_number: 2, name: "Two", overview: "Then." }] }
};

test("takes the show with that exact name, and fills gaps from the next language", async () => {
  fakeTmdb(PAGES);
  const found = await new ShowLookup("key", undefined, "fr-CA").episode("The.Bear", undefined, 1, 1);
  assert.deepEqual(found, {
    show: { tmdbId: 7, year: "2022", genres: ["Drame"], overview: "Un chef.", backdropUrl: "https://image.tmdb.org/t/p/w1280/b.jpg" },
    details: { name: "Le début", overview: "It starts.", stillUrl: "https://image.tmdb.org/t/p/w500/1.jpg" }
  });
});

test("asks for a show and a season once, however many episodes", async () => {
  const asked = fakeTmdb(PAGES);
  const shows = new ShowLookup("key", undefined, "fr-CA");
  await Promise.all([shows.episode("The Bear", undefined, 1, 1), shows.episode("The Bear", undefined, 1, 2)]);
  assert.equal(new Set(asked).size, asked.length);
});

test("a year in the name narrows the search", async () => {
  const asked = fakeTmdb({ "/search/tv#2005": { results: [{ id: 9, name: "Doctor Who" }] }, "/tv/9?en-US": { overview: "Time.", genres: [{ name: "Drama" }] } });
  const found = await new ShowLookup("key", undefined, "en-US").episode("Doctor Who 2005", undefined, 1, 1);
  assert.equal(found.show.tmdbId, 9);
  assert.deepEqual(found.details, {});
  assert.equal(asked[0], "/search/tv#2005");
});

test("an unknown show is null, and a failed request is tried again", async () => {
  const pages = { "/search/tv": 500 };
  fakeTmdb(pages);
  const shows = new ShowLookup("key", undefined, "en-US");
  await assert.rejects(shows.episode("Nope", undefined, 1, 1), /HTTP 500/);
  pages["/search/tv"] = { results: [] };
  assert.equal(await shows.episode("Nope", undefined, 1, 1), null);
});
