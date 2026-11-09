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

/**
 * One reading of the device state for the pulse panel in the shade.
 *
 * Values are raw numbers in fixed units; [DevicePulse] formats them for the current locale. Unknown
 * values are null so each metric can fall back independently.
 */
data class DevicePulseData(
    val cpuTemperatureC: Float?,
    val cpuLoadPercent: Int?,
    val batteryTemperatureC: Float?,
    val batteryLevelPercent: Int?,
    /** Positive while charging, negative while discharging. */
    val batteryCurrentA: Float?,
    val memoryUsedGb: Float?,
    val memoryTotalGb: Float?,
    val swapUsedGb: Float?,
    val bigCoreFrequencyGhz: Float?,
    val maxFrequencyGhz: Float?,
) {
    val cpuTemperatureFraction: Float
        get() = fraction(cpuTemperatureC, TEMPERATURE_SCALE_C)

    val batteryTemperatureFraction: Float
        get() = fraction(batteryTemperatureC, TEMPERATURE_SCALE_C)

    val memoryFraction: Float
        get() = fraction(memoryUsedGb, memoryTotalGb)

    val memoryUsedPercent: Int?
        get() =
            if (memoryUsedGb != null && memoryTotalGb != null && memoryTotalGb > 0f) {
                Math.round(memoryFraction * 100)
            } else {
                null
            }

    val frequencyFraction: Float
        get() = fraction(bigCoreFrequencyGhz, maxFrequencyGhz)

    private companion object {
        /** Temperature bars are drawn on a 0..100 °C scale. */
        const val TEMPERATURE_SCALE_C = 100f

        fun fraction(value: Float?, max: Float?): Float =
            if (value != null && max != null && max > 0f) {
                (value / max).coerceIn(0f, 1f)
            } else {
                0f
            }
    }
}
