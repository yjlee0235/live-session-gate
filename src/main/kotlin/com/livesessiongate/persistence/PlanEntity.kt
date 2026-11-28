package com.livesessiongate.persistence

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table

@Entity
@Table(name = "plans")
class PlanEntity(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @Column(nullable = false, unique = true)
    val code: String = "",
    @Column(name = "concurrent_limit", nullable = false)
    val concurrentLimit: Int = 1,
    @Column(name = "display_name", nullable = false)
    val displayName: String = "",
)
