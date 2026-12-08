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

import com.adobe.marketing.mobile.MobileCore;
import com.adobe.marketing.mobile.services.DataEntity;
import com.adobe.marketing.mobile.services.DataQueueInspection;
import com.adobe.marketing.mobile.services.DataQueuing;
import com.adobe.marketing.mobile.services.DataStoring;
import com.adobe.marketing.mobile.services.EventHistoryInspection;
import com.adobe.marketing.mobile.services.NamedCollection;
import com.adobe.marketing.mobile.services.ServiceProvider;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Collects the Adobe Mobile SDK's persisted state through the read-only inspection APIs of core.
 * Everything that touches those APIs lives in this class, so a host app running an older core fails
 * here (with a {@link LinkageError} or {@link UnsupportedOperationException}) and the caller can
 * report "unsupported core" instead of crashing.
 */
final class SdkStateCollector {

    static final int MAX_QUEUE_ENTRIES = 50;
    static final int MAX_EVENT_HISTORY_ENTRIES = 50;
    static final int MAX_ENTRY_CHARS = 2000;
    static final int MAX_TOTAL_CHARS = 500_000;
    // Largest integer a JSON number (a double in the browser) holds exactly: 2^53 - 1.
    static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    private static final String V4_PREFERENCES = "APP_MEASUREMENT_CACHE";
    private static final String V4_INSTALL_DATE = "ADMS_InstallDate";
    private static final String V4_PRIVACY_KEY = "PrivacyStatus";
    private static final String V5_IDENTITY = "visitorIDServiceDataStore";
    private static final String V5_VISITOR_ID = "ADOBEMOBILE_VISITOR_ID";
    private static final String V5_MOBILE_SERVICES = "ADBMobileServices";
    private static final String LOCATION_CACHE = "cache";

    static final String STATUS_OK = "ok";
    static final String STATUS_PARTIAL = "partial";

    private SdkStateCollector() {}

    static Map<String, Object> collect() {
        final Budget budget = new Budget(MAX_TOTAL_CHARS);
        final ServiceProvider services = ServiceProvider.getInstance();
        boolean partial = false;

        final Map<String, Object> datastores = new LinkedHashMap<>();
        final DataStoring dataStoring = services.getDataStoreService();
        for (final String name : dataStoring.getNamedCollectionNames()) {
            final Map<String, Object> entry = new LinkedHashMap<>();
            try {
                final NamedCollection collection = dataStoring.getNamedCollection(name);
                if (collection == null) {
                    entry.put("error", "collection unavailable");
                    partial = true;
                } else {
                    for (final Map.Entry<String, Object> item : collection.getAll().entrySet()) {
                        entry.put(item.getKey(), jsonSafe(item.getValue(), budget));
                    }
                }
            } catch (final RuntimeException e) {
                entry.clear();
                entry.put("error", String.valueOf(e.getMessage()));
                partial = true;
            }
            datastores.put(name, entry);
        }

        final Map<String, Object> queues = new LinkedHashMap<>();
        final DataQueuing dataQueuing = services.getDataQueueService();
        for (final String name : dataQueuing.getDataQueueNames()) {
            final DataQueueInspection inspection =
                    dataQueuing.inspectDataQueue(name, MAX_QUEUE_ENTRIES, MAX_ENTRY_CHARS);
            final Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("location", inspection.getLocation());
            if (inspection.getError() != null) {
                entry.put("error", inspection.getError());
                partial = true;
            } else {
                entry.put("count", inspection.getCount());
                final List<Map<String, Object>> items = new ArrayList<>();
                for (final DataEntity dataEntity : inspection.getEntries()) {
                    if (!budget.tryConsume(length(dataEntity.getData()))) {
                        break;
                    }
                    final Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", dataEntity.getUniqueIdentifier());
                    item.put("timestamp", dataEntity.getTimestamp().getTime());
                    item.put("data", dataEntity.getData());
                    items.add(item);
                }
                entry.put("items", items);
                if (inspection.isTruncated() || items.size() < inspection.getEntries().size()) {
                    budget.truncated = true;
                }
            }
            queues.put(name, entry);
        }

        // A null location means no Event History database exists, so it is left out entirely.
        final Map<String, Object> eventHistory =
                describeEventHistory(
                        dataQueuing.inspectEventHistory(MAX_EVENT_HISTORY_ENTRIES), budget);
        if (eventHistory != null && eventHistory.containsKey("error")) {
            partial = true;
        }

        final Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("sdkVersion", MobileCore.extensionVersion());
        meta.put("truncated", budget.truncated);
        meta.put("empty", datastores.isEmpty() && queues.isEmpty() && eventHistory == null);

        final Map<String, Object> result = new HashMap<>();
        result.put("status", partial ? STATUS_PARTIAL : STATUS_OK);
        result.put("datastores", datastores);
        result.put("queues", queues);
        if (eventHistory != null) {
            result.put("eventHistory", eventHistory);
        }
        result.put("migration", describeMigration(datastores, queues, eventHistory));
        result.put("meta", meta);
        return result;
    }

