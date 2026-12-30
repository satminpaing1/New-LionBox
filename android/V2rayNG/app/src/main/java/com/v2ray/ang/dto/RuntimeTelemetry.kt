package com.v2ray.ang.dto

import java.io.Serializable

data class RuntimeTelemetry(
    val uptimeSeconds: Long = 0,
    val downloadBytesPerSecond: Long = 0,
    val uploadBytesPerSecond: Long = 0,
    val transport: String = "unknown",
    val ipAddress: String? = null,
    val countryCode: String? = null,
    val countryName: String? = null,
    val ipLookupState: String = "loading",
    /** True while the Extra security (Psiphon) chain carries this session's TCP traffic. */
    val extraSecurityActive: Boolean = false,
    /** The selected server's own exit (looked up through the server, bypassing Psiphon). */
    val keyIpAddress: String? = null,
    val keyCountryCode: String? = null,
    val keyCountryName: String? = null,
    val keyIpLookupState: String = "none",
) : Serializable
