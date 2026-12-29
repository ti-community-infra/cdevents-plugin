/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.sinks;

import com.sun.net.httpserver.HttpServer;
import io.cloudevents.CloudEvent;
import io.cloudevents.core.v03.CloudEventBuilder;
import io.jenkins.plugins.cdevents.CDEventsGlobalConfig;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.logging.StreamHandler;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class HttpSinkLoggingTest {
    @Test
    void logsStatusWithoutTheEventOrResponseBody() throws Exception {
        CloudEvent event = new CloudEventBuilder()
                .withId("private-event-id")
                .withSource(URI.create("job/test/1/"))
                .withType("test")
                .withData("text/plain", "step output".getBytes(UTF_8))
                .build();
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            byte[] response = "{\"echo\":\"private-response\"}".getBytes(UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        Logger logger = Logger.getLogger("HttpSink");
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        StreamHandler handler = new StreamHandler(log, new SimpleFormatter());
        handler.setEncoding("UTF-8");
        logger.addHandler(handler);
        try (MockedStatic<Jenkins> jenkins = mockStatic(Jenkins.class);
             MockedStatic<CDEventsGlobalConfig> settings = mockStatic(CDEventsGlobalConfig.class)) {
            Jenkins controller = mock(Jenkins.class);
            CDEventsGlobalConfig config = mock(CDEventsGlobalConfig.class);
            jenkins.when(Jenkins::get).thenReturn(controller);
            settings.when(CDEventsGlobalConfig::get).thenReturn(config);
            when(config.getHttpSinkUrl()).thenReturn("http://localhost:" + server.getAddress().getPort() + "/");
            new HttpSink().sendCloudEvent(event);
        } finally {
            logger.removeHandler(handler);
            handler.close();
            server.stop(0);
        }
        String messages = log.toString(UTF_8);
        assertTrue(messages.contains("HTTP 200"));
        assertFalse(messages.contains("private-event-id"));
        assertFalse(messages.contains("private-response"));
    }
}
