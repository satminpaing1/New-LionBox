package com.v2ray.ang.enums

/**
 * Load-balancing strategy types supported by xray balancer.
 *
 * @param policyGroupType The string value written into the xray config JSON.
 * @param policyGroupTypeValue The numeric string stored in [com.v2ray.ang.dto.entities.ProfileItem.policyGroupType].
 * @param requiresBurstObservatory Whether this strategy needs a burstObservatory (leastLoad).
 * @param requiresObservatory Whether this strategy needs an observatory (leastPing).
 * @param supportsObservatory Whether an observatory can health-filter this strategy.
 *
 * STICKY is app-level only: xray has no sticky strategy, so the config builder pins the
 * balancer selector to one member for the whole session and writes [policyGroupType]
 * (`roundRobin`) for that single candidate.
 */
enum class BalancerStrategyType(
    val policyGroupType: String,
    val policyGroupTypeValue: String,
    val requiresBurstObservatory: Boolean = false,
    val requiresObservatory: Boolean = false,
    val supportsObservatory: Boolean = false,
) {
    LEAST_LOAD("leastLoad", "1", requiresBurstObservatory = true),
    RANDOM("random", "2", supportsObservatory = true),
    ROUND_ROBIN("roundRobin", "3", supportsObservatory = true),
    STICKY("roundRobin", "4", supportsObservatory = true),
    LEAST_PING("leastPing", "", requiresObservatory = true); // default / else

    companion object {
        fun from(policyGroupType: String?): BalancerStrategyType =
            entries.firstOrNull { it.policyGroupTypeValue == policyGroupType } ?: LEAST_PING
    }
}
