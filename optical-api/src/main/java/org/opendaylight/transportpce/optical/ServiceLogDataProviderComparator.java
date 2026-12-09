/*
 * Copyright © 2026 Highstreet Technologies GmbH and others. All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v10.html
 */
package org.opendaylight.transportpce.optical;

import java.util.Comparator;
import java.util.List;
import org.opendaylight.transportpce.optical.model.DataproviderInputSortOrder;
import org.opendaylight.transportpce.optical.model.DataproviderInputSortOrder.SortOrder;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.ServiceLog;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.service.log.StatusHistory;

/**
 * Comparator sorting service log entries (transportpce-service-log) by
 * dataprovider sort criteria. Supports the same property names as
 * {@link org.opendaylight.transportpce.optical.model.ServiceLogMatchFilter},
 * each ascending or descending. Multiple sort criteria are applied in
 * order: the first property producing a difference decides. Null values
 * sort last regardless of direction; unknown properties are skipped.
 */
public class ServiceLogDataProviderComparator implements Comparator<ServiceLog> {

    private final List<DataproviderInputSortOrder> sortOrders;

    public ServiceLogDataProviderComparator(List<DataproviderInputSortOrder> sortOrders) {
        this.sortOrders = sortOrders;
    }

    @Override
    public int compare(ServiceLog o1, ServiceLog o2) {

        if (this.sortOrders == null || sortOrders.isEmpty()) {
            return 0;
        }
        if (o1 == null && o2 == null) {
            return 0;
        }
        if (o1 == null) {
            return 1;
        }
        if (o2 == null) {
            return -1;
        }

        for (DataproviderInputSortOrder sortOrder : this.sortOrders) {
            String value1 = sortValue(o1, sortOrder.getProperty());
            String value2 = sortValue(o2, sortOrder.getProperty());

            int tmpResult = compareNullable(value1, value2);
            if (tmpResult != 0) {
                return sortOrder.getSortorder() == SortOrder.descending ? -tmpResult : tmpResult;
            }
        }
        return 0;

    }

    /**
     * Compares two nullable string values: null sorts last, remaining
     * natural string order.
     */
    private static int compareNullable(String value1, String value2) {
        if (value1 == null && value2 == null) {
            return 0;
        }
        if (value1 == null) {
            // null last
            return 1;
        }
        return value2 == null ? -1 : value1.compareTo(value2);
    }

    /**
     * Extracts the sortable wire-name string of a filter property from the
     * log entry. Returns null if the property is not present on the entry.
     */
    private static String sortValue(ServiceLog entry, String property) {
        switch (property) {
            case "log-id":
                return entry.getLogId();
            case "service-name":
                return entry.getServiceName();
            case "action":
                return entry.getAction() != null ? entry.getAction().getName() : null;
            case "status":
                return entry.getStatus() != null ? entry.getStatus().getName() : null;
            case "request-id":
                return entry.getRequestId();
            case "status-message":
                return entry.getStatusMessage();
            case "timestamp":
                return entry.getTimestamp() != null ? entry.getTimestamp().getValue() : null;
            // nested status-history properties: the LAST transition (highest
            // sequence) is the sort key, so e.g. status-history.sequence sorts
            // entries by how many transitions they went through
            case "status-history.sequence":
                return lastHistory(entry) != null
                        // zero-padded so the string comparison of the generic
                        // comparator matches the numeric order
                        ? String.format("%010d", lastHistory(entry).getSequence().intValue())
                        : null;
            case "status-history.status":
                StatusHistory lastForStatus = lastHistory(entry);
                return lastForStatus != null && lastForStatus.getStatus() != null
                        ? lastForStatus.getStatus().getName()
                        : null;
            case "status-history.timestamp":
                StatusHistory lastForTimestamp = lastHistory(entry);
                return lastForTimestamp != null && lastForTimestamp.getTimestamp() != null
                        ? lastForTimestamp.getTimestamp().getValue()
                        : null;
            case "status-history.status-message":
                StatusHistory lastForMessage = lastHistory(entry);
                return lastForMessage != null ? lastForMessage.getStatusMessage() : null;
            default:
                return null;
        }
    }

    /**
     * The history entry with the highest sequence (the latest transition),
     * or null if the entry has no history.
     */
    private static StatusHistory lastHistory(ServiceLog entry) {
        if (entry.getStatusHistory() == null || entry.getStatusHistory().isEmpty()) {
            return null;
        }
        return entry.getStatusHistory().values().stream()
                .max(java.util.Comparator.comparing(h -> h.getSequence()))
                .orElse(null);
    }
}
