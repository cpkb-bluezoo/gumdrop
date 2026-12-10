/*
 * AnyUserRealm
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

package org.bluezoo.gumdrop.smtp.server;

import java.util.Collections;
import java.util.Set;

import org.bluezoo.gumdrop.auth.SaslMechanism;
import org.bluezoo.gumdrop.auth.SynchronousRealm;

/**
 * A realm for delivery tests: every user exists except those named
 * "nobody...".
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class AnyUserRealm implements SynchronousRealm {

    @Override
    public boolean userExists(String username) {
        return !username.startsWith("nobody");
    }

    @Override
    public Set<SaslMechanism> getSupportedSASLMechanisms() {
        return Collections.emptySet();
    }

    @Override
    public boolean passwordMatch(String username, String password) {
        return false;
    }

    @Override
    public String getDigestHA1(String username, String realmName) {
        return null;
    }

    @Override
    public boolean isUserInRole(String username, String role) {
        return false;
    }
}
