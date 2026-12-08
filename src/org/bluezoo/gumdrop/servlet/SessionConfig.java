/*
 * SessionConfig.java
 * Copyright (C) 2025 Chris Burdess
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

package org.bluezoo.gumdrop.servlet;

import java.util.LinkedHashSet;
import java.util.Set;
import jakarta.servlet.SessionTrackingMode;

/**
 * Definition of a session-config.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class SessionConfig {

    /** The value of {@link #sessionTimeout} when none was given. */
    static final int UNSET = Integer.MIN_VALUE;

    /** In minutes; zero or less means sessions do not expire. */
    int sessionTimeout = UNSET;
    CookieConfig cookieConfig;
    Set<SessionTrackingMode> trackingModes = new LinkedHashSet<>();

    void addTrackingMode(SessionTrackingMode trackingMode) {
        trackingModes.add(trackingMode);
    }

}
