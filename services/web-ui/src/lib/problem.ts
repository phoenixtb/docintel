/**
 * What the UI reads of an error response: every DocIntel service and the gateway answer an
 * error with an RFC 9457 problem document (application/problem+json).
 */
export interface Problem {
  /** Stable, upper snake case; the only member to branch on. */
  code: string | null;
  /** The server's sentence for a person; may change. */
  detail: string | null;
}

/** The problem in a parsed response body; both members are null for any other body. */
export function problemOf(body: unknown): Problem {
  const members = (typeof body === 'object' && body !== null ? body : {}) as Record<string, unknown>;
  const text = (value: unknown) => (typeof value === 'string' && value.trim() ? value.trim() : null);
  return { code: text(members.code), detail: text(members.detail) };
}
