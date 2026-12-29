/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents;

import hudson.Plugin;
import io.jenkins.plugins.cdevents.listeners.FutureRunner;
import io.jenkins.plugins.cdevents.sinks.HttpSink;
import io.jenkins.plugins.cdevents.sinks.KinesisSink;

public final class CDEventsPlugin extends Plugin {
    @Override
    public void stop() {
        FutureRunner.shutdown();
        HttpSink.shutdown();
        KinesisSink.nullifyKinesisClient();
    }
}
