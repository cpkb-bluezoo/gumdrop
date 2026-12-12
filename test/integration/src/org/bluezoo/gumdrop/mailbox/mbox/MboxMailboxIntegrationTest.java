/*
 * MboxMailboxIntegrationTest.java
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

package org.bluezoo.gumdrop.mailbox.mbox;

import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * Integration tests for {@link MboxMailbox}.
 *
 * <p>Integration test: queues two sessions on the JVM-wide gate from real
 * threads.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class MboxMailboxIntegrationTest {

    private Path tempDir;
    private Path mboxFile;

    private static final String SAMPLE_MBOX =
            "From sender@example.com Mon Jan  1 00:00:00 2025\r\n" +
            "From: sender@example.com\r\n" +
            "To: recipient@example.com\r\n" +
            "Subject: First message\r\n" +
            "\r\n" +
            "Hello, this is message one.\r\n" +
            "\r\n" +
            "From another@example.com Tue Jan  2 00:00:00 2025\r\n" +
            "From: another@example.com\r\n" +
            "To: recipient@example.com\r\n" +
            "Subject: Second message\r\n" +
            "\r\n" +
            "Hello, this is message two.\r\n";

    @Before
    public void setUp() throws IOException {
        tempDir = MemoryFileSystem.create().getPath("/mbox");
        Files.createDirectories(tempDir);
        mboxFile = tempDir.resolve("test.mbox");
    }

    @After
    public void tearDown() {
        // JVM-global test hook: never leak it into another test.
        MboxMailbox.beforeJvmGateAcquire = null;
    }

    private MboxMailbox openSampleMailbox(boolean readOnly) throws IOException {
        Files.write(mboxFile, SAMPLE_MBOX.getBytes(StandardCharsets.US_ASCII));
        return new MboxMailbox(mboxFile, "test", readOnly);
    }

    // Java file locks belong to the whole JVM, so two views of one file in
    // this process must never hold them at once; nor may an open view keep
    // another out.
    @Test(timeout = 10000)
    public void testSecondSessionOpensWhileTheFirstIsOpen() throws Exception {
        MboxMailbox first = openSampleMailbox(false);
        MboxMailbox second = new MboxMailbox(mboxFile, "test", false);
        try {
            assertEquals(2, first.getMessageCount());
            assertEquals(2, second.getMessageCount());
        } finally {
            second.close(false);
            first.close(false);
        }
    }
}
