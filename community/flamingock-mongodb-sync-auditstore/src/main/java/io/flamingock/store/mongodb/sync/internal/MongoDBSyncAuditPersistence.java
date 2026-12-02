/*
 * Copyright 2023 Flamingock (https://www.flamingock.io)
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

import com.mongodb.client.ClientSession;
import io.flamingock.internal.common.core.audit.AuditEntry;
import io.flamingock.internal.common.core.context.RuntimeContext;
import io.flamingock.internal.common.core.feature.Features;
import io.flamingock.internal.common.core.journal.DuplicateStreamSequenceException;
import io.flamingock.internal.common.core.journal.JournalEvent;
import io.flamingock.internal.common.core.external.ExecutionWrapper;
import io.flamingock.internal.core.configuration.community.CommunityConfigurable;
import io.flamingock.internal.core.context.BasicRuntimeContext;
import io.flamingock.internal.core.external.store.audit.community.AbstractCommunityAuditPersistence;
import io.flamingock.internal.core.journal.JournalEventSequencer;
import io.flamingock.internal.util.FeatureFlag;
import io.flamingock.internal.util.Result;
import io.flamingock.internal.util.id.RunnerId;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

public class MongoDBSyncAuditPersistence extends AbstractCommunityAuditPersistence {

    private final MongoDBSyncAuditRepository auditRepository;
    private final MongoDBSyncJournalEventStore journalEventStore;
    private final JournalEventSequencer journalEventSequencer;
    private final boolean supportsTransactions;
    private final ExecutionWrapper txWrapper;
    private final boolean autoCreate;

    /**
     * @param localConfiguration local Community configuration
     * @param auditRepository audit state repository
     * @param journalEventStore journal event store
     * @param journalEventSequencer sequencer for this persistence stream
     * @param supportsTransactions whether journal and audit writes must share a MongoDB transaction
     * @param txWrapper transaction wrapper; must be non-null if and only if transactions are supported
     * @param autoCreate whether required MongoDB collections and indexes may be created
     */
    public MongoDBSyncAuditPersistence(CommunityConfigurable localConfiguration,
                                       MongoDBSyncAuditRepository auditRepository,
                                       MongoDBSyncJournalEventStore journalEventStore,
                                       JournalEventSequencer journalEventSequencer,
                                       boolean supportsTransactions,
                                       ExecutionWrapper txWrapper,
                                       boolean autoCreate) {
        super(localConfiguration);
        this.auditRepository = auditRepository;
        this.journalEventStore = journalEventStore;
        this.journalEventSequencer = journalEventSequencer;
        this.supportsTransactions = supportsTransactions;
        this.txWrapper = validateTransactionWrapper(supportsTransactions, txWrapper);
        this.autoCreate = autoCreate;
    }

    private static ExecutionWrapper validateTransactionWrapper(boolean supportsTransactions,
                                                               ExecutionWrapper txWrapper) {
        if (supportsTransactions) {
            return Objects.requireNonNull(
                    txWrapper,
                    "txWrapper is required when transactions are supported"
            );
        }
        if (txWrapper != null) {
            throw new IllegalArgumentException("txWrapper must be null when transactions are not supported");
        }
        return null;
    }

    @Override
    protected void doInitialize(RunnerId runnerId) {
        auditRepository.initialize(autoCreate);
        // Creating the indexes is what brings the journal collection into existence — there is no explicit
        // createCollection call — so skipping this keeps it from ever appearing. It must stay in step with the
        // append in writeEntry: skipping setup while still appending would let insertOne create the collection
        // implicitly and without indexes, voiding the unique (streamId, streamSequence) and eventId guarantees.
        FeatureFlag.ifEnabled(Features.JOURNAL_EVENTS, () -> journalEventStore.initialize(autoCreate));
    }


    @Override
    public List<AuditEntry> getAuditHistory() {
        return auditRepository.getAuditHistory();
    }

    @Override
    public Result writeEntry(AuditEntry auditEntry) {
        // Read once rather than per branch: the journal append and the audit write shape are two halves of one
        // model. With events, the audit record is the change's current state and the journal is the history;
        // without them, the audit record set is itself the history.
        if (FeatureFlag.isEnabled(Features.JOURNAL_EVENTS)) {
            if (!supportsTransactions) {
                return writeJournalAndAuditWithoutTransaction(auditEntry);
            }
            return writeJournalAndAuditInTransaction(auditEntry);
        } else {
            return auditRepository.append(auditEntry);
        }
    }

    private Result writeJournalAndAuditInTransaction(AuditEntry auditEntry) {
        Result result = retryJournalTransaction(attempt -> {
            RuntimeContext context = new BasicRuntimeContext("write-changeState-" + auditEntry.getChangeId());
            return executeJournalTransaction(context, runtimeContext -> {
                ClientSession session = runtimeContext.getContext().getRequiredDependencyValue(ClientSession.class);
                appendMarkedJournalEvent(auditEntry, session, attempt);
                Result auditResult = auditRepository.save(session, auditEntry);
                if (auditResult.isError()) {
                    throw new IllegalStateException("MongoDB history write failed", ((Result.Error) auditResult).getError());
                }
                return auditResult;
            });
        });
        // Spends the stream position, and only a committed transaction may reach this line. In general a
        // normal return from wrapExecution does NOT mean commit — a FailedStep result is returned
        // after a rollback, without an exception. It is sound here because this operation returns a
        // Result, which can never be a FailedStep, so the commit branch is the only graceful path; a
        // failing commit is caught and rethrown as DatabaseTransactionException. Keep that true: an
        // operation that could return a failed step would silently burn a position and gap the stream,
        // and a contiguous sequence is what lets a consumer tell "in flight" from "lost".
        journalEventSequencer.confirm();
        return result;
    }

    /**
     * Persists journal and current audit state when the concrete MongoDB deployment does not support
     * transactions. The journal is written and its sequence confirmed first so a failure cannot leave an
     * audit state without its corresponding historical event. Consequently, a later audit-state failure can
     * leave a durable journal event while the current-state projection remains stale; this is the explicitly
     * accepted best-effort behavior for non-transactional deployments.
     */
    private Result writeJournalAndAuditWithoutTransaction(AuditEntry auditEntry) {
        appendStandaloneAndConfirm(auditEntry);
        return auditRepository.save(auditEntry);
    }

    private Result appendStandaloneAndConfirm(AuditEntry payload) {
        Result result = journalEventSequencer.retryOnceOnCollision(journalEventStore::getMajorityCommittedTail,
                () -> appendEventFrom(payload, null));
        journalEventSequencer.confirm();
        return result;
    }

    private static final class JournalAttempt {
        private ExecutionWrapper.RepeatableOperationFailure marked;
    }

    private Result retryJournalTransaction(Function<JournalAttempt, Result> transaction) {
        return journalEventSequencer.retryOnceOnCollision(journalEventStore::getMajorityCommittedTail, () -> {
            JournalAttempt attempt = new JournalAttempt();
            try {
                return transaction.apply(attempt);
            } catch (ExecutionWrapper.SafelyRepeatableFailure safe) {
                if (txWrapper instanceof ExecutionWrapper.RepeatableFailureBoundary
                        && attempt.marked != null && safe.getMarkedOperation() == attempt.marked) {
                    throw safe.getFailure();
                }
                throw safe;
            } catch (DuplicateStreamSequenceException unconfirmed) {
                // A direct collision from an unsupported wrapper or its setup/cleanup is not proof of rollback.
                throw new IllegalStateException("MongoDB transaction collision was not confirmed safe to retry", unconfirmed);
            }
        });
    }

    /**
     * Appends supplied audit history using its execution/change/state key, independently of the journal flag.
     *
     * @param entry historical audit entry to preserve
     * @return the repository write result
     */
    @Override
    public Result append(AuditEntry entry) {
        return auditRepository.append(entry);
    }

    /**
     * Durably appends a CHANGE_STATE event to this persistence stream without writing audit records.
     * Transaction-capable deployments use an owned session, independent of any ambient business transaction.
     * Other deployments use a standalone journal insert. The stream position is confirmed only after success.
     *
     * @param payload source audit entry preserved in the event
     * @return the durable journal write result
     * @throws IllegalStateException if journal events are disabled or a contribution reports failure
     */
    @Override
    public Result appendEventFrom(AuditEntry payload) {
        if (!supportsTransactions) {
            return appendStandaloneAndConfirm(payload);
        }
        Result result = retryJournalTransaction(attempt -> {
            RuntimeContext context = new BasicRuntimeContext("append-journal-" + UUID.randomUUID());
            return executeJournalTransaction(context, runtimeContext -> {
                ClientSession session = runtimeContext.getContext().getRequiredDependencyValue(ClientSession.class);
                return appendMarkedJournalEvent(payload, session, attempt);
            });
        });
        journalEventSequencer.confirm();
        return result;
    }

    private Result executeJournalTransaction(RuntimeContext context, java.util.function.Function<RuntimeContext, Result> operation) {
        if (txWrapper instanceof ExecutionWrapper.RepeatableFailureBoundary) {
            return ((ExecutionWrapper.RepeatableFailureBoundary) txWrapper).wrapRepeatableFailure(context, operation);
        }
        return txWrapper.wrapExecution(context, operation);
    }

    private Result appendMarkedJournalEvent(AuditEntry payload, ClientSession session, JournalAttempt attempt) {
        try {
            return appendEventFrom(payload, session);
        } catch (DuplicateStreamSequenceException collision) {
            if (txWrapper instanceof ExecutionWrapper.RepeatableFailureBoundary) {
                attempt.marked = new ExecutionWrapper.RepeatableOperationFailure(collision);
                throw attempt.marked;
            }
            throw collision;
        }
    }

    private Result appendEventFrom(AuditEntry payload, ClientSession session) {
        if (!FeatureFlag.isEnabled(Features.JOURNAL_EVENTS, false)) {
            throw new IllegalStateException("Journal history requires JOURNAL_EVENTS to be enabled");
        }
        JournalEvent<AuditEntry> event = journalEventSequencer.newEvent(payload);
        Result result = session == null ? journalEventStore.write(event) : journalEventStore.write(session, event);
        if (result.isError()) {
            throw new IllegalStateException("MongoDB history write failed", ((Result.Error) result).getError());
        }
        return result;
    }

}
