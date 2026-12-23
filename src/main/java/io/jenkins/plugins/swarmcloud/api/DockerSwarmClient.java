package io.jenkins.plugins.swarmcloud.api;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateServiceResponse;
import com.github.dockerjava.api.model.*;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.core.SSLConfig;
import com.github.dockerjava.core.command.LogContainerResultCallback;
import com.github.dockerjava.transport.DockerHttpClient;
import io.jenkins.plugins.swarmcloud.api.transport.ApacheDockerHttpClientCompat;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.jenkins.plugins.swarmcloud.ServiceLabels;
import io.jenkins.plugins.swarmcloud.SwarmAgentTemplate;
import io.jenkins.plugins.swarmcloud.SwarmCloud;
import static io.jenkins.plugins.swarmcloud.security.InputValidator.isBlank;
import static io.jenkins.plugins.swarmcloud.security.InputValidator.isNotBlank;
import io.jenkins.plugins.swarmcloud.SwarmComputerLauncher;
import io.jenkins.plugins.swarmcloud.SwarmConfigFile;
import io.jenkins.plugins.swarmcloud.SwarmSecretConfig;
import io.jenkins.plugins.swarmcloud.config.DockerCredentialsHelper;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.docker.commons.credentials.DockerServerCredentials;

import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.security.SecureRandom;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Client for Docker Swarm API operations.
 */
public class DockerSwarmClient implements Closeable {

    private static final Logger LOGGER = Logger.getLogger(DockerSwarmClient.class.getName());

    private final DockerClient dockerClient;
    private final String dockerHost;

    public DockerSwarmClient(@NonNull String dockerHost, @Nullable String credentialsId) {
        this.dockerHost = dockerHost;

        DefaultDockerClientConfig.Builder configBuilder = DefaultDockerClientConfig.createDefaultConfigBuilder()
                .withDockerHost(dockerHost)
                .withDockerTlsVerify(false);  // Disable TLS by default to ignore system env variables

        SSLConfig sslConfig = null;

        // Configure TLS if credentials are provided
        if (isNotBlank(credentialsId)) {
            DockerServerCredentials credentials = DockerCredentialsHelper.lookupCredentials(credentialsId, dockerHost);
            if (credentials != null) {
                LOGGER.log(Level.FINE, "Configuring TLS with credentials: {0}", credentialsId);
                try {
                    sslConfig = createSslConfig(credentials);
                    // Note: We don't set withDockerTlsVerify(true) here because that would
                    // trigger DefaultDockerClientConfig to look for DOCKER_CERT_PATH env variable.
                    // Instead, we apply our custom SSLConfig directly to the HTTP client.
                } catch (Exception e) {
                    LOGGER.log(Level.WARNING, "Failed to configure TLS, falling back to insecure connection", e);
                }
            } else {
                LOGGER.log(Level.WARNING, "Credentials not found: {0}", credentialsId);
            }
        }

        DockerClientConfig config = configBuilder.build();

        ApacheDockerHttpClientCompat.Builder httpClientBuilder = new ApacheDockerHttpClientCompat.Builder()
                .dockerHost(config.getDockerHost())
                .maxConnections(100)
                .connectionTimeout(Duration.ofSeconds(30))
                .responseTimeout(Duration.ofSeconds(45));

        // Apply SSL config if available
        if (sslConfig != null) {
            httpClientBuilder.sslConfig(sslConfig);
        } else {
            httpClientBuilder.sslConfig(config.getSSLConfig());
        }

        DockerHttpClient httpClient = httpClientBuilder.build();
        this.dockerClient = DockerClientImpl.getInstance(config, httpClient);
    }

    /**
     * Creates an SSLConfig from Docker server credentials.
     */
    @Nullable
    private SSLConfig createSslConfig(DockerServerCredentials credentials) throws Exception {
        String caCert = DockerCredentialsHelper.getCaCertificate(credentials);
        String clientCert = DockerCredentialsHelper.getClientCertificate(credentials);
        String clientKey = DockerCredentialsHelper.getClientKey(credentials);

        if (caCert == null || clientCert == null || clientKey == null) {
            LOGGER.log(Level.WARNING, "Incomplete TLS credentials - missing certificate or key");
            return null;
        }

        return new SSLConfig() {
            @Override
            public SSLContext getSSLContext() {
                try {
                    // Load CA certificate
                    CertificateFactory cf = CertificateFactory.getInstance("X.509");
                    X509Certificate caCertificate = (X509Certificate) cf.generateCertificate(
                            new ByteArrayInputStream(caCert.getBytes(StandardCharsets.UTF_8)));

                    // Load client certificate
                    X509Certificate clientCertificate = (X509Certificate) cf.generateCertificate(
                            new ByteArrayInputStream(clientCert.getBytes(StandardCharsets.UTF_8)));

                    // Load client private key
                    PrivateKey privateKey = loadPrivateKey(clientKey);

                    KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
                    trustStore.load(null, null);
                    trustStore.setCertificateEntry("ca", caCertificate);

                    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                    tmf.init(trustStore);

                    KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
                    keyStore.load(null, null);
                    keyStore.setKeyEntry("client", privateKey, "docker".toCharArray(),
                            new Certificate[]{clientCertificate});

                    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                    kmf.init(keyStore, "docker".toCharArray());

                    SSLContext sslContext = SSLContext.getInstance("TLS");
                    sslContext.init(kmf.getKeyManagers(), tmf.getTrustManagers(), new SecureRandom());

                    return sslContext;
                } catch (Exception e) {
                    throw new RuntimeException("Failed to create SSL context", e);
                }
            }
        };
    }

