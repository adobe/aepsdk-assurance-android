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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.adobe.marketing.mobile.MobileCore;
import com.adobe.marketing.mobile.assurance.internal.AssuranceConstants.UILogColorVisibility;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;

public class AssurancePluginSdkStateTest {

    @Mock AssuranceSession mockSession;

    private MockedStatic<SdkStateCollector> mockedCollector;
    private MockedStatic<MobileCore> mockedMobileCore;
    private AssurancePluginSdkState plugin;

    @Before
    public void setUp() {
        MockitoAnnotations.openMocks(this);
        mockedCollector = Mockito.mockStatic(SdkStateCollector.class);
        mockedMobileCore = Mockito.mockStatic(MobileCore.class);
        mockedMobileCore.when(MobileCore::extensionVersion).thenReturn("3.9.2");
        plugin = new AssurancePluginSdkState(new DirectExecutorService());
        plugin.onRegistered(mockSession);
    }

    @After
    public void tearDown() {
        mockedCollector.close();
        mockedMobileCore.close();
    }

    @Test
    public void routesOnVendorAndControlType() {
        assertEquals(AssuranceConstants.VENDOR_ASSURANCE_MOBILE, plugin.getVendor());
        assertEquals("sdkStateSnapshot", plugin.getControlType());
    }

    @Test
    public void snapshot_isSentAsGenericEventWithTypeAndEchoedRequestId() {
        final Map<String, Object> collected = new HashMap<>();
        collected.put("status", "ok");
        collected.put("datastores", new HashMap<String, Object>());
        mockedCollector.when(SdkStateCollector::collect).thenReturn(collected);

        plugin.onEventReceived(request("req-1"));

        final Map<String, Object> payload = sentPayload("generic");
        assertEquals("sdkStateSnapshot", payload.get("type"));
        assertEquals("req-1", payload.get("requestId"));
        assertEquals("ok", payload.get("status"));
        verify(mockSession).logLocalUI(any(UILogColorVisibility.class), any(String.class));
    }

    @Test
    public void missingRequestId_isNotInventedInTheResponse() {
        mockedCollector.when(SdkStateCollector::collect).thenReturn(new HashMap<>());

        plugin.onEventReceived(request(null));

        assertFalse(sentPayload("generic").containsKey("requestId"));
    }

    @Test
    public void olderCore_noSuchMethod_repliesIncompatibleCoreWithCodeVersionAndRequestId() {
        mockedCollector.when(SdkStateCollector::collect).thenThrow(new NoSuchMethodError("x"));

        plugin.onEventReceived(request("req-2"));

        final Map<String, Object> payload = sentPayload("generic");
        assertEquals("error", payload.get("status"));
        assertEquals("incompatible core", payload.get("error"));
        assertEquals("CORE_INCOMPATIBLE", payload.get("errorCode"));
        assertEquals("3.9.2", payload.get("coreVersion"));
        assertEquals("req-2", payload.get("requestId"));
        assertEquals("sdkStateSnapshot", payload.get("type"));
    }

    @Test
    public void olderCore_missingClass_repliesIncompatibleCore() {
        mockedCollector
                .when(SdkStateCollector::collect)
                .thenThrow(new NoClassDefFoundError("DataQueueInspection"));

        plugin.onEventReceived(request("req-3"));

        final Map<String, Object> payload = sentPayload("generic");
        assertEquals("incompatible core", payload.get("error"));
        assertEquals("CORE_INCOMPATIBLE", payload.get("errorCode"));
    }

    @Test
    public void storageWithoutInspection_repliesStorageUnsupportedNotIncompatible() {
        mockedCollector
                .when(SdkStateCollector::collect)
                .thenThrow(new UnsupportedOperationException("nope"));

        plugin.onEventReceived(request("req-4"));

        final Map<String, Object> payload = sentPayload("generic");
        assertEquals("error", payload.get("status"));
        assertEquals("STORAGE_UNSUPPORTED", payload.get("errorCode"));
        assertEquals("storage inspection not supported", payload.get("error"));
        assertEquals("3.9.2", payload.get("coreVersion"));
    }

    @Test
    public void errorReply_withoutAReadableCoreVersion_stillSendsCodeAndOmitsVersion() {
        mockedMobileCore.when(MobileCore::extensionVersion).thenThrow(new NoSuchMethodError("v"));
        mockedCollector.when(SdkStateCollector::collect).thenThrow(new NoSuchMethodError("x"));

        plugin.onEventReceived(request("req-7"));

        final Map<String, Object> payload = sentPayload("generic");
        assertEquals("CORE_INCOMPATIBLE", payload.get("errorCode"));
        assertFalse(payload.containsKey("coreVersion"));
    }

    @Test
    public void unexpectedFailure_repliesWithErrorAndKeepsRequestId() {
        mockedCollector
                .when(SdkStateCollector::collect)
                .thenThrow(new IllegalStateException("boom"));

        plugin.onEventReceived(request("req-5"));

        final Map<String, Object> payload = sentPayload("generic");
        assertEquals("error", payload.get("status"));
        assertTrue(String.valueOf(payload.get("error")).contains("boom"));
        assertEquals("COLLECTION_FAILED", payload.get("errorCode"));
        assertEquals("req-5", payload.get("requestId"));
    }

    @Test
    public void noSession_doesNotCollectOrSend() {
        final AssurancePluginSdkState unregistered =
                new AssurancePluginSdkState(new DirectExecutorService());

        unregistered.onEventReceived(request("req-6"));

        verify(mockSession, never()).queueOutboundEvent(any(AssuranceEvent.class));
    }

    private static AssuranceEvent request(final String requestId) {
        final Map<String, Object> payload = new HashMap<>();
        payload.put("type", "sdkStateSnapshot");
        if (requestId != null) {
            payload.put("requestId", requestId);
        }
        return new AssuranceEvent("control", payload);
    }

    private Map<String, Object> sentPayload(final String expectedEventType) {
        final ArgumentCaptor<AssuranceEvent> captor = ArgumentCaptor.forClass(AssuranceEvent.class);
        verify(mockSession).queueOutboundEvent(captor.capture());
        assertEquals(expectedEventType, captor.getValue().type);
        return captor.getValue().getPayload();
    }

    private static final class DirectExecutorService extends AbstractExecutorService {
        private boolean shutdown = false;

        @Override
        public void execute(final Runnable command) {
            command.run();
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return java.util.Collections.emptyList();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(final long timeout, final TimeUnit unit) {
            return true;
        }
    }
}
