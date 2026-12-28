import {
  createResolveRecommendationsHandler,
  favouredDirectors,
  parseSeeds,
  recommendedFor,
} from "../functions/resolve-recommendations/index.ts";
import { mapLimited } from "../functions/_shared/tmdb.ts";

function assert(condition: boolean, message: string): asserts condition {
  if (!condition) throw new Error(message);
}

const film = (id: number, extra: Record<string, unknown> = {}) => ({
  id,
  title: `Film ${id}`,
  release_date: "2015-01-01",
  vote_count: 500,
  vote_average: 7.5,
  ...extra,
});

function seedMovie(id: number, recommended: unknown[]) {
  return film(id, {
    imdb_id: `tt${id}`,
    genres: [{ id: 18, name: "Drama" }, { id: 53, name: "Thriller" }],
    recommendations: { results: recommended },
    credits: { crew: [{ id: 90, name: "Dee Rector", job: "Director" }, { id: 91, name: "Pro Ducer", job: "Producer" }] },
    keywords: { keywords: [{ id: 5 }] },
  });
}

function request(body: unknown, authorized = true): Request {
  return new Request("https://functions.test/resolve-recommendations", {
    method: "POST",
    headers: authorized ? { Authorization: "Bearer user-token" } : {},
    body: JSON.stringify(body),
  });
}

function handler(tmdb: (url: URL) => Response, { key = "user-key", env = "" } = {}) {
  const urls: string[] = [];
  const handle = createResolveRecommendationsHandler({
    supabaseUrl: "https://project.test",
    anonKey: "anon-key",
    serviceRole: "service-role",
    envTmdbKey: env,
    decrypt: () => Promise.resolve({ config: { api_key: key } }),
    now: () => new Date("2026-12-28T00:00:00Z"),
    fetchImpl: (input) => {
      const url = new URL(input.toString());
      urls.push(url.toString());
      if (url.pathname === "/auth/v1/user") return Promise.resolve(Response.json({ id: "user-a" }));
      if (url.pathname.startsWith("/rest/")) return Promise.resolve(Response.json(key ? [{ encrypted_config: "blob" }] : []));
      return Promise.resolve(tmdb(url));
    },
  });
  return { handle, urls };
}

/** Two seeds that both recommend film 10; the director also made film 20; film 30 is a gem. */
function tmdb(url: URL): Response {
  const path = url.pathname.slice(2);
  if (path === "/find/tt1") return Response.json({ movie_results: [{ id: 1 }] });
  if (path === "/movie/1" ) return Response.json(seedMovie(1, [film(10), film(11), film(2)]));
  if (path === "/movie/2") return Response.json(seedMovie(2, [film(10), film(12, { release_date: "2027-05-01" })]));
  if (path === "/person/90/movie_credits") {
    return Response.json({ crew: [film(20, { job: "Director" }), film(21, { job: "Writer" }), film(1, { job: "Director" })] });
  }
  if (path === "/discover/movie") return Response.json({ results: [film(30)] });
  const id = Number(path.split("/")[2]);
  return Response.json(film(id, { imdb_id: id === 11 ? null : `tt${id}`, runtime: 101, genres: [{ id: 18, name: "Drama" }] }));
}
const seeds = [{ id: "tt1", weight: 3 }, { id: "tmdb:2", weight: 1 }];

Deno.test("the pool names every source and leaves out seeds, unreleased films, and films without an IMDb id", async () => {
  const { handle, urls } = handler(tmdb);
  const response = await handle(request({ seeds }));
  assert(response.status === 200, `expected 200, got ${response.status}`);
  const { candidates } = await response.json();
  const byId = new Map<string, Record<string, unknown>>(
    candidates.map((candidate: { preview: { id: string } }) => [candidate.preview.id, candidate]),
  );
  assert([...byId.keys()].sort().join() === "tt10,tt20,tt30", `unexpected pool ${[...byId.keys()]}`);
  assert(JSON.stringify(byId.get("tt10")?.seeds) === JSON.stringify(["tt1", "tmdb:2"]), "seeds keep the client's ids");
  assert(byId.get("tt20")?.director === "Dee Rector", "director source");
  assert(byId.get("tt30")?.gem === true, "gem source");
  assert(urls.filter((url) => url.includes("themoviedb")).every((url) => url.includes("api_key=user-key")), "own key");
  assert(!JSON.stringify(candidates).includes("user-key"), "the key never reaches the client");
});