    /**
     * Loads a private key from PEM format using BouncyCastle.
     * Supports PKCS#8 (BEGIN PRIVATE KEY), PKCS#1 (BEGIN RSA PRIVATE KEY),
     * and EC (BEGIN EC PRIVATE KEY) formats.
     */
    private PrivateKey loadPrivateKey(String pemKey) throws Exception {
        try (PEMParser pemParser = new PEMParser(new StringReader(pemKey))) {
            Object object = pemParser.readObject();

            JcaPEMKeyConverter converter = new JcaPEMKeyConverter();

            if (object instanceof PEMKeyPair) {
                // PKCS#1 format (BEGIN RSA PRIVATE KEY)
                PEMKeyPair keyPair = (PEMKeyPair) object;
                return converter.getPrivateKey(keyPair.getPrivateKeyInfo());
            } else if (object instanceof PrivateKeyInfo) {
                // PKCS#8 format (BEGIN PRIVATE KEY)
                return converter.getPrivateKey((PrivateKeyInfo) object);
            } else {
                throw new IllegalArgumentException(
                        "Unsupported key format. Expected PEM private key, got: " +
                                (object != null ? object.getClass().getName() : "null"));
            }
        }
    }

    @NonNull
    public String getSwarmVersion() {
        try {
            Swarm swarm = dockerClient.inspectSwarmCmd().exec();
            ResourceVersion version = swarm.getVersion();
            return version != null ? String.valueOf(version.getIndex()) : "unknown";
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to get Swarm version", e);
            return "unknown";
        }
    }

    public int getNodeCount() {
        try {
            List<SwarmNode> nodes = dockerClient.listSwarmNodesCmd().exec();
            return nodes.size();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to get node count", e);
            return 0;
        }
    }

    /**
     * Creates a Docker Swarm service for a Jenkins agent.
     *
     * @param agentName   Unique name for the agent
     * @param template    Agent template configuration
     * @param jenkinsUrl  URL for agents to connect to Jenkins
     * @param secret      Secret for agent authentication
     * @param networkName Docker network to attach (optional)
     * @return Service ID
     */
    @NonNull
    public String createService(@NonNull String agentName,
                                @NonNull SwarmAgentTemplate template,
                                @NonNull String jenkinsUrl,
                                @NonNull String secret,
                                @Nullable String networkName) {
        return createService(agentName, template, jenkinsUrl, secret, networkName, ServiceLabels.CLOUD_NAME);
    }

    /**
     * Creates a Docker Swarm service for a Jenkins agent and labels it with
     * the owning Jenkins cloud.
     *
     * @param agentName   Unique name for the agent
     * @param template    Agent template configuration
     * @param jenkinsUrl  URL for agents to connect to Jenkins
     * @param secret      Secret for agent authentication
     * @param networkName Docker network to attach (optional)
     * @param cloudName   Jenkins cloud that owns the service
     * @return Service ID
     */
    @NonNull
    public String createService(@NonNull String agentName,
                                @NonNull SwarmAgentTemplate template,
                                @NonNull String jenkinsUrl,
                                @NonNull String secret,
                                @Nullable String networkName,
                                @NonNull String cloudName) {
        return createService(agentName, template, jenkinsUrl, secret, networkName, cloudName, true);
    }

