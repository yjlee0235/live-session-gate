package com.livesessiongate.persistence

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table

@Entity
@Table(name = "accounts")
class AccountEntity(
    @Id
    val id: String = "",
    @ManyToOne(optional = false, fetch = FetchType.EAGER)
    @JoinColumn(name = "plan_id")
    val plan: PlanEntity = PlanEntity(),
    @Column(name = "display_name", nullable = false)
    val displayName: String = "",
)
