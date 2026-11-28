package com.livesessiongate.content

import com.livesessiongate.api.error.ContentNotFoundException
import com.livesessiongate.config.AppProperties
import com.livesessiongate.domain.ContentMetadata
import com.livesessiongate.metrics.AppMetrics
import com.livesessiongate.persistence.ContentRepository
import org.springframework.stereotype.Service

@Service
class ContentMetadataService(
    private val contents: ContentRepository,
    private val cache: LayeredContentCache,
    private val props: AppProperties,
    private val metrics: AppMetrics,
) {
    fun get(contentId: String): ContentMetadata = cache.getOrLoad(contentId, loader(contentId))

    fun prewarm(contentId: String): ContentMetadata = cache.prewarm(contentId, loader(contentId))

    fun invalidate(contentId: String) = cache.invalidate(contentId)

    fun invalidateAll() = cache.invalidateAll()

    private fun loader(contentId: String): () -> ContentMetadata = {
        val delay = props.cache.dbQueryDelay
        if (!delay.isZero && !delay.isNegative) {
            Thread.sleep(delay.toMillis())
        }
        metrics.recordDbQuery()
        contents.findById(contentId)
            .map { it.toMetadata() }
            .orElseThrow { ContentNotFoundException(contentId) }
    }
}
