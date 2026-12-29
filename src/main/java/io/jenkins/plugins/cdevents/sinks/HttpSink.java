/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents.sinks;

import io.cloudevents.CloudEvent;
import io.jenkins.plugins.cdevents.CDEventsGlobalConfig;
import io.jenkins.plugins.cdevents.CDEventsSink;
import io.jenkins.plugins.cdevents.util.BoundedJson;
import jenkins.model.Jenkins;
import org.apache.http.HttpHost;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.config.SocketConfig;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;

import hudson.ProxyConfiguration;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

public class HttpSink extends CDEventsSink {

    private static final Logger LOGGER = Logger.getLogger("HttpSink");
    private static final String STRUCTURED_CONTENT_TYPE = "application/cloudevents+json";
    static final RequestConfig TIMEOUTS = RequestConfig.custom()
            .setConnectionRequestTimeout(3_000)
            .setConnectTimeout(3_000)
            .setSocketTimeout(10_000)
            .build();
    private final ProxyConfiguration proxy = Jenkins.get().proxy;

    private static String getSinkUrl() {
        return CDEventsGlobalConfig.get().getHttpSinkUrl();
    }

    @Override
    public void sendCloudEvent(CloudEvent cloudEvent) throws IOException {
        String sinkUrl = getSinkUrl();
        HttpPost httpPost = new HttpPost(sinkUrl);
        ByteArrayEntity entity = new ByteArrayEntity(BoundedJson.structured(cloudEvent));
        httpPost.setEntity(entity);
        httpPost.setHeader("Accept", "application/json");
        httpPost.setHeader("Content-type", STRUCTURED_CONTENT_TYPE);

        HttpHost httpProxy = (proxy != null ? new HttpHost(proxy.name, proxy.port) : null);
        try (CloseableHttpClient client = HttpClientBuilder.create()
                .useSystemProperties()
                .setDefaultRequestConfig(TIMEOUTS)
                .setDefaultSocketConfig(SocketConfig.custom().setSoTimeout(TIMEOUTS.getSocketTimeout()).build())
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
