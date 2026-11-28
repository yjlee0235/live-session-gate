package com.livesessiongate.domain

import java.time.Instant

data class ContentMetadata(
    val contentId: String,
    val title: String,
    val contentType: ContentType,
    val manifestUrl: String,
    val liveStartAt: Instant?,
)
