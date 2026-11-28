package com.livesessiongate.api

import com.livesessiongate.api.dto.CreateSessionRequest
import com.livesessiongate.api.dto.CreateSessionResponse
import com.livesessiongate.api.dto.HeartbeatRequest
import com.livesessiongate.api.dto.HeartbeatResponse
import com.livesessiongate.session.SessionService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/v1/sessions")
class SessionController(
    private val sessions: SessionService,
) {
    @PostMapping
    fun create(
        @Valid @RequestBody request: CreateSessionRequest,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
    ): ResponseEntity<CreateSessionResponse> {
        val body = sessions.create(request, idempotencyKey)
        val status = if (body.reused) HttpStatus.OK else HttpStatus.CREATED
        return ResponseEntity.status(status).body(body)
    }

    @PostMapping("/{sessionId}/heartbeat")
    fun heartbeat(
        @PathVariable sessionId: String,
        @RequestBody(required = false) request: HeartbeatRequest?,
    ): HeartbeatResponse = sessions.heartbeat(sessionId, request)

    @DeleteMapping("/{sessionId}")
    fun release(@PathVariable sessionId: String): ResponseEntity<Void> {
        sessions.release(sessionId)
        return ResponseEntity.noContent().build()
    }
}
