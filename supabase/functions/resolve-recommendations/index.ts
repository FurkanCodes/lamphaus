import { createProviderConfigCrypto } from "../_shared/provider_config_crypto.ts";
import { type Decrypt, type FetchImpl, imageUrl, loadTmdbKey, mapLimited, tmdbJson } from "../_shared/tmdb.ts";

// resolve-recommendations — candidate movies for one viewer's For You
// (SHR-PROD-20).
//
// Authenticated (verify_jwt=true). The app sends up to eight movies the
// viewer liked; TMDB, asked with the caller's own key, answers with movies
// recommended for them, other films by the directors they favour, and
// lesser-known films in the same genres and themes. The app ranks and
// filters the pool against the viewer's history, so nothing about what was
// watched beyond those seeds leaves the device, and a reaction re-ranks
// without a new request. Titles without an IMDb id are left out, because
// each must open through the viewer's own add-ons (SHR-PROD-05). No title or
// id is ever logged (SHR-PROD-06).

const MAX_SEEDS = 8;
const TMDB_CONCURRENCY = 10;
const RECOMMENDED_LIMIT = 60;
/** Every seed keeps this many of its own, so each can fill a "Because you…" row. */
const PER_SEED_MINIMUM = 10;
const DIRECTORS = 2;
const PER_DIRECTOR = 10;
const GEM_LIMIT = 16;
/** A director counts when two seeds share them, or the viewer loved the one seed (weight 3). */
const LOVED_WEIGHT = 3;
const GEM_FILTER = {
  include_adult: "false",
  "vote_average.gte": "7.2",
  "vote_count.gte": "100",
  "vote_count.lte": "2000",
  sort_by: "vote_average.desc",
};

const CORS: Record<string, string> = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
};

type Seed = { id: string; weight: number };

type Movie = {
  id?: number | null;
  imdb_id?: string | null;
  title?: string | null;
  overview?: string | null;
  poster_path?: string | null;
  backdrop_path?: string | null;
  release_date?: string | null;
  runtime?: number | null;
  adult?: boolean | null;
  vote_average?: number | null;
  vote_count?: number | null;
  genres?: Array<{ id: number; name: string }> | null;
  recommendations?: { results?: Movie[] | null } | null;
  credits?: { crew?: Array<{ id?: number; name?: string; job?: string }> | null } | null;
  keywords?: { keywords?: Array<{ id: number }> | null } | null;
};

type LoadedSeed = Seed & { tmdbId: number; movie: Movie };

/** Where a candidate came from; one movie can have several sources. */
type Found = { id: number; score: number; seeds: string[]; director: string | null; gem: boolean };

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", ...CORS },
  });
}

export function parseSeeds(value: unknown): Seed[] | null {
  if (!Array.isArray(value) || value.length === 0 || value.length > MAX_SEEDS) return null;
  const seeds = new Map<string, Seed>();
  for (const entry of value) {
    const id = entry?.id;
    const weight = entry?.weight;
    if (typeof id !== "string" || !/^(tt[0-9]{1,12}|tmdb:[0-9]{1,12})$/.test(id)) return null;
    if (typeof weight !== "number" || !Number.isFinite(weight) || weight <= 0 || weight > 10) return null;
    if (!seeds.has(id)) seeds.set(id, { id, weight });
  }
  return [...seeds.values()];
}

function released(movie: Movie, today: string): boolean {
  return typeof movie.release_date === "string" && movie.release_date.length === 10 && movie.release_date <= today;
}

/** The ids with the most seed weight behind them, heaviest first. */
function heaviest(seeds: LoadedSeed[], idsOf: (movie: Movie) => number[], minimumSeeds = 1): number[] {
  const totals = new Map<number, { weight: number; seeds: number }>();
  for (const seed of seeds) {
    for (const id of new Set(idsOf(seed.movie))) {
      const total = totals.get(id) ?? { weight: 0, seeds: 0 };
      totals.set(id, { weight: total.weight + seed.weight, seeds: total.seeds + 1 });
    }
  }
  return [...totals]
    .filter(([, total]) => total.seeds >= minimumSeeds)
    .sort(([, a], [, b]) => b.weight - a.weight)
    .map(([id]) => id);
}

