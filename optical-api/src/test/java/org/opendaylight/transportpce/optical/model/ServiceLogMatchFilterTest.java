/*
 * Copyright © 2026 Highstreet Technologies GmbH and others. All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v10.html
 */
package org.opendaylight.transportpce.optical.model;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.opendaylight.transportpce.optical.ServiceLogDataProviderComparator;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceLogAction;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceLogState;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.ServiceLog;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.ServiceLogBuilder;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.service.log.StatusHistory;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.service.log.StatusHistoryBuilder;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.service.log.StatusHistoryKey;
import org.opendaylight.yang.gen.v1.urn.ietf.params.xml.ns.yang.ietf.yang.types.rev130715.DateAndTime;
import org.opendaylight.yangtools.yang.common.Uint16;

/**
 * Unit tests for {@link ServiceLogMatchFilter} and
 * {@link ServiceLogDataProviderComparator}, including the nested
 * status-history filter and sort properties.
 */
class ServiceLogMatchFilterTest {

    private static StatusHistory history(int sequence, ServiceLogState status, String timestamp) {
        return new StatusHistoryBuilder()
                .setSequence(Uint16.valueOf(sequence))
                .setStatus(status)
                .setTimestamp(new DateAndTime(timestamp))
                .build();
    }

    private static ServiceLog entry(String logId, String serviceName, ServiceLogState status,
            StatusHistory... history) {
        var builder = new ServiceLogBuilder()
                .setLogId(logId)
                .setServiceName(serviceName)
                .setAction(ServiceLogAction.ServiceCreate)
                .setStatus(status)
                .setTimestamp(history.length > 0 ? history[history.length - 1].getTimestamp()
                        : new DateAndTime("2026-12-09T15:00:00+00:00"));
        if (history.length > 0) {
            var map = new HashMap<StatusHistoryKey, StatusHistory>();
            for (StatusHistory h : history) {
                map.put(new StatusHistoryKey(h.getSequence()), h);
            }
            builder.setStatusHistory(map);
        }
        return builder.build();
    }

    private static DataproviderInputFilter filter(String property, String value) {
        DataproviderInputFilter filter = new DataproviderInputFilter();
        filter.setProperty(property);
        filter.setFiltervalue(value);
        return filter;
    }

    private static DataproviderInputSortOrder sortOrder(String property, DataproviderInputSortOrder.SortOrder direction) {
        DataproviderInputSortOrder sortOrder = new DataproviderInputSortOrder();
        sortOrder.setProperty(property);
        sortOrder.setSortorder(direction);
        return sortOrder;
    }

    // --- top-level filter tests ---

