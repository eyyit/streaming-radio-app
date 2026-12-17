/*
 * Copyright 2026 Impostor Labs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.impostorlabs.streamingradio.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.impostorlabs.streamingradio.BuildConfig

/** Identifies projected Android Auto media controllers on phone builds. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object AndroidAutoHost {
    const val GEARHEAD_PACKAGE: String = "com.google.android.projection.gearhead"

    fun isAndroidAutoPackage(packageName: String?): Boolean =
        packageName == GEARHEAD_PACKAGE

    fun isAndroidAutoController(controller: MediaSession.ControllerInfo?): Boolean =
        !BuildConfig.IS_AUTOMOTIVE && isAndroidAutoPackage(controller?.packageName)
}
