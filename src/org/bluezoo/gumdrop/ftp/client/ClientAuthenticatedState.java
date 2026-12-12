/*
 * ClientAuthenticatedState.java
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

package org.bluezoo.gumdrop.ftp.client;

import java.net.InetSocketAddress;

/**
 * Operations available once the FTP session is authenticated.
 * RFC 959 section 4.1.2 (TYPE/STRU/MODE), section 4.1.3 (CWD/CDUP/PWD/DELE/RMD/MKD/
 * RETR/STOR/APPE/LIST/NLST), RFC 2428 (EPSV), RFC 3659 section 7 (MLSD).
 *
 * <p>PORT/EPRT (active mode) are added separately in a follow-up.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see PassReplyHandler#handleAuthenticated
 * @see AcctReplyHandler#handleAuthenticated
 * @see <a href="https://www.rfc-editor.org/rfc/rfc959">RFC 959</a>
 */
public interface ClientAuthenticatedState {

    /**
     * Sends a CWD command to change the working directory.
     * RFC 959 section 4.1.3.
     *
     * @param pathname the directory to change into
     * @param callback receives the server's response
     */
    void cwd(String pathname, CwdReplyHandler callback);

    /**
     * Sends a CDUP command to change to the parent directory.
     * RFC 959 section 4.1.3.
     *
     * @param callback receives the server's response
     */
    void cdup(SimpleReplyHandler callback);

    /**
     * Sends a PWD command to query the current working directory.
     * RFC 959 section 4.1.3.
     *
     * @param callback receives the server's response
     */
    void pwd(PwdReplyHandler callback);

    /**
     * Sends a TYPE command to set the representation type.
     * RFC 959 section 4.1.2 (e.g. "A" for ASCII, "I" for image/binary).
     *
     * @param type the representation type parameters, e.g. {@code "A"} or
     *      {@code "I"}
     * @param callback receives the server's response
     */
    void type(String type, SimpleReplyHandler callback);

    /**
     * Sends a STRU command to set the file structure.
     * RFC 959 section 4.1.2 (e.g. "F" for file, "R" for record, "P" for page).
     *
     * @param structure the file structure code
     * @param callback receives the server's response
     */
    void stru(String structure, SimpleReplyHandler callback);

    /**
     * Sends a MODE command to set the transfer mode.
     * RFC 959 section 4.1.2 (e.g. "S" for stream, "B" for block, "C" for
     * compressed).
     *
     * @param mode the transfer mode code
     * @param callback receives the server's response
     */
    void mode(String mode, SimpleReplyHandler callback);

    /**
     * Sends a DELE command to delete a remote file.
     * RFC 959 section 4.1.3.
     *
     * @param pathname the file to delete
     * @param callback receives the server's response
     */
    void dele(String pathname, SimpleReplyHandler callback);

    /**
     * Sends an RMD command to remove a remote directory.
     * RFC 959 section 4.1.3.
     *
     * @param pathname the directory to remove
     * @param callback receives the server's response
     */
    void rmd(String pathname, SimpleReplyHandler callback);

    /**
     * Sends an MKD command to create a remote directory.
     * RFC 959 section 4.1.3.
     *
     * @param pathname the directory to create
     * @param callback receives the server's response
     */
    void mkd(String pathname, MkdReplyHandler callback);

    /**
     * Sends a PASV command to enter passive mode. RFC 959 section 4.1.2.
     *
     * @param callback receives the data connection address
     */
    void pasv(PasvReplyHandler callback);

    /**
     * Sends an EPSV command to enter extended passive mode. RFC 2428 section 3.
     *
     * @param callback receives the data connection address
     */
    void epsv(EpsvReplyHandler callback);

    /**
     * Sends a PORT command to switch to active mode. RFC 959 section 4.1.2.
     *
     * <p>Opens a local listener and announces its address to the server.
     * On success, pass {@code null} as the {@code dataAddress} to {@link
     * #retr}/{@link #stor}/{@link #appe}/{@link #list}/{@link
     * #nlst}/{@link #mlsd} to accept the server's connection on that
     * listener, instead of connecting out as PASV/EPSV do.
     *
     * @param callback receives the server's response
     */
    void port(PortReplyHandler callback);

