/*
 * Copyright (C) 2024 The Android Open Source Project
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

package com.android.systemui.qs.panels.ui.viewmodel

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import com.android.systemui.lifecycle.HydratedActivatable
import com.android.systemui.media.controls.ui.controller.MediaLocation
import com.android.systemui.media.remedia.ui.compose.MediaUiBehavior
import com.android.systemui.qs.isoline.IsolineQsConfig
import com.android.systemui.qs.panels.domain.interactor.LargeTileSpanInteractor
import com.android.systemui.qs.panels.domain.interactor.QSColumnsInteractor
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * View model for the number of columns that should be shown in a QS grid.
 * * Create it with a [MediaLocation] to halve the number of columns when media should show in a row
 *   with the tiles.
 * * Create it with a `null` [MediaLocation] to ignore media visibility (useful for edit mode).
 */
class QSColumnsViewModel
@AssistedInject
constructor(
    // Isoline: kept for the injection graph and test fixtures; the grid size is fixed below.
    @Suppress("UNUSED_PARAMETER") interactor: QSColumnsInteractor,
    mediaInRowInLandscapeViewModelFactory: MediaInRowInLandscapeViewModel.Factory,
    @Suppress("UNUSED_PARAMETER") largeTileSpanInteractor: LargeTileSpanInteractor,
    @Assisted @MediaLocation mediaLocation: Int?,
    @Assisted mediaUiBehavior: MediaUiBehavior?,
) : HydratedActivatable() {

    val columns by derivedStateOf {
        // Isoline: a fixed four-column grid (two wide tiles per row). When media shows in a
        // row next to the tiles (landscape), the grid gets half the width and half the columns,
        // as in stock: one wide tile per row.
        if (mediaInRowInLandscapeViewModel?.shouldMediaShowInRow == true) {
            IsolineQsConfig.EXPANDED_TILE_COLUMNS / 2
        } else {
            IsolineQsConfig.EXPANDED_TILE_COLUMNS
        }
    }

    val largeSpan: Int
        // Isoline: every expanded tile is wide; it never spans more than the grid has.
        get() = minOf(IsolineQsConfig.EXPANDED_TILE_SPAN, columns)

    private val mediaInRowInLandscapeViewModel =
        if (mediaLocation != null && mediaUiBehavior != null) {
            mediaInRowInLandscapeViewModelFactory.create(mediaLocation, mediaUiBehavior)
        } else {
            null
        }

    override suspend fun onActivated() {
        coroutineScope { launch { mediaInRowInLandscapeViewModel?.activate() } }
    }

    @AssistedFactory
    interface Factory {
        fun create(mediaLocation: Int?, mediaUiBehavior: MediaUiBehavior?): QSColumnsViewModel

        fun createWithoutMediaTracking() = create(null, null)
    }
}
