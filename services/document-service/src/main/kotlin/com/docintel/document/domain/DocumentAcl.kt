package com.docintel.document.domain

/**
 * How sensitive a document is, lowest first. A reader needs a clearance at or above it.
 * [wire] is the form used in the API, in events and on the chunks.
 */
enum class Classification(val wire: String) {
    PUBLIC("public"),
    INTERNAL("internal"),
    CONFIDENTIAL("confidential"),
    RESTRICTED("restricted");

    fun coveredBy(clearance: Classification): Boolean = clearance.ordinal >= ordinal

    companion object {
        fun ofWire(value: String?): Classification? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * Who may read a document, beyond belonging to its tenant.
 *
 * A reader needs a clearance covering [classification]. If [allowedRoles] and [allowedUsers]
 * are both empty every tenant member with that clearance may read; otherwise the reader's role
 * must be listed or the reader must be named. The lists are kept sorted and without duplicates
 * so two ACLs meaning the same thing are equal.
 */
data class DocumentAcl(
    val classification: Classification,
    val allowedRoles: List<String>,
    val allowedUsers: List<String>,
) {
    val restrictsReaders: Boolean get() = allowedRoles.isNotEmpty() || allowedUsers.isNotEmpty()

    fun permits(reader: AclSubject): Boolean {
        val clearance = reader.clearance ?: return false
        if (!classification.coveredBy(clearance)) return false
        if (!restrictsReaders) return true
        return (!reader.role.isNullOrEmpty() && reader.role in allowedRoles) ||
            (!reader.userId.isNullOrEmpty() && reader.userId in allowedUsers)
    }

    companion object {
        /** What a document gets when the upload says nothing: every tenant member may read. */
        val DEFAULT = DocumentAcl(Classification.INTERNAL, emptyList(), emptyList())

        /** The roles an identity can carry; a role nobody can hold would lock the document. */
        val KNOWN_ROLES = setOf("tenant_user", "tenant_admin", "platform_admin")

        const val MAX_ALLOWED_USERS = 50

        /** A user id as the identity provider issues it; bounded so it is safe in a filter. */
        private val USER_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

        /**
         * The ACL an uploader asks for, checked against who the uploader is.
         *
         * The order matters to what a caller learns: shape first (400), then whether the
         * caller is a user at all, then clearance (403), then whether the uploader would be
         * shut out of the document they are uploading (400).
         */
        fun requested(
            classification: String?,
            allowedRoles: List<String?>?,
            allowedUsers: List<String?>?,
            uploader: AclSubject,
        ): AclDecision {
            // JSON can put a null inside a list whatever the declared element type says.
            if (allowedRoles.orEmpty().any { it == null } || allowedUsers.orEmpty().any { it == null }) {
                return AclDecision.Refused(AclRefusal.INVALID, "allowedRoles and allowedUsers hold names, not null")
            }
            val level = if (classification == null) Classification.INTERNAL else
                Classification.ofWire(classification)
                    ?: return AclDecision.Refused(
                        AclRefusal.INVALID,
                        "classification must be one of ${Classification.entries.joinToString { it.wire }}",
                    )
            val roles = allowedRoles.orEmpty().filterNotNull().distinct().sorted()
            val unknown = roles.filterNot { it in KNOWN_ROLES }
            if (unknown.isNotEmpty()) {
                return AclDecision.Refused(
                    AclRefusal.INVALID, "allowedRoles may only name ${KNOWN_ROLES.sorted().joinToString()}"
                )
            }
            val users = allowedUsers.orEmpty().filterNotNull().distinct().sorted()
            if (users.size > MAX_ALLOWED_USERS) {
                return AclDecision.Refused(AclRefusal.INVALID, "allowedUsers may name at most $MAX_ALLOWED_USERS users")
            }
            if (users.any { !USER_ID.matches(it) }) {
                return AclDecision.Refused(AclRefusal.INVALID, "allowedUsers holds a value that is not a user id")
            }
            val acl = DocumentAcl(level, roles, users)

            val clearance = uploader.clearance
                ?: return AclDecision.Refused(
                    AclRefusal.REQUIRES_USER, "Only a signed-in user may set a document's access."
                )
            if (!level.coveredBy(clearance)) {
                return AclDecision.Refused(
                    AclRefusal.ABOVE_CLEARANCE,
                    "A document cannot be classified above the uploader's clearance (${clearance.wire}).",
                )
            }
            if (!acl.permits(uploader)) {
                return AclDecision.Refused(
                    AclRefusal.EXCLUDES_UPLOADER,
                    "The uploader's role or user id must be among those allowed to read the document.",
                )
            }
            return AclDecision.Granted(acl)
        }
    }
}

/** The part of a caller's signed identity an ACL is checked against. A service caller has none. */
data class AclSubject(val role: String?, val clearance: Classification?, val userId: String?) {
    /** The classifications at or below the clearance, in wire form; none without a clearance. */
    val readableClassifications: List<String>
        get() = clearance?.let { top -> Classification.entries.filter { it.coveredBy(top) }.map { it.wire } }.orEmpty()
}

enum class AclRefusal { INVALID, REQUIRES_USER, ABOVE_CLEARANCE, EXCLUDES_UPLOADER }

sealed interface AclDecision {
    data class Granted(val acl: DocumentAcl) : AclDecision
    data class Refused(val reason: AclRefusal, val message: String) : AclDecision
}
