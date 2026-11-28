package com.livesessiongate.session

object RedisKeys {
    const val SESSION_PREFIX = "csl:session:"
    const val USER_PREFIX = "csl:user:"
    const val SLOTS_SUFFIX = ":slots"
    const val DEVICES_SUFFIX = ":devices"

    fun slots(userId: String) = "$USER_PREFIX$userId$SLOTS_SUFFIX"
    fun devices(userId: String) = "$USER_PREFIX$userId$DEVICES_SUFFIX"
    fun session(sessionId: String) = "$SESSION_PREFIX$sessionId"
    fun idempotency(userId: String, key: String) = "csl:idem:$userId:$key"
    fun content(contentId: String) = "csl:content:$contentId"
}
