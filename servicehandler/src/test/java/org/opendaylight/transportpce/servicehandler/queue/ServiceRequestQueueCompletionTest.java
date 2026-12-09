/*
 * Copyright © 2026 Orange, Inc. and others.  All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v10.html
 */
package org.opendaylight.transportpce.servicehandler.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Tests for the interaction of {@link ServiceRequestQueue} request completion
 * and logging: a terminal requestCompleted() must release the queue slot,
 * dispatch the next queued request and NOT throw when reading the finished
 * request afterwards (regression: NPE when reading current/finished after
 * releaseLocked() nulls the reference).
 */
class ServiceRequestQueueCompletionTest {

    @Test
    void requestCompletedReleasesSlotAndDispatchesNext() throws Exception {
        RecordingLogStore logStore = new RecordingLogStore();
        ServiceRequestQueue queue = new ServiceRequestQueue(() -> 10, logStore);

        // two requests that both park (never complete synchronously), so the
        // second one waits in the queue until the first is completed
        SettableFuture<ListenableFuture<String>> firstWork = SettableFuture.create();
        ListenableFuture<String> first = queue.submit("service1", "service-create",
                handle -> {
                    firstWork.set(SettableFuture.create());
                    return SettableFuture.create();
                },
                () -> SettableFuture.create(),
                () -> SettableFuture.create());
        assertTrue(firstWork.get(5, TimeUnit.SECONDS).isDone() || !first.isDone());

        ListenableFuture<String> second = queue.submit("service2", "service-delete",
                handle -> SettableFuture.create(),
                () -> SettableFuture.create(),
                () -> SettableFuture.create());

        // terminal completion of the first request must not throw and must
        // dispatch the second one
        queue.requestCompleted("service1", ServiceRequestQueue.RequestOutcome.FAILED, "PCE failed");

        // the second request must now be in flight
        assertEquals("service2", queue.getCurrentServiceName());
        assertTrue(logStore.containsStatus("service2", "RUNNING"),
                "second request should have been dispatched: " + logStore.states);
        // terminal log entry for the first request was written
        assertTrue(logStore.containsStatus("service1", "FAILED"));
        queue.close();
    }

    @Test
    void unmatchedCompletionIsIgnoredWithoutSideEffects() throws Exception {
        RecordingLogStore logStore = new RecordingLogStore();
        ServiceRequestQueue queue = new ServiceRequestQueue(() -> 10, logStore);

        SettableFuture<ListenableFuture<String>> started = SettableFuture.create();
        queue.submit("service1", "service-create",
                handle -> {
                    started.set(SettableFuture.create());
                    return SettableFuture.create();
                },
                () -> SettableFuture.create(),
                () -> SettableFuture.create());
        started.get(5, TimeUnit.SECONDS);

        // completion for a service that is not in flight is ignored, must not throw
        queue.requestCompleted("other-service", ServiceRequestQueue.RequestOutcome.FAILED, "stale");
        assertEquals("service1", queue.getCurrentServiceName());

        queue.requestCompleted("service1", ServiceRequestQueue.RequestOutcome.SUCCESS, "done");
        assertNull(queue.getCurrentServiceName());
        queue.close();
    }

    /** In-memory log store recording the written states per service name. */
    private static final class RecordingLogStore extends ServiceLogStore {
        private final java.util.List<String> states = new java.util.ArrayList<>();

        RecordingLogStore() {
            super(null);
        }

        @Override
        public void writeLogEntry(String logId, String serviceName,
                org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209
                        .ServiceLogAction action,
                org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209
                        .ServiceLogState status, String statusMessage) {
            states.add(serviceName + "=" + status.getName());
        }

        boolean containsStatus(String serviceName, String state) {
            return states.contains(serviceName + "=" + state);
        }
    }
}
