/*
 * CompareResultHandler.java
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

package org.bluezoo.gumdrop.ldap.client;

/**
 * Handler for compare operation results.
 * 
 * <p>The compare operation tests whether an entry contains a specific
 * attribute value without retrieving the entry.
 * 
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see LdapSession#compare
 * @see <a href="https://www.rfc-editor.org/rfc/rfc4511#section-4.10">RFC 4511 section 4.10 - Compare</a>
 */
public interface CompareResultHandler {

    /**
     * Called when the comparison matches.
     * 
     * <p>The entry contains the specified attribute value.
     * 
     * @param session operations for further directory access
     */
    void handleCompareTrue(LdapSession session);

    /**
     * Called when the comparison does not match.
     * 
     * <p>The entry does not contain the specified attribute value.
     * 
     * @param session operations for further directory access
     */
    void handleCompareFalse(LdapSession session);

    /**
     * Called when the compare operation fails.
     * 
     * <p>Common failure reasons include:
     * <ul>
     * <li>{@code NO_SUCH_OBJECT} - entry does not exist</li>
     * <li>{@code NO_SUCH_ATTRIBUTE} - attribute does not exist in entry</li>
     * <li>{@code INSUFFICIENT_ACCESS_RIGHTS} - not authorized</li>
     * </ul>
     * 
     * @param result the failure result
     * @param session operations for further directory access
     */
    void handleCompareFailure(LdapResult result, LdapSession session);

}

