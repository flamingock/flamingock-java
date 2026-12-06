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
package io.flamingock.core.processor.system;

import io.flamingock.internal.common.core.change.RecoveryDescriptor;
import io.flamingock.internal.common.core.change.TargetSystemDescriptor;
import io.flamingock.internal.common.core.pipeline.PipelineHelper;
import io.flamingock.internal.common.core.preview.CodePreviewChange;
import io.flamingock.internal.common.core.preview.PreviewConstructor;
import io.flamingock.internal.common.core.preview.PreviewMethod;
import io.flamingock.internal.common.core.preview.builder.CodePreviewChangeBuilder;

import java.util.Collections;
import java.util.List;

/**
 * Contributes the core system changes that must run on every application startup, unconditionally - unlike
 * the Mongock importer, they are not discovered from a user annotation, because they do not depend on any
 * module the user chose to add.
 * <p>
 * Currently contributes only the audit-cleanup system change (compacts the audit store to one record per
 * change). Deliberately references {@code io.flamingock.internal.core.system.AuditCleanupChange} and
 * {@code AuditCompactor} by fully-qualified string name rather than by class literal.
 * {@code flamingock-processor} must stay free of a compile dependency on {@code flamingock-core}: this
 * module's own compile classpath doubles as every consuming project's annotation-processor classpath, so
 * pulling flamingock-core in here would leak it onto that classpath for every project that merely applies
 * the processor - changing what else the processor can see and resolve while it runs (see
 * {@code MultiModuleProcessingIT#builderClass} for a validator that depends on flamingock-core being
 * absent from exactly this classpath). A test in {@code flamingock-core}'s test scope (which may safely
 * depend on {@code flamingock-processor} - test classpath never leaks to consumers) diffs the real class
 * literal against {@link #getSystemChanges()} to catch drift between the two at build time.
 * <p>
 * Reserved order sequence: Mongock import {@code "00100"} (conditional, contributed by
 * {@code MongockAnnotationProcessorPlugin} when {@code mongock-support} is present), journal backfill
 * {@code "00200"} (not yet contributed - no system change exists for it), audit cleanup {@code "00300"}.
 * Resolves against the reserved {@link PipelineHelper#AUDIT_STORE_TARGET_SYSTEM} alias, since it operates
 * on the audit store itself rather than on a target system the user declared.
 */
public final class CoreSystemChangeProvider {

    // Must match io.flamingock.internal.core.system.AuditCleanupChange.class.getName()
    private static final String AUDIT_CLEANUP_CHANGE_CLASS = "io.flamingock.internal.core.system.AuditCleanupChange";

    // Must match io.flamingock.internal.core.external.store.AuditCompactor.class.getName()
    private static final String AUDIT_COMPACTOR_CLASS = "io.flamingock.internal.core.external.store.AuditCompactor";

    private static final TargetSystemDescriptor AUDIT_STORE_TARGET_SYSTEM =
            new TargetSystemDescriptor(PipelineHelper.AUDIT_STORE_TARGET_SYSTEM);

    private CoreSystemChangeProvider() {
    }

    public static List<CodePreviewChange> getSystemChanges() {
        return Collections.singletonList(buildAuditCleanupChange());
    }

    private static CodePreviewChange buildAuditCleanupChange() {
        CodePreviewChangeBuilder builder = CodePreviewChangeBuilder.instance();
        builder.setId("compact-audit-store");
        builder.setOrder("00300");
        builder.setAuthor("flamingock-team");
        builder.setTargetSystem(AUDIT_STORE_TARGET_SYSTEM);
        builder.setTransactionalFlag(true);
        builder.setSystem(true);
        builder.setRecovery(RecoveryDescriptor.getDefault());
        builder.setSourceClassPath(AUDIT_CLEANUP_CHANGE_CLASS);
        builder.setConstructor(PreviewConstructor.getDefault());
        builder.setApplyMethod(new PreviewMethod("compactAuditStore", Collections.singletonList(AUDIT_COMPACTOR_CLASS)));
        return builder.build();
    }
}
