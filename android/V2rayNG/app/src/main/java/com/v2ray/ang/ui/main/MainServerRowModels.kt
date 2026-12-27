package com.v2ray.ang.ui.main

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.ServersCache

internal data class ServerRowUiModel(
    val guid: String,
    val profile: ProfileItem,
    val remarks: String,
    val statistics: String,
    val typeDescription: String,
    val testDelayMillis: Long,
    val subscriptionBadge: String,
)

internal data class ServerGroupUiState(
    val servers: List<ServersCache> = emptyList(),
    val rows: List<ServerRowUiModel> = emptyList(),
    val loaded: Boolean = false,
)

internal fun buildServerRowUiModel(
    server: ServersCache,
    subscriptionRemarks: String,
): ServerRowUiModel {
    val profile = server.profile
    return ServerRowUiModel(
        guid = server.guid,
        profile = profile,
        remarks = maskServerAddress(profile.remarks, profile.server),
        statistics = maskedServerEndpoint(profile.server, profile.serverPort),
        typeDescription = serverProtocolDescription(profile),
        testDelayMillis = server.testDelayMillis,
        subscriptionBadge = subscriptionRemarks.firstOrNull()?.toString().orEmpty(),
    )
}

internal fun dashboardProtocol(profile: ProfileItem?): String = profile?.configType?.name ?: "—"

private fun serverProtocolDescription(profile: ProfileItem): String = profile.configType.name

internal fun maskServerAddress(text: String, address: String?): String =
    if (address.isNullOrBlank()) text else text.replace(address, "******", ignoreCase = true)

/**
 * Endpoint shown on the server card: the first few characters of the address stay visible,
 * the middle stays hidden, and the port is always readable — `192.****:443`.
 */
internal fun maskedServerEndpoint(address: String?, port: String?): String {
    val head = address?.trim()?.take(4).orEmpty()
    val portPart = port?.trim()?.takeIf { it.isNotEmpty() }?.let { ":$it" }.orEmpty()
    if (head.isEmpty() && portPart.isEmpty()) return "******"
    return "$head****$portPart"
}
