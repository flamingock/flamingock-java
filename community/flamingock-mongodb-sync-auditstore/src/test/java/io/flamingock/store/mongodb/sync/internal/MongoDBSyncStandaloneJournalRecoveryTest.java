/*
 * Copyright 2026 Flamingock (https://www.flamingock.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.flamingock.store.mongodb.sync.internal;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import io.flamingock.core.kit.audit.AuditEntryTestFactory;
import io.flamingock.internal.common.core.audit.AuditEntry;
import io.flamingock.internal.common.core.audit.AuditTxType;
import io.flamingock.internal.common.core.feature.Features;
import io.flamingock.internal.common.core.journal.JournalEvent;
import io.flamingock.internal.core.configuration.community.CommunityConfiguration;
import io.flamingock.internal.core.journal.JournalEventSequencerFactory;
import io.flamingock.internal.util.FeatureFlag;
import io.flamingock.internal.util.id.RunnerId;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

@Testcontainers
class MongoDBSyncStandaloneJournalRecoveryTest {

    private static final String STREAM_ID = "standalone-stage";
    private static final int MONGO_PORT = 27017;

    @Container
    static final GenericContainer<?> MONGO = new GenericContainer<>(DockerImageName.parse("mongo:4.4.6"))
            .withExposedPorts(MONGO_PORT)
            .withCommand("mongod", "--bind_ip_all");

    @Test
    @DisplayName("recovers a duplicate journal position on MongoDB 4.4.6 standalone")
    void retriesAtNextPositionOnStandalone() {
        String uri = "mongodb://" + MONGO.getHost() + ":" + MONGO.getMappedPort(MONGO_PORT);
        try (MongoClient client = MongoClients.create(uri)) {
            MongoDatabase database = client.getDatabase("standaloneJournalRecovery");
            Document topology = database.runCommand(new Document("isMaster", 1));
            assertNull(topology.getString("setName"), "MongoDB must be standalone");

            WriteConcern durableWrite = WriteConcern.MAJORITY.withJournal(true);
            MongoDBSyncAuditRepository auditRepository = new MongoDBSyncAuditRepository(database, "audit",
                    ReadConcern.MAJORITY, ReadPreference.primary(), durableWrite);
            MongoDBSyncJournalEventStore journal = new MongoDBSyncJournalEventStore(database, "journal",
                    ReadConcern.MAJORITY, ReadPreference.primary(), durableWrite);
            FeatureFlag.enable(Features.JOURNAL_EVENTS);
            try {
                journal.initialize(true);
                MongoDBSyncAuditPersistence writer = persistence(auditRepository, journal);
                // Both sequencers start from the empty stream: the second writer will try position 1 again.
                MongoDBSyncAuditPersistence staleWriter = persistence(auditRepository, journal);

                assertFalse(writer.writeEntry(auditEntry("first")).isError());
                assertTail(journal, 1L, "first");
                assertFalse(staleWriter.writeEntry(auditEntry("second")).isError());
                assertTail(journal, 2L, "second");

                List<String> auditChangeIds = staleWriter.getAuditHistory().stream()
                        .map(AuditEntry::getChangeId)
                        .sorted()
                        .collect(Collectors.toList());
                assertEquals(Arrays.asList("first", "second"), auditChangeIds);
            } finally {
                FeatureFlag.remove(Features.JOURNAL_EVENTS);
            }
        }
    }

    private MongoDBSyncAuditPersistence persistence(MongoDBSyncAuditRepository repository,
                                                    MongoDBSyncJournalEventStore journal) {
        MongoDBSyncAuditPersistence persistence = new MongoDBSyncAuditPersistence(
                new CommunityConfiguration(), repository, journal,
                new JournalEventSequencerFactory(journal).forStream(STREAM_ID), false, null, true);
        persistence.initialize(RunnerId.generate());
        return persistence;
    }

    private static AuditEntry auditEntry(String changeId) {
        return AuditEntryTestFactory.createTestAuditEntry(
                changeId, AuditEntry.Status.APPLIED, AuditTxType.NON_TX, (Class<?>) null);
    }

    private static void assertTail(MongoDBSyncJournalEventStore journal, long sequence, String changeId) {
        JournalEvent<AuditEntry> tail = journal.getLastEventByStream(STREAM_ID)
                .orElseThrow(() -> new AssertionError("Expected a persisted journal event"));
        assertEquals(sequence, tail.getStreamSequence());
        assertEquals(changeId, tail.getData().getChangeId());
    }
}
