/*
 * TransportFactoryKeySharePolicyTest.java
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

import org.junit.Test;

import static org.junit.Assert.assertTrue;

import org.bluezoo.gumdrop.testsupport.TestCertificates;
import org.bluezoo.gumdrop.tls.DtlsVersion;
import org.bluezoo.gumdrop.tls.TlsVersion;

/**
 * Plain TLS and DTLS servers answer with a group the client sent a key share
 * for, as QUIC servers do, so that putting a 384-bit group first in the
 * preference order does not cost every client a HelloRetryRequest.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class TransportFactoryKeySharePolicyTest {

    @Test
    public void tcpServerAcceptsAnOfferedKeyShare() throws Exception {
        TcpTransportFactory tcp = new TcpTransportFactory();
        tcp.setSecure(true);
        tcp.setTlsVersion(TlsVersion.TLS_1_3);
        tcp.setServerCredentials(TestCertificates.ec256().credentials());
        tcp.setTrustManager(TestCertificates.trustAll());
        tcp.start();
        assertTrue(tcp.buildServerConfig().isAcceptOfferedKeyShare());
    }

    @Test
    public void dtlsServerAcceptsAnOfferedKeyShareAndPassesItToTheEngine() throws Exception {
        UdpTransportFactory udp = new UdpTransportFactory();
        udp.setSecure(true);
        udp.setDtlsVersion(DtlsVersion.DTLS_1_3);
        udp.setServerCredentials(TestCertificates.ec256().credentials());
        udp.setTrustManager(TestCertificates.trustAll());
        udp.start();
        assertTrue(udp.getSharedServerConfig13().getBase().isAcceptOfferedKeyShare());
        assertTrue(udp.getSharedServerConfig13().copyBaseForEngine().isAcceptOfferedKeyShare());
    }
}
