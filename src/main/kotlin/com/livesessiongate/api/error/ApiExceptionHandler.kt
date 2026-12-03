package com.livesessiongate.api.error

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

data class ErrorBody(
    val code: String,
    val message: String,
    val limit: Int? = null,
    val activeCount: Int? = null,
    val reason: String? = null,
)

@RestControllerAdvice
class ApiExceptionHandler {
    @ExceptionHandler(ConcurrentLimitExceededException::class)
    fun handleLimit(ex: ConcurrentLimitExceededException): ResponseEntity<ErrorBody> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(
            ErrorBody(ex.code, ex.message ?: "", limit = ex.limit, activeCount = ex.activeCount),
        )

    @ExceptionHandler(IdempotencyConflictException::class)
    fun handleIdempotencyConflict(ex: IdempotencyConflictException): ResponseEntity<ErrorBody> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(ErrorBody(ex.code, ex.message ?: ""))

    @ExceptionHandler(SessionEvictedException::class)
    fun handleEvicted(ex: SessionEvictedException): ResponseEntity<ErrorBody> =
        ResponseEntity.status(HttpStatus.GONE).body(
            ErrorBody(ex.code, ex.message ?: "", reason = ex.reason),
        )

    @ExceptionHandler(AccountNotFoundException::class, ContentNotFoundException::class, SessionNotFoundException::class)
    fun handleNotFound(ex: ApiException): ResponseEntity<ErrorBody> =
        ResponseEntity.status(HttpStatus.NOT_FOUND).body(ErrorBody(ex.code, ex.message ?: ""))

    @ExceptionHandler(RedisUnavailableException::class)
    fun handleRedis(ex: RedisUnavailableException): ResponseEntity<ErrorBody> =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ErrorBody(ex.code, ex.message ?: ""))

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun handleValidation(ex: MethodArgumentNotValidException): ResponseEntity<ErrorBody> {
        val message = ex.bindingResult.fieldErrors.joinToString(", ") { "${it.field}: ${it.defaultMessage}" }
        return ResponseEntity.badRequest().body(ErrorBody("VALIDATION_ERROR", message))
    }
}