Deno.test("a signed-out caller, a missing key, and a rejected key get no TMDB answer", async () => {
  assert((await handler(tmdb).handle(request({ seeds }, false))).status === 401, "signed out");
  assert((await handler(tmdb, { key: "" }).handle(request({ seeds }))).status === 404, "no key");
  const rejected = await handler(() => new Response(null, { status: 401 })).handle(request({ seeds }));
  assert(rejected.status === 404 && (await rejected.json()).error === "tmdb_key_missing", "rejected key");
});

Deno.test("a partial TMDB failure still answers; a total one is retryable", async () => {
  const partial = await handler((url) =>
    url.pathname.includes("/discover/") || url.pathname.endsWith("/movie/10") ? new Response(null, { status: 503 }) : tmdb(url)
  ).handle(request({ seeds }));
  const { candidates } = await partial.json();
  assert(partial.status === 200 && candidates.length === 1, "the director's film survives");
  assert((await handler(() => new Response(null, { status: 503 })).handle(request({ seeds }))).status === 502, "total failure");
});

Deno.test("requests are limited to eight well-formed seeds", async () => {
  assert(parseSeeds([]) === null, "empty");
  assert(parseSeeds(Array.from({ length: 9 }, (_, i) => ({ id: `tt${i + 1}`, weight: 1 }))) === null, "too many");
  assert(parseSeeds([{ id: "tt1/../x", weight: 1 }]) === null, "path injection");
  assert(parseSeeds([{ id: "tt1", weight: Infinity }]) === null, "weight");
  assert((await handler(tmdb).handle(request({ seeds: "tt1" }))).status === 400, "not a list");
  assert((await handler(tmdb).handle(request(null))).status === 400, "null body");
});

Deno.test("agreement between seeds ranks first and every seed keeps its own films", () => {
  const lists = Array.from({ length: 8 }, (_, s) => ({
    id: `tt${s + 1}`,
    weight: s === 0 ? 3 : 1,
    tmdbId: s + 1,
    movie: seedMovie(s + 1, [film(999), ...Array.from({ length: 19 }, (_, i) => film(1000 + s * 100 + i))]),
  }));
  const found = recommendedFor(lists, "2026-12-28");
  assert(found[0].id === 999, "shared film first");
  for (const seed of lists) {
    assert(found.filter((entry) => entry.seeds.includes(seed.id)).length >= 10, `${seed.id} keeps ten`);
  }
  assert(found.length <= 80, `bounded, got ${found.length}`);
});

Deno.test("a director counts when shared or loved, never from one ordinary seed", () => {
  const one = (weight: number) => [{ id: "tt1", weight, tmdbId: 1, movie: seedMovie(1, []) }];
  assert(favouredDirectors(one(1)).length === 0, "one ordinary seed");
  assert(favouredDirectors(one(3))[0].name === "Dee Rector", "loved");
  assert(favouredDirectors([...one(1), { ...one(1)[0], id: "tt2" }]).length === 1, "shared");
});

Deno.test("lookups never exceed the concurrency limit", async () => {
  let running = 0;
  let peak = 0;
  const results = await mapLimited(Array.from({ length: 30 }, (_, i) => i), 10, async (i) => {
    peak = Math.max(peak, ++running);
    await new Promise((resolve) => setTimeout(resolve, 1));
    running--;
    return i;
  });
  assert(peak === 10, `peak ${peak}`);
  assert(results.every((value, i) => value === i), "order kept");
});
