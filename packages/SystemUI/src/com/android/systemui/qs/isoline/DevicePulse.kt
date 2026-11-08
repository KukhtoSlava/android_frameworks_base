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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.android.systemui.res.R
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

@Composable
fun CompactDevicePulse(
    modifier: Modifier = Modifier,
    provider: DevicePulseProvider = FakeDevicePulseProvider,
) {
    val data = remember(provider) { provider.snapshot() }
    val format = rememberPulseFormat()
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = modifier.fillMaxWidth()) {
        CompactMetric(
            label = R.string.isoline_device_pulse_processor,
            value =
                stringResource(R.string.isoline_pulse_celsius, format.whole(data.cpuTemperatureC)),
            progress = data.cpuTemperatureFraction,
            modifier = Modifier.weight(1f),
        )
        CompactMetric(
            label = R.string.isoline_device_pulse_battery,
            value =
                stringResource(
                    R.string.isoline_pulse_celsius,
                    format.whole(data.batteryTemperatureC),
                ),
            progress = data.batteryTemperatureFraction,
            modifier = Modifier.weight(1f),
        )
        CompactMetric(
            label = R.string.isoline_device_pulse_memory,
            value = stringResource(R.string.isoline_pulse_percent, data.memoryUsedPercent),
            progress = data.memoryFraction,
            modifier = Modifier.weight(1f),
        )
        CompactMetric(
            label = R.string.isoline_device_pulse_frequency,
            value =
                stringResource(
                    R.string.isoline_pulse_ghz,
                    format.oneDecimal(data.bigCoreFrequencyGhz),
                ),
            progress = data.frequencyFraction,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
fun ExpandedDevicePulse(
    modifier: Modifier = Modifier,
    provider: DevicePulseProvider = FakeDevicePulseProvider,
) {
    val data = remember(provider) { provider.snapshot() }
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
                // Plain text until the device monitor screen exists (stage 3): a button
                // without an action would still look and announce itself as clickable.
                Text(
                    text = stringResource(R.string.isoline_device_pulse_details),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                ExpandedMetric(
                    label = R.string.isoline_device_pulse_processor,
                    value =
                        stringResource(
                            R.string.isoline_pulse_celsius,
                            format.whole(data.cpuTemperatureC),
                        ),
                    progress = data.cpuTemperatureFraction,
                    secondary =
                        stringResource(R.string.isoline_pulse_cpu_secondary, data.cpuLoadPercent),
                    modifier = Modifier.weight(1f),
                )
                ExpandedMetric(
                    label = R.string.isoline_device_pulse_battery,
                    value =
                        stringResource(
                            R.string.isoline_pulse_celsius,
                            format.whole(data.batteryTemperatureC),
                        ),
                    progress = data.batteryTemperatureFraction,
                    secondary =
                        stringResource(
                            R.string.isoline_pulse_battery_secondary,
                            data.batteryLevelPercent,
                            format.signedOneDecimal(data.batteryCurrentA),
                        ),
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                ExpandedMetric(
                    label = R.string.isoline_device_pulse_memory,
                    value =
                        stringResource(
                            R.string.isoline_pulse_gb,
                            format.upToOneDecimal(data.memoryUsedGb),
                        ),
                    progress = data.memoryFraction,
                    secondary =
                        stringResource(
                            R.string.isoline_pulse_memory_secondary,
                            stringResource(
                                R.string.isoline_pulse_gb,
                                format.upToOneDecimal(data.memoryTotalGb),
                            ),
                            format.upToOneDecimal(data.swapUsedGb),
                        ),
                    modifier = Modifier.weight(1f),
                )
                ExpandedMetric(
                    label = R.string.isoline_device_pulse_frequency,
                    value = format.twoDecimals(data.bigCoreFrequencyGhz),
                    progress = data.frequencyFraction,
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
