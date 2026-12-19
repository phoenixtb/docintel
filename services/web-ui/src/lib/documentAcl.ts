/**
 * A document's access list as the upload form builds it and the list shows it.
 * The rule and the wire shape: docs/contracts/document-acl.md. The server checks
 * every upload against the signed identity; this module only keeps the form from
 * offering what the server would refuse.
 */

export type Classification = 'public' | 'internal' | 'confidential' | 'restricted';

export interface DocumentAcl {
  classification: Classification;
  allowedRoles: string[];
  allowedUsers: string[];
}

const ORDER: Classification[] = ['public', 'internal', 'confidential', 'restricted'];

/** Clearance by coarse role, as the identity provider derives it. */
const CLEARANCE: Record<string, Classification> = {
  tenant_user: 'internal',
  tenant_admin: 'confidential',
  platform_admin: 'restricted',
};

const ADMIN_ROLES = ['platform_admin', 'tenant_admin'];

export const DEFAULT_CLASSIFICATION: Classification = 'internal';

export const CLASSIFICATION_LABELS: Record<Classification, string> = {
  public: 'Public',
  internal: 'Internal',
  confidential: 'Confidential',
  restricted: 'Restricted',
};

/** The classifications a role may give a document: those at or below its clearance. */
export function classificationsFor(role: string): Classification[] {
  const clearance = CLEARANCE[role];
  return clearance ? ORDER.slice(0, ORDER.indexOf(clearance) + 1) : [];
}

/** Only an admin can limit a document to admins without shutting themselves out. */
export function canLimitToAdmins(role: string): boolean {
  return ADMIN_ROLES.includes(role);
}

/**
 * The `acl` field of an upload, or null when the choice is the default
 * (internal, open to the tenant): then the field is not sent at all.
 */
export function uploadAcl(classification: Classification, adminsOnly: boolean): DocumentAcl | null {
  if (classification === DEFAULT_CLASSIFICATION && !adminsOnly) return null;
  return { classification, allowedRoles: adminsOnly ? [...ADMIN_ROLES] : [], allowedUsers: [] };
}

/** A short label for a document that is not internal and open; null for one that is. */
export function aclLabel(acl: DocumentAcl | null | undefined): string | null {
  if (!acl) return null;
  const parts: string[] = [];
  if (acl.classification !== DEFAULT_CLASSIFICATION) {
    parts.push(CLASSIFICATION_LABELS[acl.classification] ?? acl.classification);
  }
  const roles = acl.allowedRoles ?? [];
  const users = acl.allowedUsers ?? [];
  if (roles.length > 0 || users.length > 0) {
    const adminsOnly = users.length === 0 && roles.every((role) => ADMIN_ROLES.includes(role));
    parts.push(adminsOnly ? 'Admins only' : 'Limited access');
  }
  return parts.length > 0 ? parts.join(' · ') : null;
}

/** The sentence to show for a refused upload: the server's own when it sent one. */
export function uploadError(status: number, body: unknown): string {
  const error = (body as { error?: { message?: unknown } } | null)?.error;
  const message = typeof error?.message === 'string' ? error.message.trim() : '';
  return message ? `Upload failed: ${message}` : `Upload failed: HTTP ${status}`;
}
