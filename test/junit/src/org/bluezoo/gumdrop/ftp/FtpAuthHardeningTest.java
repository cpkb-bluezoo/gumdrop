/*
 * FtpAuthHardeningTest.java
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

package org.bluezoo.gumdrop.ftp;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.Test;

import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.auth.RealmCallback;
import org.bluezoo.gumdrop.ftp.file.BasicFTPFileSystem;
import org.bluezoo.gumdrop.ftp.file.SimpleFTPHandler;
import org.bluezoo.gumdrop.testsupport.RecordingStubEndpoint;
import org.bluezoo.gumdrop.testsupport.TestGumdrop;
import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Login on the FTP server: lockout, what a failed login reveals, the options
 * that require TLS, and what REIN leaves behind.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class FtpAuthHardeningTest {

    private FtpProtocolHandler handler;
    private RecordingStubEndpoint control;
    private FtpListener listener;

    /** Knows one user, "alice", with the password "secret". */
    private static final class Users extends SimpleFTPHandler {
        Users(BasicFTPFileSystem fs) {
            super(fs);
        }

        @Override
        public void authenticate(String username, String password, String account,
                FtpConnectionMetadata metadata,
                RealmCallback<FtpAuthenticationResult> callback) {
            if (!"alice".equals(username)) {
                callback.completed(FtpAuthenticationResult.INVALID_USER);
            } else if (password == null) {
                callback.completed(FtpAuthenticationResult.NEED_PASSWORD);
            } else if ("secret".equals(password)) {
                callback.completed(FtpAuthenticationResult.SUCCESS);
            } else {
                callback.completed(FtpAuthenticationResult.INVALID_PASSWORD);
            }
        }
    }

    private void start(FtpListener l, boolean secure) throws Exception {
        MemoryFileSystem mem = MemoryFileSystem.create();
        Path root = mem.getPath("/srv/ftp");
        Files.createDirectories(root);
        Gumdrop gumdrop = TestGumdrop.create();
        listener = l;
        listener.start(gumdrop);
        handler = new FtpProtocolHandler(listener,
                new Users(new BasicFTPFileSystem(root, false)));
        control = new RecordingStubEndpoint(21);
        control.setSelectorLoop(gumdrop.nextWorkerLoop());
        control.setSecure(secure);
        handler.setDataTransport(new MockFtpDataTransport(gumdrop.nextWorkerLoop()));
        handler.connected(control);
    }

    private String cmd(String command) {
        control.clearResponses();
        handler.receive(ByteBuffer.wrap((command + "\r\n").getBytes(StandardCharsets.ISO_8859_1)));
        List<String> lines = control.getResponses();
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private void expect(String code, String command) {
        String r = cmd(command);
        assertTrue(command + " -> " + r, r.startsWith(code));
    }

    // ── lockout ──

    @Test
    public void userIsRefusedWhileLockedOut() throws Exception {
        start(new FtpListener().maxAuthFailures(2).authLockoutTimeMs(60000), false);
        expect("331", "USER alice");
        expect("530", "PASS wrong");
        expect("530", "PASS wrong");
        expect("421", "USER alice");
    }

    @Test
    public void acctIsRefusedWhileLockedOut() throws Exception {
        start(new FtpListener().maxAuthFailures(2).authLockoutTimeMs(60000), false);
        expect("331", "USER alice");
        expect("530", "PASS wrong");
        expect("530", "PASS wrong");
        expect("421", "ACCT anything");
    }

    @Test
    public void aConnectionIsClosedAfterTooManyFailures() throws Exception {
        start(new FtpListener(), false);
        expect("331", "USER alice");
        for (int i = 0; i < 4; i++) {
            expect("530", "PASS wrong" + i);
        }
        String r = cmd("PASS wrong5");
        assertTrue(r, r.startsWith("421"));
        assertFalse("closed", control.isOpen());
    }

    // ── what a failed login reveals ──

    @Test
    public void anUnknownUserLooksLikeAWrongPassword() throws Exception {
        start(new FtpListener(), false);
        expect("331", "USER ghost");
        String ghost = cmd("PASS secret");
        assertTrue(ghost, ghost.startsWith("530"));
        expect("331", "USER alice");
        String wrong = cmd("PASS wrong");
        assertEquals(wrong, ghost);
    }

    @Test
    public void statBeforeLoginDoesNotDescribeTheServer() throws Exception {
        start(new FtpListener(), false);
        String r = cmd("STAT");
        assertFalse(r, r.contains("Server:"));
    }

    // ── TLS ──

    @Test
    public void loginCanRequireTls() throws Exception {
        start(new FtpListener().requireTLSForLogin(true), false);
        expect("534", "USER alice");
        expect("534", "PASS secret");
    }

    @Test
    public void loginRequiringTlsIsOpenOnceSecure() throws Exception {
        start(new FtpListener().requireTLSForLogin(true), true);
        expect("331", "USER alice");
        expect("230", "PASS secret");
    }

    @Test
    public void dataCanRequireProtection() throws Exception {
        start(new FtpListener().requireTLSForData(true), true);
        expect("331", "USER alice");
        expect("230", "PASS secret");
        expect("522", "PASV");
        expect("522", "EPSV");
        expect("522", "PORT 127,0,0,1,195,80");
        expect("200", "PBSZ 0");
        expect("200", "PROT P");
        expect("227", "PASV");
        expect("534", "PROT C");
    }

    // ── REIN ──

    @Test
    public void reinEndsTheLogin() throws Exception {
        start(new FtpListener(), false);
        expect("331", "USER alice");
        expect("230", "PASS secret");
        expect("220", "REIN");
        expect("530", "PWD");
        expect("503", "PASS secret");
        expect("331", "USER alice");
        expect("230", "PASS secret");
    }
}
