package com.livesessiongate.session

/**
 * Lettuce/Jedis 가 Lua 배열을 바이트·문자열 혼합으로 돌려줄 수 있어 문자열로 정규화한다.
 */
internal fun luaStrings(raw: List<*>?): List<String> =
    raw.orEmpty().map { value ->
        when (value) {
            null -> ""
            is ByteArray -> value.toString(Charsets.UTF_8)
            else -> value.toString()
        }
    }
