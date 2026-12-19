package com.docintel.document.sse

import com.docintel.document.config.StatusStreamProperties
import com.docintel.document.domain.AclSubject
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Holds active SSE connections keyed by tenantId.
 *
 * Listens for [DocumentStatusEvent] (fired by [DocumentService] at every lifecycle
 * transition) and broadcasts to all emitters registered for that tenant.
 *
 * Event ID: monotonically increasing sequence so the browser's Last-Event-ID header
 * works on reconnect.  Server-side replay is not implemented; instead the SSE endpoint
 * sends a full in-flight snapshot on every (re)connect, making replay unnecessary.
 *
 * reconnectTime (retry:) is sent with every event so the browser knows to wait 3s
 * before reconnecting if the connection drops.  No per-connection scheduled task
 * is used — the single shared @EventListener handles all tenants.
 *
 * A connection is filtered by the identity it was opened with, so none is served longer than
 * [StatusStreamProperties.maxAge]: the heartbeat ends it, the client reconnects with its
 * current token and gets a new snapshot.
 */
@Component
class SseEmitterRegistry(
    private val clock: Clock,
    private val properties: StatusStreamProperties,
) {

    private val logger = LoggerFactory.getLogger(SseEmitterRegistry::class.java)
    private val emitters = ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>>()

    /** Who listens on an emitter: a status event goes only to those its document's ACL permits. */
    private val readers = ConcurrentHashMap<SseEmitter, AclSubject>()
    private val openedAt = ConcurrentHashMap<SseEmitter, Instant>()
    private val eventSequence = AtomicLong(0)

    fun register(tenantId: String, reader: AclSubject): SseEmitter {
        val emitter = SseEmitter(Long.MAX_VALUE)
        readers[emitter] = reader
        openedAt[emitter] = clock.instant()
        emitters.getOrPut(tenantId) { CopyOnWriteArrayList() }.add(emitter)

        val cleanup = Runnable { remove(tenantId, emitter) }
        emitter.onCompletion(cleanup)
        emitter.onTimeout(cleanup)
        emitter.onError { cleanup.run() }

        logger.debug("SSE client registered for tenant={}", tenantId)
        return emitter
    }

    /**
     * Send a pre-built snapshot event (current_state) directly to a specific emitter.
     * Called by the controller immediately after [register] to give the new client the
     * current in-flight document list before live events start flowing.
     */
    fun sendSnapshot(emitter: SseEmitter, payloads: List<Map<String, Any?>>) {
        payloads.forEach { payload ->
            try {
                emitter.send(
                    SseEmitter.event()
                        .id(eventSequence.incrementAndGet().toString())
                        .name("current_state")
                        .reconnectTime(3000)
                        .data(payload)
                )
            } catch (_: Exception) { /* emitter already gone */ }
        }
    }

    @EventListener
    fun onDocumentStatusEvent(event: DocumentStatusEvent) {
        val list = emitters[event.tenantId] ?: return
        val eventId = eventSequence.incrementAndGet().toString()
        val payload = buildMap<String, Any?> {
            put("documentId",   event.documentId)
            put("status",       event.status)
            put("stage",        event.stage)
            put("filename",     event.filename)
            put("chunkCount",   event.chunkCount)
            put("errorMessage", event.errorMessage)
            event.progress?.let {
                put("progress", mapOf(
                    "currentPage"  to it.currentPage,
                    "totalPages"   to it.totalPages,
                    "currentStage" to it.currentStage,
                ))
            }
        }
        val dead = mutableListOf<SseEmitter>()
        for (emitter in list) {
            val reader = readers[emitter]
            if (reader == null || event.acl?.permits(reader) != true) continue
            try {
                emitter.send(
                    SseEmitter.event()
                        .id(eventId)
                        .name("document_status")
                        .reconnectTime(3000)
                        .data(payload)
                )
            } catch (_: Exception) {
                dead += emitter
            }
        }
        list.removeAll(dead)
        dead.forEach(::forget)
    }

    /**
     * Idle mobile/corporate proxies drop silent SSE connections — document events
     * can go minutes between status transitions, so send a comment-only ": keepalive"
     * line (no `data:`, ignored by EventSource/fetch-stream parsers) on every
     * connection roughly every 20s. See docs/api/sse-contracts.md.
     *
     * The same pass ends the connections that have reached their maximum age.
     */
    @Scheduled(fixedRate = 20_000L, initialDelay = 20_000L)
    fun sendHeartbeat() {
        val oldest = clock.instant().minus(properties.maxAge)
        for ((_, list) in emitters) {
            val dead = mutableListOf<SseEmitter>()
            for (emitter in list) {
                if (openedAt[emitter]?.isAfter(oldest) != true) {
                    dead += emitter
                    runCatching { emitter.complete() }
                    continue
                }
                try {
                    emitter.send(SseEmitter.event().comment("keepalive"))
                } catch (_: Exception) {
                    dead += emitter
                }
            }
            if (dead.isNotEmpty()) {
                list.removeAll(dead)
                dead.forEach(::forget)
            }
        }
    }

    private fun remove(tenantId: String, emitter: SseEmitter) {
        emitters[tenantId]?.remove(emitter)
        forget(emitter)
        logger.debug("SSE client removed for tenant={}", tenantId)
    }

    private fun forget(emitter: SseEmitter) {
        readers.remove(emitter)
        openedAt.remove(emitter)
    }
}
