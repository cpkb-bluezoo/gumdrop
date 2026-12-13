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

package org.bluezoo.gumdrop.grpc;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.Collections;
import java.util.Random;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.Server;
import org.bluezoo.gumdrop.grpc.client.GrpcClient;
import org.bluezoo.gumdrop.grpc.client.GrpcClientCall;
import org.bluezoo.gumdrop.grpc.client.GrpcResponseHandler;
import org.bluezoo.gumdrop.grpc.proto.ProtoDefaultHandler;
import org.bluezoo.gumdrop.grpc.proto.ProtoFile;
import org.bluezoo.gumdrop.grpc.proto.ProtoFileParser;
import org.bluezoo.gumdrop.grpc.proto.ProtoMessageHandler;
import org.bluezoo.gumdrop.grpc.proto.ProtoModelSerializer;
import org.bluezoo.gumdrop.grpc.proto.ProtoParseException;
import org.bluezoo.gumdrop.grpc.server.GrpcCall;
import org.bluezoo.gumdrop.grpc.server.GrpcCallHandler;
import org.bluezoo.gumdrop.grpc.server.GrpcRequestHandler;
import org.bluezoo.gumdrop.grpc.server.GrpcResponseMessage;
import org.bluezoo.gumdrop.grpc.server.GrpcServer;
import org.bluezoo.gumdrop.http.HttpServer;
import org.bluezoo.gumdrop.http.HttpClient;
import org.bluezoo.gumdrop.http.client.HttpClientHandler;
import org.bluezoo.gumdrop.http.server.Http2Listener;
import org.bluezoo.gumdrop.AbstractServerIntegrationTest;
import org.bluezoo.protobuf.ByteBufferChannel;
import org.bluezoo.protobuf.ProtobufWriter;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * gRPC over a real connection with a message near the largest allowed, and
 * with a stream of messages far larger in total than either end holds, each
 * sent as the other side has room.
 *
 * <p>Integration test: opens loopback sockets.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class GrpcLargeTransferIntegrationTest extends AbstractServerIntegrationTest {

    private static final int PORT = 18097;
    private static final String PATH = "/large.Echo/Echo";
    private static final String PROTO = "syntax = \"proto3\";\n"
            + "package large;\n"
            + "message Chunk { bytes data = 1; }\n"
            + "service Echo { rpc Echo(stream Chunk) returns (stream Chunk); }\n";

    private static ProtoFile proto() {
        try {
            return ProtoFileParser.parse(PROTO);
        } catch (ProtoParseException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] chunk(int index, int size) {
        // incompressible, so that the connection carries all of it
        byte[] data = new byte[size];
        new Random(index).nextBytes(data);
        return data;
    }

    /** Gathers one message's bytes field, to be told when it is whole. */
    private abstract static class Chunks extends ProtoDefaultHandler implements GrpcCallHandler {
        private ByteBuffer data = ByteBuffer.allocate(0);

        @Override
        public void field(String name, Object value) {
            data = ByteBuffer.wrap((byte[]) value);
        }

        @Override
        public void endMessage() throws ProtoParseException {
            whole(data);
            data = ByteBuffer.allocate(0);
        }

        abstract void whole(ByteBuffer data);
    }

    private static final class Echo implements GrpcServer {
        @Override
        public boolean isStreamingSupported() {
            return true;
        }

        @Override
        public ProtoMessageHandler startCall(String path, final GrpcCall call) {
            return new Chunks() {
                @Override
                void whole(ByteBuffer data) {
                    byte[] bytes = new byte[data.remaining()];
                    data.get(bytes);
                    try {
                        GrpcResponseMessage reply = call.openMessage("large.Chunk");
                        reply.getSerializer().field(reply.getWriter(), "data", bytes);
                        reply.complete();
                    } catch (IOException e) {
                        call.sendError(e);
                        return;
                    }
                    if (!call.isReady()) {
                        call.pauseRequests();
                        call.onReady(new Runnable() {
                            @Override
                            public void run() {
                                call.resumeRequests();
                            }
                        });
                    }
                }

                @Override
                public void endRequests() {
                    call.close();
                }
            };
        }
    }

    @Override
    protected Collection<? extends Server> buildServers() throws Exception {
        return Collections.singletonList(HttpServer.compose()
                .listener(new Http2Listener()
                        .port(PORT)
                        .addresses(InetAddress.getByName("::1")))
                .streamHandler(new GrpcRequestHandler(proto(), new Echo()))
                .server());
    }

    @Test
    public void aMessageNearTheLargestEchoesWhole() throws Exception {
        echo(1, 4 * 1024 * 1024 - 1024);
    }

    @Test
    public void aLongStreamOfMessagesEchoesWhole() throws Exception {
        echo(256, 64 * 1024);
    }

    @Test
    public void aClientPausingItsResponsesGetsAll() throws Exception {
        pauseEvery = 16;
        echo(256, 64 * 1024);
        assertTrue(whilePaused + " messages delivered while paused", whilePaused <= 64);
    }

    private int pauseEvery;
    private volatile boolean paused;
    private volatile int whilePaused;

    private void echo(final int count, final int size) throws Exception {
        HttpClient http = new HttpClient("::1", PORT);
        http.h2WithPriorKnowledge(true);
        final CountDownLatch connected = new CountDownLatch(1);
        http.connect(gumdrop, new HttpClientHandler() {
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
        try {
            assertTrue(connected.await(5, TimeUnit.SECONDS));
            final ProtoFile proto = proto();
            final CountDownLatch done = new CountDownLatch(1);
            final AtomicReference<String> failure = new AtomicReference<String>();
            final int[] received = new int[1];
            final AtomicReference<GrpcClientCall> made = new AtomicReference<GrpcClientCall>();
            final Timer timer = new Timer(true);
            final Chunks replies = new Chunks() {
                @Override
                void whole(ByteBuffer data) {
                    if (!data.equals(ByteBuffer.wrap(chunk(received[0], size)))) {
                        failure.compareAndSet(null, "message " + received[0] + " differs");
                    }
                    received[0]++;
                    if (paused) {
                        whilePaused++;
                    } else if (pauseEvery > 0 && received[0] % pauseEvery == 0
                            && received[0] < count) {
                        pauseBriefly(made.get(), timer);
                    }
                }
            };
            final GrpcClientCall call = new GrpcClient(proto).call(http, PATH,
                    new GrpcResponseHandler() {
                        @Override
                        public ProtoMessageHandler startMessage(String typeName) {
                            return replies;
                        }

                        @Override
                        public void onComplete(int status, String message) {
                            if (status != 0) {
                                failure.compareAndSet(null, status + " " + message);
                            }
                            done.countDown();
                        }

                        @Override
                        public void onError(Exception e) {
                            failure.compareAndSet(null, String.valueOf(e));
                            done.countDown();
                        }
                    });
            made.set(call);
            new Runnable() {
                private int sent;

                @Override
                public void run() {
                    while (sent < count && call.isReady()) {
                        call.send(serialise(proto, chunk(sent, size)));
                        sent++;
                    }
                    if (sent < count) {
                        call.onReady(this);
                    } else {
                        call.halfClose();
                    }
                }
            }.run();

            boolean finished = done.await(30, TimeUnit.SECONDS);
            assertTrue("stalled after " + received[0] + " messages", finished);
            assertNull(failure.get(), failure.get());
            assertEquals(count, received[0]);
        } finally {
            http.close();
        }
    }

    private void pauseBriefly(final GrpcClientCall call, Timer timer) {
        paused = true;
        call.pauseResponses();
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                paused = false;
                call.resumeResponses();
            }
        }, 20L);
    }

    private static ByteBuffer serialise(ProtoFile proto, byte[] data) {
        try {
            ByteBufferChannel channel = new ByteBufferChannel(data.length + 16);
            ProtobufWriter writer = new ProtobufWriter(channel);
            ProtoModelSerializer serializer = new ProtoModelSerializer(proto);
            serializer.startMessage(writer, "large.Chunk");
            serializer.field(writer, "data", data);
            serializer.endMessage();
            return channel.toByteBuffer();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
