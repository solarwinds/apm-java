/*
 * © SolarWinds Worldwide, LLC. All rights reserved.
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

package com.solarwinds.opentelemetry.extensions.profiling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.opentelemetry.sdk.profiles.data.LinkData;
import org.junit.jupiter.api.Test;

class ScopeIndexTest {
  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";

  private static final String OUTER = "b7ad6b7169203331";

  private static final String INNER = "00f067aa0ba902b7";

  private static final String SIBLING = "53995c3f42cd8ad8";

  private static final String INVALID_TRACE_ID = "00000000000000000000000000000000";

  private static final String INVALID_SPAN_ID = "0000000000000000";

  @Test
  void returnsInnermostScopeContainingTime() {
    ScopeIndex index =
        ScopeIndex.builder()
            .add(1, 100, 200, TRACE_ID, INNER)
            .add(1, 0, 1000, TRACE_ID, OUTER)
            .build();

    assertEquals(LinkData.create(TRACE_ID, INNER), index.find(1, 150));
    assertEquals(LinkData.create(TRACE_ID, OUTER), index.find(1, 50));
    assertEquals(LinkData.create(TRACE_ID, OUTER), index.find(1, 500));
  }

  @Test
  void skipsEndedSiblingsToFindEnclosingScope() {
    ScopeIndex.Builder builder = ScopeIndex.builder().add(1, 0, 10_000, TRACE_ID, OUTER);
    for (int i = 0; i < 100; i++) {
      builder.add(1, 10 + i * 10, 15 + i * 10, TRACE_ID, SIBLING);
    }
    ScopeIndex index = builder.build();

    assertEquals(LinkData.create(TRACE_ID, SIBLING), index.find(1, 512));
    assertEquals(LinkData.create(TRACE_ID, OUTER), index.find(1, 518));
    assertEquals(LinkData.create(TRACE_ID, OUTER), index.find(1, 9_000));
  }

  @Test
  void returnsNullOutsideAnyScope() {
    ScopeIndex index = ScopeIndex.builder().add(1, 100, 200, TRACE_ID, OUTER).build();

    assertNull(index.find(1, 99));
    assertNull(index.find(1, 201));
  }

  @Test
  void matchesOnlyScopesOfTheSameThread() {
    ScopeIndex index = ScopeIndex.builder().add(1, 100, 200, TRACE_ID, OUTER).build();
    assertNull(index.find(2, 150));
  }

  @Test
  void contextWithoutSpanHidesEnclosingSpan() {
    ScopeIndex index =
        ScopeIndex.builder()
            .add(1, 0, 1000, TRACE_ID, OUTER)
            .add(1, 100, 200, INVALID_TRACE_ID, INVALID_SPAN_ID)
            .build();

    assertNull(index.find(1, 150));
    assertEquals(LinkData.create(TRACE_ID, OUTER), index.find(1, 250));
  }

  @Test
  void includesScopeBoundaries() {
    ScopeIndex index = ScopeIndex.builder().add(1, 100, 200, TRACE_ID, OUTER).build();
    assertEquals(LinkData.create(TRACE_ID, OUTER), index.find(1, 100));
    assertEquals(LinkData.create(TRACE_ID, OUTER), index.find(1, 200));
  }
}