/** Movies TMDB recommends for the seeds; agreement between seeds and a high place in a list rank first. */
export function recommendedFor(seeds: LoadedSeed[], today: string): Found[] {
  const own = new Set(seeds.map((seed) => seed.tmdbId));
  const found = new Map<number, Found>();
  const perSeed = seeds.map((seed) => {
    const usable = (seed.movie.recommendations?.results ?? []).filter((movie) =>
      typeof movie.id === "number" && !own.has(movie.id) && movie.adult !== true &&
      released(movie, today) && (movie.vote_count ?? 0) >= 20
    );
    usable.forEach((movie, place) => {
      const entry = found.get(movie.id!) ?? { id: movie.id!, score: 0, seeds: [], director: null, gem: false };
      entry.score += seed.weight / (1 + place / 10);
      entry.seeds.push(seed.id);
      found.set(movie.id!, entry);
    });
    return usable.slice(0, PER_SEED_MINIMUM).map((movie) => movie.id!);
  });
  const ranked = [...found.values()].sort((a, b) => b.score - a.score);
  const kept = new Set(perSeed.flat());
  for (const entry of ranked) {
    if (kept.size >= RECOMMENDED_LIMIT) break;
    kept.add(entry.id);
  }
  return ranked.filter((entry) => kept.has(entry.id));
}

export function favouredDirectors(seeds: LoadedSeed[]): Array<{ id: number; name: string }> {
  const totals = new Map<number, { id: number; name: string; weight: number; seeds: number }>();
  for (const seed of seeds) {
    const directors = new Map<number, string>();
    for (const person of seed.movie.credits?.crew ?? []) {
      if (person.job === "Director" && typeof person.id === "number" && person.name) {
        directors.set(person.id, person.name);
      }
    }
    for (const [id, name] of directors) {
      const total = totals.get(id) ?? { id, name, weight: 0, seeds: 0 };
      totals.set(id, { id, name, weight: total.weight + seed.weight, seeds: total.seeds + 1 });
    }
  }
  return [...totals.values()]
    .filter((total) => total.seeds >= 2 || total.weight >= LOVED_WEIGHT)
    .sort((a, b) => b.seeds - a.seeds || b.weight - a.weight)
    .slice(0, DIRECTORS)
    .map(({ id, name }) => ({ id, name }));
}

