/*
 * Copyright 2026 Adobe. All rights reserved.
 * This file is licensed to you under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License. You may obtain a copy
 * of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR REPRESENTATIONS
 * OF ANY KIND, either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */

// Deliberately in the Assurance internal package: the collector is package-private, and this
// test-app helper must not widen the product's public API.
package com.adobe.marketing.mobile.assurance.internal

import android.util.Log
import org.json.JSONObject

/** Test-app helper that runs the same snapshot the "sdkStateSnapshot" control event produces. */
object SdkStateSnapshotBridge {

    /** Takes the same SDK state snapshot the "sdkStateSnapshot" control event produces. */
    fun snapshotJson(): String =
        try {
            val startedAt = System.nanoTime()
            val json = JSONObject(SdkStateCollector.collect()).toString(2)
            val tookMs = (System.nanoTime() - startedAt) / 1_000_000
            // One log call per line: logcat truncates a single long message.
            Log.i("SdkStateSnapshot", "BEGIN took=${tookMs}ms bytes=${json.length}")
            json.lines().forEach { Log.i("SdkStateSnapshot", it) }
            Log.i("SdkStateSnapshot", "END")
            json
        } catch (e: LinkageError) {
            "unsupported core: $e"
        } catch (e: RuntimeException) {
            "snapshot failed: $e"
        }
}