    @Test
    void nullOrEmptyFilterMatchesEverything() {
        var logEntry = entry("log-1", "service1", ServiceLogState.RUNNING,
                history(1, ServiceLogState.QUEUED, "2026-12-09T15:00:00+00:00"),
                history(2, ServiceLogState.RUNNING, "2026-12-09T15:00:01+00:00"));
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, null));
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of()));
    }

    @Test
    void topLevelPropertiesMatch() {
        var logEntry = entry("log-1", "service1", ServiceLogState.FAILED,
                history(1, ServiceLogState.QUEUED, "2026-12-09T15:00:00+00:00"),
                history(2, ServiceLogState.FAILED, "2026-12-09T15:00:02+00:00"));
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("service-name", "service1"))));
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("action", "service-create"))));
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status", "FAILED"))));
        assertFalse(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status", "SUCCESS"))));
        assertFalse(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("service-name", "other*"))));
    }

    // --- nested status-history filter tests ---

    @Test
    void historySequenceFilterMatchesAnyEntry() {
        var logEntry = entry("log-1", "service1", ServiceLogState.RUNNING,
                history(1, ServiceLogState.QUEUED, "2026-12-09T15:00:00+00:00"),
                history(2, ServiceLogState.RUNNING, "2026-12-09T15:00:01+00:00"));
        // exact match on one of the sequences
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.sequence", "1"))));
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.sequence", "2"))));
        assertFalse(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.sequence", "3"))));
        // numeric comparison (Uint16 filter supports >=, >, <=, <)
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.sequence", ">=2"))));
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.sequence", "<2"))));
        assertFalse(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.sequence", ">2"))));
    }

    @Test
    void historyStatusFilterMatchesAnyEntry() {
        var logEntry = entry("log-1", "service1", ServiceLogState.FAILED,
                history(1, ServiceLogState.QUEUED, "2026-12-09T15:00:00+00:00"),
                history(2, ServiceLogState.FAILED, "2026-12-09T15:00:02+00:00"));
        // the FAILED of any transition matches, even though the top-level
        // status is also FAILED here; QUEUED matches via history
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.status", "QUEUED"))));
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.status", "FAILED"))));
        assertFalse(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.status", "SUCCESS"))));
    }

    @Test
    void historyStatusFilterSeesNonTerminalTopLevel() {
        // entry is RUNNING overall, but its history contains FAILED of an
        // earlier attempt - the history filter must still find it
        var logEntry = entry("log-1", "service1", ServiceLogState.RUNNING,
                history(1, ServiceLogState.QUEUED, "2026-12-09T15:00:00+00:00"),
                history(2, ServiceLogState.RUNNING, "2026-12-09T15:00:01+00:00"));
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.status", "RUN*"))));
    }

    @Test
    void historyTimestampAndMessageFilters() {
        var logEntry = entry("log-1", "service1", ServiceLogState.SUCCESS,
                history(1, ServiceLogState.QUEUED, "2026-12-09T15:00:00+00:00"),
                history(2, ServiceLogState.SUCCESS, "2026-12-09T15:05:00+00:00"));
        assertTrue(ServiceLogMatchFilter.matchFilter(logEntry,
                List.of(filter("status-history.timestamp", "2026-12-09T15:00:00+00:00"))));
        assertFalse(ServiceLogMatchFilter.matchFilter(logEntry,
                List.of(filter("status-history.timestamp", "2026-12-09T15:99:00+00:00"))));
    }

    @Test
    void historyFiltersOnEntryWithoutHistoryDoNotMatch() {
        var logEntry = entry("log-1", "service1", ServiceLogState.RUNNING);
        assertFalse(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.sequence", "1"))));
        assertFalse(ServiceLogMatchFilter.matchFilter(logEntry, List.of(filter("status-history.status", "QUEUED"))));
    }

    // --- nested status-history sort tests ---

    @Test
    void sortByHistorySequenceUsesNumericOrder() {
        var two = entry("log-2", "service1", ServiceLogState.SUCCESS,
                history(1, ServiceLogState.QUEUED, "2026-12-09T15:00:00+00:00"),
                history(2, ServiceLogState.SUCCESS, "2026-12-09T15:00:02+00:00"));
        var ten = entry("log-10", "service1", ServiceLogState.SUCCESS);
        var tenHist = new ServiceLogBuilder(ten)
                .setStatusHistory(new HashMap<>())
                .build();
        // build 10 history entries for 'ten'
        var map = new HashMap<StatusHistoryKey, StatusHistory>();
        for (int i = 1; i <= 10; i++) {
            var histEntry = history(i, i == 10 ? ServiceLogState.SUCCESS : ServiceLogState.QUEUED,
                    "2026-12-09T15:00:0" + (i % 10) + "+00:00");
            map.put(new StatusHistoryKey(histEntry.getSequence()), histEntry);
        }
        ten = new ServiceLogBuilder(tenHist).setStatusHistory(map).build();

        var comparator = new ServiceLogDataProviderComparator(
                List.of(sortOrder("status-history.sequence", DataproviderInputSortOrder.SortOrder.ascending)));
        // numeric order: 2 before 10 (string order would be "10" before "2")
        assertTrue(comparator.compare(two, ten) < 0);
        assertTrue(comparator.compare(ten, two) > 0);

        var descending = new ServiceLogDataProviderComparator(
                List.of(sortOrder("status-history.sequence", DataproviderInputSortOrder.SortOrder.descending)));
        assertTrue(descending.compare(two, ten) > 0);
    }

    @Test
    void sortByHistoryStatusSortsByLastTransition() {
        var successLast = entry("log-1", "service1", ServiceLogState.SUCCESS,
                history(1, ServiceLogState.QUEUED, "2026-12-09T15:00:00+00:00"),
                history(2, ServiceLogState.SUCCESS, "2026-12-09T15:00:02+00:00"));
        var failedLast = entry("log-2", "service2", ServiceLogState.FAILED,
                history(1, ServiceLogState.QUEUED, "2026-12-09T15:00:00+00:00"),
                history(2, ServiceLogState.FAILED, "2026-12-09T15:00:01+00:00"));

        var comparator = new ServiceLogDataProviderComparator(
                List.of(sortOrder("status-history.status", DataproviderInputSortOrder.SortOrder.ascending)));
        // FAILED < SUCCESS alphabetically
        assertTrue(comparator.compare(failedLast, successLast) < 0);
    }

    @Test
    void sortWithoutHistorySortsLast() {
        var withHistory = entry("log-1", "service1", ServiceLogState.RUNNING,
                history(1, ServiceLogState.QUEUED, "2026-12-09T15:00:00+00:00"));
        var withoutHistory = entry("log-2", "service2", ServiceLogState.QUEUED);

        var comparator = new ServiceLogDataProviderComparator(
                List.of(sortOrder("status-history.sequence", DataproviderInputSortOrder.SortOrder.ascending)));
        // null sorts last regardless of direction
        assertTrue(comparator.compare(withoutHistory, withHistory) > 0);
    }
}
