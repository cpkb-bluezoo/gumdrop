/*
 * HTTP3ClientIntegrationTest.java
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

package org.bluezoo.gumdrop.webdav;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.bluezoo.gumdrop.AbstractServerIntegrationTest;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.Server;
import org.bluezoo.gumdrop.http.HttpClient;
import org.bluezoo.gumdrop.http.HttpMethod;
import org.bluezoo.gumdrop.http.HttpServer;
import org.bluezoo.gumdrop.http.HttpVersion;
import org.bluezoo.gumdrop.http.client.DefaultHttpResponseHandler;
import org.bluezoo.gumdrop.http.client.HttpClientHandler;
import org.bluezoo.gumdrop.http.client.HttpRequest;
import org.bluezoo.gumdrop.http.server.Http2Listener;
import org.bluezoo.gumdrop.webdav.server.WebDAVRequestHandler;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * WebDAV over a real connection with a file far larger than either end holds,
 * written and read back, and a listing of a large collection.
 *
 * <p>Integration test: opens loopback sockets and uses a temporary directory.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class WebDAVLargeTransferIntegrationTest extends AbstractServerIntegrationTest {

    private static final int PORT = 18099;
    private static final int SIZE = 32 * 1024 * 1024;
    private static final int FILES = 5000;

    private Path root;

    @Override
    protected Collection<? extends Server> buildServers() throws Exception {
        root = Files.createTempDirectory("webdav-large");
        Path many = Files.createDirectory(root.resolve("many"));
        for (int i = 0; i < FILES; i++) {
            Files.createFile(many.resolve("file" + i + ".txt"));
        }
        return Collections.singletonList(HttpServer.compose()
                .listener(new Http2Listener()
                        .port(PORT)
                        .addresses(InetAddress.getByName("::1")))
                .streamHandler(WebDAVRequestHandler.builder()
                        .rootPath(root)
                        .allowWrite(true)
                        .webdavEnabled(true)
                        .build())
                .server());
    }

    @Override
    public void stopServer() throws Exception {
        super.stopServer();
        try {
            delete(root);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void delete(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(path)) {
                for (Path entry : entries) {
                    delete(entry);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    /** Keeps the status, the length, and the body where asked. */
    private static final class Reply extends DefaultHttpResponseHandler {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> failure = new AtomicReference<String>();
        volatile int status;
        ByteBuffer keep;
        volatile long length;

        @Override
        public void status(int code) {
            status = code;
        }

        @Override
        public void bodyContent(ByteBuffer data) {
            length += data.remaining();
            if (keep != null) {
                keep.put(data);
            }
            data.position(data.limit());
        }

        @Override
        public void endMessage() {
            done.countDown();
        }

        @Override
        public void failed(Exception cause) {
            failure.set(String.valueOf(cause));
            done.countDown();
        }

        void await() throws InterruptedException {
            boolean finished = done.await(30, TimeUnit.SECONDS);
            assertTrue("stalled after " + length, finished);
            assertNull(failure.get(), failure.get());
        }
    }

    @Test
    public void aLargeFileRoundTripsOverHttp1() throws Exception {
        roundTrip(false);
    }

    @Test
    public void aLargeFileRoundTripsOverHttp2() throws Exception {
        roundTrip(true);
    }

    @Test
    public void aLargeCollectionIsListedOverHttp1() throws Exception {
        list(false);
    }

    @Test
    public void aLargeCollectionIsListedOverHttp2() throws Exception {
        list(true);
    }

    private void roundTrip(boolean h2) throws Exception {
        byte[] content = new byte[SIZE];
        new Random(1).nextBytes(content);
        HttpClient client = connect(h2);
        try {
            Reply put = new Reply();
            final HttpRequest request = client.request(HttpMethod.of("PUT"), "/big.bin", put);
            request.header("Content-Length", Integer.toString(SIZE));
            final ByteBuffer data = ByteBuffer.wrap(content);
            new Runnable() {
                @Override
                public void run() {
                    request.bodyContent(data);
                    if (data.hasRemaining()) {
                        request.onWritable(this);
                    } else {
                        request.endMessage();
                    }
                }
            }.run();
            put.await();
            assertEquals(201, put.status);
            assertArrayEquals(content, Files.readAllBytes(root.resolve("big.bin")));

            Reply get = new Reply();
            get.keep = ByteBuffer.allocate(SIZE);
            client.get("/big.bin", get).endMessage();
            get.await();
            assertEquals(200, get.status);
            assertEquals(SIZE, get.length);
            assertTrue(Arrays.equals(content, get.keep.array()));
        } finally {
            client.close();
        }
    }

    private void list(boolean h2) throws Exception {
        HttpClient client = connect(h2);
        try {
            Reply listing = new Reply();
            listing.keep = ByteBuffer.allocate(8 * 1024 * 1024);
            HttpRequest request = client.request(HttpMethod.of("PROPFIND"), "/many/", listing);
            request.header("Depth", "1");
            request.endMessage();
            listing.await();
            assertEquals(207, listing.status);
            String xml = new String(listing.keep.array(), 0, listing.keep.position(),
                    StandardCharsets.UTF_8);
            // the collection and each of its members
            int responses = 0;
            for (int at = xml.indexOf("</D:response>"); at >= 0;
                    at = xml.indexOf("</D:response>", at + 1)) {
                responses++;
            }
            assertEquals(FILES + 1, responses);
        } finally {
            client.close();
        }
    }

    private HttpClient connect(boolean h2) throws Exception {
        HttpClient client = new HttpClient("::1", PORT);
        client.altSvcEnabled(false);
        if (h2) {
            client.h2WithPriorKnowledge(true);
        } else {
            client.versions(HttpVersion.HTTP_1_1);
        }
        final CountDownLatch connected = new CountDownLatch(1);
        client.connect(gumdrop, new HttpClientHandler() {
            @Override
            public void onConnected(Endpoint endpoint) {
                connected.countDown();
            }

            @Override
            public void onSecurityEstablished(SecurityInfo info) {
            }

            @Override
            public void onError(Exception cause) {
                connected.countDown();
            }

            @Override
            public void onDisconnected() {
            }
        });
        assertTrue(connected.await(5, TimeUnit.SECONDS));
        return client;
    }
}
