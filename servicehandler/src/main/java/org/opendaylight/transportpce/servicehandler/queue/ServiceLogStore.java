/*
 * Copyright © 2026 Orange, Inc. and others.  All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v10.html
 */
package org.opendaylight.transportpce.servicehandler.queue;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.opendaylight.mdsal.binding.api.DataBroker;
import org.opendaylight.mdsal.binding.api.ReadTransaction;
import org.opendaylight.mdsal.binding.api.WriteTransaction;
import org.opendaylight.mdsal.common.api.LogicalDatastoreType;
import org.opendaylight.transportpce.common.Timeouts;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceLogAction;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceLogState;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceLogs;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceQueue;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceQueueBuilder;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.ServiceLog;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.ServiceLogBuilder;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.ServiceLogKey;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.service.log.StatusHistory;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.service.log.StatusHistoryBuilder;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.service.log.StatusHistoryKey;
import org.opendaylight.yang.gen.v1.urn.ietf.params.xml.ns.yang.ietf.yang.types.rev130715.DateAndTime;
import org.opendaylight.yangtools.binding.DataObjectIdentifier;
import org.opendaylight.yangtools.yang.common.Uint16;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes transportPCE service log entries and the service queue status to the
 * operational datastore (transportpce-service-log YANG model).
 *
 * <p>The service log tracks every service request processed by the
 * {@link ServiceRequestQueue}. One {@code service-log} entry is created when a
 * request is accepted (QUEUED); every status change (RUNNING, SUCCESS, FAILED)
 * appends a {@code status-history} entry with its own timestamp and updates
 * the top-level status leaves, so the complete progress of a request with all
 * states and timestamps is preserved. The {@code service-queue} container
 * mirrors the current queue state. Northbound clients (odlux-nx optical-api)
 * read both through the optical API to display progress and final results of
 * asynchronous service operations.
 *
 * <p>All writes are best-effort: a failing datastore write must never break
 * the request queue itself, errors are logged and swallowed.
 */
public class ServiceLogStore {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceLogStore.class);

    private final DataBroker dataBroker;

    public ServiceLogStore(DataBroker dataBroker) {
        this.dataBroker = dataBroker;
    }

    /**
     * Create or advance one service log entry. Creates the entry with its first
     * status-history element on first call and appends a history element on every
     * subsequent call, mirroring the latest state into the top-level status,
     * timestamp and status-message leaves.
     *
     * @param logId unique log entry id (assigned by the request queue)
     * @param serviceName service name the request operates on
     * @param action request action
     * @param status new state of the request
     * @param statusMessage optional details / failure reason
     */
    public void writeLogEntry(String logId, String serviceName, ServiceLogAction action,
            ServiceLogState status, String statusMessage) {
        if (dataBroker == null) {
            return;
        }
        DataObjectIdentifier<ServiceLog> entryIID = DataObjectIdentifier.builder(ServiceLogs.class)
                .child(ServiceLog.class, new ServiceLogKey(logId))
                .build();
        try {
            // read-modify-write of the history list; the queue serializes all
            // requests, so there is no concurrent writer for one log entry
            ServiceLog existing;
            try (ReadTransaction readTx = dataBroker.newReadOnlyTransaction()) {
                existing = readTx.read(LogicalDatastoreType.OPERATIONAL, entryIID)
                        .get(Timeouts.DATASTORE_READ, TimeUnit.MILLISECONDS).orElse(null);
            }
            ServiceLogBuilder builder = existing != null
                    ? new ServiceLogBuilder(existing)
                    : new ServiceLogBuilder()
                        .setLogId(logId)
                        .setServiceName(serviceName)
                        .setAction(action);
            int nextSequence = existing != null && existing.getStatusHistory() != null
                    && !existing.getStatusHistory().isEmpty()
                        ? existing.getStatusHistory().values().stream()
                            .mapToInt(h -> h.getSequence().intValue()).max().orElse(0) + 1
                        : 1;
            StatusHistory historyEntry = new StatusHistoryBuilder()
                    .setSequence(Uint16.valueOf(nextSequence))
                    .setStatus(status)
                    .setTimestamp(now())
                    .setStatusMessage(statusMessage)
                    .build();
            if (existing != null && existing.getStatusHistory() != null) {
                builder.setStatusHistory(new java.util.HashMap<>(existing.getStatusHistory()));
            } else {
                builder.setStatusHistory(new java.util.HashMap<>());
            }
            builder.getStatusHistory()
                    .put(new StatusHistoryKey(historyEntry.getSequence()), historyEntry);
            WriteTransaction writeTx = dataBroker.newWriteOnlyTransaction();
            writeTx.put(
                LogicalDatastoreType.OPERATIONAL,
                entryIID,
                builder.build());
            writeTx.commit().get(Timeouts.DATASTORE_WRITE, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            LOG.warn("service log write for '{}' interrupted", serviceName, e);
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOG.warn("cannot write service log entry for '{}' (status {})", serviceName, status, e);
        }
    }

    /**
     * Replace the service queue status container with the current queue state.
     * Uses put() so leaves of a previous state (e.g. current-service-name) are
     * removed when the queue goes idle.
     *
     * @param busy true if a request is currently in flight
     * @param currentServiceName service name of the request in flight (null if idle)
     * @param currentAction action of the request in flight (null if idle)
     * @param queuedCount number of requests waiting in the queue
     */
    public void writeQueueStatus(boolean busy, String currentServiceName, ServiceLogAction currentAction,
            int queuedCount) {
        if (dataBroker == null) {
            return;
        }
        try {
            WriteTransaction writeTx = dataBroker.newWriteOnlyTransaction();
            writeTx.put(
                LogicalDatastoreType.OPERATIONAL,
                DataObjectIdentifier.builder(ServiceQueue.class).build(),
                new ServiceQueueBuilder()
                    .setBusy(busy)
                    .setCurrentServiceName(currentServiceName)
                    .setCurrentAction(currentAction)
                    .setQueuedCount(Uint16.valueOf(queuedCount))
                    .build());
            writeTx.commit().get(Timeouts.DATASTORE_WRITE, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            LOG.warn("queue status write interrupted", e);
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOG.warn("cannot write service queue status", e);
        }
    }

    private static DateAndTime now() {
        return new DateAndTime(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")
                .format(java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC)));
    }
}
