package com.livesessiongate.persistence

import org.springframework.data.jpa.repository.JpaRepository

interface ContentRepository : JpaRepository<ContentEntity, String>
