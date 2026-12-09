/*
 * Copyright © 2026 Highstreet Technologies GmbH and others. All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v10.html
 */
package org.opendaylight.transportpce.devicediscovery.kafka;

import java.io.InvalidObjectException;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.opendaylight.transportpce.devicediscovery.config.TransportPceConfig;
import org.opendaylight.transportpce.devicediscovery.model.ves.Event;
import org.opendaylight.transportpce.devicediscovery.reconciliation.AbstractTopologyRestconfClient;
import org.opendaylight.transportpce.devicediscovery.reconciliation.RemoteNode;
import org.opendaylight.transportpce.devicediscovery.topology.TopologyWriter;
import org.opendaylight.transportpce.devicediscovery.ves.VesEventWrapper;
import org.opendaylight.transportpce.devicediscovery.ves.VesEventWrapperDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Kafka consumer that listens for VES notification events on the configured topic.
 * <p>
 * On "connected": fetches the complete node data from the controller via RESTCONF and writes it into MDSAL with the
 * controller-uuid augmentation. On "connecting": same as connected (fetch full data). On "disconnected"/"removed":
 * deletes the node from MDSAL.
 */
public class VesKafkaConsumer {

    private static final Logger LOG = LoggerFactory.getLogger(VesKafkaConsumer.class);

    private final TransportPceConfig config;
    private final TopologyWriter topologyWriter;
    private final AbstractTopologyRestconfClient restconfClient;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private KafkaConsumer<String, VesEventWrapper> consumer;
    private final CompletableFuture<Void> initialReady = new CompletableFuture<>();
    private final AtomicBoolean preloadComplete = new AtomicBoolean(false);
    private volatile boolean ready;

    public VesKafkaConsumer(TransportPceConfig config, TopologyWriter topologyWriter,
            AbstractTopologyRestconfClient restconfClient) {
        this.config = config;
        this.topologyWriter = topologyWriter;
        this.restconfClient = restconfClient;
    }


    public void start() {
        if (running.get()) {
            LOG.warn("Kafka consumer already running");
            return;
        }

        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, config.getKafkaBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, config.getKafkaGroupId());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, VesEventWrapperDeserializer.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");

