/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.util;

import hudson.Extension;
import hudson.console.AnnotatedLargeText;
import hudson.console.ConsoleNote;
import hudson.console.PlainTextConsoleOutputStream;
import hudson.model.Queue;
import io.jenkins.plugins.cdevents.models.StageModel;
import org.jenkinsci.plugins.workflow.actions.LogAction;
import org.jenkinsci.plugins.workflow.flow.FlowExecution;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionListener;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.log.FileLogStorage;
import org.jenkinsci.plugins.workflow.log.LogStorage;
import org.kohsuke.accmod.restrictions.suppressions.SuppressRestrictedWarnings;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Semaphore;
import java.util.logging.Level;
import java.util.logging.Logger;

/** One nonblocking reservation, held until the sink finishes sending the event. */
public final class StepLogCapture implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(StepLogCapture.class.getName());
    private static final int MAX_BYTES = 64 * 1024;
    private static final int MAX_INDEX_BYTES = 128 * 1024;
    private static final int NOTE_LOOKBEHIND = 8192;
    private static final String TRUNCATED = "[truncated]\n";
    private static final int MAX_IN_FLIGHT = 4;
    private static final Semaphore SLOTS = new Semaphore(MAX_IN_FLIGHT);

    // Older workflow-api builds materialize the entire step inside stepLog(), before
    // any caller can seek. Fail closed if the streaming implementation is absent.
    private static final boolean STREAMING =
            FileLogStorage.class.getResource("FileLogStorage$StreamingStepLog.class") != null;

    // LogStorage.of() creates an entry in workflow-api's global file cache. A delayed
    // worker calling it after the build listener closes would recreate that entry
    // with no future close. Only resolve storage during the active flow lifecycle.
    private static final Map<FlowExecution, FileLogStorage> ACTIVE =
            Collections.synchronizedMap(new WeakHashMap<>());

    @Extension
    public static final class StorageListener extends FlowExecutionListener {
        @Override
        @SuppressRestrictedWarnings(LogStorage.class)
        public void onRunning(FlowExecution execution) {
            if (!STREAMING || execution.isComplete()) {
                return;
            }
            LogStorage storage = LogStorage.of(execution.getOwner());
            if (storage instanceof FileLogStorage) {
                ACTIVE.put(execution, (FileLogStorage) storage);
            }
        }

        @Override
        public void onResumed(FlowExecution execution) {
            onRunning(execution);
        }

        @Override
        public void onCompleted(FlowExecution execution) {
            ACTIVE.remove(execution);
        }
    }

    private boolean acquired;

    private StepLogCapture() {
        acquired = SLOTS.tryAcquire();
    }

    public static StepLogCapture tryOpen() {
        return new StepLogCapture();
    }

    @Override
    public void close() {
        if (acquired) {
            acquired = false;
            SLOTS.release();
        }
    }

    @SuppressRestrictedWarnings(FileLogStorage.class)
    void capture(FlowNode parent, StageModel stage) {
        if (!acquired || !STREAMING) {
            return;
        }
        try {
            FlowExecution execution = parent.getExecution();
            FileLogStorage storage = ACTIVE.get(execution);
            if (storage == null || execution.isComplete() || parent.getAction(LogAction.class) == null) {
                return;
            }
            // Even streaming stepLog() scans the whole sidecar to compute the size.
            // Check the actual FileLogStorage path before opening a step snapshot.
            Queue.Executable build = execution.getOwner().getExecutable();
            if (!(build instanceof FlowExecutionOwner.Executable)) {
                return;
            }
            Path log = storage.getLogFile((FlowExecutionOwner.Executable) build, false).toPath();
            Path index = log.resolveSibling(log.getFileName() + "-index");
            BasicFileAttributes attributes = Files.readAttributes(index, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.size() > MAX_INDEX_BYTES) {
                return;
            }
            stage.setLog(readStepLog(storage.stepLog(parent, true)));
        } catch (IOException | RuntimeException e) {
            LOGGER.log(Level.FINE, "Sending the step event without its log", e);
        }
    }

    static String readStepLog(AnnotatedLargeText<?> logText) throws IOException {
        long length = logText.length();
        if (length < 0) {
            throw new IOException("Unknown step log size");
        }
        long cut = length > MAX_BYTES ? length - MAX_BYTES + TRUNCATED.length() : 0;
        long start = Math.max(0, cut - NOTE_LOOKBEHIND);
        int budget = (int) (length - start);
        ByteArrayOutputStream snapshot = new ByteArrayOutputStream(budget);
        long unused = logText.writeRawLogTo(start, new LimitedOutputStream(snapshot, budget));
        byte[] raw = snapshot.toByteArray();
        int offset = cut == 0 ? 0 : skipPartialNote(raw, (int) (cut - start), start > 0);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        // The console filter buffers a whole line. Only feed it the bounded tail.
        try (PlainTextConsoleOutputStream plain = new PlainTextConsoleOutputStream(output)) {
            plain.write(raw, offset, raw.length - offset);
        }
        // Discard partial and malformed sequences without expanding them to U+FFFD.
        String text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.IGNORE)
                .decode(ByteBuffer.wrap(output.toByteArray())).toString();
        return cut == 0 ? text : TRUNCATED + text;
    }

    // ConsoleNote is an ASCII preamble, Base64 payload and ANSI reset. Keep
    // byte offsets intact until after filtering, even if the cut splits UTF-8.
    private static int skipPartialNote(byte[] raw, int cut, boolean partialWindow) {
        if (cut >= raw.length) {
            return raw.length;
        }
        String window = new String(raw, StandardCharsets.ISO_8859_1);
        int open = window.lastIndexOf(ConsoleNote.PREAMBLE_STR, cut - 1);
        if (open >= 0) {
            int close = window.indexOf(ConsoleNote.POSTAMBLE_STR, open + ConsoleNote.PREAMBLE_STR.length());
            return close < 0 ? raw.length : Math.max(cut, close + ConsoleNote.POSTAMBLE_STR.length());
        }
        // A long note can start before our lookbehind. An ANSI reset by itself
        // is common in colored output, so require a continuous encoded prefix.
        if (partialWindow) {
            int close = window.indexOf(ConsoleNote.POSTAMBLE_STR);
            int end = close + ConsoleNote.POSTAMBLE_STR.length();
            if (close >= 0 && end > cut && isEncodedPrefix(window, close)) {
                return end;
            }
        }
        return cut;
    }

    private static boolean isEncodedPrefix(String text, int end) {
        // The read window can itself start in the preamble.
        int from = 0;
        String marker = ConsoleNote.PREAMBLE_STR;
        for (int i = 1; i < marker.length(); i++) {
            if (text.startsWith(marker.substring(i))) {
                from = marker.length() - i;
                break;
            }
        }
        for (int i = from; i < end; i++) {
            char c = text.charAt(i);
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9'
                    || c == '+' || c == '/' || c == '=')) {
                return false;
            }
        }
        return true;
    }

    private static final class LimitedOutputStream extends OutputStream {
        private final OutputStream target;
        private int remaining;

        LimitedOutputStream(OutputStream target, int remaining) {
            this.target = target;
            this.remaining = remaining;
        }

        private void reserve(int count) throws IOException {
            if (count < 0 || count > remaining) {
                throw new IOException("Step log exceeded its snapshot size");
            }
            remaining -= count;
        }

        @Override
        public void write(int b) throws IOException {
            reserve(1);
            target.write(b);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            reserve(length);
            target.write(bytes, offset, length);
        }
    }
}
