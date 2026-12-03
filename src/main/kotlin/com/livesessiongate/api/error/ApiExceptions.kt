package com.livesessiongate.api.error

open class ApiException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class ConcurrentLimitExceededException(
    val limit: Int,
    val activeCount: Int,
) : ApiException(
    code = "CONCURRENT_LIMIT_EXCEEDED",
    message = "동시시청 한도를 초과했습니다. (한도 $limit, 활성 ${activeCount})",
)

class AccountNotFoundException(userId: String) :
    ApiException("ACCOUNT_NOT_FOUND", "계정을 찾을 수 없습니다: $userId")

class ContentNotFoundException(contentId: String) :
    ApiException("CONTENT_NOT_FOUND", "콘텐츠를 찾을 수 없습니다: $contentId")

class SessionNotFoundException(sessionId: String) :
    ApiException("SESSION_NOT_FOUND", "세션을 찾을 수 없습니다: $sessionId")

class SessionEvictedException(
    sessionId: String,
    val reason: String,
) : ApiException(
    code = "SESSION_EVICTED",
    message = "세션이 강제 종료되어 같은 sessionId로 이어갈 수 없습니다: $sessionId",
)

class IdempotencyConflictException : ApiException(
    code = "IDEMPOTENCY_KEY_CONFLICT",
    message = "같은 Idempotency-Key를 다른 콘텐츠나 기기 요청에 사용할 수 없습니다.",
)

class RedisUnavailableException(cause: Throwable? = null) : ApiException(
    code = "REDIS_UNAVAILABLE",
    message = "세션 저장소에 연결할 수 없어 신규 발급을 거절했습니다 (fail-closed).",
    cause = cause,
)