    /**
     * Creates a Docker Swarm service for a Jenkins agent.
     *
     * @param incrementTemplateInstances whether to increment the template's instance counter after service creation
     */
    @NonNull
    public String createService(@NonNull String agentName,
                                @NonNull SwarmAgentTemplate template,
                                @NonNull String jenkinsUrl,
                                @NonNull String secret,
                                @Nullable String networkName,
                                @NonNull String cloudName,
                                boolean incrementTemplateInstances) {

        LOGGER.log(Level.FINE, "Creating service for agent: {0}, template: {1}, image: {2}",
                new Object[]{agentName, template.getName(), template.getImage()});

        // Build environment variables with secret
        List<String> env = buildEnvironmentVariables(template, jenkinsUrl, agentName, secret);

        ContainerSpecWithCapabilities containerSpec = new ContainerSpecWithCapabilities();
        containerSpec.withImage(template.getImage());
        containerSpec.withEnv(env);

        List<Mount> mounts = buildMounts(template);
        if (!mounts.isEmpty()) {
            containerSpec.withMounts(mounts);
        }

        boolean hasCustomEntrypoint = isNotBlank(template.getEntrypoint());
        if (hasCustomEntrypoint) {
            List<String> commandParts = parseCommand(template.getEntrypoint());
            containerSpec.withCommand(commandParts);
            LOGGER.log(Level.FINE, "Container entrypoint configured: {0}", commandParts);
        }

        // Pass Jenkins URL and agent info as args for images that expect command-line arguments
        // This supports images with entrypoints like: wget $1/jnlpJars/agent.jar
        // Args are passed to the ENTRYPOINT as positional arguments ($1, $2, $3)
        // Skip args if:
        // - disableContainerArgs is enabled (image uses env vars only)
        // - custom entrypoint is specified (user controls the full entrypoint)
        if (!template.isDisableContainerArgs() && !hasCustomEntrypoint) {
            List<String> args = List.of(jenkinsUrl, secret, agentName);
            containerSpec.withArgs(args);
            // Note: Don't log args as they contain the agent secret
            LOGGER.log(Level.FINE, "Container args configured for {0}", agentName);
        } else {
            LOGGER.log(Level.FINE, "Container args disabled for {0} (customEntrypoint={1}, disableArgs={2})",
                    new Object[]{agentName, hasCustomEntrypoint, template.isDisableContainerArgs()});
        }

        containerSpec.withDir(template.getRemoteFs());

        if (template.hasHealthCheck()) {
            HealthCheck healthCheck = new HealthCheck()
                    .withTest(List.of("CMD-SHELL", template.getHealthCheckCommand()))
                    .withInterval(Duration.ofSeconds(template.getHealthCheckIntervalSeconds()).toNanos())
                    .withTimeout(Duration.ofSeconds(template.getHealthCheckTimeoutSeconds()).toNanos())
                    .withRetries(template.getHealthCheckRetries());
            containerSpec.withHealthCheck(healthCheck);
        }

        // Add secrets if configured
        List<ContainerSpecSecret> secretRefs = buildSecretReferences(template);
        if (!secretRefs.isEmpty()) {
            containerSpec.withSecrets(secretRefs);
        }

        // Add configs if configured
        List<ContainerSpecConfig> configRefs = buildConfigReferences(template);
        if (!configRefs.isEmpty()) {
            containerSpec.withConfigs(configRefs);
        }

        // Add advanced container options (#120)
        applyAdvancedContainerOptions(containerSpec, template);

        // Build task template
        TaskSpec taskSpec = new TaskSpec().withContainerSpec(containerSpec);

        // Add resource constraints
        ResourceRequirements resources = buildResourceRequirements(template);
        if (resources != null) {
            taskSpec.withResources(resources);
        }

        // Add placement constraints
        ServicePlacement placement = buildPlacement(template);
        if (placement != null) {
            taskSpec.withPlacement(placement);
        }

        // Configure restart policy - on-failure with limited retries
        taskSpec.withRestartPolicy(new ServiceRestartPolicy()
                .withCondition(ServiceRestartCondition.ON_FAILURE)
                .withMaxAttempts(3L)
                .withDelay(5_000_000_000L)); // 5 seconds in nanoseconds

        // Build service spec
        ServiceSpec serviceSpec = new ServiceSpec()
                .withName(agentName)
                .withTaskTemplate(taskSpec)
                .withMode(new ServiceModeConfig().withReplicated(
                        new ServiceReplicatedModeOptions().withReplicas(1)));

        Map<String, String> labels = new HashMap<>();
        labels.put(ServiceLabels.AGENT, "true");
        labels.put(ServiceLabels.AGENT_NAME, agentName);
        labels.put(ServiceLabels.TEMPLATE, template.getName());
        labels.put(ServiceLabels.CLOUD, cloudName);
        labels.put(ServiceLabels.CREATED, String.valueOf(System.currentTimeMillis()));
        labels.put(ServiceLabels.ONE_SHOT, String.valueOf(template.isOneShot()));
        serviceSpec.withLabels(labels);

        if (isNotBlank(networkName)) {
            NetworkAttachmentConfig networkConfig = new NetworkAttachmentConfig()
                    .withTarget(networkName);

            // Add network aliases if configured
            List<String> aliases = template.getNetworkAliases();
            if (!aliases.isEmpty()) {
                networkConfig.withAliases(aliases);
            }

            serviceSpec.withNetworks(List.of(networkConfig));
        }

        // Add port bindings
        List<SwarmAgentTemplate.PortBinding> portBindings = template.getPortBindings();
        if (!portBindings.isEmpty()) {
            List<PortConfig> ports = new ArrayList<>();
            for (SwarmAgentTemplate.PortBinding binding : portBindings) {
                PortConfig portConfig = new PortConfig()
                        .withTargetPort(binding.getTargetPort())
                        .withProtocol(PortConfigProtocol.valueOf(binding.getProtocol().toUpperCase(Locale.ROOT)))
                        .withPublishMode(PortConfig.PublishMode.ingress);

                if (binding.getPublishedPort() > 0) {
                    portConfig.withPublishedPort(binding.getPublishedPort());
                }
                ports.add(portConfig);
            }

            EndpointSpec endpointSpec = new EndpointSpec().withPorts(ports);
            serviceSpec.withEndpointSpec(endpointSpec);

            LOGGER.log(Level.FINE, "Configured {0} port binding(s) for service {1}",
                    new Object[]{ports.size(), agentName});
        }

        var createServiceCmd = dockerClient.createServiceCmd(serviceSpec);

        String registryCredentialsId = template.getRegistryCredentialsId();
        if (isNotBlank(registryCredentialsId)) {
            String registryAddress = DockerCredentialsHelper.extractRegistryAddress(template.getImage());
            AuthConfig authConfig = DockerCredentialsHelper.createAuthConfig(
                    registryCredentialsId, registryAddress);
            if (authConfig != null) {
                createServiceCmd.withAuthConfig(authConfig);
                LOGGER.log(Level.FINE, "Using registry auth for image {0}, registry: {1}",
                        new Object[]{template.getImage(), registryAddress});
            } else {
                LOGGER.log(Level.WARNING, "Registry credentials not found: {0}", registryCredentialsId);
            }
        }

        CreateServiceResponse response = createServiceCmd.exec();
        String serviceId = response.getId();

        LOGGER.log(Level.FINE, "Created service: {0} with ID: {1}", new Object[]{agentName, serviceId});
        if (incrementTemplateInstances) {
            template.incrementInstances();
        }

        return serviceId;
    }

