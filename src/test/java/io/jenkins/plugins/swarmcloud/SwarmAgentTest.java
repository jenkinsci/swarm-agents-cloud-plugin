package io.jenkins.plugins.swarmcloud;

import hudson.model.Descriptor;
import hudson.model.Node;
import hudson.model.Slave;
import hudson.slaves.ComputerLauncher;
import hudson.slaves.RetentionStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for SwarmAgent.
 */
@WithJenkins
class SwarmAgentTest {

    private JenkinsRule jenkins;
    private SwarmCloud cloud;
    private SwarmAgentTemplate template;

    @BeforeEach
    void setUp(JenkinsRule jenkins) {
        this.jenkins = jenkins;
        cloud = new SwarmCloud("test-cloud");
        cloud.setDockerHost("tcp://localhost:2376");

        template = new SwarmAgentTemplate("test-template");
        template.setImage("jenkins/inbound-agent:latest");
        template.setLabelString("test-label");
        template.setNumExecutors(2);
        template.setRemoteFs("/home/jenkins/agent");
        template.setConnectionTimeoutSeconds(120);
    }

    @Test
    void testAgentCreation() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-123"
        );

        assertEquals("test-agent", agent.getNodeName());
        assertEquals("test-cloud", agent.getCloudName());
        assertEquals("service-123", agent.getServiceId());
        assertEquals("test-template", agent.getTemplateName());
    }

    @Test
    void testAgentProperties() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-456"
        );

        assertEquals("/home/jenkins/agent", agent.getRemoteFS());
        assertEquals(2, agent.getNumExecutors());
        assertEquals("test-label", agent.getLabelString());
        assertEquals(Node.Mode.NORMAL, agent.getMode());
    }

    @Test
    void testConstructionDoesNotLogReadResolveWarning() throws Exception {
        Logger slaveLogger = Logger.getLogger(Slave.class.getName());
        List<String> warnings = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()
                        && record.getMessage() != null) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Level previousLevel = slaveLogger.getLevel();
        slaveLogger.setLevel(Level.ALL);
        slaveLogger.addHandler(handler);
        try {
            new SwarmAgent("warn-agent", template, "test-cloud", "service-warn");
        } finally {
            slaveLogger.removeHandler(handler);
            slaveLogger.setLevel(previousLevel);
        }

        assertTrue(warnings.stream().noneMatch(msg -> msg.contains("readResolve")),
                "SwarmAgent construction must not trigger core's readResolve warning, got: " + warnings);
    }

    @Test
    void testAgentDescription() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "my-agent",
                template,
                "test-cloud",
                "service-789"
        );

        assertEquals("Swarm Agent my-agent", agent.getNodeDescription());
    }

    @Test
    void testCreatedTime() throws Descriptor.FormException, IOException {
        long beforeCreation = System.currentTimeMillis();

        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-123"
        );

        long afterCreation = System.currentTimeMillis();

        assertTrue(agent.getCreatedTime() >= beforeCreation);
        assertTrue(agent.getCreatedTime() <= afterCreation);
    }

    @Test
    void testCustomIdleTimeout() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-123",
                30 // 30 minutes idle timeout
        );

        RetentionStrategy<?> retention = agent.getRetentionStrategy();
        assertNotNull(retention);
        assertInstanceOf(SwarmRetentionStrategy.class, retention);

        SwarmRetentionStrategy swarmRetention = (SwarmRetentionStrategy) retention;
        assertEquals(30, swarmRetention.getIdleMinutes());
    }

    @Test
    void testDefaultIdleTimeout() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-123"
        );

        RetentionStrategy<?> retention = agent.getRetentionStrategy();
        assertNotNull(retention);
        assertInstanceOf(SwarmRetentionStrategy.class, retention);

        SwarmRetentionStrategy swarmRetention = (SwarmRetentionStrategy) retention;
        assertEquals(10, swarmRetention.getIdleMinutes()); // Default is 10 minutes
    }

    @Test
    void testInvalidIdleTimeoutUsesDefault() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-123",
                0 // Invalid - should use default
        );

        RetentionStrategy<?> retention = agent.getRetentionStrategy();
        SwarmRetentionStrategy swarmRetention = (SwarmRetentionStrategy) retention;
        assertEquals(10, swarmRetention.getIdleMinutes()); // Should use default
    }

    @Test
    void testNegativeIdleTimeoutUsesDefault() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-123",
                -5 // Negative - should use default
        );

        RetentionStrategy<?> retention = agent.getRetentionStrategy();
        SwarmRetentionStrategy swarmRetention = (SwarmRetentionStrategy) retention;
        assertEquals(10, swarmRetention.getIdleMinutes()); // Should use default
    }

    @Test
    void testComputerLauncher() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-123"
        );

        ComputerLauncher launcher = agent.getLauncher();
        assertNotNull(launcher);
        assertInstanceOf(SwarmComputerLauncher.class, launcher);

        SwarmComputerLauncher swarmLauncher = (SwarmComputerLauncher) launcher;
        assertEquals("test-cloud", swarmLauncher.getCloudName());
        assertEquals("jenkins/inbound-agent:latest", swarmLauncher.getImage());
        assertTrue(swarmLauncher.isUseWebSocket());
    }

    @Test
    void testConnectionTimeout() throws Descriptor.FormException, IOException {
        template.setConnectionTimeoutSeconds(180);

        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-123"
        );

        ComputerLauncher launcher = agent.getLauncher();
        SwarmComputerLauncher swarmLauncher = (SwarmComputerLauncher) launcher;
        assertEquals(180, swarmLauncher.getConnectionTimeoutSeconds());
    }

    @Test
    void testCreateComputer() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-123"
        );

        // Register agent with Jenkins to properly initialize computer
        jenkins.jenkins.addNode(agent);

        SwarmAgent.SwarmComputer computer = (SwarmAgent.SwarmComputer) agent.toComputer();
        assertNotNull(computer);
        // After registration, getNode() should return the agent
        assertNotNull(computer.getNode());
        assertEquals("service-123", computer.getServiceId());
        assertEquals("test-cloud", computer.getCloudName());

        // Clean up
        jenkins.jenkins.removeNode(agent);
    }

    @Test
    void testSwarmComputerToString() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "test-cloud",
                "service-123"
        );

        // Register agent with Jenkins to properly initialize computer
        jenkins.jenkins.addNode(agent);

        SwarmAgent.SwarmComputer computer = (SwarmAgent.SwarmComputer) agent.toComputer();
        assertNotNull(computer);
        String str = computer.toString();

        assertTrue(str.contains("SwarmComputer"));
        // After registration, toString should include serviceId and cloudName
        assertTrue(str.contains("service-123"));
        assertTrue(str.contains("test-cloud"));

        // Clean up
        jenkins.jenkins.removeNode(agent);
    }

    @Test
    void testDescriptorDisplayName() {
        SwarmAgent.DescriptorImpl descriptor = new SwarmAgent.DescriptorImpl();
        assertEquals("Docker Swarm Agent", descriptor.getDisplayName());
    }

    @Test
    void testDescriptorNotInstantiable() {
        SwarmAgent.DescriptorImpl descriptor = new SwarmAgent.DescriptorImpl();
        assertFalse(descriptor.isInstantiable());
    }

    @Test
    void testGetCloudWhenNotRegistered() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "non-existent-cloud",
                "service-123"
        );

        // Cloud is not registered in Jenkins
        assertNull(agent.getCloud());
    }

    @Test
    void testGetTemplateWhenCloudNotRegistered() throws Descriptor.FormException, IOException {
        SwarmAgent agent = new SwarmAgent(
                "test-agent",
                template,
                "non-existent-cloud",
                "service-123"
        );

        // Cloud is not registered, so template should be null
        assertNull(agent.getTemplate());
    }

    @Test
    void testTerminateIsIdempotent() throws Exception {
        jenkins.jenkins.clouds.add(cloud);
        cloud.setTemplates(java.util.List.of(template));
        template.incrementInstances();
        assertEquals(1, template.getCurrentInstances());

        SwarmAgent agent = new SwarmAgent(
                "idempotent-agent",
                template,
                "test-cloud",
                "service-idempotent"
        );

        hudson.util.StreamTaskListener listener =
                hudson.util.StreamTaskListener.fromStdout();

        // First termination: decrement fires.
        agent._terminate(listener);
        int afterFirst = template.getCurrentInstances();

        // Second termination from a racing path (e.g. launch-failure cleanup after retention
        // already terminated): must be a no-op and must NOT decrement again.
        agent._terminate(listener);
        int afterSecond = template.getCurrentInstances();

        assertEquals(0, afterFirst, "first _terminate should decrement counter once");
        assertEquals(afterFirst, afterSecond, "second _terminate must not decrement again");
    }

    @Test
    void testAgentIsJavaSerializable() throws Exception {
        SwarmAgent agent = new SwarmAgent(
                "serializable-agent",
                template,
                "test-cloud",
                "service-ser"
        );
        jenkins.jenkins.addNode(agent);

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
            oos.writeObject(agent);
        }

        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
            Object restored = ois.readObject();
            assertInstanceOf(SwarmAgent.class, restored);
            SwarmAgent restoredAgent = (SwarmAgent) restored;
            assertEquals("serializable-agent", restoredAgent.getNodeName());
            assertEquals("test-cloud", restoredAgent.getCloudName());
            assertEquals("service-ser", restoredAgent.getServiceId());
        } finally {
            jenkins.jenkins.removeNode(agent);
        }
    }

    @Test
    void testLauncherIsJavaSerializable() throws IOException {
        SwarmComputerLauncher launcher = new SwarmComputerLauncher(
                "test-cloud",
                "jenkins/inbound-agent:latest",
                true,
                null,
                "/home/jenkins/agent",
                600
        );

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
            oos.writeObject(launcher);
        }

        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
            SwarmComputerLauncher restored = (SwarmComputerLauncher) ois.readObject();
            assertEquals("test-cloud", restored.getCloudName());
            assertEquals("jenkins/inbound-agent:latest", restored.getImage());
            assertTrue(restored.isUseWebSocket());
            assertEquals("/home/jenkins/agent", restored.getWorkDir());
            assertEquals(600, restored.getConnectionTimeoutSeconds());
        } catch (ClassNotFoundException e) {
            fail("Deserialization failed: " + e.getMessage());
        }
    }

    @Test
    void testLauncherTcpModeIsJavaSerializable() throws IOException {
        SwarmComputerLauncher launcher = new SwarmComputerLauncher(
                "tcp-cloud",
                "custom/agent:v2",
                false,
                "jenkins:50000",
                "/work",
                120
        );

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
            oos.writeObject(launcher);
        }

        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
            SwarmComputerLauncher restored = (SwarmComputerLauncher) ois.readObject();
            assertEquals("tcp-cloud", restored.getCloudName());
            assertEquals("custom/agent:v2", restored.getImage());
            assertFalse(restored.isUseWebSocket());
            assertEquals("/work", restored.getWorkDir());
            assertEquals(120, restored.getConnectionTimeoutSeconds());
        } catch (ClassNotFoundException e) {
            fail("Deserialization failed: " + e.getMessage());
        }
    }

    @Test
    void testProxyFailsWhenNodeRemoved() throws Exception {
        SwarmAgent agent = new SwarmAgent(
                "proxy-fail-agent",
                template,
                "test-cloud",
                "service-pf"
        );
        jenkins.jenkins.addNode(agent);

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
            oos.writeObject(agent);
        }

        jenkins.jenkins.removeNode(agent);

        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
            assertThrows(IllegalStateException.class, ois::readObject,
                    "Deserializing a proxy for a removed node must throw IllegalStateException");
        }
    }
}
