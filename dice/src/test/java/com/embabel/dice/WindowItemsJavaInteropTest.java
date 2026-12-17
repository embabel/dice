/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.dice;

import com.embabel.agent.core.DataDictionary;
import com.embabel.agent.rag.model.Chunk;
import com.embabel.dice.common.SourceAnalysisContext;
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver;
import com.embabel.dice.common.support.Sha256ContentHasher;
import com.embabel.dice.incremental.AbstractIncrementalAnalyzer;
import com.embabel.dice.incremental.InMemoryChunkHistoryStore;
import com.embabel.dice.incremental.IncrementalSource;
import com.embabel.dice.incremental.IncrementalSourceFormatter;
import com.embabel.dice.incremental.ItemwiseFormatter;
import com.embabel.dice.incremental.WindowConfig;
import com.embabel.dice.incremental.WindowItem;
import com.embabel.dice.incremental.WindowItems;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * A Java source that does not implement itemId gets the default, and Java code can read a
 * window's items and derive grounding ids.
 */
class WindowItemsJavaInteropTest {

    private final SourceAnalysisContext context = SourceAnalysisContext
            .withContextId("acme")
            .withEntityResolver(AlwaysCreateEntityResolver.INSTANCE)
            .withSchema(DataDictionary.fromClasses("test"));

    /** A source written in Java that leaves itemId to the interface default. */
    private static final class JavaListSource implements IncrementalSource<String> {
        private final List<String> items;

        JavaListSource(List<String> items) {
            this.items = items;
        }

        @Override
        public @NotNull String getId() {
            return "java-src";
        }

        @Override
        public int getSize() {
            return items.size();
        }

        @Override
        public @NotNull List<String> getItems(int start, int end) {
            return items.subList(start, end);
        }
    }

    /** A Java formatter that wraps each item in brackets. */
    private static final class BracketFormatter implements IncrementalSourceFormatter<String>, ItemwiseFormatter {
        @Override
        public @NotNull String format(@NotNull List<? extends String> items) {
            return items.stream().map(it -> "[" + it + "]").collect(Collectors.joining("\n"));
        }
    }

    /** Hands back the chunk it was given. */
    private static final class CapturingAnalyzer extends AbstractIncrementalAnalyzer<String, Chunk> {
        CapturingAnalyzer() {
            super(new InMemoryChunkHistoryStore(), new BracketFormatter(), new WindowConfig(3, 0, 3),
                    Sha256ContentHasher.INSTANCE);
        }

        @Override
        protected Chunk processChunk(@NotNull Chunk chunk, @NotNull SourceAnalysisContext context) {
            return chunk;
        }
    }

    @Test
    void javaSourceGetsTheDefaultItemId() {
        assertEquals("java-src#3", new JavaListSource(List.of("a", "b", "c", "d")).itemId(3));
    }

    @Test
    void javaCodeReadsWindowItemsAndGroundingIds() {
        Chunk chunk = new CapturingAnalyzer().analyze(new JavaListSource(List.of("a", "b", "c")), context);
        assertNotNull(chunk);

        assertEquals("--- item 1 ---\n[a]\n\n--- item 2 ---\n[b]\n\n--- item 3 ---\n[c]", chunk.getText());
        List<WindowItem> items = WindowItems.of(chunk);
        assertEquals(3, items.size(), "items: " + items);
        assertEquals("java-src#1", items.get(1).getItemId());
        assertEquals("[b]", chunk.getText().substring(items.get(1).getStartOffset(), items.get(1).getEndOffset()));
        assertEquals(WindowItems.groundingId("acme", "java-src", "java-src#1"), items.get(1).getId());
    }
}
