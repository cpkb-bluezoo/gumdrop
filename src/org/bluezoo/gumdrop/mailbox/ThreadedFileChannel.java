/*
 * BufferedAsyncMessageContent.java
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
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An asynchronous file channel over the plain channel of a file system that
 * has no asynchronous ones. Each operation runs on a thread of a small pool
 * shared by all such channels, so the caller never waits, and its completion
 * handler runs on that thread, as the handlers of the JDK's own channels do.
 *
 * <p>The plain channel has one position, so operations run one at a time on
 * each channel. Locks are not offered: no mailbox takes one on these channels.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class ThreadedFileChannel extends AsynchronousFileChannel {

    private static final int THREADS =
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));

    private static final ThreadPoolExecutor POOL = createPool();

    private static ThreadPoolExecutor createPool() {
        final AtomicInteger count = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(THREADS, THREADS, 30,
                TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r,
                                "gumdrop-mailbox-io-" + count.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    }
                });
        // idle threads end, so a server that never meets such a file system
        // keeps none
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private final SeekableByteChannel channel;

    private ThreadedFileChannel(SeekableByteChannel channel) {
        this.channel = channel;
    }

    static ThreadedFileChannel create(Path path, OpenOption... options)
            throws IOException {
        Set<OpenOption> set = new HashSet<OpenOption>(Arrays.asList(options));
        return new ThreadedFileChannel(Files.newByteChannel(path, set));
    }

    @Override
    public long size() throws IOException {
        synchronized (channel) {
            return channel.size();
        }
    }

    @Override
    public AsynchronousFileChannel truncate(long size) throws IOException {
        synchronized (channel) {
            channel.truncate(size);
        }
        return this;
    }

    @Override
    public void force(boolean metaData) throws IOException {
        synchronized (channel) {
            if (channel instanceof FileChannel) {
                ((FileChannel) channel).force(metaData);
            }
        }
    }

    @Override
    public <A> void lock(long position, long size, boolean shared, A attachment,
            CompletionHandler<FileLock, ? super A> handler) {
        throw new UnsupportedOperationException();
    }

    @Override
    public Future<FileLock> lock(long position, long size, boolean shared) {
        throw new UnsupportedOperationException();
    }

    @Override
    public FileLock tryLock(long position, long size, boolean shared) throws IOException {
        throw new UnsupportedOperationException();
    }

    private int readAt(ByteBuffer dst, long position) throws IOException {
        synchronized (channel) {
            channel.position(position);
            return channel.read(dst);
        }
    }

    private int writeAt(ByteBuffer src, long position) throws IOException {
        synchronized (channel) {
            channel.position(position);
            return channel.write(src);
        }
    }

    @Override
    public <A> void read(final ByteBuffer dst, final long position, final A attachment,
            final CompletionHandler<Integer, ? super A> handler) {
        if (position < 0) {
            throw new IllegalArgumentException("Negative position");
        }
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                int n;
                try {
                    n = readAt(dst, position);
                } catch (IOException | RuntimeException e) {
                    handler.failed(e, attachment);
                    return;
                }
                handler.completed(Integer.valueOf(n), attachment);
            }
        });
    }

    @Override
    public Future<Integer> read(final ByteBuffer dst, final long position) {
        if (position < 0) {
            throw new IllegalArgumentException("Negative position");
        }
        return POOL.submit(new Callable<Integer>() {
            @Override
            public Integer call() throws IOException {
                return Integer.valueOf(readAt(dst, position));
            }
        });
    }

    @Override
    public <A> void write(final ByteBuffer src, final long position, final A attachment,
            final CompletionHandler<Integer, ? super A> handler) {
        if (position < 0) {
            throw new IllegalArgumentException("Negative position");
        }
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                int n;
                try {
                    n = writeAt(src, position);
                } catch (IOException | RuntimeException e) {
                    handler.failed(e, attachment);
                    return;
                }
                handler.completed(Integer.valueOf(n), attachment);
            }
        });
    }

    @Override
    public Future<Integer> write(final ByteBuffer src, final long position) {
        if (position < 0) {
            throw new IllegalArgumentException("Negative position");
        }
        return POOL.submit(new Callable<Integer>() {
            @Override
            public Integer call() throws IOException {
                return Integer.valueOf(writeAt(src, position));
            }
        });
    }

    @Override
    public boolean isOpen() {
        return channel.isOpen();
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

}
