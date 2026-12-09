/*
 * Copyright © 2026 Orange, Inc. and others.  All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v10.html
 */
package org.opendaylight.transportpce.servicehandler.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.opendaylight.mdsal.binding.api.DataBroker;
import org.opendaylight.mdsal.binding.api.ReadTransaction;
import org.opendaylight.mdsal.common.api.LogicalDatastoreType;
import org.opendaylight.transportpce.test.AbstractTest;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceLogAction;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceLogState;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceLogs;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceQueue;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.ServiceLog;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.ServiceLogKey;
import org.opendaylight.yangtools.binding.DataObjectIdentifier;

/**
 * datastore-backed tests for {@link ServiceLogStore}: log entry creation with
 * mandatory top-level leaves, status-history appends and queue status writes.
 */
class ServiceLogStoreDatastoreTest extends AbstractTest {

    private DataBroker dataBroker;
    private ServiceLogStore logStore;

    @BeforeEach
    void init() {
        this.dataBroker = this.getNewDataBroker();
        this.logStore = new ServiceLogStore(dataBroker, 100, 100);
    }

    @Test
    void writeQueuedThenRunningCreatesEntryWithHistory() throws Exception {
        logStore.writeLogEntry("log-1", "service1", ServiceLogAction.ServiceCreate,
                ServiceLogState.QUEUED, "accepted");
        logStore.writeLogEntry("log-1", "service1", ServiceLogAction.ServiceCreate,
                ServiceLogState.RUNNING, "in progress");

        ServiceLog entry = readLog("log-1").orElseThrow();
        assertEquals(ServiceLogState.RUNNING, entry.getStatus());
        assertEquals("service1", entry.getServiceName());
        assertEquals(ServiceLogAction.ServiceCreate, entry.getAction());
        assertEquals("in progress", entry.getStatusMessage());
        assertEquals(2, entry.getStatusHistory().size());

        // history carries both transitions in order with their own timestamps
        var history = entry.getStatusHistory().values().stream()
                .sorted(java.util.Comparator.comparing(h -> h.getSequence())).toList();
        assertEquals(ServiceLogState.QUEUED, history.get(0).getStatus());
        assertEquals(ServiceLogState.RUNNING, history.get(1).getStatus());
        assertTrue(history.get(0).getTimestamp() != null);
        assertTrue(history.get(1).getTimestamp() != null);

        // top-level timestamp mirrors the latest transition
        assertEquals(history.get(1).getTimestamp(), entry.getTimestamp());
    }

    @Test
    void terminalWriteAppendsThirdHistoryEntry() throws Exception {
        logStore.writeLogEntry("log-2", "service1", ServiceLogAction.ServiceDelete,
                ServiceLogState.QUEUED, null);
        logStore.writeLogEntry("log-2", "service1", ServiceLogAction.ServiceDelete,
                ServiceLogState.RUNNING, null);
        logStore.writeLogEntry("log-2", "service1", ServiceLogAction.ServiceDelete,
                ServiceLogState.FAILED, "PCE path computation failed !");

        ServiceLog entry = readLog("log-2").orElseThrow();
        assertEquals(ServiceLogState.FAILED, entry.getStatus());
        assertEquals("PCE path computation failed !", entry.getStatusMessage());
        assertEquals(3, entry.getStatusHistory().size());
    }

    @Test
    void queueStatusReplacesPreviousState() throws Exception {
        logStore.writeQueueStatus(true, "service1", ServiceLogAction.ServiceCreate, 2);
        ServiceQueue queue = readQueue().orElseThrow();
        assertEquals(Boolean.TRUE, queue.getBusy());
        assertEquals("service1", queue.getCurrentServiceName());
        assertEquals(ServiceLogAction.ServiceCreate, queue.getCurrentAction());
        assertEquals(org.opendaylight.yangtools.yang.common.Uint16.valueOf(2), queue.getQueuedCount());

        // idle write must remove the current-* leaves, not leave stale values
        logStore.writeQueueStatus(false, null, null, 0);
        queue = readQueue().orElseThrow();
        assertEquals(Boolean.FALSE, queue.getBusy());
        assertEquals(null, queue.getCurrentServiceName());
        assertEquals(org.opendaylight.yangtools.yang.common.Uint16.ZERO, queue.getQueuedCount());
    }

    @Test
    void cleanupDeletesOldestTerminalEntriesBeyondLimit() throws Exception {
        for (int i = 0; i < 6; i++) {
            logStore.writeLogEntry("log-" + i, "service" + i, ServiceLogAction.ServiceCreate,
                    ServiceLogState.QUEUED, null);
            logStore.writeLogEntry("log-" + i, "service" + i, ServiceLogAction.ServiceCreate,
                    ServiceLogState.SUCCESS, "done");
        }
        // limit 100 does not trigger; now with a small limit
        ServiceLogStore smallStore = new ServiceLogStore(dataBroker, 4, 100);
        smallStore.writeLogEntry("log-new", "serviceNew", ServiceLogAction.ServiceCreate,
                ServiceLogState.QUEUED, null);

        int total = readAllLogs().size();
        assertTrue(total <= 4, "expected at most 4 entries after cleanup, got " + total);
        // the freshly written entry must survive
        assertTrue(readLog("log-new").isPresent(), "newest entry must not be cleaned up");
    }

    private Optional<ServiceLog> readLog(String logId) throws Exception {
        try (ReadTransaction readTx = dataBroker.newReadOnlyTransaction()) {
            return readTx.read(LogicalDatastoreType.OPERATIONAL,
                    DataObjectIdentifier.builder(ServiceLogs.class)
                            .child(ServiceLog.class, new ServiceLogKey(logId))
                            .build())
                    .get();
        }
    }

    private java.util.List<ServiceLog> readAllLogs() throws Exception {
        try (ReadTransaction readTx = dataBroker.newReadOnlyTransaction()) {
            ServiceLogs logs = readTx.read(LogicalDatastoreType.OPERATIONAL,
                    DataObjectIdentifier.builder(ServiceLogs.class).build()).get().orElse(null);
            return logs != null && logs.getServiceLog() != null
                    ? new java.util.ArrayList<>(logs.getServiceLog().values())
                    : java.util.Collections.emptyList();
        }
    }

    private Optional<ServiceQueue> readQueue() throws Exception {
        try (ReadTransaction readTx = dataBroker.newReadOnlyTransaction()) {
            return readTx.read(LogicalDatastoreType.OPERATIONAL,
                    DataObjectIdentifier.builder(ServiceQueue.class).build()).get();
        }
    }
}
