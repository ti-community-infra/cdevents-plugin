/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.util;

import hudson.console.AnnotatedLargeText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StepLogReaderTest {
    @TempDir
    Path directory;

    private String capture(String text) throws IOException {
        Path file = Files.writeString(directory.resolve("log"), text);
        return StepLogCapture.readStepLog(new AnnotatedLargeText<>(file.toFile(), UTF_8, true, null));
    }

    @Test
    void preservesSmallAndExactLimitLogs() throws IOException {
        assertEquals("", capture(""));
        assertEquals("last line", capture("last line"));
        assertEquals("hello 世界\n", capture("hello 世界\n"));
        String exact = "a".repeat(65535) + "\n";
        assertEquals(exact, capture(exact));
    }

    @Test
    void keepsTheTailWithoutSplittingUtf8() throws IOException {
        String tail = "a".repeat(65536 - "[truncated]\n".length() - 1) + "\n";
        String text = capture("prefix that will be dropped🙂" + tail.substring(1));
        assertEquals("[truncated]\n" + tail.substring(1), text);
        assertTrue(text.getBytes(UTF_8).length <= 65536);
    }

    @Test
    void seeksPastThePrefixOfALargeLog() throws IOException {
        AnnotatedLargeText<?> log = mock(AnnotatedLargeText.class);
        long size = 64L * 1024 * 1024;
        long offset = size - 65536 + "[truncated]\n".length();
        when(log.length()).thenReturn(size);
        doAnswer(invocation -> {
            OutputStream output = invocation.getArgument(1);
            output.write("last error".getBytes(UTF_8));
            return size;
        }).when(log).writeRawLogTo(eq(offset), any(OutputStream.class));

        assertEquals("[truncated]\nlast error", StepLogCapture.readStepLog(log));
        verify(log).writeRawLogTo(eq(offset), any(OutputStream.class));
    }

    @Test
    void stopsGrowingUnterminatedLogBeforeFiltering() throws IOException {
        AnnotatedLargeText<?> log = mock(AnnotatedLargeText.class);
        when(log.length()).thenReturn(65536L);
        AtomicInteger written = new AtomicInteger();
        doAnswer(invocation -> {
            OutputStream output = invocation.getArgument(1);
            byte[] block = new byte[4096];
            for (int i = 0; i < 256; i++) {
                output.write(block);
                written.addAndGet(block.length);
            }
            return (long) written.get();
        }).when(log).writeRawLogTo(eq(0L), any(OutputStream.class));

        assertThrows(IOException.class, () -> StepLogCapture.readStepLog(log));
        assertEquals(65536, written.get());
    }

    @Test
    void singleByteWritesCannotExceedTheSnapshot() throws IOException {
        AnnotatedLargeText<?> log = mock(AnnotatedLargeText.class);
        when(log.length()).thenReturn(1L);
        doAnswer(invocation -> {
            OutputStream output = invocation.getArgument(1);
            output.write('x');
            output.write('y');
            return 2L;
        }).when(log).writeRawLogTo(eq(0L), any(OutputStream.class));
        assertThrows(IOException.class, () -> StepLogCapture.readStepLog(log));
    }

    @Test
    void malformedUtf8DoesNotExpandTheLog() throws IOException {
        byte[] bytes = new byte[65536];
        Arrays.fill(bytes, (byte) 0xff);
        Path file = Files.write(directory.resolve("binary"), bytes);
        String text = StepLogCapture.readStepLog(new AnnotatedLargeText<>(file.toFile(), UTF_8, true, null));
        assertTrue(text.getBytes(UTF_8).length <= 65536);
    }
}
