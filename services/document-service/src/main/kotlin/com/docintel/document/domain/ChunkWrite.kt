package com.docintel.document.domain

/** What became of an ingestion run's chunk write. */
sealed interface ChunkWrite {
    data class Saved(val count: Int) : ChunkWrite

    /** The document no longer waits for the run (see [DocumentLifecycle.ownsWrites]); nothing was written. */
    data object Superseded : ChunkWrite
}
