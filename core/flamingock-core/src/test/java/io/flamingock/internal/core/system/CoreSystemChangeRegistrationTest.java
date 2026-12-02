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

import io.flamingock.core.processor.system.CoreSystemChangeProvider;
import io.flamingock.internal.common.core.preview.CodePreviewChange;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Diffs the real system change classes (class literals, in {@code flamingock-core}) against
 * {@code CoreSystemChangeProvider.getSystemChanges()} (fully-qualified strings, in
 * {@code flamingock-processor}) to catch drift between the two: if either side forgets to add, rename or
 * remove an entry when the other one changes, this test fails. Renaming or deleting one of
 * {@link #EXPECTED_SYSTEM_CHANGE_CLASSES} also breaks compilation of this test immediately, since they're
 * referenced by real class literal rather than by string.
 */
class CoreSystemChangeRegistrationTest {

    private static final List<Class<?>> EXPECTED_SYSTEM_CHANGE_CLASSES = Arrays.asList(
            JournalBackfillChange.class,
            AuditCleanupChange.class
    );

    @Test
    void systemChangeClassesMatchProviderRegistration() {
        Set<String> expected = EXPECTED_SYSTEM_CHANGE_CLASSES.stream()
                .map(Class::getName)
                .collect(Collectors.toSet());

        Set<String> fromProvider = CoreSystemChangeProvider.getSystemChanges().stream()
                .map(CodePreviewChange::getSource)
                .collect(Collectors.toSet());

        assertEquals(expected, fromProvider,
                "Expected system change classes and CoreSystemChangeProvider's registered sources must match 1:1");
    }
}
