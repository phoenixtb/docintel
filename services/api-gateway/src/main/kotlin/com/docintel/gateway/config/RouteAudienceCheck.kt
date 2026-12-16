package com.docintel.gateway.config

import com.docintel.gateway.filter.InternalIdentityFilter
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.cloud.gateway.config.GatewayProperties
import org.springframework.stereotype.Component

/**
 * Refuses to start when a configured route does not name the backend it forwards to.
 *
 * [InternalIdentityFilter] signs the identity token for `metadata.audience`; a route without a
 * known audience could only fail at request time, on the first user who hits it.
 */
@Component
class RouteAudienceCheck(private val gateway: GatewayProperties) : SmartInitializingSingleton {

    override fun afterSingletonsInstantiated() {
        val unnamed = gateway.routes
            .filter { it.metadata[InternalIdentityFilter.AUDIENCE_METADATA_KEY] !in InternalIdentityFilter.AUDIENCES }
            .map { it.id }
        check(unnamed.isEmpty()) {
            "Routes without a known metadata.audience (${InternalIdentityFilter.AUDIENCES.sorted()}): $unnamed"
        }
    }
}
