/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents.sinks;

import com.amazonaws.auth.STSAssumeRoleSessionCredentialsProvider;
import com.amazonaws.client.builder.AwsClientBuilder;
import com.amazonaws.services.kinesis.AmazonKinesis;
import com.amazonaws.services.kinesis.AmazonKinesisClientBuilder;
import com.amazonaws.services.kinesis.model.PutRecordRequest;
import com.amazonaws.services.kinesis.model.PutRecordResult;
import io.cloudevents.CloudEvent;
import io.jenkins.plugins.cdevents.CDEventsGlobalConfig;
import io.jenkins.plugins.cdevents.CDEventsSink;
import io.jenkins.plugins.cdevents.util.BoundedJson;
import jenkins.model.Jenkins;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.logging.Logger;

public class KinesisSink extends CDEventsSink {

    public static final Logger LOGGER = Logger.getLogger(KinesisSink.class.getName());
    private static Client shared;
    private final Client client;
    private final String streamName;

    public KinesisSink() {
        if (Jenkins.get().getPlugin("aws-java-sdk") == null
                && Jenkins.get().getPlugin("aws-java-sdk-kinesis") == null) {
            throw new IllegalStateException(
                    "Jenkins plugin aws-java-sdk or aws-java-sdk-kinesis must be installed to use Kinesis sink");
        }

        synchronized (KinesisSink.class) {
            String configured = CDEventsGlobalConfig.get().getKinesisStreamName();
            if (configured == null || configured.isBlank()) {
                throw new NullPointerException("Kinesis stream name cannot be blank");
            }
            streamName = configured.trim();
            rebuildKinesisClient();
            client = shared;
        }
    }

    public static void nullifyKinesisClient() {
        Client previous;
        synchronized (KinesisSink.class) {
            previous = shared;
            shared = null;
        }
        if (previous != null) {
            previous.close();
        }
    }

    public static synchronized void rebuildKinesisClient() {
        if (shared == null) {
            shared = new Client();
        }
    }

    @Override
    public void sendCloudEvent(CloudEvent cloudEvent) throws IOException {
        client.send(streamName, cloudEvent);
    }

    // The JVM can resolve AWS types while verifying a class, before its
    // constructor runs. Keep them out of the sink and configuration reset path.
    private static final class Client implements AutoCloseable {
        private final AmazonKinesis kinesis;
        private final STSAssumeRoleSessionCredentialsProvider credentials;

        Client() {
            String region = CDEventsGlobalConfig.get().getKinesisRegion();
            String endpoint = CDEventsGlobalConfig.get().getKinesisEndpoint();
            String iamRole = CDEventsGlobalConfig.get().getIamRole();
            String roleSessionName = "cdevents-plugin";

            AmazonKinesisClientBuilder kinesisBuilder = AmazonKinesisClientBuilder.standard();
            if (endpoint != null && !endpoint.isBlank()) {
                AwsClientBuilder.EndpointConfiguration endpointConfiguration = new AwsClientBuilder.EndpointConfiguration(
                        endpoint, region);
                kinesisBuilder.withEndpointConfiguration(endpointConfiguration);
            } else if (region != null && !region.isBlank()) {
                kinesisBuilder.withRegion(region);
            }
            credentials = iamRole == null || iamRole.isBlank() ? null
                    : new STSAssumeRoleSessionCredentialsProvider.Builder(iamRole, roleSessionName).build();
            try {
                if (credentials != null) {
                    kinesisBuilder.withCredentials(credentials);
                }
                kinesis = kinesisBuilder.build();
            } catch (RuntimeException | Error failure) {
                closeCredentials();
                throw failure;
            }
        }

        void send(String stream, CloudEvent event) throws IOException {
            PutRecordRequest request = new PutRecordRequest();
            request.setStreamName(stream);
            request.setData(ByteBuffer.wrap(BoundedJson.structured(event)));
            request.setPartitionKey(event.getType());
            PutRecordResult result = kinesis.putRecord(request);
            LOGGER.fine(() -> "Kinesis putRecord result: " + result);
        }

        @Override
        public void close() {
            try {
                kinesis.shutdown();
            } finally {
                closeCredentials();
            }
        }

        private void closeCredentials() {
            if (credentials != null) {
                credentials.close();
            }
        }
    }
}
