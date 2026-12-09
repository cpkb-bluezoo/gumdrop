/*
 * FtpUploadQuotaTest.java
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.ftp.file.BasicFTPFileSystem;
import org.bluezoo.gumdrop.ftp.file.SimpleFTPHandler;
import org.bluezoo.gumdrop.quota.Quota;
import org.bluezoo.gumdrop.quota.QuotaManager;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;
import org.bluezoo.gumdrop.testsupport.StubSocketChannel;
import org.bluezoo.gumdrop.testsupport.TestGumdrop;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Uploads are held to the user's storage quota as the data arrives, and
 * what an upload replaces, and what a delete removes, is given back.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class FtpUploadQuotaTest {

    /** Usage kept in a {@link Quota}, as a real quota manager keeps it. */
    private static final class Usage implements QuotaManager {
        final Quota quota;

        Usage(long limit, long used) {
            quota = new Quota(limit, Quota.UNLIMITED);
            quota.setStorageUsed(used);
        }

        @Override public Quota getQuota(String u) { return quota; }
        @Override public void recalculateUsage(String u) { }
        @Override public boolean canStore(String u, long b) { return quota.canAddStorage(b); }
        @Override public boolean canStoreMessage(String u) { return true; }
        @Override public void recordBytesAdded(String u, long b) { quota.addStorageUsed(b); }
        @Override public void recordBytesRemoved(String u, long b) { quota.subtractStorageUsed(b); }
        @Override public void recordMessageAdded(String u, long s) { }
        @Override public void recordMessageRemoved(String u, long s) { }
        @Override public void setUserQuota(String u, long s, long m) { }
        @Override public void clearUserQuota(String u) { }
        @Override public boolean hasUserQuota(String u) { return true; }
        @Override public void saveUsageData() { }
        @Override public void loadUsageData() { }
    }

    private Path root;
    private FtpProtocolHandler handler;
    private RecordingStubEndpoint control;
    private MockFtpDataTransport transport;

    private void session(final Usage usage) throws Exception {
        MemoryFileSystem mem = MemoryFileSystem.create();
        root = mem.getPath("/srv/ftp");
        Files.createDirectories(root);
        Gumdrop gumdrop = TestGumdrop.create();
        FtpListener listener = new FtpListener();
        listener.start(gumdrop);
        BasicFTPFileSystem fs = new BasicFTPFileSystem(root, false);
        handler = new FtpProtocolHandler(listener, new SimpleFTPHandler(fs) {
            @Override
            public QuotaManager getQuotaManager() {
                return usage;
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
        handler.receive(ByteBuffer.wrap((command + "\r\n").getBytes(StandardCharsets.US_ASCII)));
        List<String> lines = control.getResponses();
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private String upload(String command, int size) throws Exception {
        String r = cmd("PASV");
        assertTrue(r, r.startsWith("227"));
        transport.lastListener().accept(new StubSocketChannel(
                new InetSocketAddress("127.0.0.1", 40000), new InetSocketAddress("127.0.0.1", 50000)));
        r = cmd(command);
        assertTrue(r, r.startsWith("150"));
        // sent in pieces, as a real client's would arrive
        int sent = 0;
        while (sent < size) {
            int n = Math.min(1024, size - sent);
            transport.lastEndpoint().handler.receive(ByteBuffer.wrap(new byte[n]));
            sent += n;
        }
        transport.lastEndpoint().handler.disconnected();
        return replies();
    }

    private String replies() {
        StringBuilder sb = new StringBuilder();
        for (String line : control.getResponses()) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    @Test
    public void uploadWithinTheQuotaIsCharged() throws Exception {
        Usage usage = new Usage(100000L, 0L);
        session(usage);
        upload("STOR a.bin", 3000);
        assertNotNull(control.findLineStartingWith("226"));
        assertEquals(3000L, usage.quota.getStorageUsed());
    }

    @Test
    public void uploadBeyondTheQuotaIsRefused() throws Exception {
        Usage usage = new Usage(5000L, 0L);
        session(usage);
        upload("STOR big.bin", 20000);
        assertNull(control.findLineStartingWith("226"));
        assertNotNull(control.findLineStartingWith("552"));
        assertTrue("used " + usage.quota.getStorageUsed(), usage.quota.getStorageUsed() <= 5000L);
        assertTrue(Files.size(root.resolve("big.bin")) <= 5000L);
    }

    @Test
    public void severalUploadsCannotTogetherPassTheQuota() throws Exception {
        Usage usage = new Usage(5000L, 0L);
        session(usage);
        upload("STOR a.bin", 3000);
        upload("STOR b.bin", 3000);
        assertNotNull(control.findLineStartingWith("552"));
        assertTrue("used " + usage.quota.getStorageUsed(), usage.quota.getStorageUsed() <= 5000L);
    }

    @Test
    public void replacingAFileGivesBackWhatItHeld() throws Exception {
        Usage usage = new Usage(100000L, 2000L);
        session(usage);
        Files.write(root.resolve("f.bin"), new byte[2000]);
        upload("STOR f.bin", 500);
        assertEquals(500L, usage.quota.getStorageUsed());
    }

    @Test
    public void appendIsCharged() throws Exception {
        Usage usage = new Usage(100000L, 2000L);
        session(usage);
        Files.write(root.resolve("f.bin"), new byte[2000]);
        upload("APPE f.bin", 500);
        assertEquals(2500L, usage.quota.getStorageUsed());
    }

    @Test
    public void deletingAFileGivesBackItsSize() throws Exception {
        Usage usage = new Usage(100000L, 2000L);
        session(usage);
        Files.write(root.resolve("f.bin"), new byte[2000]);
        String r = cmd("DELE f.bin");
        assertTrue(r, r.startsWith("250"));
        assertEquals(0L, usage.quota.getStorageUsed());
    }
}
