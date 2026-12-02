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
package io.flamingock.targetsystem.mongodb.sync;

import com.mongodb.client.ClientSession;
import io.flamingock.internal.common.core.error.DatabaseTransactionException;
import io.flamingock.internal.core.context.BasicRuntimeContext;
import io.flamingock.internal.core.transaction.TransactionManager;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MongoDBSyncTxWrapperTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"setup", "commit", "close", "cleanup"})
    void boundaryDoesNotExposeForeignApprovalFromTransactionPhases(String phase) {
        @SuppressWarnings("unchecked")
        TransactionManager<ClientSession> manager = mock(TransactionManager.class);
        ClientSession session = mock(ClientSession.class);
        when(manager.startSession(anyString())).thenReturn(session);
        io.flamingock.internal.common.core.external.ExecutionWrapper.SafelyRepeatableFailure foreign =
                new io.flamingock.internal.common.core.external.ExecutionWrapper.SafelyRepeatableFailure(
                        new IllegalStateException("not an operation collision"));
        if (phase.equals("setup")) {
            org.mockito.Mockito.doThrow(foreign).when(session).startTransaction(org.mockito.ArgumentMatchers.any());
        } else if (phase.equals("commit")) {
            org.mockito.Mockito.doThrow(foreign).when(session).commitTransaction();
        } else if (phase.equals("close")) {
            org.mockito.Mockito.doThrow(foreign).when(session).close();
        } else {
            org.mockito.Mockito.doThrow(foreign).when(manager).closeSession(anyString());
        }
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> new MongoDBSyncTxWrapper(manager).wrapRepeatableFailure(
                        new BasicRuntimeContext("foreign"), context -> "ok"));
        org.junit.jupiter.api.Assertions.assertNotSame(foreign, failure);
        assertSame(foreign, failure.getCause());
    }

    @Test
    void ordinaryExecutionRetainsTransactionDiagnosticsAndCleanup() {
        @SuppressWarnings("unchecked")
        TransactionManager<ClientSession> manager = mock(TransactionManager.class);
        ClientSession session = mock(ClientSession.class);
        when(manager.startSession(anyString())).thenReturn(session);
        IllegalStateException cause = new IllegalStateException("operation failed");
        MongoDBSyncTxWrapper wrapper = new MongoDBSyncTxWrapper(manager);

        DatabaseTransactionException failure = assertThrows(DatabaseTransactionException.class,
                () -> wrapper.wrapExecution(new BasicRuntimeContext("ordinary"), context -> { throw cause; }));

        assertSame(cause, failure.getCause());
        assertEquals(DatabaseTransactionException.RollbackStatus.SUCCESS, failure.getRollbackStatus());
        verify(session).abortTransaction();
        verify(session).close();
        verify(manager).closeSession(anyString());
    }
}
