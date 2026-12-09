/*
 * Copyright © 2026 Orange, Inc. and others.  All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v10.html
 */
package org.opendaylight.transportpce.servicehandler.queue;

import com.google.common.util.concurrent.ListenableFuture;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceLogAction;
import org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.servicelog.rev261209.ServiceLogState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Global FIFO queue serializing all transportPCE service requests
 * (create, delete, temp-service, reconfigure, restoration, reroute).
 *
 * <p>Background: the PCE and renderer notification handlers are shared singletons whose
 * per-request state ({@code input}, {@code tempService}, ...) is overwritten by every new
 * RPC invocation. Overlapping service requests therefore corrupt each other's state
 * (e.g. a delete of service A triggered while service B is in flight deletes the wrong
 * entry from the service-list). Serializing all service requests through this queue
 * guarantees at most one request is in flight at any time.
 *
 * <p>Behavior:
 * <ul>
 *   <li>If no request is in flight and the queue is empty, the submitted work is executed
 *       inline on the caller thread, preserving the existing synchronous RPC semantics.</li>
 *   <li>If a request is in flight, the work is enqueued and the caller immediately
 *       receives the {@code queuedReply} (typically {@code ackFinalIndicator=No}); the
 *       final outcome is delivered later through the usual NBI notifications.</li>
 *   <li>A request is considered finished when either a terminal notification handler
 *       calls {@link #requestCompleted(String)} with the matching service name, the
 *       request work itself reports synchronous completion via
 *       {@link ServiceRequestHandle#completed()}, or a dynamic timeout elapses.</li>
 * </ul>
 *
 * <p>The dynamic timeout scales linearly with the number of nodes reported by
 * {@code nodeCountSupplier}: 60 seconds for 50 nodes or fewer, up to 300 seconds for
 * 500 nodes or more, linearly interpolated in between. The timeout is a safety net: if a
 * terminal event is never delivered (e.g. a listener was left in an inconsistent state),
 * the queue would otherwise be blocked forever.
 */
public final class ServiceRequestQueue {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceRequestQueue.class);

    private static final long MIN_TIMEOUT_MS = 60_000L;
    private static final long MAX_TIMEOUT_MS = 300_000L;
    private static final int NODES_AT_MIN_TIMEOUT = 50;
    private static final int NODES_AT_MAX_TIMEOUT = 500;
    private static final int MAX_QUEUE_LENGTH = 100;

    /**
     * Handle handed to request work so it can signal that the request finished
     * synchronously (i.e. no asynchronous notification tail will follow).
     */
    public interface ServiceRequestHandle {
        void completed();
    }

    /** Terminal outcome of a service request, used for the service log. */
    public enum RequestOutcome {
        /** Request finished successfully. */
        SUCCESS,
        /** Request failed. */
        FAILED,
        /** Outcome unknown (e.g. stale or unmatched completion notification). */
        UNKNOWN
    }

    /**
     * Work to execute for a service request. Must call
     * {@link ServiceRequestHandle#completed()} on every execution path that terminates
     * the request synchronously; paths that hand over to the asynchronous PCE/renderer
     * notification chain must NOT complete the handle.
     *
     * @param <T> RPC result type
     */
    public interface ServiceWork<T> {
        ListenableFuture<T> execute(ServiceRequestHandle handle);
    }

    private final class PendingRequest {
        private final String serviceName;
        private final String rpcName;
        private final ServiceWork<?> work;
        private final String logId;
        private ScheduledFuture<?> timeoutTask;

        PendingRequest(String serviceName, String rpcName, ServiceWork<?> work) {
            this.serviceName = serviceName;
            this.rpcName = rpcName;
            this.work = work;
            this.logId = UUID.randomUUID().toString();
        }
    }

    private final Object lock = new Object();
    private final Deque<PendingRequest> waiting = new ArrayDeque<>();
    private final IntSupplier nodeCountSupplier;
    private final ExecutorService worker;
    private final ScheduledExecutorService timeoutScheduler;
    private final ServiceLogStore logStore;
    private PendingRequest current;
    private boolean closed;

    public ServiceRequestQueue(IntSupplier nodeCountSupplier) {
        this(nodeCountSupplier, null);
    }

    public ServiceRequestQueue(IntSupplier nodeCountSupplier, ServiceLogStore logStore) {
        this.nodeCountSupplier = nodeCountSupplier;
        this.logStore = logStore;
        this.worker = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "service-request-queue-worker");
            thread.setDaemon(true);
            return thread;
        });
        this.timeoutScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "service-request-queue-timeout");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Submit a service request. Executes the work inline if no other request is in
     * flight, enqueues it otherwise.
     *
     * @param serviceName service name (or common-id for temp-services) the request
     *                    operates on; notification handlers complete the request with
     *                    this name
     * @param rpcName RPC name used for logging only
     * @param work request work
     * @param queuedReply reply returned to the caller when the request is enqueued
     * @param rejectedReply reply returned to the caller when the queue is full or the
     *                      queue is already closed
     * @param <T> RPC result type
     * @return the reply future for the caller
     */
    public <T> ListenableFuture<T> submit(String serviceName, String rpcName, ServiceWork<T> work,
            Supplier<ListenableFuture<T>> queuedReply, Supplier<ListenableFuture<T>> rejectedReply) {
        PendingRequest request = new PendingRequest(serviceName, rpcName, work);
        boolean runInline;
        synchronized (lock) {
            if (closed) {
                LOG.warn("service request '{}' rejected: queue is closed", serviceName);
                return rejectedReply.get();
            }
            if (current == null && waiting.isEmpty()) {
                current = request;
                runInline = true;
            } else if (waiting.size() >= MAX_QUEUE_LENGTH) {
                LOG.error("service request '{}' rejected: queue is full ({} pending)", serviceName, waiting.size());
                return rejectedReply.get();
            } else {
                waiting.addLast(request);
                runInline = false;
            }
        }
        if (!runInline) {
            LOG.info("service request '{}' ({}) queued: another service request is in flight, {} request(s) waiting",
                    serviceName, rpcName, waiting.size());
            writeLog(request, ServiceLogState.QUEUED, "request queued, waiting for in-flight request to finish");
            return queuedReply.get();
        }
        LOG.debug("service request '{}' ({}) starting inline", serviceName, rpcName);
        writeLog(request, ServiceLogState.QUEUED, "request accepted, starting immediately");
        writeRunningLog(request);
        startTimeout(request);
        return runWork(request);
    }

    /**
     * Called by terminal notification handlers when the in-flight request is fully
     * finished. Ignored if no request is in flight or the service name does not match
     * the current request (stale or duplicate notification from an earlier request).
     *
     * @param serviceName service name of the finished request
     */
    public void requestCompleted(String serviceName) {
        requestCompleted(serviceName, RequestOutcome.UNKNOWN, null);
    }

    /**
     * Called by terminal notification handlers when the in-flight request is fully
     * finished. Ignored if no request is in flight or the service name does not match
     * the current request (stale or duplicate notification from an earlier request).
     *
     * @param serviceName service name of the finished request
     * @param outcome terminal outcome of the request for the service log
     * @param statusMessage human readable details / failure reason for the service log
     */
    public void requestCompleted(String serviceName, RequestOutcome outcome, String statusMessage) {
        if (serviceName == null) {
            return;
        }
        PendingRequest finished = null;
        synchronized (lock) {
            if (current == null) {
                LOG.debug("request completion for '{}' ignored: no request in flight", serviceName);
                return;
            }
            if (!current.serviceName.equals(serviceName)) {
                LOG.warn("request completion for '{}' ignored: '{}' ({}) is in flight",
                        serviceName, current.serviceName, current.rpcName);
                return;
            }
            finished = current;
            releaseLocked(finished);
            LOG.info("service request '{}' ({}) completed, dispatching next queued request",
                    finished.serviceName, finished.rpcName);
        }
        writeTerminalLog(finished, outcome, statusMessage);
        dispatchNext();
    }

    /**
     * Number of requests currently waiting in the queue.
     *
     * @return queue length
     */
    public int getQueueLength() {
        synchronized (lock) {
            return waiting.size();
        }
    }

    /**
     * Service name of the request currently in flight, if any. For monitoring and
     * testing.
     *
     * @return service name or {@code null} if no request is in flight
     */
    public String getCurrentServiceName() {
        synchronized (lock) {
            return current == null ? null : current.serviceName;
        }
    }

    /**
     * Compute the dynamic request timeout in milliseconds for the given node count:
     * 60 seconds for up to {@value #NODES_AT_MIN_TIMEOUT} nodes, 300 seconds from
     * {@value #NODES_AT_MAX_TIMEOUT} nodes, linear in between.
     *
     * @param nodeCount number of nodes currently known to the controller
     * @return timeout in milliseconds
     */
    public long computeTimeoutMs(int nodeCount) {
        if (nodeCount <= NODES_AT_MIN_TIMEOUT) {
            return MIN_TIMEOUT_MS;
        }
        if (nodeCount >= NODES_AT_MAX_TIMEOUT) {
            return MAX_TIMEOUT_MS;
        }
        return MIN_TIMEOUT_MS + (MAX_TIMEOUT_MS - MIN_TIMEOUT_MS) * (nodeCount - NODES_AT_MIN_TIMEOUT)
                / (NODES_AT_MAX_TIMEOUT - NODES_AT_MIN_TIMEOUT);
    }

    /**
     * Signal that the in-flight request continues with a follow-up asynchronous chain
     * (service reconfigure: delete chain completed, create chain is relaunched). The
     * dynamic timeout is restarted so it covers the longer combined chain; a new
     * terminal completion notification for the same service name is expected.
     *
     * @param serviceName service name of the continuing request
     */
    public void requestContinues(String serviceName) {
        if (serviceName == null) {
            return;
        }
        synchronized (lock) {
            if (current == null) {
                LOG.debug("continue for '{}' ignored: no request in flight", serviceName);
                return;
            }
            if (!current.serviceName.equals(serviceName)) {
                LOG.warn("continue for '{}' ignored: '{}' ({}) is in flight",
                        serviceName, current.serviceName, current.rpcName);
                return;
            }
            if (current.timeoutTask != null) {
                current.timeoutTask.cancel(false);
                current.timeoutTask = null;
            }
            LOG.debug("service request '{}' ({}) continues with a follow-up chain, timeout restarted",
                    serviceName, current.rpcName);
            PendingRequest request = current;
            // restart the timeout outside the lock is not needed: schedule() only reads
            // immutable request fields and the node count supplier, no queue state
            startTimeout(request);
        }
    }

    /**
     * Shut down the queue worker and timeout scheduler. Pending requests are discarded.
     */
    public void close() {
        synchronized (lock) {
            closed = true;
        }
        worker.shutdownNow();
        timeoutScheduler.shutdownNow();
        LOG.info("service request queue closed");
    }

    private <T> ListenableFuture<T> runWork(PendingRequest request) {
        ServiceRequestHandle handle = () -> handleCompleted(request);
        @SuppressWarnings("unchecked")
        ListenableFuture<T> reply =
                ((ServiceWork<T>) request.work).execute(handle);
        return reply;
    }

    private void handleCompleted(PendingRequest request) {
        synchronized (lock) {
            if (current != request) {
                LOG.debug("completion handle for '{}' ignored: request no longer in flight", request.serviceName);
                return;
            }
            releaseLocked(request);
            LOG.debug("service request '{}' ({}) completed synchronously", request.serviceName, request.rpcName);
        }
        writeLog(request, ServiceLogState.SUCCESS, "request finished synchronously");
        writeQueueStatusLocked();
        dispatchNext();
    }

    private void onTimeout(PendingRequest request) {
        synchronized (lock) {
            if (current != request) {
                return;
            }
            LOG.error("service request '{}' ({}) timed out: no terminal notification arrived, "
                    + "releasing queue slot", request.serviceName, request.rpcName);
            releaseLocked(request);
        }
        writeLog(request, ServiceLogState.FAILED,
                "request timed out: no terminal notification arrived within the dynamic timeout");
        writeQueueStatusLocked();
        dispatchNext();
    }

    private void startTimeout(PendingRequest request) {
        int nodeCount = nodeCountSupplier.getAsInt();
        long timeoutMs = computeTimeoutMs(nodeCount);
        request.timeoutTask = timeoutScheduler.schedule(() -> onTimeout(request), timeoutMs,
                TimeUnit.MILLISECONDS);
        LOG.debug("service request '{}' ({}) timeout set to {} ms ({} nodes)",
                request.serviceName, request.rpcName, timeoutMs, nodeCount);
    }

    private void releaseLocked(PendingRequest request) {
        if (request.timeoutTask != null) {
            request.timeoutTask.cancel(false);
            request.timeoutTask = null;
        }
        if (current == request) {
            current = null;
        }
    }

    private void dispatchNext() {
        PendingRequest next;
        synchronized (lock) {
            next = waiting.pollFirst();
            if (next == null) {
                return;
            }
            current = next;
        }
        LOG.info("dispatching queued service request '{}' ({})", next.serviceName, next.rpcName);
        writeRunningLog(next);
        try {
            worker.submit(() -> {
                startTimeout(next);
                // if the work throws, the dynamic timeout releases the queue slot
                runWork(next);
            });
        } catch (RejectedExecutionException e) {
            LOG.error("failed to dispatch queued service request '{}'", next.serviceName, e);
            requestCompleted(next.serviceName);
        }
    }

    /**
     * Write a service log entry for the given request. Never throws: the log is
     * best-effort and must not affect queue operation.
     */
    private void writeLog(PendingRequest request, ServiceLogState status, String statusMessage) {
        if (logStore == null) {
            return;
        }
        logStore.writeLogEntry(request.logId, request.serviceName, rpcNameToAction(request.rpcName),
                status, statusMessage);
    }

    /** Terminal log write, also refreshes the queue status container. */
    private void writeTerminalLog(PendingRequest request, RequestOutcome outcome, String statusMessage) {
        if (request == null) {
            return;
        }
        ServiceLogState status = outcome == RequestOutcome.SUCCESS ? ServiceLogState.SUCCESS
                : ServiceLogState.FAILED;
        String message = statusMessage;
        if (message == null && status == ServiceLogState.SUCCESS) {
            message = "request finished";
        }
        if (message == null && status == ServiceLogState.FAILED) {
            message = "request finished with unknown outcome";
        }
        writeLog(request, status, message);
        writeQueueStatusLocked();
    }

    /** RUNNING transition: the request left the queue and is now in flight. */
    private void writeRunningLog(PendingRequest request) {
        writeLog(request, ServiceLogState.RUNNING, "request in progress");
        writeQueueStatusLocked();
    }

    /** Mirror the current queue occupancy into the service-queue container. */
    private void writeQueueStatusLocked() {
        if (logStore == null) {
            return;
        }
        boolean busy;
        String currentServiceName;
        ServiceLogAction currentAction;
        int queued;
        synchronized (lock) {
            busy = current != null;
            currentServiceName = current != null ? current.serviceName : null;
            currentAction = current != null ? rpcNameToAction(current.rpcName) : null;
            queued = waiting.size();
        }
        logStore.writeQueueStatus(busy, currentServiceName, currentAction, queued);
    }

    /** Map the rpcName passed to submit() to the service-log action enum. */
    private static ServiceLogAction rpcNameToAction(String rpcName) {
        if (rpcName == null) {
            return null;
        }
        switch (rpcName) {
            case "service-create":
                return ServiceLogAction.ServiceCreate;
            case "temp-service-create":
                return ServiceLogAction.TempServiceCreate;
            case "service-delete":
                return ServiceLogAction.ServiceDelete;
            case "temp-service-delete":
                return ServiceLogAction.TempServiceDelete;
            case "service-reroute":
                return ServiceLogAction.ServiceReroute;
            case "service-reconfigure":
                return ServiceLogAction.ServiceReconfigure;
            case "service-feasibility-check":
                return ServiceLogAction.ServiceFeasibilityCheck;
            case "service-restoration":
                return ServiceLogAction.ServiceRestoration;
            case "service-roll":
                return ServiceLogAction.ServiceRoll;
            case "service-revert":
                return ServiceLogAction.ServiceRevert;
            case "service-restart":
                return ServiceLogAction.ServiceRestart;
            default:
                LOG.debug("cannot map rpc name '{}' to a service-log action", rpcName);
                return null;
        }
    }

    @Override
    public String toString() {
        synchronized (lock) {
            return "[" + (current == null ? "idle" : current.serviceName)
                    + "," + waiting.size() + " queued" + "]";
        }
    }
}
