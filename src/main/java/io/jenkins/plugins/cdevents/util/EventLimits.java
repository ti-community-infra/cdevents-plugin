/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.util;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import hudson.EnvVars;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.Run;

import java.io.IOException;
import java.lang.reflect.Array;
import java.net.URI;
import java.util.Map;

/** Sanitize optional Jenkins data before SDK validation can traverse it. */
public final class EventLimits {
    private static final String TRUNCATED = "[truncated]";
    private static final int FIELD_BYTES = 4096;
    private static final int PARAMETERS_BYTES = 32 * 1024;
    private static final int ARGUMENTS_BYTES = 16 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private EventLimits() {
    }

    public static String field(String value) {
        return clip(value, FIELD_BYTES);
    }

    public static String error(String value) {
        return clip(value, 8192);
    }

    // Avoid getBytes() or a full scan of an arbitrarily large input.
    private static String clip(String value, int limit) {
        if (value == null) {
            return null;
        }
        int bytes = 0;
        int prefix = 0;
        for (int pos = 0; pos < value.length();) {
            int cp = value.codePointAt(pos);
            bytes += cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            if (bytes > limit) {
                return value.substring(0, prefix) + TRUNCATED;
            }
            pos += Character.charCount(cp);
            if (bytes <= limit - TRUNCATED.length()) {
                prefix = pos;
            }
        }
        return value;
    }

    public static URI source(String url) {
        // A clipped percent escape would not be a valid URI.
        if (url.length() > FIELD_BYTES || !field(url).equals(url)) {
            return URI.create("jenkins/");
        }
        return URI.create(url);
    }

    static Map<String, String> parameters(Run<?, ?> run, ParametersAction action) throws IOException {
        EnvVars result = new EnvVars();
        EnvVars values = new EnvVars();
        int remaining = PARAMETERS_BYTES - 2; // braces
        for (ParameterValue parameter : action.getParameters()) {
            if (parameter.isSensitive()) {
                continue;
            }
            values.clear();
            parameter.buildEnvironment(run, values);
            for (Map.Entry<String, String> entry : values.entrySet()) {
                String key = entry.getKey();
                if (key.length() > FIELD_BYTES) {
                    continue;
                }
                String value = field(entry.getValue());
                // Include quotes and escape expansion. Counting both braces per entry
                // also leaves room for the commas between entries.
                int size = JSON.writeValueAsBytes(Map.of(key, value)).length;
                if (size > remaining) {
                    return result;
                }
                remaining -= size;
                result.put(key, value);
            }
        }
        return result;
    }

    static Map<String, Object> arguments(Map<String, Object> arguments) {
        BoundedJson output = new BoundedJson(ARGUMENTS_BYTES);
        try {
            try (JsonGenerator generator = JSON.getFactory().createGenerator(output)) {
                writeArgument(generator, arguments, 0);
            }
            return JSON.readValue(output.toByteArray(), new TypeReference<Map<String, Object>>() {});
        } catch (IOException e) {
            return Map.of("truncated", true);
        }
    }

    // Do not ask Jackson to inspect arbitrary plugin objects or follow cycles.
    private static void writeArgument(JsonGenerator out, Object value, int depth) throws IOException {
        if (depth > 8) {
            throw new IOException("Step arguments nested too deeply");
        }
        if (value instanceof Map) {
            out.writeStartObject();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (!(entry.getKey() instanceof String) || ((String) entry.getKey()).length() > ARGUMENTS_BYTES) {
                    throw new IOException("Invalid step argument key");
                }
                if (depth == 0 && entry.getValue() == null) {
                    continue;
                }
                out.writeFieldName((String) entry.getKey());
                writeArgument(out, entry.getValue(), depth + 1);
            }
            out.writeEndObject();
        } else if (value instanceof Iterable) {
            out.writeStartArray();
            for (Object item : (Iterable<?>) value) {
                writeArgument(out, item, depth + 1);
            }
            out.writeEndArray();
        } else if (value != null && value.getClass().isArray()) {
            out.writeStartArray();
            for (int i = 0; i < Array.getLength(value); i++) {
                writeArgument(out, Array.get(value, i), depth + 1);
            }
            out.writeEndArray();
        } else if (value instanceof String) {
            if (((String) value).length() > ARGUMENTS_BYTES) {
                throw new IOException("Step argument too large");
            }
            out.writeString((String) value);
        } else if (value instanceof Boolean || value instanceof Integer || value instanceof Long
                || value instanceof Double || value instanceof Float || value instanceof Short || value instanceof Byte) {
            out.writeObject(value);
        } else if (value instanceof Enum) {
            out.writeString(((Enum<?>) value).name());
        } else if (value == null) {
            out.writeNull();
        } else {
            out.writeString("[omitted]");
        }
    }
}
