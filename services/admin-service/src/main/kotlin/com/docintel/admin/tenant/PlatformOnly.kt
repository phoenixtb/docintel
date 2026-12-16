package com.docintel.admin.tenant

/**
 * Marks a handler that acts on the whole platform rather than on one tenant. It runs only if
 * [com.docintel.admin.domain.PlatformAccessPolicy] allows the caller ([PlatformOnlyInterceptor]);
 * otherwise the request is refused with 403 PLATFORM_ADMIN_REQUIRED before the body is read.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class PlatformOnly