    /**
     * Core keeps no migration flags: it decides what to migrate by checking for leftover legacy
     * keys. This repeats those checks over what was already collected, so it only reflects the
     * stores visible to the snapshot. Names mirror core's internal MigrationConstants.
     */
    private static Map<String, Object> describeMigration(
            final Map<String, Object> datastores,
            final Map<String, Object> queues,
            final Map<String, Object> eventHistory) {
        final boolean v4Present = datastores.containsKey(V4_PREFERENCES);
        final boolean lifecyclePending = hasKey(datastores, V4_PREFERENCES, V4_INSTALL_DATE);
        final boolean configurationPending = hasKey(datastores, V4_PREFERENCES, V4_PRIVACY_KEY);
        final boolean visitorIdPending = hasKey(datastores, V5_IDENTITY, V5_VISITOR_ID);

        final List<String> legacyCacheQueues = new ArrayList<>();
        for (final Map.Entry<String, Object> queue : queues.entrySet()) {
            if (LOCATION_CACHE.equals(((Map<?, ?>) queue.getValue()).get("location"))) {
                legacyCacheQueues.add(queue.getKey());
            }
        }
        final boolean historyInCache =
                eventHistory != null && LOCATION_CACHE.equals(eventHistory.get("location"));

        final Map<String, Object> section = new LinkedHashMap<>();
        section.put("v4PreferencesPresent", v4Present);
        section.put("v4LifecyclePending", lifecyclePending);
        section.put("v4ConfigurationPending", configurationPending);
        section.put("visitorIdMigrationPending", visitorIdPending);
        section.put("v5LegacyDataPresent", !isEmpty(datastores, V5_MOBILE_SERVICES));
        section.put("legacyCacheQueues", legacyCacheQueues);
        section.put("eventHistoryInLegacyCache", historyInCache);
        section.put(
                "pending",
                lifecyclePending
                        || configurationPending
                        || visitorIdPending
                        || !legacyCacheQueues.isEmpty()
                        || historyInCache);
        return section;
    }

    private static boolean hasKey(
            final Map<String, Object> datastores, final String store, final String key) {
        final Object entry = datastores.get(store);
        return entry instanceof Map && ((Map<?, ?>) entry).containsKey(key);
    }

    private static boolean isEmpty(final Map<String, Object> datastores, final String store) {
        final Object entry = datastores.get(store);
        return !(entry instanceof Map) || ((Map<?, ?>) entry).isEmpty();
    }

    private static Map<String, Object> describeEventHistory(
            final EventHistoryInspection history, final Budget budget) {
        if (history.getLocation() == null) {
            return null;
        }

        final Map<String, Object> section = new LinkedHashMap<>();
        section.put("location", history.getLocation());
        if (history.getError() != null) {
            section.put("error", history.getError());
            return section;
        }

        section.put("count", history.getCount());
        final List<Map<String, Object>> items = new ArrayList<>();
        for (final EventHistoryInspection.Entry historyEntry : history.getEntries()) {
            final Map<String, Object> item = new LinkedHashMap<>();
            item.put("eventHash", safeNumber(historyEntry.getEventHash()));
            item.put("timestamp", safeNumber(historyEntry.getTimestamp()));
            items.add(item);
        }
        section.put("items", items);
        if (history.isTruncated()) {
            budget.truncated = true;
        }
        return section;
    }

    private static Object jsonSafe(final Object value, final Budget budget) {
        if (value instanceof Set) {
            final List<Object> list = new ArrayList<>();
            for (final Object element : (Set<?>) value) {
                list.add(jsonSafe(element, budget));
            }
            return list;
        }

        if (value instanceof String) {
            String text = (String) value;
            if (text.length() > MAX_ENTRY_CHARS) {
                text = text.substring(0, MAX_ENTRY_CHARS);
                budget.truncated = true;
            }
            if (!budget.tryConsume(text.length())) {
                return "";
            }
            return text;
        }

        if (value instanceof Long) {
            return safeNumber((Long) value);
        }

        return value;
    }

    /**
     * JSON numbers are doubles in the browser, so a long beyond 2^53 loses precision when the
     * Assurance UI shows it (for example a double stored as raw long bits). Such values are sent as
     * text instead.
     */
    static Object safeNumber(final long value) {
        if (value > MAX_SAFE_INTEGER || value < -MAX_SAFE_INTEGER) {
            return Long.toString(value);
        }
        return Long.valueOf(value);
    }

    private static int length(final String text) {
        return text == null ? 0 : text.length();
    }

    private static final class Budget {
        private int remaining;
        private boolean truncated = false;

        Budget(final int total) {
            this.remaining = total;
        }

        boolean tryConsume(final int chars) {
            if (chars > remaining) {
                truncated = true;
                remaining = 0;
                return false;
            }
            remaining -= chars;
            return true;
        }
    }
}
