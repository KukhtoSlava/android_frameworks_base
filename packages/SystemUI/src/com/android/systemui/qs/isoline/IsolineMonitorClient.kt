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

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.UserHandle
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import org.isoline.monitor.IIsolineMonitor
import org.isoline.monitor.IIsolineMonitorListener
import org.isoline.monitor.MonitorSample

/** Cold connection to the monitor app. Each collector owns one remote listener. */
class IsolineMonitorClient(context: Context) {
    private val appContext = context.applicationContext

    val samples: Flow<DevicePulseData?>
        get() = callbackFlow {
            var service: IIsolineMonitor? = null
            var bound = false
            val listener =
                object : IIsolineMonitorListener.Stub() {
                    override fun onSample(sample: MonitorSample) {
                        trySend(sample.toDevicePulseData().also { lastKnown = it })
                    }
                }
            val connection =
                object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                        service = IIsolineMonitor.Stub.asInterface(binder)
                        try {
                            service?.registerListener(listener)
                        } catch (exception: Exception) {
                            Log.w(TAG, "Unable to register monitor listener", exception)
                            trySend(null)
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName) {
                        service = null
                        trySend(null)
                    }
                }
            val intent =
                Intent(ACTION_BIND_MONITOR)
                    .setComponent(ComponentName(MONITOR_PACKAGE, MONITOR_SERVICE))
            try {
                bound =
                    appContext.bindServiceAsUser(
                        intent,
                        connection,
                        Context.BIND_AUTO_CREATE,
                        UserHandle.SYSTEM,
                    )
                if (!bound) trySend(null)
            } catch (exception: Exception) {
                Log.w(TAG, "Unable to bind monitor service", exception)
                trySend(null)
            }

            awaitClose {
                try {
                    service?.unregisterListener(listener)
                } catch (exception: Exception) {
                    Log.w(TAG, "Unable to unregister monitor listener", exception)
                }
                if (bound) appContext.unbindService(connection)
            }
        }

    private fun MonitorSample.toDevicePulseData() =
        DevicePulseData(
            cpuTemperatureC = cpuTemperatureC.known(),
            cpuLoadPercent = cpuLoadPercent.known()?.let(Math::round),
            batteryTemperatureC = batteryTemperatureC.known(),
            batteryLevelPercent = batteryLevelPercent.takeIf { it >= 0 },
            batteryCurrentA = batteryCurrentA.known(),
            memoryUsedGb = memoryUsedGb.known(),
            memoryTotalGb = memoryTotalGb.known(),
            swapUsedGb = swapUsedGb.known(),
            bigCoreFrequencyGhz = bigKhz.takeIf { it >= 0L }?.div(KHZ_PER_GHZ),
            maxFrequencyGhz = bigMaxKhz.takeIf { it > 0L }?.div(KHZ_PER_GHZ),
        )

    private fun Float.known(): Float? = takeIf { it.isFinite() }

    companion object {
        /** The latest reading received by any client in this process, shown on open. */
        @Volatile
        var lastKnown: DevicePulseData? = null
            private set

        private const val TAG = "IsolineMonitor"
        private const val ACTION_BIND_MONITOR = "org.isoline.monitor.action.BIND_MONITOR"
        private const val MONITOR_PACKAGE = "org.isoline.monitor"
        private const val MONITOR_SERVICE = "org.isoline.monitor.MonitorService"
        private const val KHZ_PER_GHZ = 1_000_000f
    }
}
