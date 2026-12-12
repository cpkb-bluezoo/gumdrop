/*
 * DavConstants.java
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

/**
 * WebDAV (RFC 4918) constants, plus RFC 3744 (WebDAV ACL) constants
 * used when a {@link org.bluezoo.gumdrop.auth.Realm} is configured.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc4918">RFC 4918</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc3744">RFC 3744</a>
 */
final class DavConstants {

    private DavConstants() {
        // Utility class
    }

    // -------------------------------------------------------------------------
    // Namespace (RFC 4918 section 12)
    // -------------------------------------------------------------------------

    /** The DAV: namespace URI (RFC 4918 section 12) */
    static final String NAMESPACE = "DAV:";

    /** Default namespace prefix for DAV elements */
    static final String PREFIX = "D";

    // -------------------------------------------------------------------------
    // HTTP Headers (RFC 4918 section 10)
    // -------------------------------------------------------------------------

    static final String HEADER_DAV = "DAV";
    /** Depth header (RFC 4918 section 10.2) */
    static final String HEADER_DEPTH = "Depth";
    /** Destination header (RFC 4918 section 10.3) */
    static final String HEADER_DESTINATION = "Destination";
    /** If header (RFC 4918 section 10.4) */
    static final String HEADER_IF = "If";
    /** Lock-Token header (RFC 4918 section 10.5) */
    static final String HEADER_LOCK_TOKEN = "Lock-Token";
    /** Overwrite header (RFC 4918 section 10.6) */
    static final String HEADER_OVERWRITE = "Overwrite";
    /** Timeout header (RFC 4918 section 10.7) */
    static final String HEADER_TIMEOUT = "Timeout";

    // -------------------------------------------------------------------------
    // Depth Values (RFC 4918 section 10.2)
    // -------------------------------------------------------------------------

    static final int DEPTH_0 = 0;
    static final int DEPTH_1 = 1;
    static final int DEPTH_INFINITY = Integer.MAX_VALUE;

    // -------------------------------------------------------------------------
    // Element Names (RFC 4918 section 14)
    // -------------------------------------------------------------------------

    // Request elements (section 14)
    static final String ELEM_PROPFIND = "propfind";
    static final String ELEM_PROPERTYUPDATE = "propertyupdate";
    static final String ELEM_LOCKINFO = "lockinfo";

    // PROPFIND request types (section 14.20)
    static final String ELEM_ALLPROP = "allprop";
    static final String ELEM_INCLUDE = "include";
    static final String ELEM_PROPNAME = "propname";
    static final String ELEM_PROP = "prop";

    // PROPPATCH elements (section 14.19)
    static final String ELEM_SET = "set";
    static final String ELEM_REMOVE = "remove";

    // Response elements (section 13 Multi-Status)
    static final String ELEM_MULTISTATUS = "multistatus";
    static final String ELEM_RESPONSE = "response";
    static final String ELEM_HREF = "href";
    static final String ELEM_PROPSTAT = "propstat";
    static final String ELEM_STATUS = "status";
    static final String ELEM_ERROR = "error";
    static final String ELEM_RESPONSEDESCRIPTION = "responsedescription";

    // Lock elements (section 14.1-14.26)
    static final String ELEM_LOCKSCOPE = "lockscope";
    static final String ELEM_LOCKTYPE = "locktype";
    static final String ELEM_OWNER = "owner";
    static final String ELEM_LOCKDISCOVERY = "lockdiscovery";
    static final String ELEM_ACTIVELOCK = "activelock";
    static final String ELEM_LOCKTOKEN = "locktoken";
    static final String ELEM_TIMEOUT = "timeout";
    static final String ELEM_DEPTH = "depth";
    static final String ELEM_LOCKROOT = "lockroot";
    static final String ELEM_EXCLUSIVE = "exclusive";
    static final String ELEM_SHARED = "shared";
    static final String ELEM_WRITE = "write";
    static final String ELEM_SUPPORTEDLOCK = "supportedlock";
    static final String ELEM_LOCKENTRY = "lockentry";
    static final String ELEM_COLLECTION = "collection";

    // -------------------------------------------------------------------------
    // Live Properties (RFC 4918 section 15)
    // -------------------------------------------------------------------------

