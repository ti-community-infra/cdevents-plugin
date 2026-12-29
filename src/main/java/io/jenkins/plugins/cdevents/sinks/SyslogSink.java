/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents.sinks;

import io.cloudevents.CloudEvent;
import io.jenkins.plugins.cdevents.CDEventsSink;
import io.jenkins.plugins.cdevents.util.BoundedJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.logging.Logger;

public class SyslogSink extends CDEventsSink {
    private static final Logger LOGGER = Logger.getLogger("SyslogSink");

    @Override
    public void sendCloudEvent(CloudEvent cloudEvent) throws IOException {
        LOGGER.info(new String(BoundedJson.structured(cloudEvent), StandardCharsets.UTF_8));
    }
}
