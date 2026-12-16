package com.docintel.document.filter

/**
 * Which form of the internal token authenticated a request (docs/contracts/internal-auth.md):
 * the gateway form signs request id, tenant and user, so a GATEWAY caller is a user whose JWT the
 * gateway validated and OPA authorised; the service form signs the tenant alone, so a SERVICE
 * caller is another backend acting for that tenant, with no user behind it.
 */
enum class CallerKind { GATEWAY, SERVICE }
