/*
  Copyright 2026 Adobe. All rights reserved.
  This file is licensed to you under the Apache License, Version 2.0 (the "License");
  you may not use this file except in compliance with the License. You may obtain a copy
  of the License at http://www.apache.org/licenses/LICENSE-2.0
  Unless required by applicable law or agreed to in writing, software distributed under
  the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR REPRESENTATIONS
  OF ANY KIND, either express or implied. See the License for the specific language
  governing permissions and limitations under the License.
*/

package com.adobe.marketing.mobile.assurance.internal;

import com.adobe.marketing.mobile.Assurance;
import com.adobe.marketing.mobile.MobileCore;
import com.adobe.marketing.mobile.assurance.internal.AssuranceConstants.UILogColorVisibility;
import com.adobe.marketing.mobile.services.Log;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Handles the "sdkStateSnapshot" control event: collects the SDK's persisted state and sends it
 * back as one snapshot. The request's {@code requestId} is echoed in the response payload.
 */
class AssurancePluginSdkState implements AssurancePlugin {

    private static final String LOG_TAG = "AssurancePluginSdkState";
    private static final String KEY_TYPE = "type";
    private static final String KEY_REQUEST_ID = "requestId";
    private static final String KEY_STATUS = "status";
    private static final String KEY_ERROR = "error";
    private static final String KEY_ERROR_CODE = "errorCode";
    private static final String KEY_CORE_VERSION = "coreVersion";
    private static final String STATUS_ERROR = "error";
    // Shown as the event's label in the Assurance events list.
    static final String EVENT_NAME_DATASTORE_STATE = "Datastore State";

    // Machine-readable codes the UI can switch on; the text in "error" may change.
    static final String CODE_CORE_INCOMPATIBLE = "CORE_INCOMPATIBLE";
    static final String CODE_STORAGE_UNSUPPORTED = "STORAGE_UNSUPPORTED";
    static final String CODE_COLLECTION_FAILED = "COLLECTION_FAILED";
    static final String ERROR_INCOMPATIBLE_CORE = "incompatible core";
    static final String ERROR_STORAGE_UNSUPPORTED = "storage inspection not supported";

    private final AtomicReference<AssuranceSession> parentSession = new AtomicReference<>(null);
    private final ExecutorService executor;

    AssurancePluginSdkState() {
        this(
                Executors.newSingleThreadExecutor(
                        runnable -> {
                            final Thread thread = new Thread(runnable, "AssuranceSdkStateSnapshot");
                            thread.setDaemon(true);
                            return thread;
                        }));
    }

    AssurancePluginSdkState(final ExecutorService executor) {
        this.executor = executor;
    }

    @Override
    public String getVendor() {
        return AssuranceConstants.VENDOR_ASSURANCE_MOBILE;
    }

    @Override
    public String getControlType() {
        return AssuranceConstants.ControlType.SDK_STATE;
    }

    @Override
    public void onEventReceived(final AssuranceEvent event) {
        final Map<String, Object> requestPayload = event.getPayload();
        final Object requestId = requestPayload == null ? null : requestPayload.get(KEY_REQUEST_ID);
        final String requestIdText = requestId instanceof String ? (String) requestId : null;

        // Collection reads databases, so it must not run on the inbound event worker thread.
        executor.execute(() -> respond(requestIdText));
    }

    @Override
    public void onRegistered(final AssuranceSession parentSession) {
        this.parentSession.set(parentSession);
    }

    @Override
    public void onSessionConnected() {}

    @Override
    public void onSessionDisconnected(final int code) {}

    @Override
    public void onSessionTerminated() {}

    private void respond(final String requestId) {
        final AssuranceSession session = parentSession.get();
        if (session == null) {
            Log.warning(
                    Assurance.LOG_TAG,
                    LOG_TAG,
                    "Unable to send the SDK state snapshot, Assurance session unavailable.");
            return;
        }

        Map<String, Object> payload;
        try {
            payload = SdkStateCollector.collect();
        } catch (final LinkageError e) {
            // The host app's core is older than the core this Assurance was built against.
            payload = errorPayload(ERROR_INCOMPATIBLE_CORE, CODE_CORE_INCOMPATIBLE);
        } catch (final UnsupportedOperationException e) {
            // The core has the methods, but its storage services do not implement them.
            payload = errorPayload(ERROR_STORAGE_UNSUPPORTED, CODE_STORAGE_UNSUPPORTED);
        } catch (final RuntimeException e) {
            payload = errorPayload("collection failed: " + e.getMessage(), CODE_COLLECTION_FAILED);
        }

        payload.put(KEY_TYPE, AssuranceConstants.ControlType.SDK_STATE);
        payload.put(
                AssuranceConstants.GenericEventPayloadKey.ACP_EXTENSION_EVENT_NAME,
                EVENT_NAME_DATASTORE_STATE);
        if (requestId != null) {
            payload.put(KEY_REQUEST_ID, requestId);
        }

        session.queueOutboundEvent(
                new AssuranceEvent(AssuranceConstants.AssuranceEventType.GENERIC, payload));
        session.logLocalUI(UILogColorVisibility.LOW, "SDK state snapshot sent");
    }

    private static Map<String, Object> errorPayload(final String reason, final String code) {
        final Map<String, Object> payload = new HashMap<>();
        payload.put(KEY_STATUS, STATUS_ERROR);
        payload.put(KEY_ERROR, reason);
        payload.put(KEY_ERROR_CODE, code);
        final String coreVersion = coreVersion();
        if (coreVersion != null) {
            payload.put(KEY_CORE_VERSION, coreVersion);
        }
        return payload;
    }

    /** The core version running in the host app, so the UI can tell the user what to update. */
    private static String coreVersion() {
        try {
            return MobileCore.extensionVersion();
        } catch (final RuntimeException | LinkageError e) {
            return null;
        }
    }
}
