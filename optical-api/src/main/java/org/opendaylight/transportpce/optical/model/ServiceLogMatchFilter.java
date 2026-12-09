/*
 * Copyright © 2026 Highstreet Technologies GmbH and others. All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v10.html
 */
package org.opendaylight.transportpce.optical.model;

import java.util.List;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.ServiceLog;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.service.logs.service.log.StatusHistory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Matcher evaluating dataprovider filter criteria against service log entries
 * (transportpce-service-log). Reflection-free property dispatch; filter
 * property names mirror the RFC7951 wire names of the log entry fields.
 */
public class ServiceLogMatchFilter extends BaseDataproviderFilter {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceLogMatchFilter.class);

    public static boolean matchFilter(ServiceLog entry, List<DataproviderInputFilter> filter) {
        if (filter == null || filter.isEmpty()) {
            return true;
        }

        if (entry == null) {
            // should never happen
            return true;
        }
        for (var f : filter) {
            if (!matchesProperty(entry, f)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesProperty(ServiceLog entry, DataproviderInputFilter filter) {
        switch (filter.getProperty()) {
            case "log-id":
                return filterMatches(entry.getLogId(), filter);
            case "service-name":
                return filterMatches(entry.getServiceName(), filter);
            case "action":
                return entry.getAction() != null
                        && filterMatches(entry.getAction().getName(), filter);
            case "status":
                return entry.getStatus() != null
                        && filterMatches(entry.getStatus().getName(), filter);
            case "request-id":
                return filterMatches(entry.getRequestId(), filter);
            case "status-message":
                return filterMatches(entry.getStatusMessage(), filter);
            case "timestamp":
                return entry.getTimestamp() != null
                        && filterMatches(entry.getTimestamp().getValue(), filter);
            // nested status-history properties: matches if ANY history entry
            // matching the criterion exists
            case "status-history.sequence":
                return anyHistory(entry, h -> filterMatches(h.getSequence(), filter));
            case "status-history.status":
                return anyHistory(entry, h -> h.getStatus() != null
                        && filterMatches(h.getStatus().getName(), filter));
            case "status-history.timestamp":
                return anyHistory(entry, h -> h.getTimestamp() != null
                        && filterMatches(h.getTimestamp().getValue(), filter));
            case "status-history.status-message":
                return anyHistory(entry, h -> filterMatches(h.getStatusMessage(), filter));
            default:
                LOG.warn("filter property '{}' is not supported by the service log", filter.getProperty());
                return true;
        }
    }

    /** Evaluates the predicate against all history entries; true if one matches. */
    private static boolean anyHistory(ServiceLog entry, java.util.function.Predicate<StatusHistory> predicate) {
        if (entry.getStatusHistory() == null || entry.getStatusHistory().isEmpty()) {
            return false;
        }
        for (StatusHistory history : entry.getStatusHistory().values()) {
            if (predicate.test(history)) {
                return true;
            }
        }
        return false;
    }
}
