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

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.android.systemui.res.R
import com.android.systemui.util.policy.PolicyRestriction
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IsolineBrightnessTrack(sliderState: SliderState, trackHeight: Dp) {
    val activeColor = MaterialTheme.colorScheme.primary
    val inactiveColor = MaterialTheme.colorScheme.surfaceContainer
    Box(
        Modifier.fillMaxWidth().height(trackHeight).drawBehind {
            val radius = size.height / 2f
            drawRoundRect(color = inactiveColor, cornerRadius = CornerRadius(radius))
            val activeWidth =
                maxOf(48.dp.toPx(), size.width * sliderState.coercedValueAsFraction)
                    .coerceAtMost(size.width)
            val activeStart =
                if (layoutDirection == LayoutDirection.Rtl) size.width - activeWidth else 0f
            drawRoundRect(
                color = activeColor,
                topLeft = Offset(activeStart, 0f),
                size = Size(activeWidth, size.height),
                cornerRadius = CornerRadius(radius),
            )
        }
    )
}

@Composable
fun IsolineAutoBrightnessToggle(
    autoMode: Boolean,
    enabled: Boolean,
    restriction: PolicyRestriction,
    onRestrictedClick: (PolicyRestriction.Restricted) -> Unit,
    onIconClick: suspend () -> Unit,
    modifier: Modifier = Modifier,
) {
    val coroutineScope = rememberCoroutineScope()
    val painterRes =
        if (autoMode) R.drawable.ic_qs_brightness_auto_on else R.drawable.ic_brightness_full
    val contentDescription =
        stringResource(
            if (autoMode) {
                R.string.isoline_auto_brightness_on
            } else {
                R.string.isoline_auto_brightness_off
            }
        )

    IconButton(
        enabled = enabled,
        onClick = {
            if (restriction is PolicyRestriction.Restricted) {
                onRestrictedClick(restriction)
            } else {
                coroutineScope.launch { onIconClick() }
            }
        },
        modifier = modifier.size(48.dp).clip(CircleShape),
    ) {
        Icon(
            painter = painterResource(painterRes),
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onPrimary,
        )
    }
}
