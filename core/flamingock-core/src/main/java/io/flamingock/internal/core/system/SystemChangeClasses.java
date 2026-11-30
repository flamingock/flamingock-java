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
package io.flamingock.internal.core.system;

import java.util.Arrays;
import java.util.List;

/**
 * Real class literals for every core system change, kept here (where the classes themselves live) rather
 * than as fully-qualified strings, so renaming or deleting one of these classes breaks compilation
 * immediately instead of silently going stale.
 * <p>
 * {@code io.flamingock.core.processor.system.CoreSystemChangeProvider} (in {@code flamingock-processor})
 * registers the same classes by string name - forced by a module boundary, since that module's compile
 * classpath doubles as every consuming project's annotation-processor classpath and can't depend on
 * {@code flamingock-core}. A test in this module's test scope diffs {@link #ALL} against that provider's
 * registered sources to catch drift between the two.
 */
public final class SystemChangeClasses {

    public static final List<Class<?>> ALL = Arrays.asList(
            JournalBackfillChange.class,
            AuditCleanupChange.class
    );

    private SystemChangeClasses() {
    }
}
