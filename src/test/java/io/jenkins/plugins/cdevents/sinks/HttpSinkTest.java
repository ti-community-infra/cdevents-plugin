/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents.sinks;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.cdevents.CDEvents;
import dev.cdevents.constants.CDEventConstants;
import dev.cdevents.events.PipelineRunFinishedCDEvent;
import io.cloudevents.CloudEvent;
import io.jenkins.plugins.cdevents.CDEventsGlobalConfig;
import io.jenkins.plugins.cdevents.util.BoundedJson;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class HttpSinkTest {

    @Test
    void encodesStructuredJson() throws Exception {
        CloudEvent cloudEvent = pipelineRunFinishedEvent();

        byte[] payload = BoundedJson.structured(cloudEvent);
        JsonNode root = new ObjectMapper().readTree(payload);

        assertEquals("dev.cdevents.pipelinerun.finished.0.1.0", root.get("type").asText());
        assertEquals("0.3", root.get("specversion").asText());
        assertEquals("application/json", root.get("datacontenttype").asText());
        assertEquals("unittest", root.get("data").get("subject").get("content").get("pipelineName").asText());
        assertEquals(1, root.get("data").get("customData").get("build").get("number").asInt());
    }

    @Test
    void sendCloudEvent_usesHttpStatusForPlainTextResponse() throws Exception {
        AtomicInteger status = new AtomicInteger(200);
        AtomicReference<byte[]> request = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            request.set(exchange.getRequestBody().readAllBytes());
            byte[] response = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        Jenkins jenkins = mock(Jenkins.class);
        CDEventsGlobalConfig config = mock(CDEventsGlobalConfig.class);
        try (MockedStatic<Jenkins> mockJenkins = mockStatic(Jenkins.class);
             MockedStatic<CDEventsGlobalConfig> mockConfig = mockStatic(CDEventsGlobalConfig.class)) {
            mockJenkins.when(Jenkins::get).thenReturn(jenkins);
            mockConfig.when(CDEventsGlobalConfig::get).thenReturn(config);
            when(config.getHttpSinkUrl()).thenReturn("http://localhost:" + server.getAddress().getPort() + "/");

            CloudEvent event = pipelineRunFinishedEvent();
            assertDoesNotThrow(() -> new HttpSink().sendCloudEvent(event));
            assertArrayEquals(BoundedJson.structured(event), request.get());

            status.set(500);
            IOException error = assertThrows(IOException.class,
                    () -> new HttpSink().sendCloudEvent(pipelineRunFinishedEvent()));
            assertEquals("HTTP sink endpoint returned HTTP 500", error.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void boundsConnectionAndSocketTimeouts() {
        assertEquals(3000, HttpSink.TIMEOUTS.getConnectTimeout());
        assertEquals(3000, HttpSink.TIMEOUTS.getConnectionRequestTimeout());
        assertEquals(10000, HttpSink.TIMEOUTS.getSocketTimeout());
    }

    @Test
    void timesOutWaitingForResponseHeadersAndCanSendAgain() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                if (requests.incrementAndGet() == 1) {
                    release.await(16, TimeUnit.SECONDS);
                }
                exchange.sendResponseHeaders(204, -1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try (MockedStatic<Jenkins> jenkins = mockStatic(Jenkins.class);
             MockedStatic<CDEventsGlobalConfig> settings = mockStatic(CDEventsGlobalConfig.class)) {
            Jenkins controller = mock(Jenkins.class);
            CDEventsGlobalConfig config = mock(CDEventsGlobalConfig.class);
            jenkins.when(Jenkins::get).thenReturn(controller);
            settings.when(CDEventsGlobalConfig::get).thenReturn(config);
            when(config.getHttpSinkUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort() + "/");

            HttpSink sink = new HttpSink();
            CloudEvent event = pipelineRunFinishedEvent();
            assertThrows(SocketTimeoutException.class, () -> sink.sendCloudEvent(event));
            release.countDown();
            sink.sendCloudEvent(event);
            assertEquals(2, requests.get());
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void boundsTotalTimeEvenWhenResponseHeadersKeepArriving() throws Exception {
        try (ServerSocket server = new ServerSocket();
             MockedStatic<Jenkins> jenkins = mockStatic(Jenkins.class);
             MockedStatic<CDEventsGlobalConfig> settings = mockStatic(CDEventsGlobalConfig.class)) {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            server.setSoTimeout(8000);
            Jenkins controller = mock(Jenkins.class);
            CDEventsGlobalConfig config = mock(CDEventsGlobalConfig.class);
            jenkins.when(Jenkins::get).thenReturn(controller);
            settings.when(CDEventsGlobalConfig::get).thenReturn(config);
            when(config.getHttpSinkUrl()).thenReturn("http://127.0.0.1:" + server.getLocalPort() + "/");
            CloudEvent event = pipelineRunFinishedEvent();
            FutureTask<Integer> peer = new FutureTask<>(() -> {
                int sent = 0;
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    socket.getInputStream().read();
                    var output = socket.getOutputStream();
                    output.write("HTTP/1.1 200 OK\r\nX-Slow: ".getBytes(StandardCharsets.US_ASCII));
                    try {
                        for (; sent < 50; sent++) {
                            output.write('a');
                            output.flush();
                            Thread.sleep(100);
                        }
                    } catch (IOException aborted) {
                        // The deadline must close the connection even during header parsing.
                        return sent;
                    }
                    throw new AssertionError("HTTP connection still open after five seconds");
                }
            });
            Thread thread = new Thread(peer, "slow-response-test");
            thread.setDaemon(true);
            thread.start();
            try {
                HttpSink sink = new HttpSink(1500);
                SocketTimeoutException timeout = assertThrows(SocketTimeoutException.class,
                        () -> sink.sendCloudEvent(event));
                assertTrue(timeout.getMessage().contains("total request deadline"));
                assertTrue(peer.get(4, TimeUnit.SECONDS) > 1);
            } finally {
                peer.cancel(true);
            }
        }
    }

    @Test
    void rejectsLongOrNumerousResponseHeaders() throws Exception {
        for (String headers : new String[]{"X-Long: " + "x".repeat(9000) + "\r\n", "X: y\r\n".repeat(100)}) {
            IOException failure = responseFailure(false, "HTTP/1.1 200 OK\r\n" + headers + "\r\n");
            assertTrue(failure instanceof org.apache.http.MessageConstraintException, failure.toString());
        }
    }

    @Test
    void rejectsProxyRefusalWithoutReadingItsBody() throws Exception {
        // The peer closes without providing the advertised body. A buffering
        // client would fail with a truncated entity instead of reporting 403.
        IOException failure = responseFailure(true, "HTTP/1.1 403 Forbidden\r\nContent-Length: 1048576\r\n\r\n");
        assertTrue(failure.getMessage().contains("HTTP 403"), failure.toString());
    }

    private static IOException responseFailure(boolean tunnel, String response) throws Exception {
        try (ServerSocket server = new ServerSocket();
             MockedStatic<Jenkins> jenkins = mockStatic(Jenkins.class);
             MockedStatic<CDEventsGlobalConfig> settings = mockStatic(CDEventsGlobalConfig.class)) {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            server.setSoTimeout(8000);
            Jenkins controller = mock(Jenkins.class);
            CDEventsGlobalConfig config = mock(CDEventsGlobalConfig.class);
            jenkins.when(Jenkins::get).thenReturn(controller);
            settings.when(CDEventsGlobalConfig::get).thenReturn(config);
            if (tunnel) {
                controller.proxy = new hudson.ProxyConfiguration("127.0.0.1", server.getLocalPort());
            }
            when(config.getHttpSinkUrl()).thenReturn(tunnel ? "https://localhost/"
                    : "http://127.0.0.1:" + server.getLocalPort() + "/");
            FutureTask<String> peer = new FutureTask<>(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                            socket.getInputStream(), StandardCharsets.US_ASCII));
                    String method = reader.readLine().split(" ")[0];
                    int length = 0;
                    for (String line; !(line = reader.readLine()).isEmpty();) {
                        if (line.startsWith("Content-Length: ")) {
                            length = Integer.parseInt(line.substring(16));
                        }
                    }
                    for (int i = 0; i < length; i++) {
                        if (reader.read() == -1) {
                            throw new IOException("Incomplete test request");
                        }
                    }
                    socket.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
                    return method;
                }
            });
            Thread thread = new Thread(peer, "http-response-test");
            thread.setDaemon(true);
            thread.start();
            CloudEvent event = pipelineRunFinishedEvent();
            IOException failure = assertThrows(IOException.class, () -> new HttpSink().sendCloudEvent(event));
            assertEquals(tunnel ? "CONNECT" : "POST", peer.get(5, TimeUnit.SECONDS));
            return failure;
        }
    }

    private static CloudEvent pipelineRunFinishedEvent() {
        PipelineRunFinishedCDEvent event = new PipelineRunFinishedCDEvent();
        event.setSource(URI.create("http://localhost:8080/jenkins/job/PipelineTest/1/"));
        event.setSubjectId("1");
        event.setSubjectSource(URI.create("http://localhost:8080/jenkins/job/PipelineTest/1/"));
        event.setSubjectPipelineName("unittest");
        event.setSubjectOutcome(CDEventConstants.Outcome.SUCCESS);
        event.setSubjectErrors("");
        event.setCustomDataContentType("application/json");
        event.setCustomData(Map.of(
                "name", "PipelineTest",
                "build", Map.of("number", 1)));
        return CDEvents.cdEventAsCloudEvent(event);
    }
}
