/*
 * EcnReceiver.java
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

package org.bluezoo.gumdrop.quic;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.DatagramChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Reads datagrams with their ECN codepoint (RFC 3168), which {@code
 * DatagramChannel} does not deliver, by calling {@code recvmsg} on its
 * socket.
 *
 * <p>Available on 64-bit Linux when this module has native access ({@code
 * --enable-native-access}); {@link #open} returns null otherwise, without
 * touching anything restricted, and the channel is read as usual.
 *
 * <p>The JDK keeps a channel's file descriptor to itself, so it is found
 * among the process's own as the UDP socket bound to the channel's address.
 *
 * <p>{@link #release} must be called before the channel is closed, after
 * which the descriptor number may belong to something else.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class EcnReceiver {

    private static final Logger LOGGER = Logger.getLogger(EcnReceiver.class.getName());

    // Linux values
    private static final int AF_INET = 2;
    private static final int AF_INET6 = 10;
    private static final int SOCK_DGRAM = 2;
    private static final int SOL_SOCKET = 1;
    private static final int SO_TYPE = 3;
    private static final int IPPROTO_IP = 0;
    private static final int IP_TOS = 1;
    private static final int IP_RECVTOS = 13;
    private static final int IPPROTO_IPV6 = 41;
    private static final int IPV6_RECVTCLASS = 66;
    private static final int IPV6_TCLASS = 67;
    private static final int EINTR = 4;
    private static final int EAGAIN = 11;

    // struct msghdr, struct cmsghdr and struct sockaddr_storage
    private static final long MSG_SIZE = 56;
    private static final long MSG_NAME = 0;
    private static final long MSG_NAMELEN = 8;
    private static final long MSG_IOV = 16;
    private static final long MSG_IOVLEN = 24;
    private static final long MSG_CONTROL = 32;
    private static final long MSG_CONTROLLEN = 40;
    private static final long CMSG_HEADER = 16;
    private static final int ADDRESS_SIZE = 128;
    private static final int CONTROL_SIZE = 128;
    private static final int DATA_SIZE = 65536;

    private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT_UNALIGNED;
    private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED;
    private static final ValueLayout.OfShort SHORT = ValueLayout.JAVA_SHORT_UNALIGNED;

    private final int descriptor;
    private final MemorySegment message;
    private final MemorySegment vector;
    private final MemorySegment data;
    private final MemorySegment address;
    private final MemorySegment control;
    private final MemorySegment state;
    private int ecn;
    private boolean released;

    /** The C library calls, linked once and only where they may be. */
    private static final class Native {

        static final StructLayout CALL_STATE = Linker.Option.captureStateLayout();
        static final VarHandle ERRNO =
                CALL_STATE.varHandle(MemoryLayout.PathElement.groupElement("errno"));
        static final MethodHandle RECVMSG;
        static final MethodHandle SETSOCKOPT;
        static final MethodHandle GETSOCKOPT;
        static final MethodHandle GETSOCKNAME;

        static {
            Linker linker = Linker.nativeLinker();
            SymbolLookup library = linker.defaultLookup();
            RECVMSG = linker.downcallHandle(library.findOrThrow("recvmsg"),
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT),
                    Linker.Option.captureCallState("errno"));
            SETSOCKOPT = linker.downcallHandle(library.findOrThrow("setsockopt"),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            GETSOCKOPT = linker.downcallHandle(library.findOrThrow("getsockopt"),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            GETSOCKNAME = linker.downcallHandle(library.findOrThrow("getsockname"),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
        }
    }

    private EcnReceiver(int descriptor) {
        this.descriptor = descriptor;
        Arena arena = Arena.ofAuto();
        message = arena.allocate(MSG_SIZE, 8);
        vector = arena.allocate(16, 8);
        data = arena.allocate(DATA_SIZE, 8);
        address = arena.allocate(ADDRESS_SIZE, 8);
        control = arena.allocate(CONTROL_SIZE, 8);
        state = arena.allocate(Native.CALL_STATE);
        vector.set(ValueLayout.ADDRESS, 0, data);
        vector.set(LONG, 8, DATA_SIZE);
    }

    private static boolean supported() {
        String arch = System.getProperty("os.arch");
        return "Linux".equals(System.getProperty("os.name"))
                && ("amd64".equals(arch) || "aarch64".equals(arch))
                && ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
                && EcnReceiver.class.getModule().isNativeAccessEnabled();
    }

    /**
     * Starts reading the codepoints of what a bound channel receives.
     *
     * @return the receiver, or null if they cannot be read here
     */
    static EcnReceiver open(DatagramChannel channel) {
        if (!supported()) {
            return null;
        }
        try {
            InetSocketAddress local = (InetSocketAddress) channel.getLocalAddress();
            if (local == null) {
                return null;
            }
            try (Arena arena = Arena.ofConfined()) {
                int descriptor = find(arena, local);
                if (descriptor < 0 || !request(arena, descriptor)) {
                    return null;
                }
                return new EcnReceiver(descriptor);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, t.toString(), t);
            return null;
        }
    }

    // Returns the one UDP socket of this process bound to the address, or -1.
    private static int find(Arena arena, InetSocketAddress local) throws Throwable {
        int found = -1;
        MemorySegment name = arena.allocate(ADDRESS_SIZE, 8);
        MemorySegment length = arena.allocate(ValueLayout.JAVA_INT);
        MemorySegment type = arena.allocate(ValueLayout.JAVA_INT);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(Paths.get("/proc/self/fd"))) {
            for (Path entry : entries) {
                int fd = Integer.parseInt(entry.getFileName().toString());
                length.set(ValueLayout.JAVA_INT, 0, 4);
                int result = (int) Native.GETSOCKOPT.invokeExact(fd, SOL_SOCKET, SO_TYPE, type, length);
                if (result != 0 || type.get(ValueLayout.JAVA_INT, 0) != SOCK_DGRAM) {
                    continue;
                }
                length.set(ValueLayout.JAVA_INT, 0, ADDRESS_SIZE);
                result = (int) Native.GETSOCKNAME.invokeExact(fd, name, length);
                if (result == 0 && local.equals(socketAddress(name))) {
                    if (found >= 0) {
                        return -1; // two share the address: cannot tell
                    }
                    found = fd;
                }
            }
        }
        return found;
    }

    // Asks for the type-of-service or traffic class with each datagram.
    private static boolean request(Arena arena, int descriptor) throws Throwable {
        MemorySegment on = arena.allocateFrom(ValueLayout.JAVA_INT, 1);
        // fails on an IPv4 socket, which is fine; a dual-stack one needs both
        int six = (int) Native.SETSOCKOPT.invokeExact(descriptor, IPPROTO_IPV6, IPV6_RECVTCLASS, on, 4);
        int four = (int) Native.SETSOCKOPT.invokeExact(descriptor, IPPROTO_IP, IP_RECVTOS, on, 4);
        return four == 0 || six == 0;
    }

    // Reads a struct sockaddr_in or sockaddr_in6, or returns null.
    private static InetSocketAddress socketAddress(MemorySegment name) throws IOException {
        int family = name.get(SHORT, 0);
        if (family != AF_INET && family != AF_INET6) {
            return null;
        }
        int port = ((name.get(ValueLayout.JAVA_BYTE, 2) & 0xff) << 8) | (name.get(ValueLayout.JAVA_BYTE, 3) & 0xff);
        byte[] bytes = new byte[family == AF_INET ? 4 : 16];
        MemorySegment.copy(name, ValueLayout.JAVA_BYTE, family == AF_INET ? 4 : 8, bytes, 0, bytes.length);
        InetAddress host = InetAddress.getByAddress(bytes);
        int scope = family == AF_INET6 ? name.get(INT, 24) : 0;
        if (scope != 0 && host instanceof Inet6Address) {
            host = Inet6Address.getByAddress(null, bytes, scope);
        }
        return new InetSocketAddress(host, port);
    }

    /**
     * Reads one datagram, if one waits, as {@link DatagramChannel#receive}
     * does.
     *
     * @param dst where it goes; what does not fit is dropped
     * @return the sender, or null if nothing waits or this is released
     * @throws IOException if reading fails
     */
    synchronized InetSocketAddress receive(ByteBuffer dst) throws IOException {
        if (released) {
            return null;
        }
        message.fill((byte) 0);
        message.set(ValueLayout.ADDRESS, MSG_NAME, address);
        message.set(INT, MSG_NAMELEN, ADDRESS_SIZE);
        message.set(ValueLayout.ADDRESS, MSG_IOV, vector);
        message.set(LONG, MSG_IOVLEN, 1);
        message.set(ValueLayout.ADDRESS, MSG_CONTROL, control);
        message.set(LONG, MSG_CONTROLLEN, CONTROL_SIZE);
        long read;
        try {
            // the channel is non-blocking, and so is its descriptor
            read = (long) Native.RECVMSG.invokeExact(state, descriptor, message, 0);
        } catch (Throwable t) {
            throw new IOException(t);
        }
        if (read < 0) {
            int error = (int) Native.ERRNO.get(state, 0L);
            if (error == EAGAIN || error == EINTR) {
                return null;
            }
            throw new IOException("recvmsg: errno " + error);
        }
        ecn = codepoint();
        int length = (int) Math.min(read, dst.remaining());
        MemorySegment.copy(data, 0, MemorySegment.ofBuffer(dst), 0, length);
        dst.position(dst.position() + length);
        return socketAddress(address);
    }

    // Finds the codepoint among the control messages.
    private int codepoint() {
        long end = message.get(LONG, MSG_CONTROLLEN);
        long at = 0;
        while (at + CMSG_HEADER <= end) {
            long length = control.get(LONG, at);
            int level = control.get(INT, at + 8);
            int type = control.get(INT, at + 12);
            if (length < CMSG_HEADER || at + length > end) {
                break;
            }
            if ((level == IPPROTO_IP && type == IP_TOS) || (level == IPPROTO_IPV6 && type == IPV6_TCLASS)) {
                return control.get(ValueLayout.JAVA_BYTE, at + CMSG_HEADER) & 3;
            }
            at += (length + 7) & ~7L;
        }
        return 0;
    }

    /**
     * Returns the ECN field of the datagram last read: 0 not ECN-capable,
     * 1 ECT(1), 2 ECT(0), 3 congestion experienced.
     */
    synchronized int getEcn() {
        return ecn;
    }

    /** Stops using the descriptor. */
    synchronized void release() {
        released = true;
    }
}
