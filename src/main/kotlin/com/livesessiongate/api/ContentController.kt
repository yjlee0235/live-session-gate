package com.livesessiongate.api

import com.livesessiongate.content.ContentMetadataService
import com.livesessiongate.domain.ContentMetadata
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/v1/contents")
class ContentController(
    private val contents: ContentMetadataService,
) {
    @GetMapping("/{contentId}")
    fun get(@PathVariable contentId: String): ContentMetadata = contents.get(contentId)
}
