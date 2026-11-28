package com.livesessiongate.persistence

import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.domain.ContentType
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

@Entity
@Table(name = "contents")
class ContentEntity(
    @Id
    val id: String = "",
    @Column(nullable = false)
    val title: String = "",
    @Enumerated(EnumType.STRING)
    @Column(name = "content_type", nullable = false)
    val contentType: ContentType = ContentType.VOD,
    @Column(name = "manifest_url", nullable = false)
    val manifestUrl: String = "",
    @Column(name = "live_start_at")
    val liveStartAt: Instant? = null,
) {
    fun toMetadata() = ContentMetadata(
        contentId = id,
        title = title,
        contentType = contentType,
        manifestUrl = manifestUrl,
        liveStartAt = liveStartAt,
    )
}
