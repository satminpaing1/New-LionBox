package com.v2ray.ang.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.v2ray.ang.R
import com.v2ray.ang.core.countryFlag
import com.v2ray.ang.extension.toSpeedString
import com.v2ray.ang.ui.compose.GlassCard
import com.v2ray.ang.ui.compose.GlassTints
import com.v2ray.ang.ui.compose.glassTextLabel
import com.v2ray.ang.ui.compose.glassTextPrimary
import com.v2ray.ang.ui.compose.glassTextSecondary

@Composable
internal fun RuntimeStats(ui: MainUiState) {
    val stats = ui.runtime
    val unavailable = stringResource(R.string.runtime_unavailable)
    GlassCard(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        tint = GlassTints.mist,
        tintAlpha = 0.65f
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.runtime_exit_ip_label), fontSize = 14.sp, color = glassTextLabel())
            when {
                !ui.isRunning -> Text(unavailable, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = glassTextPrimary())
                stats == null -> Text(stringResource(R.string.runtime_ip_loading), fontSize = 14.sp, color = glassTextSecondary())
                stats.extraSecurityActive -> {
                    // Extra security: the selected server's own exit on top, then the
                    // Psiphon exit underneath, with a downward arrow between them.
                    ExitEndpointBlock(stats.keyIpLookupState, stats.keyIpAddress, stats.keyCountryCode, stats.keyCountryName, unavailable)
                    Text(
                        "\u2193",
                        modifier = Modifier.fillMaxWidth(),
                        fontSize = 18.sp,
                        color = glassTextSecondary(),
                        textAlign = TextAlign.Center
                    )
                    ExitEndpointBlock(stats.ipLookupState, stats.ipAddress, stats.countryCode, stats.countryName, unavailable)
                }
                stats.ipLookupState == "loading" -> Text(stringResource(R.string.runtime_ip_loading), fontSize = 14.sp, color = glassTextSecondary())
                stats.ipLookupState != "ready" -> Text(stringResource(R.string.runtime_ip_error), fontSize = 14.sp, color = glassTextSecondary())
                else -> ExitEndpointBlock(stats.ipLookupState, stats.ipAddress, stats.countryCode, stats.countryName, unavailable)
            }
        }
    }
}

@Composable
private fun ExitEndpointBlock(
    state: String,
    ipAddress: String?,
    countryCode: String?,
    countryName: String?,
    unavailable: String,
) {
    when {
        state == "loading" -> Text(stringResource(R.string.runtime_ip_loading), fontSize = 14.sp, color = glassTextSecondary())
        state != "ready" || ipAddress.isNullOrBlank() -> Text(stringResource(R.string.runtime_ip_error), fontSize = 14.sp, color = glassTextSecondary())
        else -> {
            val country = countryName?.takeIf { it.isNotBlank() } ?: countryCode?.takeIf { it.isNotBlank() } ?: unavailable
            val flag = countryFlag(countryCode).orEmpty()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (flag.isNotBlank()) {
                    Text(flag, fontSize = 20.sp)
                }
                Text(
                    country,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = glassTextPrimary()
                )
            }
            Text(ipAddress, fontSize = 15.sp, color = glassTextLabel())
        }
    }
}

@Composable
internal fun TrafficStats(ui: MainUiState) {
    val stats = ui.runtime
    val unavailable = stringResource(R.string.runtime_unavailable)
    val download = if (ui.isRunning && stats != null) stats.downloadBytesPerSecond.toSpeedString() else unavailable
    val upload = if (ui.isRunning && stats != null) stats.uploadBytesPerSecond.toSpeedString() else unavailable
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth / LocalDensity.current.fontScale < 300.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                RuntimeMetric(stringResource(R.string.runtime_download_label), download, tint = GlassTints.iceBlue)
                RuntimeMetric(stringResource(R.string.runtime_upload_label), upload, tint = GlassTints.rose)
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RuntimeMetric(stringResource(R.string.runtime_download_label), download, Modifier.weight(1f), GlassTints.iceBlue)
                RuntimeMetric(stringResource(R.string.runtime_upload_label), upload, Modifier.weight(1f), GlassTints.rose)
            }
        }
    }
}

@Composable
private fun RuntimeMetric(label: String, value: String, modifier: Modifier = Modifier, tint: Color? = null) {
    GlassCard(modifier = modifier.fillMaxWidth().heightIn(min = 96.dp), shape = RoundedCornerShape(22.dp), tint = tint) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, fontSize = 14.sp, color = glassTextLabel())
            Text(
                value,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = glassTextPrimary(),
                maxLines = 1
            )
        }
    }
}
