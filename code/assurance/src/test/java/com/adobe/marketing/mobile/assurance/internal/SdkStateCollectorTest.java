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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.adobe.marketing.mobile.MobileCore;
import com.adobe.marketing.mobile.services.DataEntity;
import com.adobe.marketing.mobile.services.DataQueueInspection;
import com.adobe.marketing.mobile.services.DataQueuing;
import com.adobe.marketing.mobile.services.DataStoring;
import com.adobe.marketing.mobile.services.EventHistoryInspection;
import com.adobe.marketing.mobile.services.NamedCollection;
import com.adobe.marketing.mobile.services.ServiceProvider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

public class SdkStateCollectorTest {

    private MockedStatic<ServiceProvider> mockedServiceProvider;
    private MockedStatic<MobileCore> mockedMobileCore;
    private DataStoring dataStoring;
    private DataQueuing dataQueuing;

    @Before
    public void setUp() {
        final ServiceProvider provider = mock(ServiceProvider.class);
        dataStoring = mock(DataStoring.class);
        dataQueuing = mock(DataQueuing.class);
        when(provider.getDataStoreService()).thenReturn(dataStoring);
        when(provider.getDataQueueService()).thenReturn(dataQueuing);
        when(dataStoring.getNamedCollectionNames()).thenReturn(Collections.<String>emptyList());
        when(dataQueuing.getDataQueueNames()).thenReturn(Collections.<String>emptyList());
        stubEventHistory(eventHistory("database not found", null, 0, false));

        mockedServiceProvider = Mockito.mockStatic(ServiceProvider.class);
        mockedServiceProvider.when(ServiceProvider::getInstance).thenReturn(provider);
        mockedMobileCore = Mockito.mockStatic(MobileCore.class);
        mockedMobileCore.when(MobileCore::extensionVersion).thenReturn("9.9.9");
    }

    @After
    public void tearDown() {
        mockedServiceProvider.close();
        mockedMobileCore.close();
    }

    @Test
    public void noStorage_isOkAndMarkedEmpty() {
        final Map<String, Object> result = SdkStateCollector.collect();

        assertEquals("ok", result.get("status"));
        assertTrue(map(result, "datastores").isEmpty());
        assertTrue(map(result, "queues").isEmpty());
        assertEquals(true, map(result, "meta").get("empty"));
        assertEquals(false, map(result, "meta").get("truncated"));
        assertEquals("9.9.9", map(result, "meta").get("sdkVersion"));
        assertFalse("no Event History database, so no section", result.containsKey("eventHistory"));
    }

    @Test
    public void eventHistory_isMappedWithCountLocationAndItems() {
        stubEventHistory(
                eventHistory(
                        null,
                        "databases",
                        120,
                        true,
                        historyEntry(1000L, 5L),
                        historyEntry(2000L, 6L)));

        final Map<String, Object> result = SdkStateCollector.collect();

        final Map<String, Object> history = map(result, "eventHistory");
        assertEquals("ok", result.get("status"));
        assertEquals(120, history.get("count"));
        assertEquals("databases", history.get("location"));
        final List<?> items = (List<?>) history.get("items");
        assertEquals(2, items.size());
        assertEquals(1000L, ((Map<?, ?>) items.get(0)).get("eventHash"));
        assertEquals(5L, ((Map<?, ?>) items.get(0)).get("timestamp"));
        assertEquals(true, map(result, "meta").get("truncated"));
    }

    @Test
    public void eventHistory_alone_makesSnapshotNotEmpty() {
        stubEventHistory(eventHistory(null, "databases", 0, false));

        assertEquals(false, map(SdkStateCollector.collect(), "meta").get("empty"));
    }

    @Test
    public void eventHistory_error_isPartialAndNotAnEmptyHistory() {
        stubEventHistory(eventHistory("database disk image is malformed", "databases", 0, false));

        final Map<String, Object> result = SdkStateCollector.collect();

        assertEquals("partial", result.get("status"));
        final Map<String, Object> history = map(result, "eventHistory");
        assertEquals("database disk image is malformed", history.get("error"));
        assertFalse(history.containsKey("count"));
        assertFalse(history.containsKey("items"));
    }

