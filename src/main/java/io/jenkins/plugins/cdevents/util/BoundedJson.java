/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.cdevents.config.CustomObjectMapper;
import dev.cdevents.exception.CDEventsException;
import dev.cdevents.models.CDEvent;
import io.cloudevents.CloudEvent;
import io.cloudevents.jackson.JsonFormat;
import io.jenkins.plugins.cdevents.models.StageModel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;

/** Limit encoded bytes while Jackson is writing, including JSON escapes. */
public final class BoundedJson extends OutputStream {
    private static final ObjectMapper DATA = new CustomObjectMapper().customConfiguration();
    private static final ObjectMapper STRUCTURED = new ObjectMapper()
            .registerModule(JsonFormat.getCloudEventJacksonModule());
    private static final int EVENT_BYTES = 256 * 1024;
    // Leave space for the v0.3 attributes, including the bounded source URI.
    private static final int DATA_BYTES = EVENT_BYTES - 16 * 1024;

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final int limit;
    private boolean exceeded;

    BoundedJson(int limit) {
        this.limit = limit;
    }

    private void reserve(int count) throws IOException {
        if (count < 0 || count > limit - bytes.size()) {
            exceeded = true;
            throw new IOException("JSON exceeds " + limit + " bytes");
        }
    }

    @Override
    public void write(int value) throws IOException {
        reserve(1);
        bytes.write(value);
    }

    @Override
    public void write(byte[] data, int offset, int length) throws IOException {
        reserve(length);
        bytes.write(data, offset, length);
    }

    byte[] toByteArray() {
        return bytes.toByteArray();
    }

    public static byte[] data(CDEvent event) {
        try {
            return encodeData(event);
        } catch (IOException e) {
            throw new CDEventsException("Could not encode CDEvent", e);
        }
    }

    // The caller validates the final event, including any metadata-only fallback.
    private static byte[] encodeData(CDEvent event) throws IOException {
        BoundedJson output = new BoundedJson(DATA_BYTES);
        try {
            DATA.writeValue(output, event);
        } catch (IOException e) {
            if (!output.exceeded) {
                throw e;
            }
            Object custom = event.getCustomData();
            if (custom instanceof StageModel) {
                StageModel stage = (StageModel) custom;
                StageModel summary = new StageModel();
                summary.setStageName(stage.getStageName());
                summary.setStageNodeUrl(stage.getStageNodeUrl());
                summary.setLog("[truncated]");
                event.setCustomData(summary);
            } else {
                event.setCustomData(Map.of("truncated", true));
            }
            output = new BoundedJson(DATA_BYTES);
            DATA.writeValue(output, event);
        }
        return output.toByteArray();
    }

    public static byte[] structured(CloudEvent event) throws IOException {
        BoundedJson output = new BoundedJson(EVENT_BYTES);
        STRUCTURED.writeValue(output, event);
        return output.toByteArray();
    }
}
