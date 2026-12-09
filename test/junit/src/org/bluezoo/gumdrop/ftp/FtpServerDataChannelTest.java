/*
 * FtpServerDataChannelTest.java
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

package org.bluezoo.gumdrop.ftp;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.ftp.file.BasicFTPFileSystem;
import org.bluezoo.gumdrop.ftp.file.SimpleFTPHandler;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;
import org.bluezoo.gumdrop.testsupport.StubSocketChannel;
import org.bluezoo.gumdrop.testsupport.TestGumdrop;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The server's passive listener, the paths it accepts and the replies that
 * quote them, as a client that is not well behaved would meet them.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class FtpServerDataChannelTest {

    private Path root;
    private FtpProtocolHandler handler;
    private RecordingStubEndpoint control;
    private MockFtpDataTransport transport;

    @Before
    public void setUp() throws Exception {
        MemoryFileSystem mem = MemoryFileSystem.create();
        root = mem.getPath("/srv/ftp");
        Files.createDirectories(root);
        Gumdrop gumdrop = TestGumdrop.create();
        FtpListener listener = new FtpListener();
        listener.start(gumdrop);
        BasicFTPFileSystem fs = new BasicFTPFileSystem(root, false);
        handler = new FtpProtocolHandler(listener, new SimpleFTPHandler(fs) {
            @Override
            public boolean isAuthorized(FtpOperation operation, String path,
                    FtpConnectionMetadata metadata) {
                // a path-based policy: nothing may be written under /protected
                if (path != null && path.startsWith("/protected")
                        && (operation == FtpOperation.RENAME || operation == FtpOperation.WRITE)) {
                    return false;
                }
                return true;
            }
        });
        control = new RecordingStubEndpoint(21);
        control.setSelectorLoop(gumdrop.nextWorkerLoop());
        transport = new MockFtpDataTransport(gumdrop.nextWorkerLoop());
        handler.setDataTransport(transport);
        handler.connected(control);
        cmd("USER alice");
        cmd("PASS secret");
        assertNotNull(control.findLineStartingWith("230"));
        cmd("TYPE I");
    }

    private String cmd(String command) {
        control.clearResponses();
        handler.receive(ByteBuffer.wrap((command + "\r\n").getBytes(StandardCharsets.ISO_8859_1)));
        return replies();
    }

    private String replies() {
        List<String> lines = control.getResponses();
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static StubSocketChannel from(String host) {
        return new StubSocketChannel(new InetSocketAddress("127.0.0.1", 40000),
                new InetSocketAddress(host, 50000));
    }

    private int fileCount() throws Exception {
        int n = 0;
        DirectoryStream<Path> ds = Files.newDirectoryStream(root);
        try {
            for (Path p : ds) {
                n++;
            }
        } finally {
            ds.close();
        }
        return n;
    }

    // ── PASV ──

    @Test
    public void pasvDoesNotTakeAPortFromTheClient() {
        String r = cmd("PASV 22");
        assertTrue(r, r.startsWith("501"));
        try {
            transport.lastListener();
            org.junit.Assert.fail("a listener was opened");
        } catch (IndexOutOfBoundsException expected) {
            // none opened
        }
    }

    @Test
    public void aStrangerCannotUseUpThePassiveListener() throws Exception {
        String r = cmd("PASV");
        assertTrue(r, r.startsWith("227"));
        MockFtpDataTransport.MockListener l = transport.lastListener();
        StubSocketChannel stranger = from("10.1.2.3");
        l.accept(stranger);
        assertFalse("stranger left open", stranger.isOpen());
        assertFalse("listener kept for the client", l.closed);
        // the client itself still gets through
        l.accept(from("127.0.0.1"));
        assertTrue("listener released once the client connected", l.closed);
        r = cmd("STOR up.bin");
        assertTrue(r, r.startsWith("150"));
    }

    // ── PORT and EPRT ──

    @Test
    public void activeModeWillNotConnectToAPrivilegedPort() {
        // 127.0.0.1:21 is the host's own FTP port; 127.0.0.1:22 its ssh
        String r = cmd("PORT 127,0,0,1,0,22");
        assertTrue(r, r.startsWith("501"));
        r = cmd("EPRT |1|127.0.0.1|22|");
        assertTrue(r, r.startsWith("501"));
        r = cmd("PORT 127,0,0,1,4,0");
        assertTrue("1024 is not privileged: " + r, r.startsWith("200"));
        r = cmd("EPRT |1|127.0.0.1|1023|");
        assertTrue(r, r.startsWith("501"));
        r = cmd("EPRT |1|127.0.0.1|1024|");
        assertTrue(r, r.startsWith("200"));
    }

    // ── RNTO ──

    @Test
    public void renameTargetIsAuthorisedToo() throws Exception {
        Files.write(root.resolve("a.txt"), new byte[3]);
        Files.createDirectories(root.resolve("protected"));
        String r = cmd("RNFR /a.txt");
        assertTrue(r, r.startsWith("350"));
        r = cmd("RNTO /protected/a.txt");
        assertTrue(r, r.startsWith("550"));
        assertTrue(Files.exists(root.resolve("a.txt")));
        assertFalse(Files.exists(root.resolve("protected/a.txt")));
    }

    // ── what a command line may hold ──

    @Test
    public void controlCharactersInAnArgumentAreRefused() throws Exception {
        String r = cmd("MKD x\n250 forged");
        assertTrue(r, r.startsWith("500") || r.startsWith("501"));
        assertEquals("one reply and no forged line: " + r, 1, control.getResponses().size());
        assertEquals(0, fileCount());
    }

    @Test
    public void nulInAnArgumentIsRefused() throws Exception {
        String r = cmd("MKD x\u0000y");
        assertTrue(r, r.startsWith("500") || r.startsWith("501"));
        assertEquals(0, fileCount());
    }

    // ── quoting a name in a 257 reply (RFC 959 section 4.1.3) ──

    @Test
    public void aQuoteInTheWorkingDirectoryIsDoubled() throws Exception {
        Files.createDirectories(root.resolve("a\"b"));
        String r = cmd("CWD a\"b");
        assertTrue(r, r.startsWith("250"));
        r = cmd("PWD");
        assertTrue(r, r.startsWith("257 \"/a\"\"b\""));
    }
}