    @Test
    public void datastoreValues_areIncludedAndSetsBecomeLists() {
        final Set<String> set = new HashSet<>(Arrays.asList("a", "b"));
        final Map<String, Object> all = new HashMap<>();
        all.put("s", "value");
        all.put("i", 7);
        all.put("set", set);
        stubDatastore("AdobeMobile_ConfigState", all);

        final Map<String, Object> store =
                map(map(SdkStateCollector.collect(), "datastores"), "AdobeMobile_ConfigState");

        assertEquals("value", store.get("s"));
        assertEquals(7, store.get("i"));
        assertTrue(store.get("set") instanceof List);
        assertEquals(2, ((List<?>) store.get("set")).size());
        assertFalse((Boolean) map(SdkStateCollector.collect(), "meta").get("empty"));
    }

    @Test
    public void datastoreLongs_withinSafeRange_stayNumbers() {
        final Map<String, Object> all = new HashMap<>();
        all.put("small", 9L);
        all.put("atPositiveLimit", 9_007_199_254_740_991L);
        all.put("atNegativeLimit", -9_007_199_254_740_991L);
        stubDatastore("AdobeMobile_ConfigState", all);

        final Map<String, Object> store =
                map(map(SdkStateCollector.collect(), "datastores"), "AdobeMobile_ConfigState");

        assertEquals(9L, store.get("small"));
        assertEquals(9_007_199_254_740_991L, store.get("atPositiveLimit"));
        assertEquals(-9_007_199_254_740_991L, store.get("atNegativeLimit"));
    }

    @Test
    public void datastoreLongs_beyondSafeRange_areSentAsExactText() {
        final Map<String, Object> all = new HashMap<>();
        // a double (3.14) stored as raw long bits, as SharedPreferencesNamedCollection does
        all.put("doubleAsBits", 4614253070214989087L);
        all.put("justOver", 9_007_199_254_740_992L);
        all.put("justUnder", -9_007_199_254_740_992L);
        all.put("min", Long.MIN_VALUE);
        all.put("max", Long.MAX_VALUE);
        stubDatastore("AdobeMobile_ConfigState", all);

        final Map<String, Object> store =
                map(map(SdkStateCollector.collect(), "datastores"), "AdobeMobile_ConfigState");

        assertEquals("4614253070214989087", store.get("doubleAsBits"));
        assertEquals("9007199254740992", store.get("justOver"));
        assertEquals("-9007199254740992", store.get("justUnder"));
        assertEquals(String.valueOf(Long.MIN_VALUE), store.get("min"));
        assertEquals(String.valueOf(Long.MAX_VALUE), store.get("max"));
    }

    @Test
    public void eventHistoryHash_beyondSafeRange_isSentAsExactText() {
        stubEventHistory(
                eventHistory(
                        null,
                        "databases",
                        2,
                        false,
                        historyEntry(5_000_000_119L, 1_700_000_119_000L),
                        historyEntry(9_000_000_000_000_000_123L, 1_700_000_118_000L)));

        final List<?> items =
                (List<?>) map(SdkStateCollector.collect(), "eventHistory").get("items");

        assertEquals(5_000_000_119L, ((Map<?, ?>) items.get(0)).get("eventHash"));
        assertEquals("9000000000000000123", ((Map<?, ?>) items.get(1)).get("eventHash"));
    }

    @Test
    public void integersAndOtherNumbers_areUnchanged() {
        final Map<String, Object> all = new HashMap<>();
        all.put("int", 2_000_000_000);
        all.put("float", 1.5f);
        all.put("bool", true);
        stubDatastore("AdobeMobile_ConfigState", all);

        final Map<String, Object> store =
                map(map(SdkStateCollector.collect(), "datastores"), "AdobeMobile_ConfigState");

        assertEquals(2_000_000_000, store.get("int"));
        assertEquals(1.5f, store.get("float"));
        assertEquals(true, store.get("bool"));
    }

