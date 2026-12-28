// TMDB lookups with the account's own key, shared by functions that ask for
// many titles at once. The key never reaches the client or the logs.

export const TMDB_BASE = "https://api.themoviedb.org/3";
export const TMDB_IMAGE = "https://image.tmdb.org/t/p";

export type FetchImpl = (input: string | URL | Request, init?: RequestInit) => Promise<Response>;

export type Decrypt = (
  userId: string,
  providerId: string,
  blob: string,
) => Promise<{ config: unknown }>;

export type TmdbResult<T> =
  | { ok: true; value: T }
  | { ok: false; status: number; transient: boolean };

export function imageUrl(path: string | null | undefined, width: "w342" | "w780"): string | null {
  return typeof path === "string" && path.startsWith("/") ? `${TMDB_IMAGE}/${width}${path}` : null;
}

export async function tmdbJson<T>(
  fetchImpl: FetchImpl,
  apiKey: string,
  path: string,
  params: Record<string, string> = {},
): Promise<TmdbResult<T>> {
  try {
    const url = new URL(`${TMDB_BASE}${path}`);
    url.searchParams.set("api_key", apiKey);
    for (const [key, value] of Object.entries(params)) url.searchParams.set(key, value);
    const response = await fetchImpl(url.toString(), { headers: { accept: "application/json" } });
    if (!response.ok) {
      await response.body?.cancel();
      return {
        ok: false,
        status: response.status,
        transient: response.status >= 500 || response.status === 429,
      };
    }
    return { ok: true, value: await response.json() as T };
  } catch {
    return { ok: false, status: 0, transient: true };
  }
}

/** The caller's own artwork.tmdb key, else the deployment's key. */
export async function loadTmdbKey({ fetchImpl, supabaseUrl, serviceRole, decrypt, userId, fallback }: {
  fetchImpl: FetchImpl;
  supabaseUrl: string;
  serviceRole: string;
  decrypt: Decrypt;
  userId: string;
  fallback: string;
}): Promise<string> {
  try {
    const response = await fetchImpl(
      `${supabaseUrl}/rest/v1/provider_configs?user_id=eq.${userId}&provider_id=eq.artwork.tmdb`,
      { headers: { apikey: serviceRole, Authorization: `Bearer ${serviceRole}` } },
    );
    if (!response.ok) return fallback;
    const rows = await response.json() as Array<{ encrypted_config?: unknown }>;
    const blob = rows[0]?.encrypted_config;
    if (typeof blob !== "string" || blob.length === 0) return fallback;
    const { config } = await decrypt(userId, "artwork.tmdb", blob);
    const apiKey = (config as { api_key?: unknown } | null)?.api_key;
    return typeof apiKey === "string" && apiKey.length > 0 ? apiKey : fallback;
  } catch {
    return fallback;
  }
}

/** Runs [task] over [items], at most [limit] at a time, keeping their order. */
export async function mapLimited<T, R>(
  items: T[],
  limit: number,
  task: (item: T) => Promise<R>,
): Promise<R[]> {
  const results = new Array<R>(items.length);
  let next = 0;
  const worker = async () => {
    while (next < items.length) {
      const index = next++;
      results[index] = await task(items[index]);
    }
  };
  await Promise.all(Array.from({ length: Math.min(limit, items.length) }, worker));
  return results;
}
