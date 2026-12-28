import type { components } from "./generated";
export type Model = components["schemas"];
export const segment = encodeURIComponent;
export const base = (id: string) => `/api/v1/contests/${segment(id)}`;

export class HttpError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
  }
}
export async function request<T>(
  url: string,
  init: RequestInit = {},
): Promise<T> {
  const timeout = AbortSignal.timeout(12000);
  const response = await fetch(url, {
    ...init,
    signal: init.signal ? AbortSignal.any([init.signal, timeout]) : timeout,
  });
  if (!response.ok) {
    const error = await response.json().catch(() => null);
    throw new HttpError(
      response.status,
      error?.message ?? `HTTP ${response.status}`,
    );
  }
  return response.json();
}
