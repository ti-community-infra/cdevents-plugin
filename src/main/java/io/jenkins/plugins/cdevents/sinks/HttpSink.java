/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents.sinks;

import io.cloudevents.CloudEvent;
import io.jenkins.plugins.cdevents.CDEventsGlobalConfig;
import io.jenkins.plugins.cdevents.CDEventsSink;
import jenkins.model.Jenkins;
import org.apache.http.HttpHost;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;

import hudson.ProxyConfiguration;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

public class HttpSink extends CDEventsSink {

    private static final Logger LOGGER = Logger.getLogger("HttpSink");
    private static final String sinkUrl = CDEventsGlobalConfig.get().getHttpSinkUrl();
    private final ProxyConfiguration proxy = Jenkins.get().proxy;

    @Override
    public void sendCloudEvent(CloudEvent cloudEvent) throws IOException {
        HttpPost httpPost = new HttpPost(sinkUrl);
        // TODO need to test the string conversion and using the Apache HTTP library is
        // successful
        StringEntity entity = new StringEntity(cloudEvent.toString());
        httpPost.setEntity(entity);
        httpPost.setHeader("Accept", "application/json");
        httpPost.setHeader("Content-type", "application/json");

        HttpHost httpProxy = (proxy != null ? new HttpHost(proxy.name, proxy.port) : null);
        try (CloseableHttpClient client = HttpClientBuilder.create()
                .useSystemProperties()
                .setProxy(httpProxy)
                .build();
             CloseableHttpResponse response = client.execute(httpPost)) {
            int statusCode = response.getStatusLine().getStatusCode();
            if (statusCode < 200 || statusCode >= 300) {
                throw new IOException("HTTP sink endpoint returned HTTP " + statusCode);
            }
            LOGGER.log(Level.INFO, "Response from HTTP Sink Endpoint: HTTP " + statusCode);
        }
    }
}
