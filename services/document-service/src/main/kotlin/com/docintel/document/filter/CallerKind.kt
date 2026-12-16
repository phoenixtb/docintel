package com.docintel.document.filter

/**
 * How a request was authenticated (docs/contracts/internal-auth.md): a GATEWAY caller carried an
 * identity token signed by the gateway, so it is a user whose access token the gateway validated
 * and OPA authorised; a SERVICE caller carried the service token, which signs the tenant alone,
 * so it is another backend acting for that tenant, with no user and no role behind it.
 */
enum class CallerKind { GATEWAY, SERVICE }
