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
import org.apache.http.HttpClientConnection;
import org.apache.http.HttpException;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpResponse;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.config.ConnectionConfig;
import org.apache.http.config.MessageConstraints;
import org.apache.http.config.SocketConfig;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.protocol.HttpContext;
import org.apache.http.protocol.HttpRequestExecutor;

import hudson.ProxyConfiguration;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

public class HttpSink extends CDEventsSink {

    private static final Logger LOGGER = Logger.getLogger("HttpSink");
    private static final String STRUCTURED_CONTENT_TYPE = "application/cloudevents+json";
    private static final ConnectionConfig CONNECTION = ConnectionConfig.custom()
            .setMessageConstraints(MessageConstraints.custom()
                    .setMaxLineLength(8192)
                    .setMaxHeaderCount(64)
                    .build())
            .build();
    static final RequestConfig TIMEOUTS = RequestConfig.custom()
            .setConnectionRequestTimeout(3_000)
            .setConnectTimeout(3_000)
            .setSocketTimeout(10_000)
            .build();
    // Socket timeouts do not cover DNS or a peer that keeps sending header bytes.
    // Only the bounded HTTP request crosses this boundary, never a Jenkins object.
    private static final ThreadPoolExecutor REQUESTS = requestPool();
    private final long deadlineMillis;
    private final ProxyConfiguration proxy = Jenkins.get().proxy;

    public HttpSink() {
        this(15_000);
    }

    HttpSink(long deadlineMillis) {
        this.deadlineMillis = deadlineMillis;
    }

    private static ThreadPoolExecutor requestPool() {
        AtomicLong sequence = new AtomicLong();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(4), runnable -> {
                    Thread thread = new Thread(null, runnable, "cdevents-http-" + sequence.incrementAndGet(), 0, false);
                    thread.setDaemon(true);
                    thread.setContextClassLoader(HttpSink.class.getClassLoader());
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public static void shutdown() {
        for (Runnable pending : REQUESTS.shutdownNow()) {
            ((FutureTask<?>) pending).cancel(false);
        }
    }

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
        FutureTask<Integer> request = new FutureTask<>(() -> execute(httpPost, httpProxy));
        try {
            REQUESTS.execute(request);
            int statusCode = request.get(deadlineMillis, TimeUnit.MILLISECONDS);
            if (statusCode < 200 || statusCode >= 300) {
                throw new IOException("HTTP sink endpoint returned HTTP " + statusCode);
            }
            LOGGER.log(Level.INFO, "Response from HTTP Sink Endpoint: HTTP " + statusCode);
        } catch (TimeoutException e) {
            throw new SocketTimeoutException("HTTP sink exceeded its total request deadline");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("HTTP sink interrupted");
        } catch (RejectedExecutionException | CancellationException e) {
            throw new IOException("HTTP sink saturated or stopped", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IOException("HTTP sink failed", cause);
        } finally {
            if (request.cancel(true)) {
                REQUESTS.remove(request);
                httpPost.abort();
            }
        }
    }

    // MainClientExec buffers the complete entity on tunnel refusal before
    // client.execute returns. Keep the status and authentication challenge,
    // but discard the unread entity and forbid reuse of that connection.
    private static final class StatusOnlyExecutor extends HttpRequestExecutor {
        @Override
        protected HttpResponse doReceiveResponse(HttpRequest request, HttpClientConnection connection,
                                                 HttpContext context) throws HttpException, IOException {
            HttpResponse response = super.doReceiveResponse(request, connection, context);
            if ("CONNECT".equalsIgnoreCase(request.getRequestLine().getMethod())
                    && response.getStatusLine().getStatusCode() >= 300) {
                response.setEntity(null);
                response.removeHeaders("Proxy-Connection");
                response.setHeader("Connection", "close");
            }
            return response;
        }
    }

    private static int execute(HttpPost httpPost, HttpHost httpProxy) throws IOException {
        try (CloseableHttpClient client = HttpClientBuilder.create()
                .useSystemProperties()
                .setRequestExecutor(new StatusOnlyExecutor())
                .setDefaultConnectionConfig(CONNECTION)
                .setDefaultRequestConfig(TIMEOUTS)
                .setDefaultSocketConfig(SocketConfig.custom().setSoTimeout(TIMEOUTS.getSocketTimeout()).build())
                .setProxy(httpProxy)
                .build();
             CloseableHttpResponse response = client.execute(httpPost)) {
            return response.getStatusLine().getStatusCode();
        }
    }
}