    /**
     * Sends an EPRT command to switch to active mode. RFC 2428 section 2. See
     * {@link #port} - used the same way, but supports IPv6.
     *
     * @param callback receives the server's response
     */
    void eprt(PortReplyHandler callback);

    /**
     * Sends a PBSZ command to set the protection buffer size, required
     * before {@link #prot} on a TLS-secured control connection. RFC 4217
     * section 8. TLS data protection ignores the buffer size (always effectively
     * 0); pass {@code 0}.
     *
     * @param size the protection buffer size (conventionally 0 for TLS)
     * @param callback receives the server's response
     */
    void pbsz(int size, SimpleReplyHandler callback);

    /**
     * Sends a PROT command to set data connection protection. RFC 4217
     * section 9. Must follow a successful {@link #pbsz} call. {@code "P"}
     * (private/TLS) applies to subsequent PASV/EPSV transfers only -
     * active-mode (PORT/EPRT) data connections do not yet support TLS
     * protection.
     *
     * @param level the protection level: {@code "P"} (private, TLS) or
     *      {@code "C"} (clear)
     * @param callback receives the server's response
     */
    void prot(String level, SimpleReplyHandler callback);

    /**
     * Sends a RETR command to download a file. RFC 959 section 4.1.3.
     *
     * <p>{@code dataAddress} is the address returned by a prior {@link
     * #pasv}/{@link #epsv} call, in which case the data connection is
     * opened before the RETR command is sent; or {@code null} following a
     * successful {@link #port}/{@link #eprt} call, in which case the
     * command is sent immediately and the transfer begins once the server
     * connects to the previously-opened listener.
     *
     * @param pathname the remote file to download
     * @param dataAddress the data connection address, or null to use a
     *      pending PORT/EPRT listener
     * @param callback receives the file content and completion/failure
     */
    void retr(String pathname, InetSocketAddress dataAddress, RetrReplyHandler callback);

    /**
     * Sends a STOR command to upload a file, replacing it if it exists.
     * RFC 959 section 4.1.3. See {@link #retr} for {@code dataAddress}.
     *
     * @param pathname the remote file to upload to
     * @param dataAddress the data connection address, or null to use a
     *      pending PORT/EPRT listener
     * @param callback receives the data sink and completion/failure
     */
    void stor(String pathname, InetSocketAddress dataAddress, StorReplyHandler callback);

    /**
     * Sends an APPE command to upload a file, appending to it if it
     * exists. RFC 959 section 4.1.3. See {@link #retr} for {@code dataAddress}.
     *
     * @param pathname the remote file to append to
     * @param dataAddress the data connection address, or null to use a
     *      pending PORT/EPRT listener
     * @param callback receives the data sink and completion/failure
     */
    void appe(String pathname, InetSocketAddress dataAddress, StorReplyHandler callback);

    /**
     * Sends a LIST command for a full (e.g. {@code ls -l}-style) directory
     * listing. RFC 959 section 4.1.3. See {@link #retr} for {@code dataAddress}.
     *
     * @param pathname the directory (or file) to list, or null/empty for
     *      the current directory
     * @param dataAddress the data connection address, or null to use a
     *      pending PORT/EPRT listener
     * @param callback receives the parsed entries
     */
    void list(String pathname, InetSocketAddress dataAddress, ListReplyHandler callback);

    /**
     * Sends an NLST command for a bare-filename directory listing.
     * RFC 959 section 4.1.3. See {@link #retr} for {@code dataAddress}.
     *
     * @param pathname the directory to list, or null/empty for the
     *      current directory
     * @param dataAddress the data connection address, or null to use a
     *      pending PORT/EPRT listener
     * @param callback receives the parsed entries
     */
    void nlst(String pathname, InetSocketAddress dataAddress, ListReplyHandler callback);

    /**
     * Sends an MLSD command for a machine-readable directory listing.
     * RFC 3659 section 7. See {@link #retr} for {@code dataAddress}.
     *
     * @param pathname the directory to list, or null/empty for the
     *      current directory
     * @param dataAddress the data connection address, or null to use a
     *      pending PORT/EPRT listener
     * @param callback receives the parsed entries
     */
    void mlsd(String pathname, InetSocketAddress dataAddress, ListReplyHandler callback);

    /**
     * Closes the connection gracefully.
     *
     * <p>Sends a QUIT command and closes the connection.
     */
    void quit();

}