    @Test
    public void longDatastoreString_isCutAndMarksSnapshotTruncated() {
        final StringBuilder longText = new StringBuilder();
        for (int i = 0; i < SdkStateCollector.MAX_ENTRY_CHARS + 50; i++) {
            longText.append('x');
        }
        final Map<String, Object> all = new HashMap<>();
        all.put("big", longText.toString());
        stubDatastore("AdobeMobile_ConfigState", all);

        final Map<String, Object> result = SdkStateCollector.collect();

        final Object cut = map(map(result, "datastores"), "AdobeMobile_ConfigState").get("big");
        assertEquals(SdkStateCollector.MAX_ENTRY_CHARS, ((String) cut).length());
        assertEquals(true, map(result, "meta").get("truncated"));
    }

    @Test
    public void datastoreReadFailure_isPartialAndKeepsOtherStores() {
        when(dataStoring.getNamedCollectionNames())
                .thenReturn(Arrays.asList("AdobeMobile_Bad", "AdobeMobile_Good"));
        final NamedCollection bad = mock(NamedCollection.class);
        when(bad.getAll()).thenThrow(new IllegalStateException("bad prefs"));
        when(dataStoring.getNamedCollection("AdobeMobile_Bad")).thenReturn(bad);
        final NamedCollection good = mock(NamedCollection.class);
        final Map<String, Object> goodValues = new HashMap<>();
        goodValues.put("k", "v");
        when(good.getAll()).thenReturn(goodValues);
        when(dataStoring.getNamedCollection("AdobeMobile_Good")).thenReturn(good);

        final Map<String, Object> result = SdkStateCollector.collect();

        assertEquals("partial", result.get("status"));
        final Map<String, Object> stores = map(result, "datastores");
        assertEquals("bad prefs", map(stores, "AdobeMobile_Bad").get("error"));
        assertEquals("v", map(stores, "AdobeMobile_Good").get("k"));
    }

    @Test
    public void queue_isMappedWithCountLocationAndItems() {
        stubQueue(
                "com.adobe.module.edge",
                inspection(
                        null,
                        "databases",
                        3,
                        false,
                        entity("id0", 1000L, "d0"),
                        entity("id1", 2000L, "d1")));

        final Map<String, Object> result = SdkStateCollector.collect();

        final Map<String, Object> queue = map(map(result, "queues"), "com.adobe.module.edge");
        assertEquals("ok", result.get("status"));
        assertEquals(3, queue.get("count"));
        assertEquals("databases", queue.get("location"));
        final List<?> items = (List<?>) queue.get("items");
        assertEquals(2, items.size());
        final Map<?, ?> first = (Map<?, ?>) items.get(0);
        assertEquals("id0", first.get("id"));
        assertEquals(1000L, first.get("timestamp"));
        assertEquals("d0", first.get("data"));
    }

    @Test
    public void queueError_isReportedAsEntryErrorNotEmptyQueue() {
        stubQueue("com.adobe.module.edge", inspection("database not found", null, 0, false));

        final Map<String, Object> result = SdkStateCollector.collect();

        assertEquals("partial", result.get("status"));
        final Map<String, Object> queue = map(map(result, "queues"), "com.adobe.module.edge");
        assertEquals("database not found", queue.get("error"));
        assertFalse(queue.containsKey("count"));
        assertFalse(queue.containsKey("items"));
    }

    @Test
    public void moreRowsThanReturned_marksSnapshotTruncated() {
        stubQueue(
                "com.adobe.module.edge",
                inspection(null, "databases", 500, true, entity("id0", 1L, "d")));

        assertEquals(true, map(SdkStateCollector.collect(), "meta").get("truncated"));
    }

