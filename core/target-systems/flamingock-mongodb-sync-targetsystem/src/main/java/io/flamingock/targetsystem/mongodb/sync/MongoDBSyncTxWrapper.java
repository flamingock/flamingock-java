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
package io.flamingock.targetsystem.mongodb.sync;

import com.mongodb.TransactionOptions;
import com.mongodb.client.ClientSession;
import io.flamingock.internal.common.core.context.Dependency;
import io.flamingock.internal.common.core.context.RuntimeContext;
import io.flamingock.internal.common.core.error.DatabaseTransactionException;
import io.flamingock.internal.core.change.navigation.step.FailedStep;
import io.flamingock.internal.common.core.external.ExecutionWrapper;
import io.flamingock.internal.core.transaction.TransactionManager;
import io.flamingock.internal.util.log.FlamingockLoggerFactory;
import org.slf4j.Logger;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.function.Function;

public class MongoDBSyncTxWrapper implements ExecutionWrapper.RepeatableFailureBoundary {
    private static final Logger logger = FlamingockLoggerFactory.getLogger("MongoTx");

    private final TransactionManager<ClientSession> sessionManager;

   public MongoDBSyncTxWrapper(TransactionManager<ClientSession> sessionManager) {
        this.sessionManager = sessionManager;
    }

    TransactionManager<ClientSession> getTxManager() {
        return sessionManager;
    }



    private String getConnectionInfo(ClientSession session) {
        try {
            return String.format("session_%s", session.getServerSession().getIdentifier());
        } catch (Exception e) {
            return "connection_info_unavailable";
        }
    }

    private String formatDuration(Duration duration) {
        long millis = duration.toMillis();
        if (millis < 1000) {
            return millis + "ms";
        } else if (millis < 60000) {
            return String.format("%.1fs", millis / 1000.0);
        } else {
            return String.format("%.1fm", millis / 60000.0);
        }
    }

    private static final class RepeatableAttempt {
        private RuntimeException operationFailure;
        private RepeatableOperationFailure markedOperation;
        private DatabaseTransactionException transactionFailure;
        private boolean rolledBack;
    }

    @Override
    public <CONTEXT extends RuntimeContext, RESULT> RESULT wrapRepeatableFailure(
            CONTEXT context, Function<CONTEXT, RESULT> operation) {
        RepeatableAttempt attempt = new RepeatableAttempt();
        try {
            return wrapExecutionInternal(context, ctx -> {
                try {
                    return operation.apply(ctx);
                } catch (RepeatableOperationFailure marked) {
                    attempt.markedOperation = marked;
                    attempt.operationFailure = marked.getFailure();
                    throw attempt.operationFailure;
                }
            }, attempt);
        } catch (DatabaseTransactionException failure) {
            // Reaching here means manager cleanup returned normally. The try-with-resources close
            // adds a suppressed failure to the transaction exception if resource cleanup failed.
            if (failure == attempt.transactionFailure && attempt.operationFailure != null
                    && attempt.rolledBack && failure.getSuppressed().length == 0) {
                throw new SafelyRepeatableFailure(attempt.markedOperation);
            }
            throw failure;
        } catch (SafelyRepeatableFailure foreign) {
            // A carrier thrown by setup or cleanup is not an approval issued by this boundary.
            throw new IllegalStateException("MongoDB transaction did not authorize a retry", foreign);
        }
    }

    @Override
    public <CONTEXT extends RuntimeContext, RESULT> RESULT wrapExecution(CONTEXT executionContext, Function<CONTEXT, RESULT> operation) {
        return wrapExecutionInternal(executionContext, operation, null);
    }

    private <CONTEXT extends RuntimeContext, RESULT> RESULT wrapExecutionInternal(
            CONTEXT executionContext, Function<CONTEXT, RESULT> operation, RepeatableAttempt attempt) {
        LocalDateTime transactionStart = LocalDateTime.now();
        String sessionId = executionContext.getSessionId();
        Dependency clienteSessionDependency;

        try (ClientSession clientSession = sessionManager.startSession(sessionId)) {
            clienteSessionDependency = new Dependency(ClientSession.class, clientSession, false);
            String connectionInfo = getConnectionInfo(clientSession);

            logger.debug("Starting MongoDB transaction [connection={}]", connectionInfo);
            clientSession.startTransaction(TransactionOptions.builder().build());
            executionContext.addDependency(clienteSessionDependency);

            try {
                RESULT result = operation.apply(executionContext);
                Duration transactionDuration = Duration.between(transactionStart, LocalDateTime.now());

                if (result instanceof FailedStep) {
                    logger.info("Rolling back MongoDB transaction due to failure [duration={}]", formatDuration(transactionDuration));
                    clientSession.abortTransaction();
                    logger.debug("MongoDB transaction rollback completed successfully [duration={}]", formatDuration(transactionDuration));
                } else {
                    logger.debug("Committing successful MongoDB transaction [duration={}]", formatDuration(transactionDuration));
                    clientSession.commitTransaction();
                    logger.debug("MongoDB transaction commit completed successfully [duration={}]", formatDuration(transactionDuration));
                }
                return result;

            } catch (Exception e) {
                Duration failureDuration = Duration.between(transactionStart, LocalDateTime.now());
                logger.debug("MongoDB transaction failed, attempting rollback [duration={} error={}]",
                        formatDuration(failureDuration), e.getMessage());

                DatabaseTransactionException.RollbackStatus rollbackStatus;
                try {
                    clientSession.abortTransaction();
                    rollbackStatus = DatabaseTransactionException.RollbackStatus.SUCCESS;
                    if (attempt != null && e == attempt.operationFailure) {
                        attempt.rolledBack = true;
                    }
                    logger.info("MongoDB transaction rollback completed successfully after failure [duration={}]",
                            formatDuration(failureDuration));
                } catch (Exception rollbackEx) {
                    rollbackStatus = DatabaseTransactionException.RollbackStatus.FAILED;
                    logger.debug("Transaction rollback failed [duration={} rollback_error={}]",
                            formatDuration(failureDuration), rollbackEx.getMessage(), rollbackEx);
                }

                DatabaseTransactionException failure = new DatabaseTransactionException(
                        "MongoDB transaction failed during operation execution",
                        DatabaseTransactionException.TransactionState.FAILED,
                        null, // isolation level not applicable to MongoDB
                        null, // timeout not available
                        failureDuration,
                        rollbackStatus,
                        null, // specific operation not available at this level
                        connectionInfo,
                        e
                );
                if (attempt != null && e == attempt.operationFailure) {
                    attempt.transactionFailure = failure;
                }
                throw failure;
            }

        } finally {
            sessionManager.closeSession(sessionId);
        }
    }
}
