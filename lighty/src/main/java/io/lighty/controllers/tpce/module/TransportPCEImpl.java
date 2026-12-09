/*
 * Copyright (c) 2018 Pantheon Technologies s.r.o. All Rights Reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v1.0 which accompanies this distribution,
 * and is available at https://www.eclipse.org/legal/epl-v10.html
 */
package io.lighty.controllers.tpce.module;

import io.lighty.controllers.tpce.utils.Preload;
import io.lighty.core.controller.api.AbstractLightyModule;
import io.lighty.core.controller.api.LightyServices;
import io.lighty.server.LightyJettyServerProvider;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import javax.servlet.ServletException;
import org.opendaylight.mdsal.binding.api.DataBroker;
import org.opendaylight.mdsal.binding.api.NotificationPublishService;
import org.opendaylight.mdsal.binding.api.NotificationService;
import org.opendaylight.mdsal.binding.api.RpcProviderService;
import org.opendaylight.mdsal.binding.api.RpcService;
import org.opendaylight.transportpce.common.crossconnect.CrossConnect;
import org.opendaylight.transportpce.common.crossconnect.CrossConnectImpl;
import org.opendaylight.transportpce.common.crossconnect.CrossConnectImpl121;
import org.opendaylight.transportpce.common.crossconnect.CrossConnectImpl221;
import org.opendaylight.transportpce.common.crossconnect.CrossConnectImpl710;
import org.opendaylight.transportpce.common.device.DeviceTransactionManager;
import org.opendaylight.transportpce.common.device.DeviceTransactionManagerImpl;
import org.opendaylight.transportpce.common.mapping.MappingUtils;
import org.opendaylight.transportpce.common.mapping.MappingUtilsImpl;
import org.opendaylight.transportpce.common.mapping.OCPortMappingVersion190;
import org.opendaylight.transportpce.common.mapping.PortMapping;
import org.opendaylight.transportpce.common.mapping.PortMappingImpl;
import org.opendaylight.transportpce.common.mapping.PortMappingVersion121;
import org.opendaylight.transportpce.common.mapping.PortMappingVersion221;
import org.opendaylight.transportpce.common.mapping.PortMappingVersion710;
import org.opendaylight.transportpce.common.metadata.OCMetaDataTransaction;
import org.opendaylight.transportpce.common.metadata.OCMetaDataTransactionImpl;
import org.opendaylight.transportpce.common.network.NetworkTransactionImpl;
import org.opendaylight.transportpce.common.network.NetworkTransactionService;
import org.opendaylight.transportpce.common.openroadminterfaces.OpenRoadmInterfaces;
import org.opendaylight.transportpce.common.openroadminterfaces.OpenRoadmInterfacesImpl;
import org.opendaylight.transportpce.common.openroadminterfaces.OpenRoadmInterfacesImpl121;
import org.opendaylight.transportpce.common.openroadminterfaces.OpenRoadmInterfacesImpl221;
import org.opendaylight.transportpce.common.openroadminterfaces.OpenRoadmInterfacesImpl710;
import org.opendaylight.transportpce.devicediscovery.DeviceDiscoveryProvider;
import org.opendaylight.transportpce.devicediscovery.config.TransportPceConfigLoader;
import org.opendaylight.transportpce.health.HealthCheckProvider;
import org.opendaylight.transportpce.nbinotifications.impl.NbiNotificationsProvider;
import org.opendaylight.transportpce.networkmodel.NetConfTopologyListener;
import org.opendaylight.transportpce.networkmodel.NetworkModelProvider;
import org.opendaylight.transportpce.networkmodel.NetworkUtilsImpl;
import org.opendaylight.transportpce.networkmodel.listeners.PortMappingListener;
import org.opendaylight.transportpce.networkmodel.service.FrequenciesServiceImpl;
import org.opendaylight.transportpce.networkmodel.service.NetworkModelService;
import org.opendaylight.transportpce.networkmodel.service.NetworkModelServiceImpl;
import org.opendaylight.transportpce.olm.OlmPowerServiceRpcImpl;
import org.opendaylight.transportpce.olm.power.PowerMgmtImpl;
import org.opendaylight.transportpce.olm.service.OlmPowerServiceImpl;
import org.opendaylight.transportpce.optical.OpticalApiProvider;
import org.opendaylight.transportpce.pce.gnpy.consumer.GnpyConsumerImpl;
import org.opendaylight.transportpce.pce.impl.PceServiceRPCImpl;
import org.opendaylight.transportpce.pce.service.PathComputationService;
import org.opendaylight.transportpce.pce.service.PathComputationServiceImpl;
import org.opendaylight.transportpce.renderer.openroadminterface.OpenRoadmInterfaceFactory;
import org.opendaylight.transportpce.renderer.provisiondevice.DeviceRendererService;
import org.opendaylight.transportpce.renderer.provisiondevice.DeviceRendererServiceImpl;
import org.opendaylight.transportpce.renderer.provisiondevice.OtnDeviceRendererService;
import org.opendaylight.transportpce.renderer.provisiondevice.OtnDeviceRendererServiceImpl;
import org.opendaylight.transportpce.renderer.provisiondevice.RendererServiceOperations;
import org.opendaylight.transportpce.renderer.provisiondevice.RendererServiceOperationsImpl;
import org.opendaylight.transportpce.renderer.provisiondevice.notification.NotificationSender;
import org.opendaylight.transportpce.renderer.rpcs.DeviceRendererRPCImpl;
import org.opendaylight.transportpce.renderer.rpcs.RendererRPCImpl;
import org.opendaylight.transportpce.sbrestconf.SbRestconfProvider;
import org.opendaylight.transportpce.sbrestconf.client.ControllerUuidResolver;
import org.opendaylight.transportpce.sbrestconf.client.SbRestconfClient;
import org.opendaylight.transportpce.sbrestconf.client.SbRestconfDataCodecFactory;
import org.opendaylight.transportpce.sbrestconf.device.RestDeviceTransactionManager;
import org.opendaylight.transportpce.servicehandler.catalog.CatalogDataStoreOperationsImpl;
import org.opendaylight.transportpce.servicehandler.impl.ServiceHandlerProvider;
import org.opendaylight.transportpce.servicehandler.impl.ServicehandlerImpl;
import org.opendaylight.transportpce.servicehandler.listeners.NetworkModelNotificationHandler;
import org.opendaylight.transportpce.servicehandler.listeners.PceNotificationHandler;
import org.opendaylight.transportpce.servicehandler.listeners.RendererNotificationHandler;
import org.opendaylight.transportpce.servicehandler.listeners.ServiceListener;
import org.opendaylight.transportpce.servicehandler.queue.ServiceLogStore;
import org.opendaylight.transportpce.servicehandler.queue.ServiceRequestQueue;
import org.opendaylight.transportpce.servicehandler.service.ServiceDataStoreOperations;
import org.opendaylight.transportpce.servicehandler.service.ServiceDataStoreOperationsImpl;
import org.opendaylight.transportpce.tapi.impl.TapiProvider;
import org.opendaylight.transportpce.tapi.listeners.TapiNetworkModelNotificationHandler;
import org.opendaylight.transportpce.tapi.topology.TapiNetworkModelServiceImpl;
import org.opendaylight.transportpce.tapi.topology.TapiNetworkUtilsImpl;
import org.opendaylight.transportpce.tapi.utils.TapiContext;
import org.opendaylight.transportpce.tapi.utils.TapiLink;
import org.opendaylight.transportpce.tapi.utils.TapiLinkImpl;
import org.opendaylight.yangtools.concepts.Registration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class TransportPCEImpl extends AbstractLightyModule implements TransportPCE {

    private static final Logger LOG = LoggerFactory.getLogger(TransportPCEImpl.class);
    private static final long MAX_TIME_FOR_TRANSACTION = 1500;
    // transaction beans
    // cannot use interface for DeviceTransactionManagerImpl
    // because implementation has additional public methods ...
    private final DeviceTransactionManager deviceTransactionManager;
    private final NetworkTransactionService networkTransaction;
    private final OCMetaDataTransaction ocMetaDataTransaction;
    // kept for data preloading in initProcedure()
    private final DataBroker dataBroker;
    private final org.opendaylight.yangtools.binding.data.codec.spi.BindingDOMCodecServices codecServices;
    private final org.opendaylight.transportpce.devicediscovery.config.TransportPceConfig config;
    // network model beans
    private final NetworkModelProvider networkModelProvider;
    // service-handler beans
    private final ServiceHandlerProvider servicehandlerProvider;
    // T-api
    private TapiProvider tapiProvider;
    // nbi-notifications beans
    private NbiNotificationsProvider nbiNotificationsProvider;
    // device-discovery
    private DeviceDiscoveryProvider deviceDiscoveryProvider;
    // southbound RESTCONF client
    private SbRestconfProvider sbRestconfProvider;
    // health check endpoint
    private HealthCheckProvider healthCheckProvider;
    // optical API (JAX-RS on the RESTCONF Jetty server)
    private OpticalApiProvider opticalApiProvider;
    private List<Registration> rpcRegistrations = new ArrayList<>();

    public TransportPCEImpl(
            LightyServices lightyServices, boolean activateNbiNotification, boolean activateTapi,
            String olmtimer1, String olmtimer2, LightyJettyServerProvider jettyServerProvider) {
        LOG.info("Initializing transaction providers ...");
        this.dataBroker = lightyServices.getBindingDataBroker();
        this.codecServices = lightyServices.getAdapterContext().currentSerializer();
        this.config = TransportPceConfigLoader.load("etc/org.opendaylight.transportpce.cfg");
        if (this.config.hasRemoteControllers()) {
            LOG.info("using remote netconf connections");
            deviceTransactionManager =
                    new RestDeviceTransactionManager(
                            new SbRestconfClient(this.config,
                                    new ControllerUuidResolver(this.dataBroker),
                                    SbRestconfDataCodecFactory.createForDeviceModel(
                                            org.opendaylight.yang.gen.v1.http.org.openroadm.device.rev200529
                                                    .OrgOpenroadmDeviceData.class)),
                            new ControllerUuidResolver(this.dataBroker),
                            this.dataBroker);
        } else {
            LOG.info("using local netconf connections");
            deviceTransactionManager = new DeviceTransactionManagerImpl(lightyServices.getBindingMountPointService(),
                    MAX_TIME_FOR_TRANSACTION);
        }
        networkTransaction = new NetworkTransactionImpl(this.dataBroker);
        ocMetaDataTransaction = new OCMetaDataTransactionImpl(this.dataBroker);

        LOG.info("Creating network-model beans ...");
        PortMapping portMapping = initPortMapping();
        NotificationPublishService notificationPublishService = lightyServices.getBindingNotificationPublishService();
        NetworkModelService networkModelService = new NetworkModelServiceImpl(this.dataBroker, deviceTransactionManager,
                networkTransaction, portMapping, notificationPublishService);
        new NetConfTopologyListener(networkModelService, this.dataBroker, deviceTransactionManager, portMapping);
        new PortMappingListener(networkModelService);
        RpcProviderService rpcProviderService = lightyServices.getRpcProviderService();
        NotificationService notificationService = lightyServices.getNotificationService();
        new NetworkUtilsImpl(this.dataBroker, rpcProviderService);
        networkModelProvider = new NetworkModelProvider(networkTransaction, this.dataBroker, networkModelService,
                deviceTransactionManager, portMapping, notificationService,
                new FrequenciesServiceImpl(this.dataBroker));

        LOG.info("Creating PCE beans ...");
        GnpyConsumerImpl gnpy;
        if (this.config.isGnpyEnabled()) {
            LOG.info("gnpy is enabled");
            gnpy = new GnpyConsumerImpl(
                    this.config.getGnpyUrl(), this.config.getGnpyUsername(), this.config.getGnpyPassword(),
                    lightyServices.getAdapterContext().currentSerializer());
        } else {
            LOG.info("gnpy is disabled");
            gnpy = new GnpyConsumerImpl(
                    "http://127.0.0.1:8008", "gnpy", "gnpy",
                    lightyServices.getAdapterContext().currentSerializer());
        }
        PathComputationService pathComputationService = new PathComputationServiceImpl(
                networkTransaction,
                notificationPublishService,
                gnpy,
                portMapping);
        rpcRegistrations.add(new PceServiceRPCImpl(rpcProviderService, pathComputationService).getRegisteredRpc());

        LOG.info("Creating OLM beans ...");
        MappingUtils mappingUtils = new MappingUtilsImpl(dataBroker);
        CrossConnect crossConnect = initCrossConnect(mappingUtils);
        OpenRoadmInterfaces openRoadmInterfaces = initOpenRoadmInterfaces(mappingUtils, portMapping);
        OlmPowerServiceRpcImpl olmPowerServiceRpc = new OlmPowerServiceRpcImpl(
                new OlmPowerServiceImpl(
                        dataBroker,
                        new PowerMgmtImpl(
                                openRoadmInterfaces,
                                crossConnect,
                                deviceTransactionManager,
                                portMapping,
                                Long.valueOf(olmtimer1).longValue(),
                                Long.valueOf(olmtimer2).longValue()),
                        deviceTransactionManager,
                        portMapping,
                        mappingUtils,
                        openRoadmInterfaces),
                rpcProviderService);
        rpcRegistrations.add(olmPowerServiceRpc.getRegisteredRpc());

        LOG.info("Creating renderer beans ...");
        new OpenRoadmInterfaceFactory(mappingUtils, portMapping, openRoadmInterfaces);
        DeviceRendererService deviceRendererService = new DeviceRendererServiceImpl(
                dataBroker,
                deviceTransactionManager,
                openRoadmInterfaces,
                crossConnect,
                mappingUtils,
                portMapping,
                null);
        OtnDeviceRendererService otnDeviceRendererService = new OtnDeviceRendererServiceImpl(
                crossConnect,
                openRoadmInterfaces,
                deviceTransactionManager,
                mappingUtils,
                portMapping,
                null);
        //FIXME: need mdsal.binding;api.RpcService from LightyServices
        RpcService rpcService = lightyServices.getRpcConsumerRegistry();
        RendererServiceOperations rendererServiceOperations = new RendererServiceOperationsImpl(
                deviceRendererService, otnDeviceRendererService, dataBroker,
                new NotificationSender(notificationPublishService),
                portMapping,
                rpcService);
        rpcRegistrations.add(new DeviceRendererRPCImpl(
                lightyServices.getRpcProviderService(),
                deviceRendererService,
                otnDeviceRendererService)
                .getRegisteredRpc());
        rpcRegistrations.add(new RendererRPCImpl(
                rendererServiceOperations,
                lightyServices.getRpcProviderService())
                .getRegisteredRpc());

        LOG.info("Creating service-handler beans ...");
        ServiceDataStoreOperations serviceDataStoreOperations = new ServiceDataStoreOperationsImpl(dataBroker);
        // global queue serializing ALL service requests; handlers need it to report
        // terminal request completions
        ServiceRequestQueue requestQueue = new ServiceRequestQueue(
                () -> readPortMappingNodeCount(dataBroker), new ServiceLogStore(dataBroker));
        RendererNotificationHandler rendererListener =
                new RendererNotificationHandler(pathComputationService, notificationPublishService,
                        networkModelService, requestQueue);
        PceNotificationHandler pceListenerImpl = new PceNotificationHandler(
                rendererServiceOperations, pathComputationService,
                notificationPublishService, serviceDataStoreOperations, requestQueue);
        NetworkModelNotificationHandler networkListener = new NetworkModelNotificationHandler(
                notificationPublishService, serviceDataStoreOperations);
        ServicehandlerImpl servicehandler = new ServicehandlerImpl(
                rpcProviderService,
                serviceDataStoreOperations,
                pceListenerImpl,
                rendererListener,
                networkListener,
                new CatalogDataStoreOperationsImpl(
                        networkTransaction,
                        lightyServices.getAdapterContext().currentSerializer()),
                pathComputationService,
                rendererServiceOperations,
                notificationPublishService,
                dataBroker,
                // the SAME queue instance as passed to the notification handlers
                // above: terminal events must complete the request the RPCs
                // submitted, otherwise every request runs into the queue timeout
                requestQueue);
        rpcRegistrations.add(servicehandler.getRegisteredRpc());
        servicehandlerProvider = new ServiceHandlerProvider(
                dataBroker,
                notificationService,
                serviceDataStoreOperations,
                pceListenerImpl,
                rendererListener,
                networkListener,
                new ServiceListener(rpcService, serviceDataStoreOperations, notificationPublishService));

        if (activateTapi) {
            LOG.info("Creating tapi beans ...");
            TapiContext tapiContext = new TapiContext(networkTransaction);
            TapiLink tapiLink = new TapiLinkImpl(networkTransaction, tapiContext);
            new TapiNetworkUtilsImpl(rpcProviderService, networkTransaction, tapiLink);
            tapiProvider = new TapiProvider(
                    dataBroker,
                    rpcProviderService,
                    rpcService,
                    notificationService,
                    notificationPublishService,
                    networkTransaction,
                    serviceDataStoreOperations,
                    networkModelService,
                    new TapiNetworkModelNotificationHandler(networkTransaction, notificationPublishService),
                    new TapiNetworkModelServiceImpl(
                            networkTransaction,
                            deviceTransactionManager,
                            tapiLink,
                            notificationPublishService),
                    tapiLink,
                    tapiContext);
            rpcRegistrations.add(tapiProvider.getRegisteredRpcs());
        }

        if (this.config.isVesPushEnabled()) {
            LOG.info("Creating nbi-notifications beans ...");
            nbiNotificationsProvider = new NbiNotificationsProvider(
                    "localhost:9092",
                    config.getKafkaBootstrapServers(),
                    rpcProviderService,
                    notificationService,
                    lightyServices.getAdapterContext().currentSerializer(),
                    networkTransaction,
                    dataBroker,
                    config.getVesReportingEntityId(),
                    config.getVesReportingEntityName(),
                    config.getVesPublisherTopic(),
                    config.getVesSourceName());
        }

        LOG.info("Creating device-discovery beans ...");
        deviceDiscoveryProvider = new DeviceDiscoveryProvider(dataBroker);

        LOG.info("Creating sb-restconf-client beans ...");
        sbRestconfProvider = new SbRestconfProvider(dataBroker,
                lightyServices.getBindingCodecTreeFactory());

        LOG.info("Creating health-check beans ...");
        healthCheckProvider = new HealthCheckProvider(jettyServerProvider);

        LOG.info("Creating optical-api beans ...");
        opticalApiProvider = new OpticalApiProvider(jettyServerProvider, dataBroker,
                lightyServices.getAdapterContext().currentSerializer());
    }

    @Override
    @SuppressWarnings("checkstyle:IllegalCatch")
    protected boolean initProcedure() {

        // Start health check early so /ready is reachable during startup (returns 503 until ready)
        if (healthCheckProvider != null) {
            healthCheckProvider.start();
        }
        LOG.info("Starting device-discovery provider ...");
        try {
            deviceDiscoveryProvider.start();
            if (!deviceDiscoveryProvider.awaitConsumerReady(Duration.ofSeconds(30))) {
                LOG.error("Kafka consumer lost its assignment before preload");
                deviceDiscoveryProvider.close();
                return false;
            }
        } catch (InterruptedException e) {
            LOG.error("Interrupted waiting for Kafka consumer readiness", e);
            deviceDiscoveryProvider.close();
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            LOG.error("Kafka consumer did not become ready before preload", e);
            deviceDiscoveryProvider.close();
            return false;
        }
        // Preload data from JSON files into MDSAL (if configured)
        if (config.isPreloadEnabled()) {
            LOG.info("Starting data preload from {} ...", config.getPreloadDir());
            try {
                new Preload(dataBroker, codecServices).preloadDirectory(Path.of(config.getPreloadDir()));
            } catch (IOException e) {
                LOG.error("Data preload from {} failed", config.getPreloadDir(), e);
                deviceDiscoveryProvider.close();
                return false;
            }
        } else {
            LOG.info("Data preload disabled (no preload.dir configured)");
        }
        deviceDiscoveryProvider.preloadComplete();

        if (opticalApiProvider != null) {
            LOG.info("Starting optical-api endpoint ...");
            try {
                opticalApiProvider.start();
            } catch (ServletException e) {
                LOG.error("Failed to register optical-api web context", e);
            }
        }

        if (tapiProvider != null) {
            LOG.info("Initializing tapi provider ...");
        }
        if (nbiNotificationsProvider != null) {
            LOG.info("Initializing nbi-notifications provider ...");
        }
        if (sbRestconfProvider != null) {
            LOG.info("Starting sb-restconf-client provider ...");
            sbRestconfProvider.start();
        }

        // Mark as ready — all providers started
        if (!deviceDiscoveryProvider.isConsumerReady()) {
            LOG.error("Kafka consumer stopped or lost its assignment during startup");
            deviceDiscoveryProvider.close();
            return false;
        }
        if (healthCheckProvider != null) {
            healthCheckProvider.setReady();
        }
        LOG.info("Init done.");
        return true;
    }

    @Override
    protected boolean stopProcedure() {
        if (opticalApiProvider != null) {
            LOG.info("Shutting down optical-api endpoint ...");
            opticalApiProvider.close();
        }
        if (healthCheckProvider != null) {
            LOG.info("Shutting down health-check endpoint ...");
            healthCheckProvider.close();
        }
        if (sbRestconfProvider != null) {
            LOG.info("Shutting down sb-restconf-client provider ...");
            sbRestconfProvider.close();
        }
        if (deviceDiscoveryProvider != null) {
            LOG.info("Shutting down device-discovery provider ...");
            deviceDiscoveryProvider.close();
        }
        if (nbiNotificationsProvider != null) {
            nbiNotificationsProvider.close();
            LOG.info("Shutting down nbi-notifications provider ...");
        }
        if (tapiProvider != null) {
            tapiProvider.close();
            LOG.info("Shutting down service-handler provider ...");
        }
        servicehandlerProvider.close();
        LOG.info("Shutting down network-model provider ...");
        networkModelProvider.close();
        LOG.info("Shutting down transaction providers ...");
        ((RestDeviceTransactionManager) deviceTransactionManager).shutdown();
        LOG.info("Closing registered RPCs...");
        for (Registration reg : rpcRegistrations) {
            reg.close();
        }
        LOG.info("Shutdown done.");
        return true;
    }

    private PortMapping initPortMapping() {
        PortMappingVersion710 portMappingVersion710 = new PortMappingVersion710(dataBroker, deviceTransactionManager);
        PortMappingVersion221 portMappingVersion221 = new PortMappingVersion221(dataBroker, deviceTransactionManager);
        PortMappingVersion121 portMappingVersion121 = new PortMappingVersion121(dataBroker, deviceTransactionManager);
        OCPortMappingVersion190 ocPortMappingVersion190 = new OCPortMappingVersion190(dataBroker,
                deviceTransactionManager, ocMetaDataTransaction, networkTransaction);
        return new PortMappingImpl(dataBroker, portMappingVersion710, portMappingVersion221, portMappingVersion121,
                ocPortMappingVersion190);
    }

    /**
     * Number of nodes currently present in the portmapping datastore (CONFIGURATION).
     * Used as input for the dynamic service request timeout.
     *
     * @return node count, 0 if the portmapping network cannot be read
     */
    private static int readPortMappingNodeCount(DataBroker broker) {
        org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce.portmapping.rev250905.Network network;
        try (org.opendaylight.mdsal.binding.api.ReadTransaction readTx = broker.newReadOnlyTransaction()) {
            network = readTx
                    .read(org.opendaylight.mdsal.common.api.LogicalDatastoreType.CONFIGURATION,
                            org.opendaylight.yangtools.binding.DataObjectIdentifier.builder(
                                    org.opendaylight.yang.gen.v1.http.org.opendaylight.transportpce
                                            .portmapping.rev250905.Network.class).build())
                    .get(5, java.util.concurrent.TimeUnit.SECONDS)
                    .orElse(null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("interrupted while reading portmapping node count for dynamic request timeout");
            return 0;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            LOG.warn("failed to read portmapping node count for dynamic request timeout: {}", e.getMessage());
            return 0;
        }
        if (network == null || network.getNodes() == null) {
            return 0;
        }
        return network.nonnullNodes().size();
    }

    private OpenRoadmInterfaces initOpenRoadmInterfaces(MappingUtils mappingUtils, PortMapping portMapping) {
        OpenRoadmInterfacesImpl121 openRoadmInterfacesImpl121 =
                new OpenRoadmInterfacesImpl121(deviceTransactionManager);
        OpenRoadmInterfacesImpl221 openRoadmInterfacesImpl221 =
                new OpenRoadmInterfacesImpl221(deviceTransactionManager, portMapping);
        OpenRoadmInterfacesImpl710 openRoadmInterfacesImpl710 =
                new OpenRoadmInterfacesImpl710(deviceTransactionManager, portMapping);
        return new OpenRoadmInterfacesImpl(deviceTransactionManager, mappingUtils, openRoadmInterfacesImpl121,
                openRoadmInterfacesImpl221, openRoadmInterfacesImpl710);
    }

    private CrossConnect initCrossConnect(MappingUtils mappingUtils) {
        CrossConnectImpl121 crossConnectImpl121 = new CrossConnectImpl121(deviceTransactionManager);
        CrossConnectImpl221 crossConnectImpl221 = new CrossConnectImpl221(deviceTransactionManager);
        CrossConnectImpl710 crossConnectImpl710 = new CrossConnectImpl710(deviceTransactionManager);
        return new CrossConnectImpl(deviceTransactionManager, mappingUtils, crossConnectImpl121,
                crossConnectImpl221, crossConnectImpl710);
    }
}