    /**
     * Overloaded method for backwards compatibility.
     */
    @NonNull
    public String createService(@NonNull String agentName,
                                @NonNull SwarmAgentTemplate template,
                                @NonNull String jenkinsUrl,
                                @Nullable String networkName) {
        String secret = SwarmComputerLauncher.getAgentSecret(agentName);
        return createService(agentName, template, jenkinsUrl, secret, networkName, ServiceLabels.CLOUD_NAME);
    }

    /**
     * Removes a Docker Swarm service.
     * Handles 404 (not found) gracefully - if service is already gone, that's fine.
     */
    public void removeService(@NonNull String serviceId) {
        LOGGER.log(Level.FINE, "Removing service: {0}", serviceId);
        try {
            dockerClient.removeServiceCmd(serviceId).exec();
            LOGGER.log(Level.FINE, "Removed service: {0}", serviceId);
        } catch (com.github.dockerjava.api.exception.NotFoundException e) {
            // Service already removed - this is fine, goal achieved
            LOGGER.log(Level.FINE, "Service {0} already removed (not found)", serviceId);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to remove service: " + serviceId, e);
            throw new RuntimeException("Failed to remove service: " + serviceId, e);
        }
    }

    /**
     * Gets information about a service.
     */
    @Nullable
    public Service getService(@NonNull String serviceId) {
        try {
            return dockerClient.inspectServiceCmd(serviceId).exec();
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Failed to inspect service: " + serviceId, e);
            return null;
        }
    }

    /**
     * Gets logs from a service.
     */
    @Nullable
    public String getServiceLogs(@NonNull String serviceId, int tailLines) {
        try {
            StringBuilder logs = new StringBuilder();

            dockerClient.logServiceCmd(serviceId)
                    .withStdout(true)
                    .withStderr(true)
                    .withTail(tailLines)
                    .withTimestamps(true)
                    .exec(new LogContainerResultCallback() {
                        @Override
                        public void onNext(Frame frame) {
                            logs.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                        }
                    })
                    .awaitCompletion(10, TimeUnit.SECONDS);

            return logs.toString();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to get service logs: " + serviceId, e);
            return null;
        }
    }

    /**
     * Lists all Jenkins agent services.
     */
    @NonNull
    public List<Service> listJenkinsServices() {
        try {
            return dockerClient.listServicesCmd()
                    .withLabelFilter(Map.of(ServiceLabels.AGENT, "true"))
                    .exec();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to list Jenkins services", e);
            return List.of();
        }
    }

    /**
     * Lists services for a specific cloud.
     *
     * <p>Services created by older plugin versions are labelled with the constant
     * {@link ServiceLabels#CLOUD_NAME} instead of the actual cloud name. To preserve those
     * services on upgrade, the legacy label is accepted only when this Jenkins has a single
     * Swarm cloud configured — otherwise we cannot tell which cloud owns them.</p>
     */
    @NonNull
    public List<Service> listServicesForCloud(@NonNull String cloudName) {
        boolean acceptLegacyLabel = isSoleSwarmCloud();
        try {
            return listJenkinsServices().stream()
                    .filter(service -> serviceBelongsToCloud(service, cloudName, acceptLegacyLabel))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to list services for cloud: " + cloudName, e);
            return List.of();
        }
    }

    private boolean serviceBelongsToCloud(Service service, String cloudName, boolean acceptLegacyLabel) {
        var serviceSpec = service.getSpec();
        Map<String, String> labels = serviceSpec != null ? serviceSpec.getLabels() : null;
        if (labels == null) {
            return false;
        }
        String serviceCloud = labels.get(ServiceLabels.CLOUD);
        if (cloudName.equals(serviceCloud)) {
            return true;
        }
        return acceptLegacyLabel && ServiceLabels.CLOUD_NAME.equals(serviceCloud);
    }

