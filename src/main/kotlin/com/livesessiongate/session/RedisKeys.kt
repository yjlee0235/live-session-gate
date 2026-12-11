package com.livesessiongate.session

object RedisKeys {
    /** 인스턴스 간 L1 무효화. 수신자는 자기 Caffeine만 지운다. */
    const val CACHE_INVALIDATE_CHANNEL = "csl:cache:invalidate"

    /** 밀려난 세션 알림. 유실되어도 tombstone과 다음 heartbeat가 보정한다. */
    const val SESSION_EVICTED_CHANNEL = "csl:session:evicted"

    const val EVICTED_REASON = "EVICTED_LRU"

    fun slots(userId: String) = "csl:user:{u:$userId}:slots"

    fun devices(userId: String) = "csl:user:{u:$userId}:devices"

    fun activity(userId: String) = "csl:user:{u:$userId}:activity"

    /** 세션 메타. 사용자 키와 같은 hash tag라 한 Lua에서 같이 다룰 수 있다. */
    fun session(userId: String, sessionId: String) = "csl:user:{u:$userId}:session:$sessionId"

    fun tombstone(userId: String, sessionId: String) = "csl:user:{u:$userId}:evicted:$sessionId"

    /**
     * sessionId → userId. 사용자 슬롯과 슬롯이 다를 수 있으므로 Lua 안에서 읽거나 쓰지 않는다.
     */
    fun sidIndex(sessionId: String) = "csl:sid:$sessionId"

    /**
     * sessionId만으로 heartbeat가 퇴출을 찾는다. 사용자 hash tag와 슬롯이 다를 수 있어 Lua 밖에 둔다.
     */
    fun evictedLookup(sessionId: String) = "csl:evicted:{$sessionId}"

    fun idempotency(userId: String, key: String) = "csl:idem:{$userId}:$key"

    fun content(contentId: String) = "csl:content:$contentId"
}