export function createResolveRecommendationsHandler({
  supabaseUrl,
  anonKey,
  serviceRole,
  envTmdbKey,
  decrypt,
  fetchImpl = fetch,
  now = () => new Date(),
}: {
  supabaseUrl: string;
  anonKey: string;
  serviceRole: string;
  envTmdbKey: string;
  decrypt: Decrypt;
  fetchImpl?: FetchImpl;
  now?: () => Date;
}): (req: Request) => Promise<Response> {
  async function requireUser(req: Request): Promise<{ id: string } | null> {
    const authorization = req.headers.get("Authorization");
    if (!authorization) return null;
    const response = await fetchImpl(`${supabaseUrl}/auth/v1/user`, {
      headers: { apikey: anonKey, Authorization: authorization },
    });
    if (!response.ok) return null;
    const user = await response.json();
    return typeof user?.id === "string" ? user : null;
  }

  return async (req: Request): Promise<Response> => {
    if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
    if (req.method !== "POST") return json({ error: "method_not_allowed" }, 405);

    const user = await requireUser(req);
    if (!user) return json({ error: "unauthorized" }, 401);

    let body: { seeds?: unknown } | null;
    try {
      body = await req.json();
    } catch {
      return json({ error: "invalid_body" }, 400);
    }
    const seeds = parseSeeds(body?.seeds);
    if (!seeds) return json({ error: "invalid_request" }, 400);

    const apiKey = await loadTmdbKey({
      fetchImpl,
      supabaseUrl,
      serviceRole,
      decrypt,
      userId: user.id,
      fallback: envTmdbKey,
    });
    if (apiKey === "") return json({ error: "tmdb_key_missing" }, 404);

    let failures = 0;
    let keyRejected = false;
    async function ask<T>(path: string, params: Record<string, string> = {}): Promise<T | null> {
      const result = await tmdbJson<T>(fetchImpl, apiKey, path, params);
      if (result.ok) return result.value;
      if (result.status === 401) keyRejected = true;
      if (result.transient) failures++;
      return null;
    }

    const loaded = (await mapLimited(seeds, TMDB_CONCURRENCY, async (seed): Promise<LoadedSeed | null> => {
      let tmdbId = seed.id.startsWith("tmdb:") ? Number(seed.id.slice(5)) : null;
      if (tmdbId === null) {
        const match = await ask<{ movie_results?: Movie[] }>(`/find/${seed.id}`, { external_source: "imdb_id" });
        tmdbId = match?.movie_results?.[0]?.id ?? null;
      }
      if (tmdbId === null) return null;
      const movie = await ask<Movie>(`/movie/${tmdbId}`, { append_to_response: "recommendations,credits,keywords" });
      return movie && { ...seed, tmdbId, movie };
    })).filter((seed) => seed !== null);
    if (keyRejected) return json({ error: "tmdb_key_missing" }, 404);
    if (loaded.length === 0) {
      return failures > 0 ? json({ error: "recommendations_unavailable" }, 502) : json({ candidates: [] });
    }

    const today = now().toISOString().slice(0, 10);
    const pool = new Map<number, Found>(recommendedFor(loaded, today).map((entry) => [entry.id, entry]));
    const own = new Set(loaded.map((seed) => seed.tmdbId));
    const add = (movie: Movie, source: { director?: string; gem?: boolean }) => {
      const entry = pool.get(movie.id!) ?? { id: movie.id!, score: 0, seeds: [], director: null, gem: false };
      entry.director ??= source.director ?? null;
      entry.gem ||= source.gem === true;
      pool.set(movie.id!, entry);
    };

    const genres = heaviest(loaded, (movie) => (movie.genres ?? []).map((genre) => genre.id));
    const themes = heaviest(loaded, (movie) => (movie.keywords?.keywords ?? []).map((keyword) => keyword.id), 2);
    const gemQueries: Array<Record<string, string>> = [];
    if (genres.length > 0) gemQueries.push({ with_genres: genres.slice(0, 2).join(",") });
    if (themes.length > 0) gemQueries.push({ with_keywords: themes.slice(0, 6).join("|") });
    else if (genres.length > 2) gemQueries.push({ with_genres: `${genres[0]},${genres[2]}` });

    await Promise.all([
      ...favouredDirectors(loaded).map(async (director) => {
        const films = await ask<{ crew?: Array<Movie & { job?: string }> }>(`/person/${director.id}/movie_credits`);
        const directed = new Map<number, Movie>();
        for (const film of films?.crew ?? []) {
          if (
            film.job === "Director" && typeof film.id === "number" && !own.has(film.id) &&
            film.adult !== true && released(film, today) && (film.vote_count ?? 0) >= 50
          ) directed.set(film.id, film);
        }
        [...directed.values()]
          .sort((a, b) => (b.vote_average ?? 0) - (a.vote_average ?? 0))
          .slice(0, PER_DIRECTOR)
          .forEach((film) => add(film, { director: director.name }));
      }),
      ...gemQueries.map(async (query) => {
        const gems = await ask<{ results?: Movie[] }>("/discover/movie", {
          ...GEM_FILTER,
          ...query,
          "primary_release_date.lte": today,
        });
        (gems?.results ?? [])
          .filter((movie) => typeof movie.id === "number" && !own.has(movie.id))
          .slice(0, Math.ceil(GEM_LIMIT / gemQueries.length))
          .forEach((movie) => add(movie, { gem: true }));
      }),
    ]);

    // IMDb id, runtime, and genres come only with a movie's own details.
    const candidates = (await mapLimited([...pool.values()], TMDB_CONCURRENCY, async (entry) => {
      const movie = await ask<Movie>(`/movie/${entry.id}`);
      if (!movie || typeof movie.imdb_id !== "string" || !movie.imdb_id.startsWith("tt") || !movie.title) return null;
      return {
        tmdbId: entry.id,
        seeds: entry.seeds,
        director: entry.director,
        gem: entry.gem,
        voteAverage: movie.vote_average ?? 0,
        voteCount: movie.vote_count ?? 0,
        preview: {
          id: movie.imdb_id,
          type: "movie",
          rawType: "movie",
          name: movie.title,
          posterUrl: imageUrl(movie.poster_path, "w342"),
          backgroundUrl: imageUrl(movie.backdrop_path, "w780"),
          description: movie.overview || null,
          releaseYear: Number.parseInt((movie.release_date ?? "").slice(0, 4), 10) || null,
          genres: (movie.genres ?? []).map((genre) => genre.name),
          runtimeMinutes: movie.runtime || null,
          providerIds: [],
        },
      };
    })).filter((candidate) => candidate !== null);

    if (candidates.length === 0 && failures > 0) return json({ error: "recommendations_unavailable" }, 502);
    return json({ candidates });
  };
}

if (import.meta.main) {
  const crypto = createProviderConfigCrypto({
    activeKeyId: Deno.env.get("PROVIDER_CONFIG_ACTIVE_KEY_ID") ?? "",
    encodedKeys: Deno.env.get("PROVIDER_CONFIG_KEYRING") ?? "",
    legacyEncodedKey: Deno.env.get("PROVIDER_CONFIG_KEY"),
  });
  Deno.serve(createResolveRecommendationsHandler({
    supabaseUrl: Deno.env.get("SUPABASE_URL")!,
    anonKey: Deno.env.get("SUPABASE_ANON_KEY")!,
    serviceRole: Deno.env.get("SERVICE_ROLE_JWT") ?? Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
    envTmdbKey: Deno.env.get("TMDB_API_KEY") ?? "",
    decrypt: (userId, providerId, blob) => crypto.decrypt(userId, providerId, blob),
  }));
}
