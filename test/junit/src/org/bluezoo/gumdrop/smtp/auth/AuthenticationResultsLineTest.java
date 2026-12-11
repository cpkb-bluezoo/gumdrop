/*
 * ArcAuthenticationResults.java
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

package org.bluezoo.gumdrop.smtp.auth;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * The plain {@code Authentication-Results} line (RFC 8601).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class AuthenticationResultsLineTest {

    @Test
    public void theLineCarriesTheVerdictsWithoutAnArcInstance() {
        ArcAuthenticationResults results = new ArcAuthenticationResults();
        results.setAuthservId("mx.example.com");
        results.setSpf(SpfResult.PASS, "example.org");
        results.setDkim(DkimResult.PASS, "example.org");
        results.setDmarc(DmarcResult.PASS, DmarcPolicy.REJECT);
        assertEquals("Authentication-Results: mx.example.com; spf=pass smtp.mailfrom=example.org;"
                + " dkim=pass header.d=example.org; dmarc=pass (policy=reject)\r\n",
                results.formatAuthenticationResultsLine());
    }

    @Test
    public void aServerThatCheckedNothingSaysNone() {
        ArcAuthenticationResults results = new ArcAuthenticationResults();
        results.setAuthservId("mx.example.com");
        assertEquals("Authentication-Results: mx.example.com; none\r\n",
                results.formatAuthenticationResultsLine());
    }

    @Test
    public void aDomainThatCouldEndTheHeaderIsLeftOut() {
        ArcAuthenticationResults results = new ArcAuthenticationResults();
        results.setAuthservId("mx.example.com");
        results.setSpf(SpfResult.FAIL, "evil.example\r\nBcc: x@example.com");
        assertEquals("Authentication-Results: mx.example.com; spf=fail\r\n",
                results.formatAuthenticationResultsLine());
    }
}
