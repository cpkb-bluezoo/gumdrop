/*
 * FTPServerIntegrationTest.java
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

import javax.net.ssl.KeyManagerFactory;
import java.security.KeyStore;
import java.net.ServerSocket;
import java.io.FileInputStream;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import java.net.Socket;
import java.io.InputStream;
import java.io.IOException;
import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

import org.bluezoo.gumdrop.ftp.client.ListReplyHandler;
import org.bluezoo.gumdrop.AbstractServerIntegrationTest;
import org.bluezoo.gumdrop.ClientEndpoint;
import org.bluezoo.gumdrop.Endpoint;
import org.bluezoo.gumdrop.Gumdrop;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.Server;
import org.bluezoo.gumdrop.TcpTransportFactory;
import org.bluezoo.gumdrop.TestCertificateManager;
import org.bluezoo.gumdrop.ftp.client.FtpClientProtocolHandler;
import org.bluezoo.gumdrop.ftp.client.FtpException;
import org.bluezoo.gumdrop.ftp.client.FtpFileEntry;
import org.bluezoo.gumdrop.ftp.client.*;
import org.bluezoo.gumdrop.ftp.server.FtpServer;
import org.bluezoo.gumdrop.ftp.server.FtpServerSessionProviders;
import org.bluezoo.gumdrop.tls.TlsConfig;

import org.junit.BeforeClass;
import org.junit.Ignore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import static org.junit.Assert.*;

/**
 * Integration tests for Gumdrop's FTP server ({@code FtpProtocolHandler})
 * over a real socket (issue #105).
 *
 * <p>Every other protocol server (HTTP, SMTP, POP3, IMAP, servlet, TLS)
 * has a real integration suite; this closes that gap for FTP. Driven by
 * the FTP client added for issue #104 ({@code FtpClientProtocolHandler})
 * rather than a hand-rolled raw-socket helper, the same way POP3's
 * integration tests use {@code POP3ClientHelper} - except here a full
 * async client implementation already exists, so there is no need for a
 * blocking raw-socket helper at all.
 *
 * <p>Covers: greeting, USER/PASS auth flow (success and rejection),
 * PWD/CWD/MKD/RMD, PASV + LIST/RETR/STOR over a real data connection,
 * EPRT active-mode RETR/LIST, AUTH TLS upgrade, and QUIT - verifying both
 * the client-visible replies
 * and, where relevant, the server's actual on-disk file system state.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class FTPServerIntegrationTest extends AbstractServerIntegrationTest {

    private static final int FTP_PORT = 18022;
    private static final String TEST_HOST = "::1";
    private static final int ASYNC_TIMEOUT_SECONDS = 5;

    @Rule
    public Timeout globalTimeout = Timeout.builder()
        .withTimeout(30, TimeUnit.SECONDS)
        .withLookingForStuckThread(true)
        .build();

    private static TestCertificateManager certManager;
    private static File dataDir;

    @Override
    protected Collection<? extends Server> buildServers() throws Exception {
        TlsConfig tls = TlsConfig.keystore(
                Path.of("test/integration/certs/ftp-test-keystore.p12"), "testpass");
        FtpServer server = FtpServer.compose()
                .listener(new org.bluezoo.gumdrop.ftp.FtpListener()
                        .port(FTP_PORT)
                        .addresses(InetAddress.getByName(TEST_HOST))
                        .tls(tls))
                .sessionProvider(FtpServerSessionProviders.fileSystem()
                        .rootDirectory(Path.of("test/integration/ftp-server-data"))
                        .readOnly(false))
                .server();
        return Collections.singletonList(server);
    }

    @Override
    protected Level getTestLogLevel() {
        return Level.WARNING;
    }

    @BeforeClass
    public static void setup() throws Exception {
        dataDir = new File("test/integration/ftp-server-data");
        if (!dataDir.exists()) {
            dataDir.mkdirs();
        }

        File certsDir = new File("test/integration/certs");
        if (!certsDir.exists()) {
            certsDir.mkdirs();
        }
        File caKeystore = new File(certsDir, "ca-keystore.p12");
        if (caKeystore.exists()) {
            caKeystore.delete();
        }

        certManager = new TestCertificateManager(certsDir);
        certManager.generateCA("Test CA", 365);
        certManager.generateServerCertificate("localhost", 365);
        certManager.saveServerKeystore(new File(certsDir, "ftp-test-keystore.p12"), "testpass");
    }

    // ---------------------------------------------------------------------
    // Helper
    // ---------------------------------------------------------------------

    private static class FTPTestClient {
        private final TcpTransportFactory factory;
        private final Gumdrop gumdrop;
        private final ClientEndpoint client;

        FTPTestClient(Gumdrop gumdrop, int port) throws Exception {
            this.factory = new TcpTransportFactory();
            factory.start();
            this.gumdrop = gumdrop;
            SelectorLoop selectorLoop = gumdrop.nextWorkerLoop();
            this.client = new ClientEndpoint(factory, selectorLoop, TEST_HOST, port);
        }

        void setTrustManager(javax.net.ssl.X509TrustManager trustManager) {
            factory.setTrustManager(trustManager);
            // AUTH TLS / PROT P: control connection starts plaintext; TLS
            // uses the trust manager after 234 + startTLS(), not implicit FTPS.
            factory.start();
        }

        void connect(RemoteGreeting handler) throws Exception {
            FtpClientProtocolHandler protocol = new FtpClientProtocolHandler(handler);
            protocol.setGumdrop(gumdrop);
            client.connect(gumdrop, protocol);
        }
    }

    private FTPTestClient createClient(int port) throws Exception {
        return new FTPTestClient(gumdrop, port);
    }

    private static String decode(ByteBuffer data) {
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Connects and logs in with USER/PASS, invoking {@code onAuth} with
     * the resulting {@link ClientAuthenticatedState} once authenticated.
     * Any unexpected reply fails the test via {@code error}/{@code latch}.
     */
    private void loginThen(FTPTestClient client, String user, String pass,
            CountDownLatch latch, AtomicReference<Exception> error,
            AuthContinuation onAuth) throws Exception {
        client.connect(new TestGreeting(latch, error) {
            @Override
            public void handleGreeting(ClientLoginState login, String message) {
                login.user(user, new TestUserHandler(latch, error) {
                    @Override
                    public void handlePasswordRequired(ClientPasswordState passState) {
                        passState.pass(pass, new TestPassHandler(latch, error) {
                            @Override
                            public void handleAuthenticated(ClientAuthenticatedState auth) {
                                onAuth.ready(auth);
                            }
                        });
                    }
                });
            }
        });
    }

    private interface AuthContinuation {
        void ready(ClientAuthenticatedState authenticated);
    }

    // ---------------------------------------------------------------------
    // Greeting / login
    // ---------------------------------------------------------------------

    @Test
    public void testGreetingAndLogin() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicReference<String> pwd = new AtomicReference<>();

        loginThen(createClient(FTP_PORT), "testuser", "testpass", latch, error, new AuthContinuation() {
            @Override
            public void ready(ClientAuthenticatedState auth) {
                auth.pwd(new TestPwdHandler(latch, error) {
                    @Override
                    public void handlePathname(String pathname, ClientAuthenticatedState a) {
                        pwd.set(pathname);
                        a.quit();
                        latch.countDown();
                    }
                });
            }
        });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        assertNotNull("Server should report a current directory", pwd.get());
    }

    @Test
    public void testInvalidUserRejected() throws Exception {
        FTPTestClient client = createClient(FTP_PORT);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicReference<String> rejectMessage = new AtomicReference<>();

        client.connect(new TestGreeting(latch, error) {
            @Override
            public void handleGreeting(ClientLoginState login, String message) {
                // Server rejects an empty username with 501 (RFC 959 section 4.1.1).
                login.user("", new TestUserHandler(latch, error) {
                    @Override
                    public void handleRejected(ClientLoginState login2, String msg) {
                        rejectMessage.set(msg);
                        login2.quit();
                        latch.countDown();
                    }
                });
            }
        });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        assertNotNull("Server should have rejected the empty username", rejectMessage.get());
    }

    // ---------------------------------------------------------------------
    // PWD / CWD / MKD / RMD
    // ---------------------------------------------------------------------

    @Test
    public void testMkdCwdPwd() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicReference<String> cwdPath = new AtomicReference<>();
        String dirName = "sub-" + System.nanoTime();

        loginThen(createClient(FTP_PORT), "testuser", "testpass", latch, error, new AuthContinuation() {
            @Override
            public void ready(ClientAuthenticatedState auth) {
                auth.mkd(dirName, new TestMkdHandler(latch, error) {
                    @Override
                    public void handlePathname(String pathname, ClientAuthenticatedState a) {
                        assertTrue("On-disk directory should now exist",
                                new File(dataDir, dirName).isDirectory());
                        a.cwd(dirName, new TestCwdHandler(latch, error) {
                            @Override
                            public void handleOk(ClientAuthenticatedState a2) {
                                a2.pwd(new TestPwdHandler(latch, error) {
                                    @Override
                                    public void handlePathname(String p, ClientAuthenticatedState a3) {
                                        cwdPath.set(p);
                                        a3.quit();
                                        latch.countDown();
                                    }
                                });
                            }
                        });
                    }
                });
            }
        });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        assertTrue("CWD then PWD should reflect the new directory",
                cwdPath.get().contains(dirName));
    }

    @Test
    public void testRmdRemovesDirectory() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicBoolean removed = new AtomicBoolean();
        String dirName = "toremove-" + System.nanoTime();
        File dir = new File(dataDir, dirName);
        assertTrue("Setup: directory should be created directly", dir.mkdir());

        loginThen(createClient(FTP_PORT), "testuser", "testpass", latch, error, new AuthContinuation() {
            @Override
            public void ready(ClientAuthenticatedState auth) {
                auth.rmd(dirName, new TestSimpleHandler(latch, error) {
                    @Override
                    public void handleOk(ClientAuthenticatedState a) {
                        removed.set(true);
                        a.quit();
                        latch.countDown();
                    }
                });
            }
        });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        assertTrue("RMD should have succeeded", removed.get());
        assertFalse("Directory should no longer exist on disk", dir.exists());
    }

    // ---------------------------------------------------------------------
    // PASV + STOR/RETR/LIST - real data connection, verified on disk
    // ---------------------------------------------------------------------

    @Test
    public void testStorWritesFileToDisk() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        String fileName = "stor-" + System.nanoTime() + ".txt";
        String content = "Server-side STOR verification.";

        loginThen(createClient(FTP_PORT), "testuser", "testpass", latch, error, new AuthContinuation() {
            @Override
            public void ready(ClientAuthenticatedState auth) {
                auth.type("I", new TestSimpleHandler(latch, error) {
                    @Override
                    public void handleOk(ClientAuthenticatedState a) {
                        a.pasv(new TestPasvHandler(latch, error) {
                            @Override
                            public void handlePassive(InetSocketAddress addr, ClientAuthenticatedState a2) {
                                a2.stor(fileName, addr, new TestStorHandler(latch, error) {
                                    @Override
                                    public void handleReadyToSend(ClientDataSink sink) {
                                        sink.write(ByteBuffer.wrap(
                                                content.getBytes(StandardCharsets.UTF_8)));
                                        sink.finish();
                                    }

                                    @Override
                                    public void handleTransferComplete(ClientAuthenticatedState a3) {
                                        a3.quit();
                                        latch.countDown();
                                    }
                                });
                            }
                        });
                    }
                });
            }
        });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        File written = new File(dataDir, fileName);
        assertTrue("File should exist on disk after STOR", written.isFile());
        assertEquals("On-disk content should match what was uploaded",
                content, new String(Files.readAllBytes(written.toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void testRetrReadsFileFromDisk() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicReference<String> downloaded = new AtomicReference<>();
        String fileName = "retr-" + System.nanoTime() + ".txt";
        String content = "Server-side RETR verification.";
        Files.write(new File(dataDir, fileName).toPath(),
                content.getBytes(StandardCharsets.UTF_8));

        loginThen(createClient(FTP_PORT), "testuser", "testpass", latch, error, new AuthContinuation() {
            @Override
            public void ready(ClientAuthenticatedState auth) {
                auth.type("I", new TestSimpleHandler(latch, error) {
                    @Override
                    public void handleOk(ClientAuthenticatedState a) {
                        a.pasv(new TestPasvHandler(latch, error) {
                            @Override
                            public void handlePassive(InetSocketAddress addr, ClientAuthenticatedState a2) {
                                StringBuilder received = new StringBuilder();
                                a2.retr(fileName, addr, new TestRetrHandler(latch, error) {
                                    @Override
                                    public void handleContent(ByteBuffer data) {
                                        received.append(decode(data));
                                    }

                                    @Override
                                    public void handleTransferComplete(ClientAuthenticatedState a3) {
                                        downloaded.set(received.toString());
                                        a3.quit();
                                        latch.countDown();
                                    }
                                });
                            }
                        });
                    }
                });
            }
        });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        assertEquals("Downloaded content should match the on-disk file",
                content, downloaded.get());
    }

    @Test
    public void testListShowsFilesOnDisk() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicReference<List<FtpFileEntry>> entriesRef = new AtomicReference<>();
        String fileName = "listme-" + System.nanoTime() + ".txt";
        Files.write(new File(dataDir, fileName).toPath(),
                "for listing".getBytes(StandardCharsets.UTF_8));

        loginThen(createClient(FTP_PORT), "testuser", "testpass", latch, error, new AuthContinuation() {
            @Override
            public void ready(ClientAuthenticatedState auth) {
                auth.pasv(new TestPasvHandler(latch, error) {
                    @Override
                    public void handlePassive(InetSocketAddress addr, ClientAuthenticatedState a) {
                        a.list(null, addr, new TestListHandler(latch, error) {
                            @Override
                            public void handleEntries(List<FtpFileEntry> entries,
                                    ClientAuthenticatedState a2) {
                                entriesRef.set(entries);
                                a2.quit();
                                latch.countDown();
                            }
                        });
                    }
                });
            }
        });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        List<FtpFileEntry> entries = entriesRef.get();
        assertNotNull(entries);
        boolean found = false;
        for (FtpFileEntry entry : entries) {
            if (entry.getName().contains(fileName)) {
                found = true;
                break;
            }
        }
        assertTrue("LIST should include the file written directly to disk", found);
    }

    /**
     * Regression test for the scalability fix streaming LIST output through
     * a bounded pooled buffer (issue #131) instead of building the whole
     * formatted listing into one buffer up front. Enough files are created
     * that the formatted listing exceeds one 32KB chunk, forcing at least
     * one entry line to be split across a chunk boundary and reassembled
     * via the handler's carry-over logic; every entry must still arrive
     * intact and none may be duplicated or dropped.
     */
    @Test
    public void testListSpanningMultipleChunksDeliversEveryEntryIntact()
            throws Exception {
        String subdirName = "bigdir-" + System.nanoTime();
        File subdir = new File(dataDir, subdirName);
        assertTrue(subdir.mkdir());

        int fileCount = 2000;
        java.util.Set<String> expectedNames = new java.util.HashSet<>();
        for (int i = 0; i < fileCount; i++) {
            String name = String.format("entry-%04d.txt", i);
            Files.write(new File(subdir, name).toPath(),
                    "x".getBytes(StandardCharsets.UTF_8));
            expectedNames.add(name);
        }

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicReference<List<FtpFileEntry>> entriesRef = new AtomicReference<>();

        loginThen(createClient(FTP_PORT), "testuser", "testpass", latch, error, new AuthContinuation() {
            @Override
            public void ready(ClientAuthenticatedState auth) {
                auth.pasv(new TestPasvHandler(latch, error) {
                    @Override
                    public void handlePassive(InetSocketAddress addr, ClientAuthenticatedState a) {
                        a.list(subdirName, addr, new TestListHandler(latch, error) {
                            @Override
                            public void handleEntries(List<FtpFileEntry> entries,
                                    ClientAuthenticatedState a2) {
                                entriesRef.set(entries);
                                a2.quit();
                                latch.countDown();
                            }
                        });
                    }
                });
            }
        });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        List<FtpFileEntry> entries = entriesRef.get();
        assertNotNull(entries);

        java.util.Set<String> seenNames = new java.util.HashSet<>();
        for (FtpFileEntry entry : entries) {
            seenNames.add(entry.getName());
        }
        assertEquals("every listed file must appear exactly once, no "
                        + "duplicates or drops across a chunk boundary",
                expectedNames, seenNames);
    }

    /**
     * Server active mode (EPRT): the server opens the data connection to the
     * client's listener ({@code FtpDataConnectionCoordinator} async connect).
     */
    @Test
    public void testActiveModeEprtRetrAndList() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicReference<String> downloaded = new AtomicReference<>();
        AtomicReference<List<FtpFileEntry>> listed = new AtomicReference<>();
        String fileName = "active-" + System.nanoTime() + ".txt";
        String content = "Server active-mode EPRT RETR/LIST.";
        Files.write(new File(dataDir, fileName).toPath(),
                content.getBytes(StandardCharsets.UTF_8));

        loginThen(createClient(FTP_PORT), "testuser", "testpass", latch, error,
                new AuthContinuation() {
                    @Override
                    public void ready(ClientAuthenticatedState auth) {
                        auth.type("I", new TestSimpleHandler(latch, error) {
                            @Override
                            public void handleOk(ClientAuthenticatedState a) {
                                a.eprt(new TestPortHandler(latch, error) {
                                    @Override
                                    public void handleOk(ClientAuthenticatedState a2) {
                                        StringBuilder received = new StringBuilder();
                                        a2.retr(fileName, null, new TestRetrHandler(latch, error) {
                                            @Override
                                            public void handleContent(ByteBuffer data) {
                                                received.append(decode(data));
                                            }

                                            @Override
                                            public void handleTransferComplete(
                                                    ClientAuthenticatedState a3) {
                                                downloaded.set(received.toString());
                                                a3.eprt(new TestPortHandler(latch, error) {
                                                    @Override
                                                    public void handleOk(
                                                            ClientAuthenticatedState a4) {
                                                        a4.list(null, null,
                                                                new TestListHandler(latch, error) {
                                                            @Override
                                                            public void handleEntries(
                                                                    List<FtpFileEntry> entries,
                                                                    ClientAuthenticatedState a5) {
                                                                listed.set(entries);
                                                                a5.quit();
                                                                latch.countDown();
                                                            }
                                                        });
                                                    }
                                                });
                                            }
                                        });
                                    }
                                });
                            }
                        });
                    }
                });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        assertEquals("Active-mode RETR should return file bytes", content,
                downloaded.get());
        List<FtpFileEntry> entries = listed.get();
        assertNotNull(entries);
        boolean sawFile = false;
        for (int i = 0; i < entries.size(); i++) {
            if (fileName.equals(entries.get(i).getName())) {
                sawFile = true;
            }
        }
        assertTrue("Active-mode LIST should include uploaded file", sawFile);
    }

    // ---------------------------------------------------------------------
    // AUTH TLS
    // ---------------------------------------------------------------------

    @Test
    public void testAuthTlsUpgrade() throws Exception {
        FTPTestClient client = createClient(FTP_PORT);
        client.setTrustManager(certManager.createClientTrustManager());
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicBoolean tlsEstablished = new AtomicBoolean();
        AtomicReference<String> pwdAfterTls = new AtomicReference<>();

        client.connect(new TestGreeting(latch, error) {
            @Override
            public void handleGreeting(ClientLoginState login, String message) {
                login.authTls(new TestAuthTlsHandler(latch, error) {
                    @Override
                    public void handleTlsEstablished(ClientLoginState login2) {
                        tlsEstablished.set(true);
                        login2.user("testuser", new TestUserHandler(latch, error) {
                            @Override
                            public void handlePasswordRequired(ClientPasswordState pass) {
                                pass.pass("testpass", new TestPassHandler(latch, error) {
                                    @Override
                                    public void handleAuthenticated(ClientAuthenticatedState auth) {
                                        auth.pwd(new TestPwdHandler(latch, error) {
                                            @Override
                                            public void handlePathname(String pathname,
                                                    ClientAuthenticatedState a) {
                                                pwdAfterTls.set(pathname);
                                                a.quit();
                                                latch.countDown();
                                            }
                                        });
                                    }
                                });
                            }
                        });
                    }
                });
            }

            @Override
            public void onSecurityEstablished(SecurityInfo info) {
                assertNotNull("Security info should be present once TLS is established", info);
            }
        });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        assertTrue("AUTH TLS should have completed the handshake", tlsEstablished.get());
        assertNotNull("Commands should still work after the TLS upgrade", pwdAfterTls.get());
    }

    /**
     * Regression test for the bug found while adding this suite: {@code
     * FtpDataConnectionCoordinator} accepted PROT P (setting the {@code
     * dataProtection} flag and replying 200) but never actually
     * TLS-wrapped the data connection's {@code TcpEndpoint} - a silent
     * downgrade where the client believes its transfer is encrypted but
     * it is not.
     *
     * <p>This is deliberately an end-to-end content check, not just a
     * check that PROT P replies 200: the FTP client (issue #104) always
     * TLS-wraps its own end of a PASV data connection once PROT P is
     * active (see {@code FtpClientDataConnectionCoordinator}). If the
     * server's data connection were still plaintext, the client's TLS
     * ClientHello would arrive at the server as literal (mis-parsed) file
     * content instead of a handshake, and the round-tripped content would
     * not match what was uploaded - so a content mismatch here is exactly
     * what the unfixed bug would have produced, without needing to
     * inspect TLS handshake bytes directly.
     */
    @Test
    public void testProtPStorRetrRoundTrip() throws Exception {
        FTPTestClient client = createClient(FTP_PORT);
        client.setTrustManager(certManager.createClientTrustManager());
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        AtomicReference<String> downloaded = new AtomicReference<>();
        String fileName = "protp-" + System.nanoTime() + ".txt";
        // far more than a connection will hold unsent
        String content = new String(new char[6 * 1024 * 1024]).replace((char) 0, 'x');

        client.connect(new TestGreeting(latch, error) {
            @Override
            public void handleGreeting(ClientLoginState login, String message) {
                login.authTls(new TestAuthTlsHandler(latch, error) {
                    @Override
                    public void handleTlsEstablished(ClientLoginState login2) {
                        login2.user("testuser", new TestUserHandler(latch, error) {
                            @Override
                            public void handlePasswordRequired(ClientPasswordState pass) {
                                pass.pass("testpass", new TestPassHandler(latch, error) {
                                    @Override
                                    public void handleAuthenticated(ClientAuthenticatedState auth) {
                                        auth.pbsz(0, new TestSimpleHandler(latch, error) {
                                            @Override
                                            public void handleOk(ClientAuthenticatedState a) {
                                                a.prot("P", new TestSimpleHandler(latch, error) {
                                                    @Override
                                                    public void handleOk(ClientAuthenticatedState a2) {
                                                        upload(a2);
                                                    }
                                                });
                                            }
                                        });
                                    }
                                });
                            }
                        });
                    }

                    private void upload(ClientAuthenticatedState auth) {
                        auth.pasv(new TestPasvHandler(latch, error) {
                            @Override
                            public void handlePassive(InetSocketAddress addr,
                                    ClientAuthenticatedState a) {
                                a.stor(fileName, addr, new TestStorHandler(latch, error) {
                                    @Override
                                    public void handleReadyToSend(final ClientDataSink sink) {
                                        final byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
                                        final int most = bytes.length - 1024;
                                        sink.write(ByteBuffer.wrap(bytes, 0, most));
                                        sink.onWriteReady(new Runnable() {
                                            @Override
                                            public void run() {
                                                sink.write(ByteBuffer.wrap(
                                                        bytes, most, bytes.length - most));
                                                sink.finish();
                                            }
                                        });
                                    }

                                    @Override
                                    public void handleTransferComplete(
                                            ClientAuthenticatedState a2) {
                                        download(a2);
                                    }
                                });
                            }
                        });
                    }

                    private void download(ClientAuthenticatedState auth) {
                        auth.pasv(new TestPasvHandler(latch, error) {
                            @Override
                            public void handlePassive(InetSocketAddress addr,
                                    ClientAuthenticatedState a) {
                                StringBuilder received = new StringBuilder();
                                a.retr(fileName, addr, new TestRetrHandler(latch, error) {
                                    @Override
                                    public void handleContent(ByteBuffer data) {
                                        received.append(decode(data));
                                    }

                                    @Override
                                    public void handleTransferComplete(
                                            ClientAuthenticatedState a2) {
                                        downloaded.set(received.toString());
                                        a2.quit();
                                        latch.countDown();
                                    }
                                });
                            }
                        });
                    }
                });
            }
        });

        assertTrue("Should complete within timeout",
                latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (error.get() != null) {
            throw error.get();
        }
        assertEquals("Content should round-trip correctly over a PROT P data "
                        + "connection (a mismatch here means the data connection "
                        + "was not actually TLS-protected)",
                content, downloaded.get());
    }

    // ---------------------------------------------------------------------
    // Test handler base classes (default: fail the test on any unexpected
    // callback)
    // ---------------------------------------------------------------------

    private abstract static class TestGreeting implements RemoteGreeting {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestGreeting(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handleServiceUnavailable(String message) {
            error.set(new FtpException("Service unavailable: " + message));
            latch.countDown();
        }

        @Override
        public void onConnected(Endpoint endpoint) { }

        @Override
        public void onDisconnected() { }

        @Override
        public void onError(Exception e) {
            error.set(e);
            latch.countDown();
        }

        @Override
        public void onSecurityEstablished(SecurityInfo info) { }
    }

    private abstract static class TestUserHandler implements UserReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestUserHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handleUserAccepted(ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected immediate login"));
            latch.countDown();
        }

        @Override
        public void handlePasswordRequired(ClientPasswordState pass) {
            error.set(new FtpException("Unexpected password-required path"));
            latch.countDown();
        }

        @Override
        public void handleAccountRequired(ClientAccountState acct) {
            error.set(new FtpException("Unexpected account-required path"));
            latch.countDown();
        }

        @Override
        public void handleRejected(ClientLoginState login, String message) {
            error.set(new FtpException("USER rejected: " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    private abstract static class TestPassHandler implements PassReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestPassHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handleAuthenticated(ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected authenticated path"));
            latch.countDown();
        }

        @Override
        public void handleAccountRequired(ClientAccountState acct) {
            error.set(new FtpException("Unexpected account-required path"));
            latch.countDown();
        }

        @Override
        public void handleAuthFailed(ClientLoginState login, String message) {
            error.set(new FtpException("PASS rejected: " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    private abstract static class TestPwdHandler implements PwdReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestPwdHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handlePathname(String pathname, ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected pathname path"));
            latch.countDown();
        }

        @Override
        public void handleError(ClientAuthenticatedState authenticated, int code, String message) {
            error.set(new FtpException("PWD error " + code + ": " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    private abstract static class TestMkdHandler implements MkdReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestMkdHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handlePathname(String pathname, ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected pathname path"));
            latch.countDown();
        }

        @Override
        public void handleError(ClientAuthenticatedState authenticated, int code, String message) {
            error.set(new FtpException("MKD error " + code + ": " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    private abstract static class TestCwdHandler implements CwdReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestCwdHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handleOk(ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected OK path"));
            latch.countDown();
        }

        @Override
        public void handleError(ClientAuthenticatedState authenticated, int code, String message) {
            error.set(new FtpException("CWD error " + code + ": " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    private abstract static class TestSimpleHandler implements SimpleReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestSimpleHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handleOk(ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected OK path"));
            latch.countDown();
        }

        @Override
        public void handleError(ClientAuthenticatedState authenticated, int code, String message) {
            error.set(new FtpException("Command error " + code + ": " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    private abstract static class TestPortHandler implements PortReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestPortHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handleOk(ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected PORT/EPRT OK path"));
            latch.countDown();
        }

        @Override
        public void handleError(ClientAuthenticatedState authenticated, int code,
                String message) {
            error.set(new FtpException("PORT/EPRT error " + code + ": " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    private abstract static class TestPasvHandler implements PasvReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestPasvHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handlePassive(InetSocketAddress dataAddress, ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected passive path"));
            latch.countDown();
        }

        @Override
        public void handleError(ClientAuthenticatedState authenticated, int code, String message) {
            error.set(new FtpException("PASV error " + code + ": " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    private abstract static class TestStorHandler implements StorReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestStorHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handleReadyToSend(ClientDataSink sink) {
            error.set(new FtpException("Unexpected ready-to-send path"));
            latch.countDown();
        }

        @Override
        public void handleTransferComplete(ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected transfer-complete path"));
            latch.countDown();
        }

        @Override
        public void handleTransferFailed(ClientAuthenticatedState authenticated, int code, String message) {
            error.set(new FtpException("STOR failed " + code + ": " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    private abstract static class TestRetrHandler implements RetrReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestRetrHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handleContent(ByteBuffer data) {
            error.set(new FtpException("Unexpected content path"));
            latch.countDown();
        }

        @Override
        public void handleTransferComplete(ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected transfer-complete path"));
            latch.countDown();
        }

        @Override
        public void handleTransferFailed(ClientAuthenticatedState authenticated, int code, String message) {
            error.set(new FtpException("RETR failed " + code + ": " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    private abstract static class TestListHandler implements ListReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestListHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handleEntries(List<FtpFileEntry> entries, ClientAuthenticatedState authenticated) {
            error.set(new FtpException("Unexpected entries path"));
            latch.countDown();
        }

        @Override
        public void handleTransferFailed(ClientAuthenticatedState authenticated, int code, String message) {
            error.set(new FtpException("Listing failed " + code + ": " + message));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }

    /**
     * A TLS data connection that just ends has not said that it was the end:
     * what arrived may be part of the file.
     */
    @Test
    public void anUploadEndedWithoutCloseNotifyIsNotAccepted() throws Exception {
        String[] versions = { "TLSv1.3", "TLSv1.2" };
        for (int i = 0; i < versions.length; i++) {
            String reply = secureUpload(versions[i], false);
            assertTrue(versions[i] + ": " + reply, reply.startsWith("450"));
        }
    }

    @Test
    public void anUploadEndedWithCloseNotifyIsAccepted() throws Exception {
        String[] versions = { "TLSv1.3", "TLSv1.2" };
        for (int i = 0; i < versions.length; i++) {
            String reply = secureUpload(versions[i], true);
            assertTrue(versions[i] + ": " + reply, reply.startsWith("226"));
        }
    }

    /** Uploads a little over PROT P and returns the server's final reply. */
    private String secureUpload(String version, boolean closeNotify) throws Exception {
        SSLContext context = SSLContext.getInstance(version);
        context.init(null, new TrustManager[] { certManager.createClientTrustManager() }, null);
        Socket plain = new Socket(TEST_HOST, FTP_PORT);
        try {
            plain.setSoTimeout(10000);
            readReply(plain.getInputStream());
            command(plain, "AUTH TLS");
            SSLSocket control = (SSLSocket) context.getSocketFactory()
                    .createSocket(plain, TEST_HOST, FTP_PORT, true);
            command(control, "USER testuser");
            command(control, "PASS testpass");
            command(control, "PBSZ 0");
            command(control, "PROT P");
            command(control, "TYPE I");
            String passive = command(control, "EPSV");
            int port = passivePort(passive);
            Socket transport = new Socket(TEST_HOST, port);
            send(control, "STOR cut-" + System.nanoTime() + ".txt");
            SSLSocket data = (SSLSocket) context.getSocketFactory()
                    .createSocket(transport, TEST_HOST, port, false);
            data.setSoTimeout(10000);
            data.startHandshake();
            String preliminary = readReply(control.getInputStream());
            assertTrue(preliminary, preliminary.startsWith("1"));
            data.getOutputStream().write("part of a file".getBytes(StandardCharsets.US_ASCII));
            data.getOutputStream().flush();
            if (closeNotify) {
                data.shutdownOutput();
            } else {
                transport.shutdownOutput(); // TCP ends, TLS was not asked
            }
            String reply = readReply(control.getInputStream());
            transport.close();
            return reply;
        } finally {
            plain.close();
        }
    }

    // 229 (|||port|), or the 227 form (h1,h2,h3,h4,p1,p2)
    private static int passivePort(String reply) {
        int bars = reply.indexOf("|||");
        if (bars >= 0) {
            return Integer.parseInt(reply.substring(bars + 3, reply.indexOf('|', bars + 3)));
        }
        int close = reply.lastIndexOf(')');
        int low = reply.lastIndexOf(',', close);
        int high = reply.lastIndexOf(',', low - 1);
        return Integer.parseInt(reply.substring(high + 1, low)) * 256
                + Integer.parseInt(reply.substring(low + 1, close));
    }

    /** A server's 226 does not make a data connection that was cut whole. */
    @Test
    public void aDownloadEndedWithoutCloseNotifyFails() throws Exception {
        String outcome = secureFetch(false, false);
        assertTrue(outcome, outcome.startsWith("failed"));
    }

    @Test
    public void aListingEndedWithoutCloseNotifyFails() throws Exception {
        String outcome = secureFetch(true, false);
        assertTrue(outcome, outcome.startsWith("failed"));
    }

    @Test
    public void aDownloadEndedWithCloseNotifyCompletes() throws Exception {
        assertEquals("complete", secureFetch(false, true));
    }

    @Test
    public void aListingEndedWithCloseNotifyCompletes() throws Exception {
        assertEquals("complete", secureFetch(true, true));
    }

    /** RETR or LIST over PROT P from a {@link ScriptedFtps}. */
    private String secureFetch(final boolean listing, boolean closeNotify) throws Exception {
        ScriptedFtps server = new ScriptedFtps(closeNotify);
        server.start();
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<Exception> error = new AtomicReference<>();
            final AtomicReference<String> outcome = new AtomicReference<>();
            FTPTestClient client = new FTPTestClient(gumdrop, server.port());
            client.setTrustManager(certManager.createClientTrustManager());
            client.connect(new TestGreeting(latch, error) {
                @Override
                public void handleGreeting(ClientLoginState login, String message) {
                    login.authTls(new TestAuthTlsHandler(latch, error) {
                        @Override
                        public void handleTlsEstablished(ClientLoginState login2) {
                            login2.user("testuser", new TestUserHandler(latch, error) {
                                @Override
                                public void handlePasswordRequired(ClientPasswordState pass) {
                                    pass.pass("testpass", new TestPassHandler(latch, error) {
                                        @Override
                                        public void handleAuthenticated(ClientAuthenticatedState a) {
                                            protect(a);
                                        }
                                    });
                                }
                            });
                        }
                    });
                }

                private void protect(ClientAuthenticatedState auth) {
                    auth.pbsz(0, new TestSimpleHandler(latch, error) {
                        @Override
                        public void handleOk(ClientAuthenticatedState a) {
                            a.prot("P", new TestSimpleHandler(latch, error) {
                                @Override
                                public void handleOk(ClientAuthenticatedState a2) {
                                    passive(a2);
                                }
                            });
                        }
                    });
                }

                private void passive(ClientAuthenticatedState auth) {
                    auth.pasv(new TestPasvHandler(latch, error) {
                        @Override
                        public void handlePassive(InetSocketAddress addr,
                                ClientAuthenticatedState a) {
                            if (listing) {
                                a.list("/", addr, listed());
                            } else {
                                a.retr("f.txt", addr, fetched());
                            }
                        }
                    });
                }

                private ListReplyHandler listed() {
                    return new ListReplyHandler() {
                        @Override
                        public void handleEntries(List<FtpFileEntry> entries,
                                ClientAuthenticatedState a) {
                            outcome.set("complete");
                            latch.countDown();
                        }

                        @Override
                        public void handleTransferFailed(ClientAuthenticatedState a,
                                int code, String message) {
                            outcome.set("failed " + code + " " + message);
                            latch.countDown();
                        }

                        @Override
                        public void handleServiceClosing(String message) {
                            latch.countDown();
                        }
                    };
                }

                private TestRetrHandler fetched() {
                    return new TestRetrHandler(latch, error) {
                        @Override
                        public void handleContent(ByteBuffer data) {
                        }

                        @Override
                        public void handleTransferComplete(ClientAuthenticatedState a) {
                            outcome.set("complete");
                            latch.countDown();
                        }

                        @Override
                        public void handleTransferFailed(ClientAuthenticatedState a,
                                int code, String message) {
                            outcome.set("failed " + code + " " + message);
                            latch.countDown();
                        }
                    };
                }
            });
            assertTrue("Should complete within timeout",
                    latch.await(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(null, error.get());
            return String.valueOf(outcome.get());
        } finally {
            server.close();
        }
    }

    /**
     * One FTPS session, by the JDK's TLS, that sends part of a file or of a
     * listing and says 226 however the data connection ended.
     */
    private static final class ScriptedFtps extends Thread {
        private final boolean closeNotify;
        private final ServerSocket control;
        private final ServerSocket data;

        ScriptedFtps(boolean closeNotify) throws IOException {
            this.closeNotify = closeNotify;
            control = new ServerSocket(0, 1, InetAddress.getByName(TEST_HOST));
            data = new ServerSocket(0, 1, InetAddress.getByName(TEST_HOST));
            control.setSoTimeout(10000);
            data.setSoTimeout(10000);
            setDaemon(true);
        }

        int port() {
            return control.getLocalPort();
        }

        void close() throws Exception {
            control.close();
            data.close();
            join(10000);
        }

        @Override
        public void run() {
            try {
                serve();
            } catch (Exception e) {
                // the client sees the connection end, and the test its result
                Logger.getLogger(ScriptedFtps.class.getName())
                        .log(Level.FINE, "scripted server ended", e);
            }
        }

        private void serve() throws Exception {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream in = new FileInputStream("test/integration/certs/ftp-test-keystore.p12")) {
                keys.load(in, "testpass".toCharArray());
            }
            KeyManagerFactory managers = KeyManagerFactory.getInstance(
                    KeyManagerFactory.getDefaultAlgorithm());
            managers.init(keys, "testpass".toCharArray());
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, null);
            try (Socket plain = control.accept()) {
                plain.setSoTimeout(10000);
                send(plain, "220 ready");
                readReply(plain.getInputStream()); // AUTH TLS
                send(plain, "234 go ahead");
                Socket session = secure(context, plain);
                while (true) {
                    String command = readReply(session.getInputStream());
                    if (command.startsWith("USER")) {
                        send(session, "331 password");
                    } else if (command.startsWith("PASS")) {
                        send(session, "230 in");
                    } else if (command.startsWith("PASV")) {
                        int port = data.getLocalPort();
                        send(session, "227 passive (0,0,0,0," + (port / 256) + "," + (port % 256) + ")");
                    } else if (command.startsWith("RETR") || command.startsWith("LIST")) {
                        transfer(context, session, command.startsWith("LIST"));
                    } else {
                        send(session, "200 ok");
                    }
                }
            }
        }

        private void transfer(SSLContext context, Socket session, boolean listing) throws Exception {
            try (Socket transport = data.accept()) {
                transport.setSoTimeout(10000);
                send(session, "150 sending");
                SSLSocket secured = secure(context, transport);
                String part = listing
                        ? "-rw-r--r-- 1 ftp ftp 5 Jan 15 10:30 a.txt\r\n" : "part of a file";
                secured.getOutputStream().write(part.getBytes(StandardCharsets.US_ASCII));
                secured.getOutputStream().flush();
                if (closeNotify) {
                    secured.shutdownOutput();
                } else {
                    transport.shutdownOutput();
                }
                send(session, "226 done");
                // hold the socket until the client has finished with it
                while (transport.getInputStream().read() >= 0) {
                    continue;
                }
            }
        }

        private static SSLSocket secure(SSLContext context, Socket socket) throws IOException {
            SSLSocket secured = (SSLSocket) context.getSocketFactory()
                    .createSocket(socket, null, socket.getPort(), false);
            secured.setUseClientMode(false);
            secured.startHandshake();
            return secured;
        }
    }

    private static void send(Socket socket, String line) throws IOException {
        socket.getOutputStream().write((line + "\r\n").getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
    }

    private static String command(Socket socket, String line) throws IOException {
        send(socket, line);
        return readReply(socket.getInputStream());
    }

    // one line, and no further: TLS may follow on the same socket
    private static String readReply(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c < 0) {
                throw new IOException("connection closed after " + line);
            }
            line.append((char) c);
        }
        return line.toString().trim();
    }

    private abstract static class TestAuthTlsHandler implements AuthTlsReplyHandler {
        final CountDownLatch latch;
        final AtomicReference<Exception> error;

        TestAuthTlsHandler(CountDownLatch latch, AtomicReference<Exception> error) {
            this.latch = latch;
            this.error = error;
        }

        @Override
        public void handleTlsEstablished(ClientLoginState login) {
            error.set(new FtpException("Unexpected TLS-established path"));
            latch.countDown();
        }

        @Override
        public void handleTlsUnavailable(ClientLoginState login) {
            error.set(new FtpException("AUTH TLS unavailable"));
            latch.countDown();
        }

        @Override
        public void handleServiceClosing(String message) {
            error.set(new FtpException("Service closing: " + message));
            latch.countDown();
        }
    }
}
