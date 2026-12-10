/*
 * ClientEndpointCloseRaceTest.java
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


package org.bluezoo.gumdrop;

import java.lang.reflect.Field;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import org.bluezoo.gumdrop.testsupport.InlineSelectorLoop;

import static org.junit.Assert.assertNull;

/**
 * An application thread may close a client while its loop reports the
 * connection gone.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class ClientEndpointCloseRaceTest {

    private static final int ROUNDS = 200000;

    @Test(timeout = 60000)
    public void closingFromTwoThreadsAtOnceIsSafe() throws Exception {
        Gumdrop gumdrop = Gumdrop.embedded(new InlineSelectorLoop(), new Executor() {
            @Override
            public void execute(Runnable task) {
                task.run();
            }
        });
        Field field = ClientEndpoint.class.getDeclaredField("gumdrop");
        field.setAccessible(true);
        TcpTransportFactory factory = new TcpTransportFactory();
        final ClientEndpoint[] clients = new ClientEndpoint[ROUNDS];
        for (int i = 0; i < ROUNDS; i++) {
            // as left by connect()
            clients[i] = new ClientEndpoint(factory, "localhost", 25);
            field.set(clients[i], gumdrop);
        }
        final AtomicInteger arrivals = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Runnable closer = new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 0; i < ROUNDS && failure.get() == null; i++) {
                        // meet, so that both close the same client together
                        arrivals.incrementAndGet();
                        while (arrivals.get() < 2 * (i + 1) && failure.get() == null) {
                            Thread.onSpinWait();
                        }
                        clients[i].close();
                    }
                } catch (Throwable t) {
                    failure.set(t);
                }
            }
        };
        Thread first = new Thread(closer);
        Thread second = new Thread(closer);
        first.start();
        second.start();
        first.join();
        second.join();
        assertNull(failure.get());
    }
}
