/**
 * SPDX-License-Identifier: Apache-2.0
 */
package io.jenkins.plugins.cdevents.util;

import hudson.console.HyperlinkNote;
import hudson.console.AnnotatedLargeText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Random;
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
        long offset = size - 65536 + "[truncated]\n".length() - 65536;
        when(log.length()).thenReturn(size);
        doAnswer(invocation -> {
            OutputStream output = invocation.getArgument(1);
            output.write(new byte[65536]);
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

    @Test
    void cutsInsideConsoleNotesWithoutLeavingEncodedFragments() throws Exception {
        String note = new HyperlinkNote("https://example.org/", 4).encode();
        int capacity = 65536 - "[truncated]\n".length();
        for (int cut : new int[]{1, note.length() / 2, note.length() - 2, note.length()}) {
            String tail = "test" + "a".repeat(capacity - (note.length() - cut) - 4);
            String input = "prefix to ignore\n" + note + tail;
            assertEquals("[truncated]\n" + tail, capture(input), "cut at " + cut);
        }
    }

    @Test
    void handlesNotesThatStartMoreThanEightKiBBeforeTheCut() throws Exception {
        byte[] random = new byte[12000];
        new Random(23).nextBytes(random);
        String url = "https://example.org/" + Base64.getUrlEncoder().encodeToString(random);
        String note = new HyperlinkNote(url, 4).encode();
        assertTrue(note.length() > 9000);
        int capacity = 65536 - "[truncated]\n".length();
        for (int cut : new int[]{8193, 9000}) {
            String tail = "test" + "x".repeat(capacity - (note.length() - cut) - 4);
            assertEquals("[truncated]\n" + tail, capture(note + tail));
        }
    }

    @Test
    void doesNotTreatAnOrdinaryAnsiResetAsAConsoleNote() throws Exception {
        String tail = "red\u001b[0m" + "x".repeat(65536 - "[truncated]\nred\u001b[0m".length());
        assertEquals("[truncated]\n" + tail, capture("prefix with spaces\n" + tail));
    }

    @Test
    void preservesLongColoredOutputEvenWhenItsTextLooksLikeBase64() throws Exception {
        String tail = "x".repeat(65536 - "[truncated]\n\u001b[0mvisible\n".length()) + "\u001b[0mvisible\n";
        String output = capture("\u001b[31m" + "x".repeat(10000) + tail);
        assertEquals(65536, output.length());
        assertEquals("[truncated]\n" + tail, output);
    }

    @Test
    void discardsASnapshotThatShrankDuringTheRead() throws IOException {
        AnnotatedLargeText<?> log = mock(AnnotatedLargeText.class);
        when(log.length()).thenReturn(100L);
        when(log.writeRawLogTo(eq(0L), any(OutputStream.class))).thenReturn(0L);
        assertThrows(IOException.class, () -> StepLogCapture.readStepLog(log));
    }
}
