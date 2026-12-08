package com.markcraft.core.common.di

import javax.inject.Qualifier

/**
 * Shared coroutine qualifiers placed in :core:common (SSOT) so any core or feature module
 * can inject dispatchers and the application scope without depending on :app.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class IoDispatcher

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DefaultDispatcher
