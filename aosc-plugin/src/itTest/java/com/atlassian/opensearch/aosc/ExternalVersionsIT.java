/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc;

import com.atlassian.opensearch.aosc.action.start.StartMigrationAction;
import com.atlassian.opensearch.aosc.action.start.StartMigrationRequest;
import com.atlassian.opensearch.aosc.model.MigrationMetadata;
import com.atlassian.opensearch.aosc.model.MigrationRequest;
import com.atlassian.opensearch.aosc.model.MigrationRequestOptions;
import com.atlassian.opensearch.aosc.model.transform.InlineTransformScript;

import org.opensearch.action.delete.DeleteRequest;
import org.opensearch.action.get.GetRequest;
import org.opensearch.action.index.IndexRequest;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.unit.TimeValue;
import org.opensearch.index.VersionType;
import org.opensearch.index.engine.VersionConflictEngineException;
import org.opensearch.test.OpenSearchIntegTestCase.ClusterScope;
import org.opensearch.test.OpenSearchIntegTestCase.Scope;

import java.util.Map;

@ClusterScope(scope = Scope.SUITE, numDataNodes = 2, numClientNodes = 0)
public class ExternalVersionsIT extends AoscIntegTestBase {

    @Override
    protected Settings nodeSettings(int nodeOrdinal) {
        return Settings.builder()
            .put(super.nodeSettings(nodeOrdinal))
            .put("aosc.backfill.controller.type", "fixed")
            .put("aosc.backfill.controller.batch.size", 1)
            .put("aosc.backfill.read.page_size", 25)
            .build();
    }

    private void create(String name, int shards) {
        createIndex(
            name,
            Settings.builder()
                .put("index.number_of_shards", shards)
                .put("index.number_of_replicas", 0)
                .put("index.gc_deletes", "1h")
                .put("index.soft_deletes.retention.operations", 10000)
                .build()
        );
        ensureGreen(name);
    }

    private void write(String name, String id, long version, String routing) {
        client().index(
            new IndexRequest(name).id(id)
                .routing(routing)
                .source(Map.of("value", version))
                .versionType(VersionType.EXTERNAL_GTE)
                .version(version)
        ).actionGet();
    }

    private void remove(String name, String id, long version) {
        client().delete(new DeleteRequest(name, id).versionType(VersionType.EXTERNAL_GTE).version(version)).actionGet();
    }

    public void testLiveAndDeletedVersionsSurviveAliasSwap() throws Exception {
        String source = indexName("versions-source");
        String target = indexName("versions-target");
        String alias = indexName("versions-alias");
        create(source, 1);
        create(target, 1);
        client().admin().indices().prepareAliases().addAlias(source, alias).get();

        write(alias, "live", 9, null);
        write(alias, "gone", 7, null);
        remove(alias, "gone", 9);
        remove(alias, "absent", 9);
        remove(alias, "recreated", 9);
        write(alias, "recreated", 9, null);
        write(alias, "zero", 0, null);
        write(alias, "large", 9007199254740993L, null);
        for (String id : new String[] { "live", "gone", "absent" }) {
            expectThrows(VersionConflictEngineException.class, () -> write(alias, id, 8, null));
        }
        flushAndRefresh(source);
        // The source delete must be covered by the historical scan, even if the global checkpoint lags.
        assertBusy(
            () -> assertTrue(
                client().admin().indices().prepareStats(source).get().getShards()[0].getSeqNoStats().getGlobalCheckpoint() >= 3
            )
        );
        startMigration(source, target, alias, null, new MigrationRequestOptions().setVersionType("external_gte"));
        assertMigrationCompleted(source, 90);
        assertTrue(getStatus(source).body().options().preserveVersions());
        assertBusy(() -> {
            var shard = getStatus(source).body().shards().get(0);
            assertNotNull(shard);
            assertTrue(shard.backfillCutoffSeqNo() >= 3);
            assertTrue(shard.meta().getBoolean(MigrationMetadata.DELETE_HISTORY_COMPLETE));
        });

        assertEquals(target, client().get(new GetRequest(alias, "live")).actionGet().getIndex());
        assertEquals(9L, client().get(new GetRequest(alias, "live")).actionGet().getVersion());
        assertEquals(9L, client().get(new GetRequest(alias, "recreated")).actionGet().getVersion());
        assertEquals(0L, client().get(new GetRequest(alias, "zero")).actionGet().getVersion());
        assertEquals(9007199254740993L, client().get(new GetRequest(alias, "large")).actionGet().getVersion());
        for (String id : new String[] { "live", "gone", "absent" }) {
            expectThrows(VersionConflictEngineException.class, () -> write(alias, id, 8, null));
            write(alias, id, 9, null);
            write(alias, id, 10, null);
        }
    }

    public void testDeleteAwareTransformAndOrderedReplay() throws Exception {
        String source = indexName("versioned-src");
        String target = indexName("versioned-tgt");
        String alias = indexName("versioned-alias");
        create(source, 1);
        create(target, 2);
        write(source, "dup", 1, null);
        remove(source, "before", 400);
        for (int i = 0; i < 300; i++) {
            write(source, "doc-" + i, i + 10, "custom");
        }
        flushAndRefresh(source);
        InlineTransformScript script = new InlineTransformScript(DELETE_AWARE_PREFIX_SCRIPT, null);
        script.setApplyToDeletes(true);
        MigrationRequest request = new MigrationRequest().setSourceIndex(source)
            .setTargetIndex(target)
            .setAlias(alias)
            .setTransformScript(script)
            .setOptions(new MigrationRequestOptions().setVersionType("external_gte"));
        assertTrue(client().execute(StartMigrationAction.INSTANCE, new StartMigrationRequest(request)).actionGet().body().accepted());
        assertBusyWithFixedSleepTime(
            () -> assertTrue(client().get(new GetRequest(target, "t-dup").routing("t-dup")).actionGet().isExists()),
            TimeValue.timeValueSeconds(60),
            TimeValue.timeValueMillis(20)
        );
        for (int version = 2; version <= 9; version++) {
            write(source, "dup", version, null);
            write(source, "dup", version, null);
        }
        remove(source, "during", 400);
        write(source, "doc-299", 400, "custom");
        assertMigrationCompleted(source, 120);
        assertEquals(400L, client().get(new GetRequest(alias, "t-doc-299").routing("t-doc-299")).actionGet().getVersion());
        assertEquals(9L, client().get(new GetRequest(alias, "t-dup").routing("t-dup")).actionGet().getVersion());
        client().delete(new DeleteRequest(alias, "t-dup").routing("t-dup").versionType(VersionType.EXTERNAL_GTE).version(10)).actionGet();
        for (String id : new String[] { "t-before", "t-during" }) {
            expectThrows(VersionConflictEngineException.class, () -> write(alias, id, 399, id));
        }
        expectThrows(VersionConflictEngineException.class, () -> write(alias, "t-dup", 9, "t-dup"));
    }

    public void testDefaultStillUsesInternalVersions() throws Exception {
        String source = indexName("default-src");
        String target = indexName("default-tgt");
        createSourceAndTarget(source, target, 1, 1);
        write(source, "doc", 99, null);
        startMigration(source, target, indexName("default-alias"), null);
        assertMigrationCompleted(source, 90);
        assertFalse(getStatus(source).body().options().preserveVersions());
        // If the checkpoint lags, both backfill and replay may write the document.
        long version = client().get(new GetRequest(target, "doc")).actionGet().getVersion();
        assertTrue("unexpected internal version " + version, version == 1 || version == 2);
    }
}
