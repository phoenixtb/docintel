package com.docintel.gateway.logging

import com.docintel.gateway.filter.RequestCorrelationFilter
import io.micrometer.context.ContextRegistry
import org.slf4j.MDC
import org.springframework.context.annotation.Configuration
import org.springframework.web.server.ServerWebExchange

/**
 * The ids every gateway log line carries (docs/contracts/log-fields.md), and how they get there.
 *
 * A reactive request has no thread of its own, so a value put in the MDC by a filter is gone,
 * or belongs to another request, by the time a later operator logs. The ids are written to the
 * Reactor context instead (`contextWrite`), and with `spring.reactor.context-propagation: auto`
 * Reactor copies every context key that has an accessor registered here into the MDC around
 * each operator, and clears it afterwards.
 *
 * The context reaches what is subscribed *inside* the filter that wrote it. Code that runs
 * outside the filter chain (a `WebExceptionHandler`) does not see it and uses [withRequestId].
 */
object LogContext {
    const val REQUEST_ID = "requestId"
    const val TENANT_ID = "tenantId"
    const val USER_ID = "userId"

    val KEYS = listOf(REQUEST_ID, TENANT_ID, USER_ID)

    /** Idempotent: registering a key again replaces its accessor. */
    fun register() {
        val registry = ContextRegistry.getInstance()
        KEYS.forEach { key ->
            registry.registerThreadLocalAccessor(
                key,
                { MDC.get(key) },
                { value: String -> MDC.put(key, value) },
                { MDC.remove(key) },
            )
        }
    }

    /** Runs [block] with the exchange's request id in the MDC, for code outside the filter chain. */
    inline fun <T> withRequestId(exchange: ServerWebExchange, block: () -> T): T {
        val requestId = exchange.getAttribute<String>(RequestCorrelationFilter.REQUEST_ID_ATTRIBUTE)
            ?: return block()
        return MDC.putCloseable(REQUEST_ID, requestId).use { block() }
    }
}

@Configuration(proxyBeanMethods = false)
class LogContextConfig {
    init {
        LogContext.register()
    }
}
