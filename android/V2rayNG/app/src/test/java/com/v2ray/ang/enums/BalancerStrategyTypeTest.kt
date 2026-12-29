package com.v2ray.ang.enums

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BalancerStrategyTypeTest {

    @Test
    fun `sticky session is selected by its stored index`() {
        // The group editor stores the dropdown index as the strategy value, and
        // Sticky Session is appended as the fifth entry (index 4).
        assertEquals(BalancerStrategyType.STICKY, BalancerStrategyType.from("4"))
    }

    @Test
    fun `sticky session maps to a strategy xray understands`() {
        // xray only knows random/roundrobin/leastping/leastload; Sticky Session is
        // implemented by narrowing the balancer selector to one member, so it must
        // emit one of the core's own strategy names.
        assertEquals("roundRobin", BalancerStrategyType.STICKY.policyGroupType)
    }

    @Test
    fun `existing stored values keep their strategies`() {
        assertEquals(BalancerStrategyType.LEAST_LOAD, BalancerStrategyType.from("1"))
        assertEquals(BalancerStrategyType.RANDOM, BalancerStrategyType.from("2"))
        assertEquals(BalancerStrategyType.ROUND_ROBIN, BalancerStrategyType.from("3"))
        assertEquals(BalancerStrategyType.LEAST_PING, BalancerStrategyType.from("0"))
        assertEquals(BalancerStrategyType.LEAST_PING, BalancerStrategyType.from(null))
        assertEquals(BalancerStrategyType.LEAST_PING, BalancerStrategyType.from("leastPing"))
    }

    @Test
    fun `sticky session health-filters like round robin`() {
        // The pinned member is observatory-probed so a dead pin can fall back to
        // another member instead of taking the whole session down.
        assertTrue(BalancerStrategyType.STICKY.supportsObservatory)
        assertTrue(BalancerStrategyType.STICKY.policyGroupTypeValue.isNotEmpty())
    }
}
