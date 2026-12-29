/**
 * Copyright FMR LLC <opensource@fidelity.com>
 * SPDX-License-Identifier: Apache-2.0
 */

package io.jenkins.plugins.cdevents.util;

import hudson.EnvVars;
import hudson.console.AnnotatedLargeText;
import hudson.console.PlainTextConsoleOutputStream;
import hudson.model.*;
import io.jenkins.plugins.cdevents.models.*;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.actions.ArgumentsAction;
import org.jenkinsci.plugins.workflow.actions.LogAction;
import org.jenkinsci.plugins.workflow.cps.nodes.StepEndNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class ModelBuilder {

    private static final int MAX_STEP_LOG_BYTES = 64 * 1024;
    private static final String TRUNCATED = "[truncated]\n";

    public static JobModel buildJobModel(Job parent, Run run, TaskListener listener) throws IOException, InterruptedException {

        String rootUrl = Jenkins.get().getRootUrl();

        JobModel jobModel = new JobModel();

        jobModel.setName(parent.getName());
        jobModel.setDisplayName(parent.getDisplayName());
        jobModel.setUrl(parent.getUrl());

        String userName = Jenkins.getAuthentication2().getCredentials().toString();
        User user = Jenkins.get().getUser(userName);
        if (user != null) {
            jobModel.setUserId(user.getId());
            jobModel.setUserName(user.getFullName());
        }

        Result result = run.getResult();

        BuildModel buildModel = new BuildModel();
        buildModel.setNumber(run.getNumber());
        buildModel.setQueueId(run.getQueueId());
        buildModel.setUrl(run.getUrl());
        buildModel.setDuration(run.getDuration());
        ParametersAction parametersAction = run.getAction(ParametersAction.class);
        if (parametersAction != null) {
            EnvVars envVars = new EnvVars();
            for (ParameterValue parameterValue : parametersAction.getParameters()) {
                if (!parameterValue.isSensitive()) {
                    parameterValue.buildEnvironment(run, envVars);
                }
            }
            buildModel.setParameters(envVars);
        }
        jobModel.setBuild(buildModel);

        EnvVars envVars = run.getEnvironment(listener);

        ScmState scmState = new ScmState();
        if (envVars.get("GIT_URL") != null) {
            scmState.setUrl(envVars.get("GIT_URL"));
        }
        if (envVars.get("GIT_BRANCH") != null) {
            scmState.setBranch(envVars.get("GIT_BRANCH"));
        }
        if (envVars.get("GIT_COMMIT") != null) {
            scmState.setCommit(envVars.get("GIT_COMMIT"));
        }
        buildModel.setScmState(scmState);
        if (result != null) {
            buildModel.setStatus(result.toString());
        }
        if (rootUrl != null) {
            buildModel.setFullUrl(rootUrl + run.getUrl());
        }

        return jobModel;
    }

    public static QueuedJobModel buildQueuedJobModel(Queue.WaitingItem item) {
        String rootUrl = Jenkins.get().getRootUrl();

        QueuedJobModel jobModel = new QueuedJobModel();

        jobModel.setName(item.task.getFullDisplayName());
        jobModel.setUrl(rootUrl + item.task.getUrl() + item.getId() + '/');
        jobModel.setId(item.getId());

        String userName = Jenkins.getAuthentication2().getCredentials().toString();
        User user = Jenkins.get().getUser(userName);
        if (user != null) {
            jobModel.setUserId(user.getId());
            jobModel.setUserName(user.getFullName());
        }

        item.getCauses().forEach(cause -> jobModel.addCause(cause.getShortDescription()));

        return jobModel;
    }

    public static StageModel buildTaskModel(Run run, FlowNode node) {
        StageModel stageModel = new StageModel();

        stageModel.setStageName(node.getDisplayName());
        try {
            stageModel.setStageNodeUrl(node.getUrl());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        if (node instanceof StepEndNode) {
            StepEndNode stepEndNode = (StepEndNode) node;
            stepEndNode.getParents().forEach(parent -> {
                ArgumentsAction argumentsAction = parent.getAction(ArgumentsAction.class);
                if (argumentsAction != null) {
                    stageModel.setArguments(argumentsAction.getArguments());
                }

                LogAction logAction = parent.getAction(LogAction.class);
                if (logAction != null) {
                    try {
                        stageModel.setLog(readStepLog(logAction.getLogText()));
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
            });
        }

        return stageModel;
    }

    static String readStepLog(AnnotatedLargeText<?> logText) throws IOException {
        // Jenkins exposes byte offsets. Seek before reading so large steps never fill a StringWriter.
        long length = logText.length();
        long start = length > MAX_STEP_LOG_BYTES ? length - MAX_STEP_LOG_BYTES + TRUNCATED.length() : 0;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        // Close the filter to flush the final line even if it has no trailing newline.
        try (PlainTextConsoleOutputStream plain = new PlainTextConsoleOutputStream(output)) {
            long unused = logText.writeRawLogTo(start, plain);
        }
        if (start == 0) {
            return output.toString(StandardCharsets.UTF_8);
        }

        // Workflow step logs use UTF-8. The offset may land inside a code point.
        byte[] tail = output.toByteArray();
        int offset = 0;
        while (offset < tail.length && (tail[offset] & 0xc0) == 0x80) {
            offset++;
        }
        return TRUNCATED + new String(tail, offset, tail.length - offset, StandardCharsets.UTF_8);
    }
}