    @Test
    public void totalBudgetExhausted_stopsAddingItemsAndMarksTruncated() {
        final List<DataEntity> entities = new ArrayList<>();
        final StringBuilder chunk = new StringBuilder();
        for (int i = 0; i < SdkStateCollector.MAX_ENTRY_CHARS; i++) {
            chunk.append('y');
        }
        // 300 entries of 2000 chars exceed the 500,000 char total budget across queues.
        final List<DataEntity> first = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            first.add(entity("a" + i, i, chunk.toString()));
        }
        for (int i = 0; i < 200; i++) {
            entities.add(entity("b" + i, i, chunk.toString()));
        }
        final DataQueueInspection inspectionOne = inspectionFromList(first);
        final DataQueueInspection inspectionTwo = inspectionFromList(entities);
        when(dataQueuing.getDataQueueNames())
                .thenReturn(Arrays.asList("com.adobe.module.one", "com.adobe.module.two"));
        when(dataQueuing.inspectDataQueue(eq("com.adobe.module.one"), anyInt(), anyInt()))
                .thenReturn(inspectionOne);
        when(dataQueuing.inspectDataQueue(eq("com.adobe.module.two"), anyInt(), anyInt()))
                .thenReturn(inspectionTwo);

        final Map<String, Object> result = SdkStateCollector.collect();

