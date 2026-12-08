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

import android.app.Application;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;
import androidx.test.core.app.ApplicationProvider;
import com.adobe.marketing.mobile.MobileCore;
import com.adobe.marketing.mobile.services.DataEntity;
import com.adobe.marketing.mobile.services.DataQueue;
import com.adobe.marketing.mobile.services.DataQueueInspection;
import com.adobe.marketing.mobile.services.NamedCollection;
import com.adobe.marketing.mobile.services.ServiceProvider;
import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * Takes a real snapshot on a real device against real SQLite databases and SharedPreferences, with
 * no mocks. The snapshot JSON is written to logcat under the tag {@code SdkStateSnapshot}.
 */
public class SdkStateSnapshotDeviceTest {

    private static final String STORE_NAME = "AdobeMobile_PocDeviceTest";
    private static final String QUEUE_NAME = "com.adobe.module.pocdevicetest";
    private static final String MISSING_QUEUE_NAME = "com.adobe.module.pocmissing";

    private Context context;
    private NamedCollection store;
    private DataQueue queue;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        MobileCore.setApplication((Application) context.getApplicationContext());

        store = ServiceProvider.getInstance().getDataStoreService().getNamedCollection(STORE_NAME);
        store.setString("ecid", "1234567890");
        store.setInt("count", 3);
        final Map<String, String> map = new HashMap<>();
        map.put("k", "v");
        store.setMap("map", map);

        queue = ServiceProvider.getInstance().getDataQueueService().getDataQueue(QUEUE_NAME);
        queue.clear();
        queue.add(new DataEntity("{\"hit\":1}"));
        queue.add(new DataEntity("{\"hit\":2}"));
    }

    @After
    public void tearDown() {
        // The queue service caches instances by name, so only clear here and delete the files
        // once after the whole class (closing or deleting would break the next test).
        store.removeAll();
        queue.clear();
    }

    @AfterClass
    public static void deleteFiles() {
        final Context appContext = ApplicationProvider.getApplicationContext();
        appContext.deleteDatabase(QUEUE_NAME);
        new File(appContext.getApplicationInfo().dataDir, "shared_prefs/" + STORE_NAME + ".xml")
                .delete();
    }

    @Test
    public void snapshot_ofRealStorage_containsSeededStoreAndQueue() throws Exception {
        final Map<String, Object> snapshot = SdkStateCollector.collect();
        final JSONObject json = new JSONObject(snapshot);
        Log.i("SdkStateSnapshot", json.toString(2));

        Assert.assertEquals("ok", json.getString("status"));

        final JSONObject seeded = json.getJSONObject("datastores").getJSONObject(STORE_NAME);
        Assert.assertEquals("1234567890", seeded.getString("ecid"));
        Assert.assertEquals(3, seeded.getInt("count"));
        Assert.assertTrue(seeded.getString("map").contains("\"k\""));

        final JSONObject queueJson = json.getJSONObject("queues").getJSONObject(QUEUE_NAME);
        Assert.assertEquals(2, queueJson.getInt("count"));
        Assert.assertEquals("databases", queueJson.getString("location"));
        Assert.assertEquals(2, queueJson.getJSONArray("items").length());
        Assert.assertEquals(
                "{\"hit\":1}", queueJson.getJSONArray("items").getJSONObject(0).getString("data"));

        Assert.assertFalse(json.getJSONObject("meta").getBoolean("empty"));
    }

    @Test
    public void snapshot_onlyContainsSdkStores() throws Exception {
        context.getSharedPreferences("host_app_prefs", 0).edit().putString("a", "b").commit();
        try {
            final JSONObject json = new JSONObject(SdkStateCollector.collect());
            Assert.assertFalse(json.getJSONObject("datastores").has("host_app_prefs"));
        } finally {
            context.getSharedPreferences("host_app_prefs", 0).edit().clear().commit();
            new File(context.getApplicationInfo().dataDir, "shared_prefs/host_app_prefs.xml")
                    .delete();
        }
    }

    @Test
    public void inspect_missingQueue_failsAndCreatesNoFile() {
        final File file = context.getDatabasePath(MISSING_QUEUE_NAME);
        Assert.assertFalse(file.exists());

        final DataQueueInspection result =
                ServiceProvider.getInstance()
                        .getDataQueueService()
                        .inspectDataQueue(MISSING_QUEUE_NAME, 10, 100);

        Assert.assertEquals("database not found", result.getError());
        Assert.assertFalse("read must not create the database", file.exists());
    }

    @Test
    public void inspect_doesNotModifyTheDatabaseFile() throws Exception {
        final File file = context.getDatabasePath(QUEUE_NAME);
        final byte[] before = Files.readAllBytes(file.toPath());

        final DataQueueInspection result =
                ServiceProvider.getInstance()
                        .getDataQueueService()
                        .inspectDataQueue(QUEUE_NAME, 10, 100);

        Assert.assertNull(result.getError());
        Assert.assertEquals(2, result.getCount());
        Assert.assertArrayEquals(before, Files.readAllBytes(file.toPath()));
    }

    @Test
    public void snapshot_includesRealEventHistoryMostRecentFirst() throws Exception {
        final File file = context.getDatabasePath("com.adobe.module.core.eventhistory");
        final boolean existedBefore = file.exists();
        final long newest = System.currentTimeMillis() + 1_000_000_000L;

        final SQLiteDatabase database = SQLiteDatabase.openOrCreateDatabase(file, null);
        database.execSQL(
                "CREATE TABLE IF NOT EXISTS Events (eventHash INTEGER, timestamp INTEGER);");
        for (int i = 0; i < 3; i++) {
            database.execSQL(
                    "INSERT INTO Events (eventHash, timestamp) VALUES (?, ?)",
                    new Object[] {777000L + i, newest + i});
        }
        database.close();

        try {
            final JSONObject json = new JSONObject(SdkStateCollector.collect());
            Log.i("SdkStateSnapshot", json.toString(2));

            final JSONObject history = json.getJSONObject("eventHistory");
            Assert.assertEquals("databases", history.getString("location"));
            Assert.assertTrue(history.getInt("count") >= 3);
            final JSONArray items = history.getJSONArray("items");
            Assert.assertEquals(777002L, items.getJSONObject(0).getLong("eventHash"));
            Assert.assertEquals(newest + 2, items.getJSONObject(0).getLong("timestamp"));
            Assert.assertEquals(777001L, items.getJSONObject(1).getLong("eventHash"));
        } finally {
            final SQLiteDatabase cleanup = SQLiteDatabase.openOrCreateDatabase(file, null);
            cleanup.execSQL("DELETE FROM Events WHERE eventHash BETWEEN 777000 AND 777002");
            cleanup.close();
            if (!existedBefore) {
                context.deleteDatabase("com.adobe.module.core.eventhistory");
            }
        }
    }

    @Test
    public void snapshot_withoutEventHistoryDatabase_omitsTheSection() throws Exception {
        final File file = context.getDatabasePath("com.adobe.module.core.eventhistory");
        Assume.assumeFalse("core already created its own Event History database", file.exists());

        final JSONObject json = new JSONObject(SdkStateCollector.collect());

        Assert.assertFalse(json.has("eventHistory"));
        Assert.assertFalse("read must not create the database", file.exists());
    }
}
