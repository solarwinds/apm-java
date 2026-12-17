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

import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.TraceId;
import io.opentelemetry.sdk.profiles.data.LinkData;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * Per-thread index of context scopes (when a span was current on a thread) that answers which span
 * was current on a thread at a given time. Scopes on one thread nest, so the innermost scope
 * containing a time is found by locating the latest scope starting at or before it and walking up
 * its chain of enclosing scopes.
 */
final class ScopeIndex {
  private final Map<Long, ThreadScopes> scopesByThread;

  private ScopeIndex(Map<Long, ThreadScopes> scopesByThread) {
    this.scopesByThread = scopesByThread;
  }

  static Builder builder() {
    return new Builder();
  }

  /** Returns the span current on {@code threadId} at {@code epochNanos}, if any. */
  @Nullable LinkData find(long threadId, long epochNanos) {
    ThreadScopes scopes = scopesByThread.get(threadId);
    return scopes == null ? null : scopes.find(epochNanos);
  }

  static final class Builder {
    private final Map<Long, List<Scope>> scopes = new HashMap<>();

    private Builder() {}

    Builder add(
        long threadId, long startEpochNanos, long endEpochNanos, String traceId, String spanId) {
      // a context without a valid span (e.g. root) is still recorded: it hides enclosing spans
      LinkData link =
          TraceId.isValid(traceId) && SpanId.isValid(spanId)
              ? LinkData.create(traceId, spanId)
              : null;
      scopes
          .computeIfAbsent(threadId, id -> new ArrayList<>())
          .add(new Scope(startEpochNanos, endEpochNanos, link));
      return this;
    }

    ScopeIndex build() {
      Map<Long, ThreadScopes> index = new HashMap<>();
      scopes.forEach((threadId, list) -> index.put(threadId, new ThreadScopes(list)));
      return new ScopeIndex(index);
    }
  }

  private static final class Scope {
    final long start;

    final long end;

    @Nullable final LinkData link;

    Scope(long start, long end, @Nullable LinkData link) {
      this.start = start;
      this.end = end;
      this.link = link;
    }
  }

  private static final class ThreadScopes {
    private final Scope[] scopes;

    private final long[] starts;

    private final int[] parents;

    ThreadScopes(List<Scope> list) {
      scopes = list.toArray(new Scope[0]);
      // outer scopes first when two start at the same time
      Arrays.sort(
          scopes,
          Comparator.<Scope>comparingLong(scope -> scope.start)
              .thenComparing(Comparator.<Scope>comparingLong(scope -> scope.end).reversed()));

      starts = new long[scopes.length];
      parents = new int[scopes.length];
      int[] open = new int[scopes.length];

      int depth = 0;
      for (int i = 0; i < scopes.length; i++) {
        starts[i] = scopes[i].start;
        while (depth > 0 && scopes[open[depth - 1]].end < scopes[i].start) {
          depth--;
        }

        parents[i] = depth > 0 ? open[depth - 1] : -1;
        open[depth++] = i;
      }
    }

    @Nullable LinkData find(long time) {
      int index = lastStartingAtOrBefore(time);
      while (index >= 0 && scopes[index].end < time) {
        index = parents[index];
      }

      return index >= 0 ? scopes[index].link : null;
    }

    private int lastStartingAtOrBefore(long time) {
      int low = 0;
      int high = starts.length - 1;

      int result = -1;
      while (low <= high) {
        int mid = (low + high) >>> 1;

        if (starts[mid] <= time) {
          result = mid;
          low = mid + 1;

        } else {
          high = mid - 1;
        }
      }
      return result;
    }
  }
}
