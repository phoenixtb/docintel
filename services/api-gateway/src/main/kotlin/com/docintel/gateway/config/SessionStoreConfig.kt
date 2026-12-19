package com.docintel.gateway.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.connection.RedisPassword
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.ReactiveRedisTemplate
import org.springframework.data.redis.serializer.JdkSerializationRedisSerializer
import org.springframework.data.redis.serializer.RedisSerializationContext
import org.springframework.data.redis.serializer.StringRedisSerializer
import org.springframework.session.data.redis.ReactiveRedisSessionRepository
import org.springframework.session.web.server.session.SpringSessionWebSessionStore
import org.springframework.web.server.session.DefaultWebSessionManager
import org.springframework.web.server.session.WebSessionIdResolver
import org.springframework.web.server.session.WebSessionManager

/**
 * Where browser sessions are stored: a Redis of the gateway's own (ADR-0011), not the one the
 * gateway shares with the backends for rate limits and quotas.
 *
 * A session holds a user's refresh token, and its values are Java-serialised, so whoever can
 * write to the store can hand the gateway bytes to deserialise. Both are reasons the store is
 * reachable with a credential only the gateway has.
 *
 * The wiring is explicit because Boot's session auto-configuration takes the application's
 * one Redis connection. The connection here is deliberately not a `RedisConnectionFactory`
 * bean: Boot would then stop configuring the shared one.
 */
@Configuration
class SessionStoreConfig {

    @Bean(destroyMethod = "close")
    fun sessionStoreConnection(session: SessionProperties) = SessionStoreConnection(session.store)

    @Bean
    fun sessionRepository(
        connection: SessionStoreConnection,
        session: SessionProperties,
    ): ReactiveRedisSessionRepository {
        val keys = StringRedisSerializer()
        val values = JdkSerializationRedisSerializer(javaClass.classLoader)
        val context = RedisSerializationContext.newSerializationContext<String, Any>(keys)
            .value(values).hashKey(keys).hashValue(values).build()
        return ReactiveRedisSessionRepository(ReactiveRedisTemplate(connection.factory, context)).apply {
            setRedisKeyNamespace(KEY_NAMESPACE)
            // Sessions begin at the start of a sign-in; SignedIn gives them their full lifetime.
            setDefaultMaxInactiveInterval(session.loginTimeout)
        }
    }

    /** Replaces WebFlux's in-memory session manager (bean name fixed by WebFlux). */
    @Bean
    fun webSessionManager(
        repository: ReactiveRedisSessionRepository,
        idResolver: WebSessionIdResolver,
    ): WebSessionManager = DefaultWebSessionManager().apply {
        sessionStore = SpringSessionWebSessionStore(repository)
        sessionIdResolver = idResolver
    }

    companion object {
        const val KEY_NAMESPACE = "docintel:gateway:session"
    }
}

/** The connection to the session store; started with the context, closed with it. */
class SessionStoreConnection(store: SessionProperties.Store) : AutoCloseable {

    val factory: LettuceConnectionFactory = LettuceConnectionFactory(
        RedisStandaloneConfiguration(store.host, store.port).apply { password = RedisPassword.of(store.password) },
        LettuceClientConfiguration.builder().commandTimeout(store.commandTimeout).build(),
    ).apply { afterPropertiesSet() }

    override fun close() = factory.destroy()
}
