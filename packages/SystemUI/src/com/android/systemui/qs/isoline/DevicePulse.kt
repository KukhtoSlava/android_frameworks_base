/*
 * Copyright (C) 2026 The Isoline Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.qs.isoline

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.android.systemui.res.R
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/** Shown instead of a value while there is no real data yet. */
private const val NO_DATA = "—"

/** [block] formats a known value; an unknown value is a dash. */
@Composable
private inline fun <T : Any> T?.text(block: @Composable (T) -> String): String =
    if (this == null) NO_DATA else block(this)

@Composable
private fun rememberPulseData(listening: Boolean): DevicePulseData? {
    val context = LocalContext.current
    val client = remember(context) { IsolineMonitorClient(context) }
    // Start from the last reading of this process, so an opened shade shows values at once
    // instead of dashes; the live stream replaces them within a second.
    var data by remember { mutableStateOf(IsolineMonitorClient.lastKnown) }
    LaunchedEffect(client, listening) {
        if (listening) {
            // A missing reading (service not bound yet) keeps the last known values.
            client.samples.collect { sample -> if (sample != null) data = sample }
        }
    }
    return data
}

@Composable
fun CompactDevicePulse(modifier: Modifier = Modifier, isListening: () -> Boolean = { false }) {
    val data = rememberPulseData(isListening())
    val format = rememberPulseFormat()
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = modifier.fillMaxWidth()) {
        CompactMetric(
            label = R.string.isoline_device_pulse_processor,
            value =
                data?.cpuTemperatureC.text {
                    stringResource(R.string.isoline_pulse_celsius, format.whole(it))
                },
            progress = data?.cpuTemperatureFraction ?: 0f,
            modifier = Modifier.weight(1f),
        )
        CompactMetric(
            label = R.string.isoline_device_pulse_battery,
            value =
                data?.batteryTemperatureC.text {
                    stringResource(R.string.isoline_pulse_celsius, format.whole(it))
                },
            progress = data?.batteryTemperatureFraction ?: 0f,
            modifier = Modifier.weight(1f),
        )
        CompactMetric(
            label = R.string.isoline_device_pulse_memory,
            value =
                data?.memoryUsedPercent.text {
                    stringResource(R.string.isoline_pulse_percent, it.toString())
                },
            progress = data?.memoryFraction ?: 0f,
            modifier = Modifier.weight(1f),
        )
        CompactMetric(
            label = R.string.isoline_device_pulse_frequency,
            value =
                data?.bigCoreFrequencyGhz.text {
                    stringResource(R.string.isoline_pulse_ghz, format.oneDecimal(it))
                },
            progress = data?.frequencyFraction ?: 0f,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
fun ExpandedDevicePulse(
    modifier: Modifier = Modifier,
    isListening: () -> Boolean = { false },
    onDetailsClick: (() -> Unit)? = null,
) {
    val data = rememberPulseData(isListening())
    val format = rememberPulseFormat()
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(24.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(bottom = 8.dp),
            ) {
                PulseIcon(Modifier.size(20.dp))
                Text(
                    text = stringResource(R.string.isoline_device_pulse_title),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(start = 8.dp).weight(1f),
                )
                if (onDetailsClick != null) {
                    TextButton(onClick = onDetailsClick) {
                        Text(text = stringResource(R.string.isoline_device_pulse_details))
                    }
                } else {
                    Text(
                        text = stringResource(R.string.isoline_device_pulse_details),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                ExpandedMetric(
                    label = R.string.isoline_device_pulse_processor,
                    value =
                        data?.cpuTemperatureC.text {
                            stringResource(R.string.isoline_pulse_celsius, format.whole(it))
                        },
                    progress = data?.cpuTemperatureFraction ?: 0f,
                    secondary =
                        data?.cpuLoadPercent.text {
                            stringResource(
                                R.string.isoline_pulse_cpu_secondary,
                                stringResource(R.string.isoline_pulse_percent, it.toString()),
                            )
                        },
                    modifier = Modifier.weight(1f),
                )
                ExpandedMetric(
                    label = R.string.isoline_device_pulse_battery,
                    value =
                        data?.batteryTemperatureC.text {
                            stringResource(R.string.isoline_pulse_celsius, format.whole(it))
                        },
                    progress = data?.batteryTemperatureFraction ?: 0f,
                    secondary =
                        if (data == null) {
                            NO_DATA
                        } else {
                            stringResource(
                                R.string.isoline_pulse_battery_secondary,
                                data.batteryLevelPercent.text {
                                    stringResource(R.string.isoline_pulse_percent, it.toString())
                                },
                                data.batteryCurrentA.text {
                                    stringResource(
                                        R.string.isoline_pulse_amperes,
                                        format.signedOneDecimal(it),
                                    )
                                },
                            )
                        },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                ExpandedMetric(
                    label = R.string.isoline_device_pulse_memory,
                    value =
                        data?.memoryUsedGb.text {
                            stringResource(R.string.isoline_pulse_gb, format.upToOneDecimal(it))
                        },
                    progress = data?.memoryFraction ?: 0f,
                    secondary =
                        if (data == null) {
                            NO_DATA
                        } else {
                            stringResource(
                                R.string.isoline_pulse_memory_secondary,
                                data.memoryTotalGb.text {
                                    stringResource(
                                        R.string.isoline_pulse_gb,
                                        format.upToOneDecimal(it),
                                    )
                                },
                                data.swapUsedGb.text {
                                    stringResource(
                                        R.string.isoline_pulse_gb,
                                        format.upToOneDecimal(it),
                                    )
                                },
                            )
                        },
                    modifier = Modifier.weight(1f),
                )
                ExpandedMetric(
                    label = R.string.isoline_device_pulse_frequency,
                    value = data?.bigCoreFrequencyGhz.text { format.twoDecimals(it) },
                    progress = data?.frequencyFraction ?: 0f,
                    secondary = stringResource(R.string.isoline_pulse_frequency_secondary),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** Locale-aware number formats for the pulse values ("5,1" in Russian, "5.1" in English). */
private class PulseFormat(locale: Locale) {
    private val symbols = DecimalFormatSymbols.getInstance(locale)
    private val whole = DecimalFormat("0", symbols)
    private val oneDecimal = DecimalFormat("0.0", symbols)
    private val upToOneDecimal = DecimalFormat("0.#", symbols)
    private val twoDecimals = DecimalFormat("0.00", symbols)
    private val signedOneDecimal = DecimalFormat("+0.0;-0.0", symbols)

    fun whole(value: Float): String = whole.format(value)

    fun oneDecimal(value: Float): String = oneDecimal.format(value)

    fun upToOneDecimal(value: Float): String = upToOneDecimal.format(value)

    fun twoDecimals(value: Float): String = twoDecimals.format(value)

    fun signedOneDecimal(value: Float): String = signedOneDecimal.format(value)
}

@Composable
private fun rememberPulseFormat(): PulseFormat {
    val locale = LocalConfiguration.current.locales[0]
    return remember(locale) { PulseFormat(locale) }
}

@Composable
private fun CompactMetric(
    @StringRes label: Int,
    value: String,
    progress: Float,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier,
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 9.dp)) {
            Text(
                text = stringResource(label),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
            )
            Text(
                text = value,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.padding(top = 3.dp, bottom = 7.dp),
            )
            PulseProgress(progress)
        }
    }
}

@Composable
private fun ExpandedMetric(
    @StringRes label: Int,
    value: String,
    progress: Float,
    secondary: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(label),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = value,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            )
        }
        PulseProgress(progress, Modifier.padding(top = 7.dp))
        Text(
            text = secondary,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun PulseProgress(progress: Float, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(2.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(1.dp))
    ) {
        Box(
            Modifier.fillMaxWidth(progress.coerceIn(0f, 1f))
                .height(2.dp)
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(1.dp))
        )
    }
}

@Composable
private fun PulseIcon(modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val y = size.height / 2f
        val points =
            listOf(
                Offset(0f, y),
                Offset(size.width * .2f, y),
                Offset(size.width * .34f, size.height * .72f),
                Offset(size.width * .5f, size.height * .18f),
                Offset(size.width * .64f, y),
                Offset(size.width, y),
            )
        points.zipWithNext().forEach { (start, end) ->
            drawLine(color, start, end, strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}