        consumer = new KafkaConsumer<>(props);
        try {
            consumer.subscribe(Collections.singletonList(config.getKafkaTopic()), new ConsumerRebalanceListener() {
                @Override
                public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                    ready = false;
                }

                @Override
                public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                    ready = false;
                    consumer.pause(partitions);
                }
            });
        } catch (RuntimeException e) {
            consumer.close();
            consumer = null;
            throw e;
        }

        running.set(true);
        executor.submit(this::pollLoop);
        LOG.info("Kafka consumer started — topic={}, groupId={}, bootstrap={}",
                config.getKafkaTopic(), config.getKafkaGroupId(), config.getKafkaBootstrapServers());
    }

    private void pollLoop() {
        try {
            while (running.get()) {
                var records = consumer.poll(Duration.ofMillis(1000));
                if (!ready || !preloadComplete.get()) {
                    // Rewind any records returned during assignment before pausing; never retain a stale batch.
                    for (var partition : records.partitions()) {
                        if (consumer.assignment().contains(partition)) {
                            consumer.seek(partition, records.records(partition).get(0).offset());
                        }
                    }
                    consumer.pause(consumer.assignment());
                    if (!ready && !consumer.assignment().isEmpty()) {
                        try {
                            var offsets = new HashMap<TopicPartition, OffsetAndMetadata>();
                            for (var partition : consumer.assignment()) {
                                offsets.put(partition,
                                        new OffsetAndMetadata(consumer.position(partition, Duration.ofSeconds(1))));
                            }
                            // Persist reset positions before preload can publish events, without advancing past records.
                            consumer.commitSync(offsets, Duration.ofSeconds(1));
                            if (running.get()) {
                                ready = true;
                                initialReady.complete(null);
                            }
                        } catch (WakeupException e) {
                            throw e;
                        } catch (KafkaException e) {
                            LOG.warn("Unable to establish and commit Kafka starting positions; retrying", e);
                        }
                    }
                    continue;
                }
                consumer.resume(consumer.assignment());
                for (var record : records) {
                    if (!running.get()) {
                        break;
                    }
                    processRecord(record.key(), record.value());
                }
                if (running.get() && !records.isEmpty()) {
                    var offsets = new HashMap<TopicPartition, OffsetAndMetadata>();
                    for (var partition : records.partitions()) {
                        var partitionRecords = records.records(partition);
                        offsets.put(partition, new OffsetAndMetadata(
                                partitionRecords.get(partitionRecords.size() - 1).offset() + 1));
                    }
                    try {
                        consumer.commitSync(offsets, Duration.ofSeconds(1));
                    } catch (WakeupException e) {
                        throw e;
                    } catch (KafkaException e) {
                        LOG.warn("Unable to commit Kafka batch; rewinding for replay", e);
                        for (var partition : records.partitions()) {
                            if (consumer.assignment().contains(partition)) {
                                consumer.seek(partition, records.records(partition).get(0).offset());
                            }
                        }
                        consumer.pause(consumer.assignment());
                    }
                }
            }
        } catch (WakeupException e) {
            if (running.get()) {
                LOG.error("Kafka consumer unexpectedly woken up", e);
                initialReady.completeExceptionally(e);
            }
        } catch (Exception e) {
            LOG.error("Kafka poll loop stopped", e);
            initialReady.completeExceptionally(e);
        } finally {
            ready = false;
            running.set(false);
            initialReady.completeExceptionally(new IllegalStateException("Kafka consumer stopped before readiness"));
            consumer.close();
            LOG.info("Kafka consumer stopped");
        }
    }

    private void processRecord(String key, VesEventWrapper value) {
        try {
            LOG.debug("handle event for key {}", key);
            Event event = value.getEvent();
            if (event == null) {
                LOG.debug("VES event has no event field, ignoring (key={})", key);
                return;
            }

            VesEventWrapper wrapper = new VesEventWrapper(event);
            if (wrapper.isConnectionStateChangeNotification()) {
                this.handleConnectionStateChange(key, wrapper);
            } else if (wrapper.isUuidGenNotification() && wrapper.changeIdentifierIs(
                    "org.opendaylight.yang.gen.v1.urn.ietf.params.xml.ns.yang.ietf.network.topology.rev180226.networks.network.Link")) {
                this.handleUuidChange(key, wrapper);
            } else {
                LOG.debug("VES event discarded for key={}", key);
            }


        } catch (Exception e) {
            LOG.error("Failed to process Kafka record (key={})", key, e);
        }
    }

    private void handleUuidChange(String key, VesEventWrapper wrapper) throws InvalidObjectException {
        var data = wrapper.getUuidGenData();
        LOG.debug("handle uuid change for {}", data);
        this.topologyWriter.updateLinkUuid(data.getValue(), data.getUuid());
    }

    private void handleConnectionStateChange(String key, VesEventWrapper wrapper) {
        if (!wrapper.assertFields()) {
            LOG.warn("VES event fields invalid, ignoring (key={})", key);
            return;
        }

        String controllerUuid = wrapper.getControllerUuid();
        if (controllerUuid != null && controllerUuid.equals(this.config.getVesReportingEntityId())) {
            LOG.warn("VES event from myself, ignoring (key={})", key);
            return;
        }
        String nodeId = wrapper.getNodeId();
        String newState = wrapper.getNewState();

        // Validate controller is known
        Optional<TransportPceConfig.ControllerEntry> controllerOpt =
                this.config.findController(controllerUuid);
        if (controllerOpt.isEmpty()) {
            LOG.warn("Unknown controller UUID '{}', ignoring event for node {}", controllerUuid, nodeId);
            return;
        }

        LOG.info("VES event: controller={}, node={}, state={}", controllerUuid, nodeId, newState);

        String baseUrl = controllerOpt.orElseThrow().getBaseUrl();

        switch (newState.toLowerCase()) {
            case "connected", "connecting" -> fetchAndWriteNode(nodeId, controllerUuid, baseUrl);
            case "disconnected", "removed" -> topologyWriter.deleteNode(nodeId);
            default -> LOG.warn("Unknown newState '{}' for node {}, ignoring", newState, nodeId);
        }
    }

    /**
     * Fetch the complete node data from the controller and write it to MDSAL.
     */
    private void fetchAndWriteNode(String nodeId, String controllerUuid, String baseUrl) {
        Optional<RemoteNode> nodeOpt = restconfClient.getNode(nodeId, baseUrl, config.getBearerToken());
        if (nodeOpt.isPresent()) {
            var node = nodeOpt.orElseThrow();
            topologyWriter.writeNode(node, controllerUuid);
        } else {
            LOG.warn("Node {} not found at controller {}, writing minimal entry", nodeId, baseUrl);
            // Fallback: write minimal node with just nodeId and controller-uuid
            RemoteNode minimal = new RemoteNode();
            minimal.setNodeId(nodeId);
            minimal.setConnectionStatus("connecting");
            minimal.setHost("unknown");
            minimal.setPort(830);
            topologyWriter.writeNode(minimal, controllerUuid);
        }
    }


    public void stop() {
        running.set(false);
        ready = false;
        if (consumer != null) {
            consumer.wakeup();
        }
        executor.shutdown();
        boolean interrupted = false;
        while (!executor.isTerminated()) {
            try {
                executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        LOG.info("Kafka consumer stop requested");
    }

    public boolean awaitReady(Duration timeout) throws InterruptedException, ExecutionException, TimeoutException {
        initialReady.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        return isReady();
    }

    public void preloadComplete() {
        preloadComplete.set(true);
    }

    public boolean isReady() {
        return this.ready;
    }
}