    static final String PROP_CREATIONDATE = "creationdate";
    static final String PROP_DISPLAYNAME = "displayname";
    static final String PROP_GETCONTENTLANGUAGE = "getcontentlanguage";
    static final String PROP_GETCONTENTLENGTH = "getcontentlength";
    static final String PROP_GETCONTENTTYPE = "getcontenttype";
    static final String PROP_GETETAG = "getetag";
    static final String PROP_GETLASTMODIFIED = "getlastmodified";
    static final String PROP_LOCKDISCOVERY = "lockdiscovery";
    static final String PROP_RESOURCETYPE = "resourcetype";
    static final String PROP_SOURCE = "source";
    static final String PROP_SUPPORTEDLOCK = "supportedlock";

    // -------------------------------------------------------------------------
    // RFC 3744 (WebDAV ACL) -- element names
    // -------------------------------------------------------------------------

    // Structural elements (section 5.5, section 5.3)
    static final String ELEM_ACL = "acl";
    static final String ELEM_ACE = "ace";
    static final String ELEM_PRINCIPAL = "principal";
    static final String ELEM_GRANT = "grant";
    static final String ELEM_DENY = "deny";
    static final String ELEM_PRIVILEGE = "privilege";
    static final String ELEM_SUPPORTED_PRIVILEGE = "supported-privilege";
    static final String ELEM_ABSTRACT = "abstract";
    static final String ELEM_DESCRIPTION = "description";
    // <principal> alternatives (section 5.5.1) not already covered by ELEM_HREF
    static final String ELEM_AUTHENTICATED = "authenticated";
    static final String ELEM_UNAUTHENTICATED = "unauthenticated";
    /** Both the {@code <principal><all/></principal>} alternative (section 5.5.1) and the {@code DAV:all} privilege (section 9.1) share this local name. */
    static final String ELEM_ALL = "all";

    // Privilege names (section 9). DAV:write (ELEM_WRITE) and DAV:all
    // (ELEM_ALL, same local name "all" as the <principal> alternative
    // above -- XML disambiguates by parent element, not name) are
    // already covered.
    static final String PRIV_READ = "read";
    static final String PRIV_WRITE_PROPERTIES = "write-properties";
    static final String PRIV_WRITE_CONTENT = "write-content";
    static final String PRIV_UNLOCK = "unlock";
    static final String PRIV_READ_ACL = "read-acl";
    static final String PRIV_READ_CURRENT_USER_PRIVILEGE_SET = "read-current-user-privilege-set";
    static final String PRIV_WRITE_ACL = "write-acl";
    static final String PRIV_BIND = "bind";
    static final String PRIV_UNBIND = "unbind";

    // Live properties (section 5)
    static final String PROP_OWNER = "owner"; // same local name as ELEM_OWNER (lock owner, section 14.17) -- reused
    static final String PROP_GROUP = "group";
    static final String PROP_SUPPORTED_PRIVILEGE_SET = "supported-privilege-set";
    static final String PROP_CURRENT_USER_PRIVILEGE_SET = "current-user-privilege-set";
    static final String PROP_ACL = "acl";
    static final String PROP_PRINCIPAL_COLLECTION_SET = "principal-collection-set";

    /**
     * Prefix a WebDAV privilege's local name is turned into a
     * {@link org.bluezoo.gumdrop.auth.Realm} role name with -- e.g. the
     * {@code DAV:read} privilege is checked as the role
     * {@code "webdav:read"}. Keeps WebDAV's own role names out of the
     * way of an application's own role names in a shared Realm.
     */
    static final String ROLE_PREFIX = "webdav:";

    // -------------------------------------------------------------------------
    // Timeout (RFC 4918 section 10.7)
    // -------------------------------------------------------------------------

    static final String TIMEOUT_INFINITE = "Infinite";
    static final String TIMEOUT_SECOND_PREFIX = "Second-";
    static final long DEFAULT_LOCK_TIMEOUT_SECONDS = 3600;
    static final long MAX_LOCK_TIMEOUT_SECONDS = 604800;

    // -------------------------------------------------------------------------
    // Content Types
    // -------------------------------------------------------------------------

    static final String CONTENT_TYPE_XML = "application/xml; charset=utf-8";

    // -------------------------------------------------------------------------
    // Lock Token URI Scheme (RFC 4918 section 6.5)
    // -------------------------------------------------------------------------

    static final String LOCK_TOKEN_SCHEME = "opaquelocktoken:";
}