        final int itemsOne =
                ((List<?>) map(map(result, "queues"), "com.adobe.module.one").get("items")).size();
        final int itemsTwo =
                ((List<?>) map(map(result, "queues"), "com.adobe.module.two").get("items")).size();
        assertTrue(
                "total stays within budget",
                (itemsOne + itemsTwo) * SdkStateCollector.MAX_ENTRY_CHARS
                        <= SdkStateCollector.MAX_TOTAL_CHARS);
        assertTrue("some items were dropped", itemsOne + itemsTwo < 400);
        assertEquals(true, map(result, "meta").get("truncated"));
    }

    @Test
    public void migration_withNoLegacyData_isNotPending() {
        stubDatastores(
                "AdobeMobile_Lifecycle",
                Collections.<String, Object>singletonMap("Launches", 7),
                "ADBMobileServices",
                Collections.<String, Object>emptyMap());

        final Map<String, Object> migration = map(SdkStateCollector.collect(), "migration");

        assertEquals(false, migration.get("pending"));
        assertEquals(false, migration.get("v4PreferencesPresent"));
        assertEquals(false, migration.get("v4LifecyclePending"));
        assertEquals(false, migration.get("v4ConfigurationPending"));
        assertEquals(false, migration.get("visitorIdMigrationPending"));
        assertEquals(false, migration.get("v5LegacyDataPresent"));
        assertEquals(false, migration.get("eventHistoryInLegacyCache"));
        assertTrue(((List<?>) migration.get("legacyCacheQueues")).isEmpty());
    }

    @Test
    public void migration_withV4LeftoverKeys_isPending() {
        final Map<String, Object> v4 = new HashMap<>();
        v4.put("ADMS_InstallDate", 1L);
        v4.put("PrivacyStatus", 1);
        stubDatastores(
                "APP_MEASUREMENT_CACHE",
                v4,
                "visitorIDServiceDataStore",
                Collections.<String, Object>singletonMap("ADOBEMOBILE_VISITOR_ID", "x"),
                "ADBMobileServices",
                Collections.<String, Object>singletonMap("leftover", "v"));

        final Map<String, Object> migration = map(SdkStateCollector.collect(), "migration");

        assertEquals(true, migration.get("pending"));
        assertEquals(true, migration.get("v4PreferencesPresent"));
        assertEquals(true, migration.get("v4LifecyclePending"));
        assertEquals(true, migration.get("v4ConfigurationPending"));
        assertEquals(true, migration.get("visitorIdMigrationPending"));
        assertEquals(true, migration.get("v5LegacyDataPresent"));
    }

    @Test
    public void migration_withQueueAndHistoryInCacheDirectory_isPending() {
        stubQueue("com.adobe.module.edge", inspection(null, "cache", 1, false));
        stubEventHistory(eventHistory(null, "cache", 0, false));

        final Map<String, Object> migration = map(SdkStateCollector.collect(), "migration");

        assertEquals(true, migration.get("pending"));
        assertEquals(
                Collections.singletonList("com.adobe.module.edge"),
                migration.get("legacyCacheQueues"));
        assertEquals(true, migration.get("eventHistoryInLegacyCache"));
    }

    // ---- helpers ----

    private void stubDatastores(final Object... nameAndValuePairs) {
        final List<String> names = new ArrayList<>();
        for (int i = 0; i < nameAndValuePairs.length; i += 2) {
            final String name = (String) nameAndValuePairs[i];
            @SuppressWarnings("unchecked")
            final Map<String, Object> values = (Map<String, Object>) nameAndValuePairs[i + 1];
            names.add(name);
            final NamedCollection collection = mock(NamedCollection.class);
            when(collection.getAll()).thenReturn(values);
            when(dataStoring.getNamedCollection(name)).thenReturn(collection);
        }
        when(dataStoring.getNamedCollectionNames()).thenReturn(names);
    }

    private void stubEventHistory(final EventHistoryInspection inspection) {
        when(dataQueuing.inspectEventHistory(anyInt())).thenReturn(inspection);
    }

    private static EventHistoryInspection.Entry historyEntry(
            final long hash, final long timestamp) {
        final EventHistoryInspection.Entry entry = mock(EventHistoryInspection.Entry.class);
        when(entry.getEventHash()).thenReturn(hash);
        when(entry.getTimestamp()).thenReturn(timestamp);
        return entry;
    }

    private static EventHistoryInspection eventHistory(
            final String error,
            final String location,
            final int count,
            final boolean truncated,
            final EventHistoryInspection.Entry... entries) {
        final EventHistoryInspection inspection = mock(EventHistoryInspection.class);
        when(inspection.getError()).thenReturn(error);
        when(inspection.getLocation()).thenReturn(location);
        when(inspection.getCount()).thenReturn(count);
        when(inspection.isTruncated()).thenReturn(truncated);
        when(inspection.getEntries()).thenReturn(Arrays.asList(entries));
        return inspection;
    }

    private void stubDatastore(final String name, final Map<String, Object> values) {
        when(dataStoring.getNamedCollectionNames()).thenReturn(Collections.singletonList(name));
        final NamedCollection collection = mock(NamedCollection.class);
        when(collection.getAll()).thenReturn(values);
        when(dataStoring.getNamedCollection(name)).thenReturn(collection);
    }

    private void stubQueue(final String name, final DataQueueInspection inspection) {
        when(dataQueuing.getDataQueueNames()).thenReturn(Collections.singletonList(name));
        when(dataQueuing.inspectDataQueue(eq(name), anyInt(), anyInt())).thenReturn(inspection);
    }

    private static DataEntity entity(final String id, final long timestamp, final String data) {
        return new DataEntity(id, new Date(timestamp), data);
    }

    private static DataQueueInspection inspection(
            final String error,
            final String location,
            final int count,
            final boolean truncated,
            final DataEntity... entries) {
        final DataQueueInspection inspection = mock(DataQueueInspection.class);
        when(inspection.getError()).thenReturn(error);
        when(inspection.getLocation()).thenReturn(location);
        when(inspection.getCount()).thenReturn(count);
        when(inspection.isTruncated()).thenReturn(truncated);
        when(inspection.getEntries()).thenReturn(Arrays.asList(entries));
        return inspection;
    }

    private static DataQueueInspection inspectionFromList(final List<DataEntity> entries) {
        return inspection(
                null, "databases", entries.size(), false, entries.toArray(new DataEntity[0]));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(final Map<String, Object> source, final String key) {
        final Object value = source.get(key);
        assertNotNull("missing key " + key, value);
        return (Map<String, Object>) value;
    }
}
