/*
 * Copyright © 2026 Orange, Inc. and others.  All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v10.html
 */
package org.opendaylight.transportpce.servicehandler.queue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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

    private static final String DEFAULT_CONFIG_PATH = "etc/org.opendaylight.transportpce.cfg";
    private static final String PROP_MAX_ENTRIES = "transportpce.serviceLog.maxEntries";
    private static final String PROP_MAX_AGE_HOURS = "transportpce.serviceLog.maxAgeHours";
    private static final String CFG_MAX_ENTRIES = "service.log.max.entries";
    private static final String CFG_MAX_AGE_HOURS = "service.log.max.age.hours";
    private static final String ENV_MAX_ENTRIES = "TRANSPORTPCE_SERVICE_LOG_MAX_ENTRIES";
    private static final String ENV_MAX_AGE_HOURS = "TRANSPORTPCE_SERVICE_LOG_MAX_AGE_HOURS";
    private static final int DEFAULT_MAX_ENTRIES = 500;
    private static final int DEFAULT_MAX_AGE_HOURS = 72;

    /**
     * Maximum number of service log entries retained in the datastore; values
     * &lt;= 0 disable the limit. When the limit is exceeded the oldest entries
     * are deleted.
     */
    private final int maxEntries;

    /**
     * Age in hours after which terminal service log entries (SUCCESS, FAILED)
     * are deleted from the datastore; values &lt;= 0 disable age-based cleanup.
     * Non-terminal entries (QUEUED, RUNNING) are never removed by age.
     */
    private final int maxAgeHours;

    private final DataBroker dataBroker;

    public ServiceLogStore(DataBroker dataBroker) {
        this(dataBroker,
                resolveRetention(PROP_MAX_ENTRIES, CFG_MAX_ENTRIES, ENV_MAX_ENTRIES, DEFAULT_MAX_ENTRIES,
                        DEFAULT_CONFIG_PATH),
                resolveRetention(PROP_MAX_AGE_HOURS, CFG_MAX_AGE_HOURS, ENV_MAX_AGE_HOURS, DEFAULT_MAX_AGE_HOURS,
                        DEFAULT_CONFIG_PATH));
    }

    public ServiceLogStore(DataBroker dataBroker, int maxEntries, int maxAgeHours) {
        this.dataBroker = dataBroker;
        this.maxEntries = maxEntries;
        this.maxAgeHours = maxAgeHours;
        LOG.info("service log retention: maxEntries={} (<=0 disables), maxAgeHours={} (<=0 disables)",
                maxEntries, maxAgeHours);
    }

    /** Maximum number of retained service log entries; values &lt;= 0 disable the limit. */
    public int getMaxEntries() {
        return maxEntries;
    }

    /** Age in hours after which terminal entries are deleted; values &lt;= 0 disable. */
    public int getMaxAgeHours() {
        return maxAgeHours;
    }

    /**
     * Resolve a retention setting with the precedence: system property,
     * config file entry ({@code etc/org.opendaylight.transportpce.cfg},
     * supporting {@code ${env:VAR:-default}} substitution), environment
     * variable, hard-coded default.
     */
    static int resolveRetention(String sysProp, String cfgKey, String envVar, int defaultValue,
            String configPath) {
        String value = System.getProperty(sysProp);
        if (value != null && !value.isBlank()) {
            return parseInt(value, sysProp, defaultValue);
        }
        value = readConfigFileValue(cfgKey, configPath);
        if (value != null && !value.isBlank()) {
            return parseInt(value, cfgKey, defaultValue);
        }
        value = System.getenv(envVar);
        if (value != null && !value.isBlank()) {
            return parseInt(value, envVar, defaultValue);
        }
        return defaultValue;
    }

    /**
     * Read one key from the TransportPCE config file, resolving
     * {@code ${env:VAR:-default}} references like the device-discovery
     * config loader does. Returns null if the file or the key is missing.
     */
    static String readConfigFileValue(String cfgKey, String configPath) {
        java.nio.file.Path path = java.nio.file.Path.of(configPath);
        if (!java.nio.file.Files.isReadable(path)) {
            return null;
        }
        java.util.Properties props = new java.util.Properties();
        try (java.io.InputStream is = java.nio.file.Files.newInputStream(path)) {
            props.load(is);
        } catch (java.io.IOException e) {
            LOG.warn("cannot read service log retention from {}: using defaults", DEFAULT_CONFIG_PATH, e);
            return null;
        }
        String raw = props.getProperty(cfgKey);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return resolveEnvVars(raw);
    }

    /** Resolve {@code ${env:VAR:-default}} patterns in a config value. */
    private static String resolveEnvVars(String value) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("\\$\\{env:([A-Za-z_][A-Za-z0-9_]*)(?::-(.*?))?\\}")
                .matcher(value);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String envValue = System.getenv(matcher.group(1));
            String replacement = envValue != null ? envValue
                    : matcher.group(2) != null ? matcher.group(2) : "";
            matcher.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static int parseInt(String value, String source, int defaultValue) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            LOG.warn("invalid value '{}' for {} (source {}), using default {}", value, source, source, defaultValue);
            return defaultValue;
        }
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
            // mirror the latest state into the top-level leaves (status and
            // timestamp are mandatory in the YANG model)
            builder.setStatus(status);
            builder.setTimestamp(historyEntry.getTimestamp());
            builder.setStatusMessage(statusMessage);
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
        cleanup();
    }

    /**
     * Remove expired and excess service log entries. Called after every log
     * write; service requests are low-frequency, so no dedicated scheduler is
     * needed. Two strategies, each independently disableable:
     * <ul>
     *   <li>age: terminal entries (SUCCESS, FAILED) older than
     *       {@link #maxAgeHours} are deleted. QUEUED/RUNNING entries are never
     *       removed by age.</li>
     *   <li>count: when more than {@link #maxEntries} entries exist, the oldest
     *       ones are deleted until the limit is met - terminal entries first,
     *       QUEUED/RUNNING entries only if the limit cannot be met otherwise
     *       (oldest first, they may be stale orphans of a lost request).</li>
     * </ul>
     * Best-effort: cleanup failures are logged and swallowed.
     */
    private void cleanup() {
        if (dataBroker == null || (maxEntries <= 0 && maxAgeHours <= 0)) {
            return;
        }
        try {
            List<ServiceLog> entries;
            DataObjectIdentifier<ServiceLogs> logsIID = DataObjectIdentifier.builder(ServiceLogs.class).build();
            try (ReadTransaction readTx = dataBroker.newReadOnlyTransaction()) {
                ServiceLogs logs = readTx.read(LogicalDatastoreType.OPERATIONAL, logsIID)
                        .get(Timeouts.DATASTORE_READ, TimeUnit.MILLISECONDS).orElse(null);
                entries = logs != null && logs.getServiceLog() != null
                        ? new ArrayList<>(logs.getServiceLog().values())
                        : Collections.emptyList();
            }
            if (entries.isEmpty()) {
                return;
            }
            List<ServiceLog> deletable = new ArrayList<>();
            // age-based: terminal entries older than the configured age
            if (maxAgeHours > 0) {
                java.time.OffsetDateTime minAge = java.time.OffsetDateTime
                        .now(java.time.ZoneOffset.UTC).minusHours(maxAgeHours);
                for (ServiceLog entry : entries) {
                    if (isTerminal(entry) && entry.getTimestamp() != null
                            && parseTimestamp(entry.getTimestamp().getValue()).isBefore(minAge)) {
                        deletable.add(entry);
                    }
                }
            }
            // count-based: oldest entries beyond the limit, terminal first
            if (maxEntries > 0 && entries.size() - deletable.size() > maxEntries) {
                List<ServiceLog> remaining = new ArrayList<>(entries);
                remaining.removeAll(deletable);
                // oldest first (entries without timestamp sort last), terminal
                // entries are deleted before QUEUED/RUNNING ones
                java.util.Comparator<ServiceLog> oldestFirst = java.util.Comparator.comparing(
                        ServiceLogStore::entryTimestamp,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
                remaining.sort(java.util.Comparator
                        .comparing((ServiceLog e) -> isTerminal(e) ? 0 : 1)
                        .thenComparing(oldestFirst));
                int excess = entries.size() - deletable.size() - maxEntries;
                for (int i = 0; i < excess && i < remaining.size(); i++) {
                    deletable.add(remaining.get(i));
                }
            }
            if (deletable.isEmpty()) {
                return;
            }
            LOG.debug("cleaning up {} service log entries ({} total)", deletable.size(), entries.size());
            WriteTransaction writeTx = dataBroker.newWriteOnlyTransaction();
            for (ServiceLog entry : deletable) {
                writeTx.delete(LogicalDatastoreType.OPERATIONAL,
                        DataObjectIdentifier.builder(ServiceLogs.class)
                                .child(ServiceLog.class, new ServiceLogKey(entry.getLogId()))
                                .build());
            }
            writeTx.commit().get(Timeouts.DATASTORE_WRITE, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            LOG.warn("service log cleanup interrupted", e);
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOG.warn("service log cleanup failed", e);
        }
    }

    private static boolean isTerminal(ServiceLog entry) {
        return entry.getStatus() == ServiceLogState.SUCCESS || entry.getStatus() == ServiceLogState.FAILED;
    }

    private static java.time.OffsetDateTime entryTimestamp(ServiceLog entry) {
        return entry.getTimestamp() != null ? parseTimestamp(entry.getTimestamp().getValue()) : null;
    }

    private static java.time.OffsetDateTime parseTimestamp(String value) {
        return java.time.OffsetDateTime.parse(value);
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
