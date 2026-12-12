/*
 * MaildirMailboxTest.java
 * Copyright (C) 2026 Chris Burdess
 *
 * This file is part of gumdrop, a multipurpose Java server.
 * For more information please visit https://www.nongnu.org/gumdrop/
 *
 * gumdrop is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * gumdrop is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.mailbox;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.CompletionHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * {@link AsyncFileChannels} gives every file system an asynchronous channel:
 * the real one where the provider has it, and one that runs plain reads and
 * writes on its own threads where it has not (an in-memory or zip file
 * system, for instance).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class AsyncFileChannelsTest {

    /** Collects the outcome of one asynchronous operation. */
    private static final class Outcome implements CompletionHandler<Integer, ByteBuffer> {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<Integer> result = new AtomicReference<Integer>();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();

        @Override
        public void completed(Integer r, ByteBuffer attachment) {
            result.set(r);
            done.countDown();
        }

        @Override
        public void failed(Throwable t, ByteBuffer attachment) {
            failure.set(t);
            done.countDown();
        }

        int await() throws Exception {
            assertTrue("no completion", done.await(10, TimeUnit.SECONDS));
            if (failure.get() != null) {
                throw new AssertionError(failure.get());
            }
            return result.get().intValue();
        }
    }

    private static int write(AsynchronousFileChannel ch, String text, long at)
            throws Exception {
        ByteBuffer src = ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII));
        Outcome o = new Outcome();
        ch.write(src, at, src, o);
        return o.await();
    }

    private static String read(AsynchronousFileChannel ch, int max, long at)
            throws Exception {
        ByteBuffer dst = ByteBuffer.allocate(max);
        Outcome o = new Outcome();
        ch.read(dst, at, dst, o);
        int n = o.await();
        if (n < 0) {
            return null;
        }
        dst.flip();
        return StandardCharsets.US_ASCII.decode(dst).toString();
    }

    @Test(timeout = 30000)
    public void aFileSystemWithoutAsynchronousChannelsStillGetsOne() throws Exception {
        Path file = MemoryFileSystem.create().getPath("/data.bin");
        AsynchronousFileChannel ch = AsyncFileChannels.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.READ);
        try {
            assertEquals(5, write(ch, "hello", 0));
            assertEquals(6, write(ch, " world", 5));
            assertEquals(11, ch.size());
            assertEquals("hello world", read(ch, 64, 0));
            assertEquals("world", read(ch, 5, 6));
            assertNull("end of the file", read(ch, 8, 11));
            assertNull("past the end", read(ch, 8, 500));
        } finally {
            ch.close();
        }
        assertEquals("hello world", new String(Files.readAllBytes(file),
                StandardCharsets.US_ASCII));
    }

    @Test(timeout = 30000)
    public void writesAtAnOffsetAndTruncates() throws Exception {
        Path file = MemoryFileSystem.create().getPath("/data.bin");
        Files.write(file, "0123456789".getBytes(StandardCharsets.US_ASCII));
        AsynchronousFileChannel ch = AsyncFileChannels.open(file,
                StandardOpenOption.WRITE, StandardOpenOption.READ);
        try {
            write(ch, "AB", 3);
            ch.truncate(8);
            assertEquals(8, ch.size());
            assertEquals("012AB567", read(ch, 64, 0));
        } finally {
            ch.close();
        }
    }

    @Test(timeout = 30000)
    public void aFailureIsReportedToTheHandlerAndNotThrown() throws Exception {
        Path file = MemoryFileSystem.create().getPath("/data.bin");
        Files.write(file, "abc".getBytes(StandardCharsets.US_ASCII));
        AsynchronousFileChannel ch = AsyncFileChannels.open(file, StandardOpenOption.READ);
        ch.close();
        assertFalse(ch.isOpen());
        ByteBuffer dst = ByteBuffer.allocate(4);
        Outcome o = new Outcome();
        ch.read(dst, 0, dst, o);
        assertTrue(o.done.await(10, TimeUnit.SECONDS));
        assertNotNull("a closed channel fails the read", o.failure.get());
    }

    @Test(timeout = 30000)
    public void aFileThatIsNotThereIsAnIoException() throws Exception {
        Path file = MemoryFileSystem.create().getPath("/missing.bin");
        try {
            AsyncFileChannels.open(file, StandardOpenOption.READ);
            fail("no such file");
        } catch (IOException expected) {
            // as for AsynchronousFileChannel.open
        }
    }

    @Test(timeout = 30000)
    public void theDefaultFileSystemKeepsItsOwnChannel() throws Exception {
        Path file = Files.createTempFile("asyncfc", ".bin");
        try {
            AsynchronousFileChannel ch = AsyncFileChannels.open(file,
                    StandardOpenOption.WRITE, StandardOpenOption.READ);
            try {
                write(ch, "native", 0);
                assertEquals("native", read(ch, 16, 0));
                assertFalse("the JDK's own channel, not a stand-in",
                        ch instanceof ThreadedFileChannel);
            } finally {
                ch.close();
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