    private static boolean isSoleSwarmCloud() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null) {
            // No Jenkins instance means we cannot verify the single-cloud condition documented on
            // listServicesForCloud, so reject the legacy label rather than accepting it blindly.
            return false;
        }
        long swarmCloudCount = jenkins.clouds.stream()
                .filter(c -> c instanceof SwarmCloud)
                .count();
        return swarmCloudCount <= 1;
    }

    /**
     * Gets tasks for a service.
     */
    @NonNull
    public List<Task> getServiceTasks(@NonNull String serviceId) {
        try {
            return dockerClient.listTasksCmd()
                    .withServiceFilter(serviceId)
                    .exec();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to get tasks for service: " + serviceId, e);
            return List.of();
        }
    }

    /**
     * Checks if a service is running (has at least one running task).
     */
    public boolean isServiceRunning(@NonNull String serviceId) {
        return getServiceTasks(serviceId).stream()
                .map(Task::getStatus)
                .anyMatch(status -> status != null && status.getState() == TaskState.RUNNING);
    }

    /**
     * Builds environment variables for the agent container.
     */
    private List<String> buildEnvironmentVariables(SwarmAgentTemplate template,
                                                    String jenkinsUrl,
                                                    String agentName,
                                                    String secret) {
        List<String> env = new ArrayList<>();

        // Core Jenkins agent environment variables
        env.add("JENKINS_URL=" + jenkinsUrl);
        env.add("JENKINS_AGENT_NAME=" + agentName);
        env.add("JENKINS_SECRET=" + secret);
        env.add("JENKINS_WEB_SOCKET=true");
        env.add("JENKINS_AGENT_WORKDIR=" + template.getRemoteFs());

        // Additional environment variables for various entrypoint scripts
        // Some scripts use JNLP_URL or JENKINS_JNLP_URL instead of JENKINS_URL
        env.add("JNLP_URL=" + jenkinsUrl);
        env.add("JENKINS_JNLP_URL=" + jenkinsUrl);

        // Compatibility with old docker-swarm-plugin entrypoint scripts
        String jenkinsUrlNormalized = jenkinsUrl.replaceAll("/$", "");
        env.add("DOCKER_SWARM_PLUGIN_JENKINS_AGENT_JAR_URL=" + jenkinsUrlNormalized + "/jnlpJars/agent.jar");
        env.add("DOCKER_SWARM_PLUGIN_JENKINS_AGENT_JNLP_URL=" + jenkinsUrlNormalized + "/computer/" + agentName + "/jenkins-agent.jnlp");
        env.add("DOCKER_SWARM_PLUGIN_JENKINS_AGENT_SECRET=" + secret);

        // For jenkins/inbound-agent image compatibility (only when not using WebSocket)
        // JENKINS_DIRECT_CONNECTION conflicts with JENKINS_WEB_SOCKET and must not be set together
        if (!env.contains("JENKINS_WEB_SOCKET=true")) {
            env.add("JENKINS_DIRECT_CONNECTION=" +
                    jenkinsUrlNormalized.replace("http://", "").replace("https://", ""));
        }

        // Add template-specific environment variables
        for (SwarmAgentTemplate.EnvironmentVariable var : template.getEnvironmentVariables()) {
            env.add(var.getName() + "=" + var.getValue());
        }

        return env;
    }

    /**
     * Builds mounts from template configuration.
     */
    private List<Mount> buildMounts(SwarmAgentTemplate template) {
        List<Mount> mounts = new ArrayList<>();

        // Add configured mounts (bind, volume, tmpfs)
        for (SwarmAgentTemplate.MountConfig config : template.getMounts()) {
            Mount mount = new Mount()
                    .withTarget(config.getTarget())
                    .withReadOnly(config.isReadOnly());

            SwarmAgentTemplate.SwarmMountType mountType = config.getType();
            if (mountType == SwarmAgentTemplate.SwarmMountType.TMPFS) {
                mount.withType(MountType.TMPFS);
            } else if (mountType == SwarmAgentTemplate.SwarmMountType.BIND) {
                mount.withType(MountType.BIND);
                mount.withSource(config.getSource());
            } else {
                // Default to VOLUME
                mount.withType(MountType.VOLUME);
                mount.withSource(config.getSource());
            }
            mounts.add(mount);
        }

        // Add cache directories as tmpfs mounts (for build caching)
        for (String cacheDir : template.getCacheDirs()) {
            if (isNotBlank(cacheDir) && cacheDir.startsWith("/")) {
                Mount cacheMount = new Mount()
                        .withType(MountType.TMPFS)
                        .withTarget(cacheDir.trim())
                        .withReadOnly(false);
                mounts.add(cacheMount);
                LOGGER.log(Level.FINE, "Added cache directory as tmpfs: {0}", cacheDir);
            }
        }

        return mounts;
    }

    /**
     * Builds resource requirements from template.
     */
    @Nullable
    private ResourceRequirements buildResourceRequirements(SwarmAgentTemplate template) {
        ResourceSpecs limits = null;
        ResourceSpecs reservations = null;

        if (template.getCpuLimit() != null || template.getMemoryLimit() != null) {
            limits = new ResourceSpecs();
            Long cpuLimitNano = template.getLimitsNanoCPUs();
            if (cpuLimitNano != null) limits.withNanoCPUs(cpuLimitNano);
            Long memLimitBytes = template.getLimitsMemoryBytes();
            if (memLimitBytes != null) limits.withMemoryBytes(memLimitBytes);
        }

        if (template.getCpuReservation() != null || template.getMemoryReservation() != null) {
            reservations = new ResourceSpecs();
            Long cpuResNano = template.getReservationsNanoCPUs();
            if (cpuResNano != null) reservations.withNanoCPUs(cpuResNano);
            Long memResBytes = template.getReservationsMemoryBytes();
            if (memResBytes != null) reservations.withMemoryBytes(memResBytes);
        }

        if (limits != null || reservations != null) {
            ResourceRequirements resources = new ResourceRequirements();
            if (limits != null) resources.withLimits(limits);
            if (reservations != null) resources.withReservations(reservations);
            return resources;
        }
        return null;
    }

    /**
     * Builds placement constraints from template.
     */
    @Nullable
    private ServicePlacement buildPlacement(SwarmAgentTemplate template) {
        List<String> constraints = template.getPlacementConstraints();
        if (constraints.isEmpty()) return null;
        return new ServicePlacement().withConstraints(constraints);
    }

    /**
     * Builds secret references from template configuration.
     */
    @NonNull
    private List<ContainerSpecSecret> buildSecretReferences(SwarmAgentTemplate template) {
        List<ContainerSpecSecret> refs = new ArrayList<>();

        for (SwarmSecretConfig secretConfig : template.getSecrets()) {
            try {
                String secretId = findSecretId(secretConfig.getSecretName());
                if (secretId == null) {
                    LOGGER.log(Level.WARNING, "Secret not found: {0}", secretConfig.getSecretName());
                    continue;
                }

                String uid = secretConfig.getUid() != null ? secretConfig.getUid() : "0";
                String gid = secretConfig.getGid() != null ? secretConfig.getGid() : "0";
                long mode = secretConfig.getFileModeAsLong() != null ? secretConfig.getFileModeAsLong() : 0444L;

                ContainerSpecSecret ref = new ContainerSpecSecret()
                        .withSecretId(secretId)
                        .withSecretName(secretConfig.getSecretName())
                        .withFile(new ContainerSpecFile()
                                .withName(secretConfig.getEffectiveFileName())
                                .withUid(uid)
                                .withGid(gid)
                                .withMode(mode));

                refs.add(ref);
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Failed to configure secret: " + secretConfig.getSecretName(), e);
            }
        }

        return refs;
    }

    @Nullable
    private String findSecretId(String secretName) {
        try {
            List<Secret> secrets = dockerClient.listSecretsCmd()
                    .withNameFilter(List.of(secretName))
                    .exec();

            // The name filter already matches by name, so return first result
            if (!secrets.isEmpty()) {
                return secrets.get(0).getId();
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to find secret: " + secretName, e);
        }
        return null;
    }

    /**
     * Builds config references from template configuration.
     */
    @NonNull
    private List<ContainerSpecConfig> buildConfigReferences(SwarmAgentTemplate template) {
        List<ContainerSpecConfig> refs = new ArrayList<>();

        for (SwarmConfigFile configFile : template.getConfigs()) {
            try {
                String configId = findConfigId(configFile.getConfigName());
                if (configId == null) {
                    LOGGER.log(Level.WARNING, "Config not found: {0}", configFile.getConfigName());
                    continue;
                }

                String uid = configFile.getUid() != null ? configFile.getUid() : "0";
                String gid = configFile.getGid() != null ? configFile.getGid() : "0";
                long mode = configFile.getFileModeAsLong() != null ? configFile.getFileModeAsLong() : 0444L;

                ContainerSpecConfig ref = new ContainerSpecConfig()
                        .withConfigID(configId)
                        .withConfigName(configFile.getConfigName())
                        .withFile(new ContainerSpecFile()
                                .withName(configFile.getEffectiveTargetPath())
                                .withUid(uid)
                                .withGid(gid)
                                .withMode(mode));

                refs.add(ref);
                LOGGER.log(Level.FINE, "Added config: {0} -> {1}",
                        new Object[]{configFile.getConfigName(), configFile.getEffectiveTargetPath()});
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Failed to configure config: " + configFile.getConfigName(), e);
            }
        }

        return refs;
    }

    @Nullable
    private String findConfigId(String configName) {
        try {
            Map<String, List<String>> filters = new HashMap<>();
            filters.put("name", List.of(configName));

            List<Config> configs = dockerClient.listConfigsCmd()
                    .withFilters(filters)
                    .exec();

            // Find exact match by name
            for (Config config : configs) {
                if (configName.equals(config.getSpec().getName())) {
                    return config.getId();
                }
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to find config: " + configName, e);
        }
        return null;
    }

    @NonNull
    public String createConfig(@NonNull String name, @NonNull byte[] data) {
        return dockerClient.createConfigCmd()
                .withName(name)
                .withData(data)
                .exec()
                .getId();
    }

    public void deleteConfig(@NonNull String configId) {
        try {
            dockerClient.removeConfigCmd(configId).exec();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to delete config: " + configId, e);
        }
    }

    @NonNull
    public List<Config> listConfigs() {
        try {
            return dockerClient.listConfigsCmd().exec();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to list configs", e);
            return List.of();
        }
    }

    @NonNull
    public String createSecret(@NonNull String name, @NonNull byte[] data) {
        SecretSpec spec = new SecretSpec()
                .withName(name)
                .withData(Base64.getEncoder().encodeToString(data));
        return dockerClient.createSecretCmd(spec).exec().getId();
    }

    public void deleteSecret(@NonNull String secretId) {
        try {
            dockerClient.removeSecretCmd(secretId).exec();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to delete secret: " + secretId, e);
        }
    }

    @NonNull
    public List<Secret> listSecrets() {
        try {
            return dockerClient.listSecretsCmd().exec();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to list secrets", e);
            return List.of();
        }
    }

    /**
     * Applies advanced container options to the container spec (#120).
     * Package-private so unit tests in the same package can invoke it directly.
     */
    void applyAdvancedContainerOptions(ContainerSpecWithCapabilities containerSpec, SwarmAgentTemplate template) {
        // Capabilities (Docker API 1.41+, Docker 20.10+).
        // docker-java-api does not expose CapabilityAdd/Drop on ContainerSpec,
        // so we rely on the project-local ContainerSpecWithCapabilities subclass.
        List<String> capAdd = template.getCapAdd();
        if (!capAdd.isEmpty()) {
            containerSpec.withCapabilityAdd(capAdd);
            LOGGER.log(Level.FINE, "Applying capabilities to add: {0}", capAdd);
        }
        List<String> capDrop = template.getCapDrop();
        if (!capDrop.isEmpty()) {
            containerSpec.withCapabilityDrop(capDrop);
            LOGGER.log(Level.FINE, "Applying capabilities to drop: {0}", capDrop);
        }

        // Privileged mode
        if (template.isPrivileged()) {
            containerSpec.withPrivileges(new ContainerSpecPrivileges());
            LOGGER.log(Level.FINE, "Running container in privileged mode");
        }

        // User
        if (isNotBlank(template.getUser())) {
            containerSpec.withUser(template.getUser());
        }

        // Hostname
        if (isNotBlank(template.getHostname())) {
            containerSpec.withHostname(template.getHostname());
        }

        // DNS configuration
        List<String> dnsServers = template.getDnsServers();
        List<String> dnsOptions = template.getDnsOptions();
        List<String> dnsSearch = template.getDnsSearch();
        if (!dnsServers.isEmpty() || !dnsOptions.isEmpty() || !dnsSearch.isEmpty()) {
            ContainerDNSConfig dnsConfig = new ContainerDNSConfig();
            if (!dnsServers.isEmpty()) {
                dnsConfig.withNameservers(dnsServers);
            }
            if (!dnsOptions.isEmpty()) {
                dnsConfig.withOptions(dnsOptions);
            }
            if (!dnsSearch.isEmpty()) {
                dnsConfig.withSearch(dnsSearch);
            }
            containerSpec.withDnsConfig(dnsConfig);
        }

        // Extra hosts entries (/etc/hosts)
        List<String> extraHosts = template.getExtraHosts();
        if (!extraHosts.isEmpty()) {
            List<String> hostsForDocker = extraHosts.stream()
                    .map(this::convertHostEntryToDockerFormat)
                    .filter(java.util.Objects::nonNull)
                    .collect(java.util.stream.Collectors.toList());

            if (!hostsForDocker.isEmpty()) {
                containerSpec.withHosts(hostsForDocker);
                LOGGER.log(Level.FINE, "Configured {0} extra host(s) for container", hostsForDocker.size());
            }
        }

        // Stop signal
        if (isNotBlank(template.getStopSignal())) {
            containerSpec.withStopSignal(template.getStopSignal());
        }

        // Stop grace period
        long stopGracePeriod = template.getStopGracePeriod();
        if (stopGracePeriod > 0) {
            containerSpec.withStopGracePeriod(stopGracePeriod * 1_000_000_000L); // Convert to nanoseconds
        }

        // Sysctls - set via Privileges in Swarm mode
        List<String> sysctls = template.getSysctls();
        if (!sysctls.isEmpty()) {
            LOGGER.log(Level.FINE, "Sysctls configured: {0}. Note: Limited Swarm support.", sysctls);
            // Sysctls in Swarm mode have limited support and require host configuration
        }

        // Security Profiles (Seccomp, AppArmor)
        applySecurityProfiles(containerSpec, template);

        // Generic Resources (GPU) - logged for future docker-java support
        var genericResources = template.getGenericResources();
        if (!genericResources.isEmpty()) {
            LOGGER.log(Level.FINE, "Generic resources requested: {0}. " +
                    "Note: Requires Docker daemon configured with node-generic-resources.", genericResources);
            // docker-java 3.3.5 doesn't fully support generic resources in ResourceSpecs.
            // GPU support requires:
            // 1. Docker daemon configured with node-generic-resources in daemon.json
            // 2. nvidia-container-runtime with swarm-resource enabled
            // The resources will be used if ServiceSpec API is extended in future docker-java versions.
        }
    }

    /**
     * Applies security profiles (Seccomp, AppArmor) to container spec.
     * Available since Docker Engine 19.03+
     */
    private void applySecurityProfiles(ContainerSpec containerSpec, SwarmAgentTemplate template) {
        String seccompProfile = template.getSeccompProfile();
        String apparmorProfile = template.getApparmorProfile();

        if (isBlank(seccompProfile) && isBlank(apparmorProfile)) {
            return;
        }

        ContainerSpecPrivileges privileges = containerSpec.getPrivileges();
        if (privileges == null) {
            privileges = new ContainerSpecPrivileges();
        }

        // Seccomp profile
        if (isNotBlank(seccompProfile)) {
            LOGGER.log(Level.FINE, "Setting Seccomp profile: {0}", seccompProfile);
            // docker-java ContainerSpecPrivileges doesn't have direct seccomp support
            // In production, this would be set via raw API or custom ContainerSpecPrivileges extension
            // For now, log and use default Docker behavior
            if (!"default".equalsIgnoreCase(seccompProfile) && !"unconfined".equalsIgnoreCase(seccompProfile)) {
                LOGGER.log(Level.WARNING, "Custom Seccomp profile '{0}' requires Docker Engine configuration. " +
                        "Using default profile.", seccompProfile);
            }
        }

        // AppArmor profile
        if (isNotBlank(apparmorProfile)) {
            LOGGER.log(Level.FINE, "Setting AppArmor profile: {0}", apparmorProfile);
            // Similar limitation as Seccomp - docker-java has limited direct support
            // AppArmor profiles must be pre-loaded on Docker hosts
            if (!"runtime/default".equalsIgnoreCase(apparmorProfile) && !"unconfined".equalsIgnoreCase(apparmorProfile)) {
                LOGGER.log(Level.FINE, "Custom AppArmor profile '{0}' must be loaded on Docker hosts.", apparmorProfile);
            }
        }

        containerSpec.withPrivileges(privileges);
    }

    /**
     * Parses a command string into a list of arguments, respecting quotes and escape characters.
     * Supports both single and double quotes, with backslash escaping in double quotes.
     * Examples:
     *   "sh -c 'echo hello'" -> ["sh", "-c", "echo hello"]
     *   "sh -c \"curl -sO $URL && java -jar agent.jar\"" -> ["sh", "-c", "curl -sO $URL && java -jar agent.jar"]
     *   "echo \"hello \\\"world\\\"\"" -> ["echo", "hello \"world\""]
     */
    @NonNull
    private List<String> parseCommand(@NonNull String command) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;

        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);

            // Handle escape character (backslash)
            if (c == '\\' && i + 1 < command.length()) {
                char next = command.charAt(i + 1);
                // In double quotes, escape specific characters
                if (inDoubleQuote && (next == '"' || next == '\\' || next == '$' || next == '`')) {
                    current.append(next);
                    i++; // skip the escaped character
                    continue;
                }
                // Outside quotes, backslash escapes the next character
                if (!inSingleQuote && !inDoubleQuote) {
                    current.append(next);
                    i++;
                    continue;
                }
                // In single quotes, backslash is literal (fall through to append)
            }

            if (c == '\'' && !inDoubleQuote) {
                inSingleQuote = !inSingleQuote;
            } else if (c == '"' && !inSingleQuote) {
                inDoubleQuote = !inDoubleQuote;
            } else if (Character.isWhitespace(c) && !inSingleQuote && !inDoubleQuote) {
                if (current.length() > 0) {
                    result.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }

        // Add the last token if any
        if (current.length() > 0) {
            result.add(current.toString());
        }

        // Warn about unclosed quotes
        if (inSingleQuote || inDoubleQuote) {
            LOGGER.log(Level.WARNING, "Command has unclosed {0} quote: {1}",
                    new Object[]{inSingleQuote ? "single" : "double", command});
        }

        return List.copyOf(result);
    }

    /**
     * Gets the underlying Docker client for advanced operations.
     */
    public DockerClient getDockerClient() {
        return dockerClient;
    }

    public String getDockerHost() {
        return dockerHost;
    }

    @Override
    public void close() throws IOException {
        if (dockerClient != null) {
            dockerClient.close();
        }
    }

    /**
     * Converts extra host entry from "hostname:IP" format to Docker API format "IP hostname".
     * Returns null if the entry format is invalid.
     */
    @Nullable
    private String convertHostEntryToDockerFormat(String entry) {
        if (!isNotBlank(entry)) {
            return null;
        }

        int colonIndex = entry.indexOf(':');
        if (colonIndex <= 0 || colonIndex >= entry.length() - 1) {
            LOGGER.log(Level.WARNING, "Invalid extra host entry format (missing colon or empty parts): {0}", entry);
            return null;
        }

        String hostname = entry.substring(0, colonIndex).trim();
        String ip = entry.substring(colonIndex + 1).trim();

        if (hostname.isEmpty() || ip.isEmpty()) {
            LOGGER.log(Level.WARNING, "Invalid extra host entry (empty hostname or IP): {0}", entry);
            return null;
        }

        return ip + " " + hostname;
    }

}
