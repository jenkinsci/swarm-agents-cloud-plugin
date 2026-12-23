package io.jenkins.plugins.swarmcloud.api.transport;

import com.github.dockerjava.transport.SSLConfig;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;

/**
 * Drop-in replacement for docker-java's {@code ApacheDockerHttpClient} that works with
 * Apache HttpClient 5.5-5.7. See {@link ApacheDockerHttpClientCompatImpl} for details.
 */
public final class ApacheDockerHttpClientCompat extends ApacheDockerHttpClientCompatImpl {

    public static final class Builder {

        private URI dockerHost = null;

        private SSLConfig sslConfig = null;

        private int maxConnections = Integer.MAX_VALUE;

        private Duration connectionTimeout;

        private Duration responseTimeout;

        public Builder dockerHost(URI value) {
            this.dockerHost = Objects.requireNonNull(value, "dockerHost");
            return this;
        }

        public Builder sslConfig(SSLConfig value) {
            this.sslConfig = value;
            return this;
        }

        public Builder maxConnections(int value) {
            this.maxConnections = value;
            return this;
        }

        public Builder connectionTimeout(Duration connectionTimeout) {
            this.connectionTimeout = connectionTimeout;
            return this;
        }

        public Builder responseTimeout(Duration responseTimeout) {
            this.responseTimeout = responseTimeout;
            return this;
        }

        public ApacheDockerHttpClientCompat build() {
            Objects.requireNonNull(dockerHost, "dockerHost");
            return new ApacheDockerHttpClientCompat(dockerHost, sslConfig, maxConnections, connectionTimeout, responseTimeout);
        }
    }

    private ApacheDockerHttpClientCompat(URI dockerHost, SSLConfig sslConfig, int maxConnections, Duration connectionTimeout,
        Duration responseTimeout) {
        super(dockerHost, sslConfig, maxConnections, connectionTimeout, responseTimeout);
    }
}
