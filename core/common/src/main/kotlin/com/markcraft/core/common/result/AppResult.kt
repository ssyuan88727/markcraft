package com.markcraft.core.common.result

/**
 * Unified result wrapper across all domain, repository, media, and batch boundaries.
 */
sealed interface AppResult<out T> {
    data class Success<T>(val data: T) : AppResult<T>
    data class Failure(val error: AppError) : AppResult<Nothing>

    val isSuccess: Boolean get() = this is Success
    val isFailure: Boolean get() = this is Failure

    fun getOrNull(): T? = (this as? Success)?.data
    fun errorOrNull(): AppError? = (this as? Failure)?.error
}

/**
 * Structured domain error hierarchy for predictable handling and user-facing reporting.
 */
sealed interface AppError {
    val code: String
    val message: String
    val cause: Throwable? get() = null

    data class InvalidInput(
        override val message: String,
        val field: String? = null,
        override val code: String = "INVALID_INPUT",
    ) : AppError

    data class IoError(
        override val message: String,
        override val cause: Throwable? = null,
        override val code: String = "IO_ERROR",
    ) : AppError

    data class DecodeError(
        override val message: String,
        override val cause: Throwable? = null,
        override val code: String = "DECODE_ERROR",
    ) : AppError

    data class PermissionDenied(
        override val message: String,
        override val code: String = "PERMISSION_DENIED",
    ) : AppError

    data class DiskFull(
        override val message: String,
        override val cause: Throwable? = null,
        override val code: String = "DISK_FULL",
    ) : AppError

    data class OutOfMemory(
        override val message: String,
        override val cause: Throwable? = null,
        override val code: String = "OUT_OF_MEMORY",
    ) : AppError

    data class QueueBusy(
        override val message: String = "目前已有批次任務正在背景執行中",
        override val code: String = "QUEUE_BUSY",
    ) : AppError

    data class NotFound(
        override val message: String,
        override val code: String = "NOT_FOUND",
    ) : AppError

    data class Cancelled(
        override val message: String = "任務已取消",
        override val code: String = "CANCELLED",
    ) : AppError

    data class NetworkError(
        override val message: String,
        override val cause: Throwable? = null,
        override val code: String = "NETWORK_ERROR",
    ) : AppError

    data class DesktopOffline(
        override val message: String,
        override val code: String = "DESKTOP_OFFLINE",
    ) : AppError

    data class Unknown(
        override val message: String,
        override val cause: Throwable? = null,
        override val code: String = "UNKNOWN",
    ) : AppError
}

inline fun <T, R> AppResult<T>.map(transform: (T) -> R): AppResult<R> = when (this) {
    is AppResult.Success -> AppResult.Success(transform(data))
    is AppResult.Failure -> this
}

inline fun <T, R> AppResult<T>.flatMap(transform: (T) -> AppResult<R>): AppResult<R> = when (this) {
    is AppResult.Success -> transform(data)
    is AppResult.Failure -> this
}

inline fun <T> AppResult<T>.onSuccess(action: (T) -> Unit): AppResult<T> {
    if (this is AppResult.Success) action(data)
    return this
}

inline fun <T> AppResult<T>.onFailure(action: (AppError) -> Unit): AppResult<T> {
    if (this is AppResult.Failure) action(error)
    return this
}
