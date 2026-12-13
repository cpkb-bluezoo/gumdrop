/*
 * FileHandlerTest.java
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

import java.util.ArrayList;
import java.util.List;
import org.bluezoo.gumdrop.http.HeaderFields;
import org.bluezoo.gumdrop.http.Header;
import org.bluezoo.gumdrop.SecurityInfo;
import org.bluezoo.gumdrop.SelectorLoop;
import org.bluezoo.gumdrop.http.server.HttpResponse;
import org.bluezoo.gumdrop.http.HttpStatus;
import org.bluezoo.gumdrop.http.HttpVersion;
import org.bluezoo.gumdrop.testsupport.ResponseRecorder;
import org.bluezoo.gumdrop.websocket.WebSocketEventHandler;

import org.bluezoo.gumdrop.testsupport.memfs.MemoryFileSystem;
import org.junit.Before;
import org.bluezoo.gumdrop.testsupport.DelegatingResponseState;
import org.bluezoo.gumdrop.testsupport.MessageEvents;
import org.junit.Test;
import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * JUnit 4 tests for the WebDAV {@link FileHandler}, exercising the request
 * methods end-to-end through {@link FileHandler#headers} with a recording
 * {@link HttpResponse} double.
 *
 * <p>These tests validate that the {@link org.bluezoo.gumdrop.StorageExecutor}
 * offload refactor preserves response semantics. Because no
 * {@code Gumdrop} instance is started, the handler's {@code offload} helper runs
 * the blocking work inline, so each request completes synchronously (file-body
 * streaming still uses an asynchronous channel and is awaited via a latch).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class FileHandlerTest {

    private MemoryFileSystem mem;
    private Path root;
    private Path outside;   // a directory beside, not inside, the web root
    private Path helloFile;   // /hello.txt
    private Path subDir;      // /sub
    private Path nestedFile;  // /sub/nested.txt

    private static final String HELLO = "Hello, WebDAV!";

    @Before
    public void setUp() throws Exception {
        Logger.getLogger(FileHandler.class.getName()).setLevel(Level.SEVERE);
        mem = MemoryFileSystem.create();
        root = mem.getPath("/webroot");
        Files.createDirectories(root);
        outside = mem.getPath("/outside");
        Files.createDirectories(outside);
        Files.write(outside.resolve("secret.txt"), "TOP SECRET".getBytes(StandardCharsets.UTF_8));
        helloFile = root.resolve("hello.txt");
        Files.write(helloFile, HELLO.getBytes(StandardCharsets.UTF_8));
        subDir = Files.createDirectory(root.resolve("sub"));
        nestedFile = subDir.resolve("nested.txt");
        Files.write(nestedFile, "nested".getBytes(StandardCharsets.UTF_8));
    }

    // -- Handler + dispatch helpers --

    // A handler takes its response at construction, before the test knows
    // which RecordingState will record it; see DelegatingResponseState.
    private final java.util.Map<FileHandler, DelegatingResponseState> responses =
            new java.util.IdentityHashMap<FileHandler, DelegatingResponseState>();

    private FileHandler track(DelegatingResponseState response, FileHandler handler) {
        responses.put(handler, response);
        return handler;
    }

    private void respondTo(FileHandler handler, RecordingState state) {
        responses.get(handler).setTarget(state);
    }

    private FileHandler newHandler(boolean allowWrite) {
        Map<String, String> types = new HashMap<String, String>();
        types.put("txt", "text/plain");
        types.put("html", "text/html");
        DelegatingResponseState response = new DelegatingResponseState();
        return track(response, new FileHandler(response, root, allowWrite, true,
                "GET, HEAD, PUT, DELETE, OPTIONS, PROPFIND, MKCOL, COPY, MOVE",
                new String[]{"index.html"}, types,
                new WebDAVLockManager(), null, null));
    }

    private RecordingState dispatch(FileHandler h, String method, String path,
            Map<String, String> extraHeaders) throws Exception {
        List<Header> req = new ArrayList<Header>();
        HeaderFields.add(req, ":method", method);
        HeaderFields.add(req, ":path", path);
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                HeaderFields.add(req, e.getKey(), e.getValue());
            }
        }
        RecordingState st = new RecordingState();
        respondTo(h, st);
        MessageEvents.headers(h, req);
        // This helper never sends a body -- matching the real
        // HttpRequestHandler contract (no startRequestBody/
        // endRequestBody at all for a genuinely bodyless request),
        // requestComplete is what a bodyless PROPFIND's allprop
        // fallback fires from (see FileHandler#pendingNoBodyAction).
        h.endMessage();
        assertTrue("Response did not complete within timeout for "
                + method + " " + path, st.await(5, TimeUnit.SECONDS));
        return st;
    }

    private Map<String, String> headers(String... kv) {
        Map<String, String> m = new HashMap<String, String>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    // -- GET / HEAD --

    @Test
    public void testGetMissing() throws Exception {
        RecordingState st = dispatch(newHandler(true), "GET", "/nope.txt", null);
        assertEquals(HttpStatus.NOT_FOUND.code, st.status());
    }

    @Test
    public void testHeadFileNoBody() throws Exception {
        RecordingState st = dispatch(newHandler(true), "HEAD", "/hello.txt", null);
        assertEquals(HttpStatus.OK.code, st.status());
        assertEquals(String.valueOf(HELLO.length()),
                st.header("Content-Length"));
        assertEquals("text/plain", st.header("Content-Type"));
        assertEquals(0, st.body().length);
    }

    @Test
    public void testGetFileBody() throws Exception {
        RecordingState st = dispatch(newHandler(true), "GET", "/hello.txt", null);
        assertEquals(HttpStatus.OK.code, st.status());
        assertEquals(HELLO, new String(st.body(), StandardCharsets.UTF_8));
    }

    @Test
    public void testGetDirectoryListing() throws Exception {
        RecordingState st = dispatch(newHandler(true), "GET", "/", null);
        assertEquals(HttpStatus.OK.code, st.status());
        assertTrue(st.header("Content-Type").startsWith("text/html"));
        String html = new String(st.body(), StandardCharsets.UTF_8);
        assertTrue("listing should mention hello.txt",
                html.contains("hello.txt"));
        assertTrue("listing should mention sub/ directory",
                html.contains("sub/"));
    }

    @Test
    public void testGetNotModified() throws Exception {
        long lm = Files.getLastModifiedTime(helloFile).toMillis();
        // If-Modified-Since at/after the file's mtime -> 304 Not Modified
        String ims = new org.bluezoo.gumdrop.http.HttpDateFormat()
                .format(lm + 60000);
        RecordingState st = dispatch(newHandler(true), "GET", "/hello.txt",
                headers("If-Modified-Since", ims));
        assertEquals(HttpStatus.NOT_MODIFIED.code, st.status());
    }

    @Test
    public void testGetNotModifiedIfNoneMatch() throws Exception {
        RecordingState initial =
                dispatch(newHandler(true), "GET", "/hello.txt", null);
        assertEquals(HttpStatus.OK.code, initial.status());
        String etag = initial.header("ETag");
        assertNotNull(etag);

        RecordingState cached = dispatch(newHandler(true), "GET", "/hello.txt",
                headers("If-None-Match", etag));
        assertEquals(HttpStatus.NOT_MODIFIED.code, cached.status());
        assertEquals(etag, cached.header("ETag"));
        assertEquals(0, cached.body().length);
    }

    @Test
    public void testGetNotModifiedIfNoneMatchWrongTag() throws Exception {
        RecordingState st = dispatch(newHandler(true), "GET", "/hello.txt",
                headers("If-None-Match", "\"stale\""));
        assertEquals(HttpStatus.OK.code, st.status());
        assertEquals(HELLO, new String(st.body(), StandardCharsets.UTF_8));
    }

    // -- DELETE --

    @Test
    public void testDeleteFile() throws Exception {
        RecordingState st = dispatch(newHandler(true), "DELETE", "/hello.txt", null);
        assertEquals(HttpStatus.NO_CONTENT.code, st.status());
        assertFalse(Files.exists(helloFile));
    }

    @Test
    public void testDeleteMissing() throws Exception {
        RecordingState st = dispatch(newHandler(true), "DELETE", "/nope.txt", null);
        assertEquals(HttpStatus.NOT_FOUND.code, st.status());
    }

    @Test
    public void testDeleteCollectionRecursive() throws Exception {
        RecordingState st = dispatch(newHandler(true), "DELETE", "/sub", null);
        assertEquals(HttpStatus.NO_CONTENT.code, st.status());
        assertFalse(Files.exists(nestedFile));
        assertFalse(Files.exists(subDir));
    }

    @Test
    public void testDeleteNotAllowed() throws Exception {
        RecordingState st = dispatch(newHandler(false), "DELETE", "/hello.txt", null);
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED.code, st.status());
        assertTrue(Files.exists(helloFile));
    }

    // -- MKCOL --

    @Test
    public void testMkcolCreates() throws Exception {
        RecordingState st = dispatch(newHandler(true), "MKCOL", "/newcol", null);
        assertEquals(HttpStatus.CREATED.code, st.status());
        assertTrue(Files.isDirectory(root.resolve("newcol")));
    }

    @Test
    public void testMkcolExisting() throws Exception {
        RecordingState st = dispatch(newHandler(true), "MKCOL", "/sub", null);
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED.code, st.status());
    }

    // -- COPY / MOVE --

    @Test
    public void testCopyFile() throws Exception {
        RecordingState st = dispatch(newHandler(true), "COPY", "/hello.txt",
                headers(DavConstants.HEADER_DESTINATION, "/copy.txt"));
        assertEquals(HttpStatus.CREATED.code, st.status());
        Path copy = root.resolve("copy.txt");
        assertTrue(Files.exists(copy));
        assertEquals(HELLO, new String(Files.readAllBytes(copy),
                StandardCharsets.UTF_8));
        assertTrue("source should remain after COPY", Files.exists(helloFile));
    }

    @Test
    public void testMoveFile() throws Exception {
        RecordingState st = dispatch(newHandler(true), "MOVE", "/hello.txt",
                headers(DavConstants.HEADER_DESTINATION, "/moved.txt"));
        assertEquals(HttpStatus.CREATED.code, st.status());
        assertFalse("source should be gone after MOVE", Files.exists(helloFile));
        Path moved = root.resolve("moved.txt");
        assertTrue(Files.exists(moved));
        assertEquals(HELLO, new String(Files.readAllBytes(moved),
                StandardCharsets.UTF_8));
    }

    // -- PROPFIND --

    @Test
    public void testPropfindFileDepth0() throws Exception {
        RecordingState st = dispatch(newHandler(true), "PROPFIND", "/hello.txt",
                headers(DavConstants.HEADER_DEPTH, "0"));
        assertEquals(HttpStatus.MULTI_STATUS.code, st.status());
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        assertTrue(xml.contains("hello.txt"));
        assertTrue(xml.contains("HTTP/1.1 200 OK"));
        assertTrue("file should report content length "
                + HELLO.length(),
                xml.contains(String.valueOf(HELLO.length())));
    }

    @Test
    public void testPropfindDirDepth1() throws Exception {
        RecordingState st = dispatch(newHandler(true), "PROPFIND", "/",
                headers(DavConstants.HEADER_DEPTH, "1"));
        assertEquals(HttpStatus.MULTI_STATUS.code, st.status());
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        assertTrue("depth-1 listing should include hello.txt",
                xml.contains("hello.txt"));
        assertTrue("depth-1 listing should include sub collection",
                xml.contains("sub"));
    }

    @Test
    public void testPropfindMissing() throws Exception {
        RecordingState st = dispatch(newHandler(true), "PROPFIND", "/nope",
                headers(DavConstants.HEADER_DEPTH, "0"));
        assertEquals(HttpStatus.NOT_FOUND.code, st.status());
    }

    // -- Request bodies without a Content-Length header (chunked
    //    HTTP/1.1, or HTTP/2 and HTTP/3, none of which require or
    //    necessarily send one) -- FileHandler must recognise these
    //    bodies from requestBodyContent itself, not from Content-Length. --

    /** Sends headers + a real body via startRequestBody/requestBodyContent/endRequestBody, deliberately setting no Content-Length. */
    private RecordingState dispatchWithChunkedBody(FileHandler h, String method, String path,
            Map<String, String> extraHeaders, String body) throws Exception {
        List<Header> req = new ArrayList<Header>();
        HeaderFields.add(req, ":method", method);
        HeaderFields.add(req, ":path", path);
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                HeaderFields.add(req, e.getKey(), e.getValue());
            }
        }
        RecordingState st = new RecordingState();
        respondTo(h, st);
        MessageEvents.headers(h, req);
        h.bodyContent(ByteBuffer.wrap(body.getBytes(StandardCharsets.UTF_8)));
        h.endMessage();
        assertTrue("Response did not complete within timeout for " + method + " " + path,
                st.await(5, TimeUnit.SECONDS));
        return st;
    }

    @Test
    public void testPropfindNamedPropertyWithoutContentLengthHeader() throws Exception {
        String body = "<?xml version=\"1.0\"?><D:propfind xmlns:D=\"DAV:\"><D:prop>"
                + "<D:getcontentlength/></D:prop></D:propfind>";
        RecordingState st = dispatchWithChunkedBody(newHandler(true), "PROPFIND", "/hello.txt",
                headers(DavConstants.HEADER_DEPTH, "0"), body);
        assertEquals(HttpStatus.MULTI_STATUS.code, st.status());
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        assertTrue("requested getcontentlength should be present: " + xml,
                xml.contains("getcontentlength"));
        // The absence of a Content-Length header must not make this
        // silently fall back to allprop -- displayname wasn't asked for.
        assertFalse("should not have fallen back to allprop: " + xml,
                xml.contains("displayname"));
    }

    @Test
    public void testProppatchBodyIsReceivedWithoutContentLengthHeader() throws Exception {
        String body = "<?xml version=\"1.0\"?><D:propertyupdate xmlns:D=\"DAV:\">"
                + "<D:set><D:prop><D:foo>bar</D:foo></D:prop></D:set></D:propertyupdate>";
        RecordingState st = dispatchWithChunkedBody(newHandler(true), "PROPPATCH", "/hello.txt",
                null, body);
        // No DeadPropertyStore is configured on this test's handler, so
        // the update itself is refused -- but as a real 207 Multi-Status
        // reporting *why*, not the 400 Bad Request handleProppatch used
        // to send for any body it hadn't yet decided was coming (i.e.
        // the body was genuinely received and parsed here, not silently
        // treated as absent).
        assertEquals(HttpStatus.MULTI_STATUS.code, st.status());
    }

    @Test
    public void testLockRequestedScopeHonouredWithoutContentLengthHeader() throws Exception {
        String body = "<?xml version=\"1.0\"?><D:lockinfo xmlns:D=\"DAV:\">"
                + "<D:lockscope><D:shared/></D:lockscope>"
                + "<D:locktype><D:write/></D:locktype>"
                + "<D:owner>test-owner</D:owner></D:lockinfo>";
        RecordingState st = dispatchWithChunkedBody(newHandler(true), "LOCK", "/hello.txt", null, body);
        assertEquals(HttpStatus.OK.code, st.status());
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        // Without a Content-Length header, handleLock used to never see
        // this body arrive and fall back to its exclusive-lock default,
        // silently discarding the client's actual shared-lock request.
        assertTrue("lock should be shared, as requested: " + xml,
                xml.contains(DavConstants.ELEM_SHARED));
        assertFalse("lock should not have fallen back to the exclusive default: " + xml,
                xml.contains(DavConstants.ELEM_EXCLUSIVE));
    }

    @Test
    public void testGetLargeFileStreamsAllChunks() throws Exception {
        byte[] data = new byte[100000];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) ('a' + (i % 26));
        }
        Files.write(root.resolve("big.bin"), data);
        RecordingState st = dispatch(newHandler(true), "GET", "/big.bin", null);
        assertEquals(HttpStatus.OK.code, st.status());
        assertEquals("100000", st.header("Content-Length"));
        org.junit.Assert.assertArrayEquals(data, st.body());
    }

    @Test
    public void testGetEmptyFileHasEmptyBody() throws Exception {
        Files.createFile(root.resolve("empty.txt"));
        RecordingState st = dispatch(newHandler(true), "GET", "/empty.txt", null);
        assertEquals(HttpStatus.OK.code, st.status());
        assertEquals("0", st.header("Content-Length"));
        assertEquals(0, st.body().length);
    }

    @Test
    public void testDirectoryListingOrdersDirectoriesFirstThenByNameIgnoringCase()
            throws Exception {
        Files.write(root.resolve("b.txt"), new byte[2048]);
        Files.write(root.resolve("A.txt"), new byte[1]);
        Files.createDirectory(root.resolve("zdir"));
        RecordingState st = dispatch(newHandler(true), "GET", "/", null);
        String html = new String(st.body(), StandardCharsets.UTF_8);
        int sub = html.indexOf("sub/");
        int zdir = html.indexOf("zdir/");
        int a = html.indexOf(">A.txt<");
        int b = html.indexOf(">b.txt<");
        int hello = html.indexOf(">hello.txt<");
        assertTrue(html, sub >= 0 && zdir > sub);
        assertTrue("directories come before files", zdir < a);
        assertTrue("files sort ignoring case", a < b && b < hello);
    }

    @Test
    public void testDirectoryListingOfSubdirectoryLinksBackToParent() throws Exception {
        RecordingState st = dispatch(newHandler(true), "GET", "/sub/", null);
        String html = new String(st.body(), StandardCharsets.UTF_8);
        assertTrue(html, html.contains("nested.txt"));
        assertTrue(html, html.contains("href=\"/\">../</a>"));
    }

    @Test
    public void testCopyDirectoryRecursively() throws Exception {
        Files.createDirectories(root.resolve("sub/deeper"));
        Files.write(root.resolve("sub/deeper/leaf.txt"),
                "leaf".getBytes(StandardCharsets.UTF_8));
        RecordingState st = dispatch(newHandler(true), "COPY", "/sub",
                headers(DavConstants.HEADER_DESTINATION, "/sub2"));
        assertEquals(HttpStatus.CREATED.code, st.status());
        assertEquals("nested", new String(
                Files.readAllBytes(root.resolve("sub2/nested.txt")), StandardCharsets.UTF_8));
        assertEquals("leaf", new String(
                Files.readAllBytes(root.resolve("sub2/deeper/leaf.txt")),
                StandardCharsets.UTF_8));
        assertTrue("source is untouched", Files.exists(root.resolve("sub/deeper/leaf.txt")));
    }

    @Test
    public void testCopyDirectoryDepthZeroCopiesOnlyTheCollection() throws Exception {
        RecordingState st = dispatch(newHandler(true), "COPY", "/sub",
                headers(DavConstants.HEADER_DESTINATION, "/shell",
                        DavConstants.HEADER_DEPTH, "0"));
        assertEquals(HttpStatus.CREATED.code, st.status());
        assertTrue(Files.isDirectory(root.resolve("shell")));
        assertFalse(Files.exists(root.resolve("shell/nested.txt")));
    }

    @Test
    public void testPropfindDepth1SkipsHiddenFiles() throws Exception {
        Files.write(root.resolve(".secret"), "x".getBytes(StandardCharsets.UTF_8));
        RecordingState st = dispatch(newHandler(true), "PROPFIND", "/",
                headers(DavConstants.HEADER_DEPTH, "1"));
        assertEquals(HttpStatus.MULTI_STATUS.code, st.status());
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        assertFalse(xml, xml.contains(".secret"));
        assertTrue(xml.contains("hello.txt"));
    }

    @Test
    public void testPropfindDepth1DoesNotDescendIntoChildren() throws Exception {
        RecordingState st = dispatch(newHandler(true), "PROPFIND", "/",
                headers(DavConstants.HEADER_DEPTH, "1"));
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        assertFalse("nested.txt is two levels down: " + xml, xml.contains("nested.txt"));
    }

    // -- COPY and symbolic links inside a collection --

    @Test
    public void testCopyDoesNotCopyThroughFileLinkPointingOutsideTheRoot() throws Exception {
        Files.createSymbolicLink(root.resolve("sub/leak"), outside.resolve("secret.txt"));
        RecordingState st = dispatch(newHandler(true), "COPY", "/sub",
                headers(DavConstants.HEADER_DESTINATION, "/copied"));
        assertEquals(HttpStatus.CREATED.code, st.status());
        assertFalse("outside content must not be copied into the web root",
                Files.exists(root.resolve("copied/leak"),
                        java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertTrue("ordinary siblings are still copied",
                Files.exists(root.resolve("copied/nested.txt")));
    }

    @Test
    public void testCopyDoesNotDescendThroughDirectoryLinkPointingOutsideTheRoot()
            throws Exception {
        Files.createSymbolicLink(root.resolve("sub/outdir"), outside);
        RecordingState st = dispatch(newHandler(true), "COPY", "/sub",
                headers(DavConstants.HEADER_DESTINATION, "/copied"));
        assertEquals(HttpStatus.CREATED.code, st.status());
        assertFalse(Files.exists(root.resolve("copied/outdir/secret.txt")));
        assertFalse(Files.exists(root.resolve("copied/outdir"),
                java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    @Test(timeout = 30000)
    public void testCopyTerminatesOnLinkLoopBackToAnAncestor() throws Exception {
        Files.createSymbolicLink(root.resolve("sub/loop"), root);
        RecordingState st = dispatch(newHandler(true), "COPY", "/sub",
                headers(DavConstants.HEADER_DESTINATION, "/copied"));
        assertEquals(HttpStatus.CREATED.code, st.status());
        assertTrue(Files.exists(root.resolve("copied/nested.txt")));
        assertFalse("the loop must not be unrolled into the copy",
                Files.exists(root.resolve("copied/loop/sub"),
                        java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void testCopyStillFollowsALinkThatStaysInsideTheRoot() throws Exception {
        Files.createSymbolicLink(root.resolve("sub/alias"), helloFile);
        RecordingState st = dispatch(newHandler(true), "COPY", "/sub",
                headers(DavConstants.HEADER_DESTINATION, "/copied"));
        assertEquals(HttpStatus.CREATED.code, st.status());
        assertEquals(HELLO, new String(
                Files.readAllBytes(root.resolve("copied/alias")), StandardCharsets.UTF_8));
    }

    @Test(timeout = 30000)
    public void testCopyOfCollectionIntoItselfIsRefused() throws Exception {
        RecordingState st = dispatch(newHandler(true), "COPY", "/sub",
                headers(DavConstants.HEADER_DESTINATION, "/sub/inner"));
        assertEquals(HttpStatus.FORBIDDEN.code, st.status());
        assertFalse(Files.exists(root.resolve("sub/inner/nested.txt")));
    }

    // -- Symbolic links in listings, PROPFIND and welcome files --

    @Test
    public void testWelcomeFileLinkedOutsideTheRootIsNotServed() throws Exception {
        Files.createSymbolicLink(root.resolve("sub/index.html"), outside.resolve("secret.txt"));
        RecordingState st = dispatch(newHandler(true), "GET", "/sub/", null);
        assertFalse("outside file must not be served as the index",
                new String(st.body(), StandardCharsets.UTF_8).contains("TOP SECRET"));
    }

    @Test
    public void testWelcomeFileLinkedInsideTheRootIsStillServed() throws Exception {
        Files.write(root.resolve("real-index.html"),
                "<p>welcome</p>".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(root.resolve("sub/index.html"), root.resolve("real-index.html"));
        RecordingState st = dispatch(newHandler(true), "GET", "/sub/", null);
        assertEquals("<p>welcome</p>", new String(st.body(), StandardCharsets.UTF_8));
    }

    @Test
    public void testDirectoryListingOmitsLinksLeadingOutsideTheRoot() throws Exception {
        Files.createSymbolicLink(root.resolve("sub/leak"), outside.resolve("secret.txt"));
        Files.createSymbolicLink(root.resolve("sub/outdir"), outside);
        RecordingState st = dispatch(newHandler(true), "GET", "/sub/", null);
        String html = new String(st.body(), StandardCharsets.UTF_8);
        assertFalse(html, html.contains("leak"));
        assertFalse(html, html.contains("outdir"));
        assertTrue(html, html.contains("nested.txt"));
    }

    @Test
    public void testDirectoryListingKeepsLinksInsideTheRoot() throws Exception {
        Files.createSymbolicLink(root.resolve("sub/alias"), helloFile);
        RecordingState st = dispatch(newHandler(true), "GET", "/sub/", null);
        assertTrue(new String(st.body(), StandardCharsets.UTF_8).contains("alias"));
    }

    @Test
    public void testPropfindDepth1DoesNotReportLinksLeadingOutsideTheRoot() throws Exception {
        Files.createSymbolicLink(root.resolve("sub/leak"), outside.resolve("secret.txt"));
        RecordingState st = dispatch(newHandler(true), "PROPFIND", "/sub",
                headers(DavConstants.HEADER_DEPTH, "1"));
        assertEquals(HttpStatus.MULTI_STATUS.code, st.status());
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        assertFalse("size or name of an outside file must not appear: " + xml,
                xml.contains("leak"));
        assertTrue(xml.contains("nested.txt"));
    }

    @Test
    public void testPropfindDoesNotEnumerateADirectoryLinkedFromOutsideTheRoot()
            throws Exception {
        Files.createSymbolicLink(root.resolve("sub/outdir"), outside);
        RecordingState st = dispatch(newHandler(true), "PROPFIND", "/",
                headers(DavConstants.HEADER_DEPTH, "infinity"));
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        assertFalse(xml, xml.contains("secret.txt"));
        assertFalse(xml, xml.contains("outdir"));
        assertTrue("the rest of the tree is still reported: " + xml, xml.contains("nested.txt"));
    }

    @Test(timeout = 30000)
    public void testPropfindInfinityTerminatesOnLinkLoopToAnAncestor() throws Exception {
        Files.createSymbolicLink(root.resolve("sub/loop"), root);
        RecordingState st = dispatch(newHandler(true), "PROPFIND", "/",
                headers(DavConstants.HEADER_DEPTH, "infinity"));
        assertEquals(HttpStatus.MULTI_STATUS.code, st.status());
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        assertTrue(xml, xml.contains("nested.txt"));
        assertFalse("the loop is not unrolled: " + xml, xml.contains("loop"));
    }

    @Test
    public void testPropfindStillReportsLinksInsideTheRoot() throws Exception {
        Files.createSymbolicLink(root.resolve("sub/alias"), helloFile);
        RecordingState st = dispatch(newHandler(true), "PROPFIND", "/sub",
                headers(DavConstants.HEADER_DEPTH, "1"));
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        assertTrue(xml, xml.contains("alias"));
        assertTrue("reports the size of the target: " + xml,
                xml.contains(String.valueOf(HELLO.length())));
    }

    // -- A transport that takes little at a time --

    /** Takes at most 100 bytes a call, and says when to go on only when driven. */
    static class ThrottledState extends RecordingState {
        final LinkedBlockingQueue<Runnable> waiting = new LinkedBlockingQueue<Runnable>();
        int largestOffered;

        @Override
        public void bodyContent(ByteBuffer data) {
            largestOffered = Math.max(largestOffered, data.remaining());
            ByteBuffer piece = data.duplicate();
            piece.limit(piece.position() + Math.min(100, piece.remaining()));
            data.position(piece.limit());
            super.bodyContent(piece);
        }

        @Override
        public void onWritable(Runnable callback) {
            if (callback != null) {
                waiting.add(callback);
            }
        }

        // a connection runs everything on one thread: the driving one
        @Override
        public void execute(Runnable task) {
            waiting.add(task);
        }
    }

    private ThrottledState getThrottled(String method, String path,
            Map<String, String> extraHeaders) throws Exception {
        FileHandler handler = newHandler(true);
        List<Header> req = new ArrayList<Header>();
        HeaderFields.add(req, ":method", method);
        HeaderFields.add(req, ":path", path);
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                HeaderFields.add(req, e.getKey(), e.getValue());
            }
        }
        ThrottledState st = new ThrottledState();
        respondTo(handler, st);
        MessageEvents.headers(handler, req);
        handler.endMessage();
        while (!st.await(0, TimeUnit.SECONDS)) {
            Runnable next = st.waiting.poll(5, TimeUnit.SECONDS);
            if (next != null) {
                next.run();
            } else {
                assertTrue("response stalled", st.await(0, TimeUnit.SECONDS));
            }
        }
        return st;
    }

    @Test
    public void aFileIsSentAsItIsTaken() throws Exception {
        byte[] content = new byte[100000];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) (i % 251);
        }
        Files.write(root.resolve("big.bin"), content);
        ThrottledState st = getThrottled("GET", "/big.bin", null);
        assertArrayEquals(content, st.body());
    }

    @Test
    public void aLargeDirectoryIsListedAPieceAtATime() throws Exception {
        for (int i = 0; i < 2000; i++) {
            Files.write(subDir.resolve("entry-" + (10000 + i) + ".txt"), new byte[1]);
        }
        ThrottledState st = getThrottled("GET", "/sub/", null);
        String listing = new String(st.body(), StandardCharsets.UTF_8);
        assertTrue(listing.contains("entry-10000.txt"));
        assertTrue(listing.contains("entry-11999.txt"));
        assertTrue(listing.trim().endsWith("</html>"));
        assertTrue("listing was held whole: " + st.largestOffered,
                st.largestOffered < 32 * 1024);
    }

    @Test
    public void aPropfindIsSentAsItIsTaken() throws Exception {
        for (int i = 0; i < 200; i++) {
            Files.write(subDir.resolve("entry-" + (10000 + i) + ".txt"), new byte[1]);
        }
        ThrottledState st = getThrottled("PROPFIND", "/sub/", headers("depth", "1"));
        String xml = new String(st.body(), StandardCharsets.UTF_8);
        assertTrue(xml.contains("entry-10199.txt"));
        assertTrue(xml.trim().endsWith("multistatus>"));
    }

    // -- Recording HttpResponse double --

    /**
     * A minimal {@link HttpResponse} that records the response and runs
     * {@code execute}/{@code onWritable} callbacks inline (simulating an
     * always-writable transport on the calling thread).
     */
    static class RecordingState implements HttpResponse {
        private final Object lock = new Object();
        private final ByteArrayOutputStream bodyOut = new ByteArrayOutputStream();
        private final CountDownLatch done = new CountDownLatch(1);
        private final ResponseRecorder recorder = new ResponseRecorder();

        boolean await(long t, TimeUnit u) throws InterruptedException {
            return done.await(t, u);
        }

        int status() {
            synchronized (lock) {
                return recorder.isStarted() ? recorder.getStatus() : -1;
            }
        }

        String header(String name) {
            synchronized (lock) {
                return recorder.getValue(name);
            }
        }

        byte[] body() {
            synchronized (lock) {
                return bodyOut.toByteArray();
            }
        }

        @Override
        public void status(int code) {
            synchronized (lock) {
                recorder.status(code);
            }
        }

        @Override
        public void header(String name, ByteBuffer rawValue) {
            String value = java.nio.charset.StandardCharsets.ISO_8859_1.decode(rawValue.duplicate()).toString();
            synchronized (lock) {
                recorder.header(name, value);
            }
        }

        @Override
        public void endHeaders() {
            synchronized (lock) {
                recorder.endHeaders();
            }
        }

        @Override
        public void bodyContent(ByteBuffer data) {
            synchronized (lock) {
                recorder.bodyContent();
                byte[] b = new byte[data.remaining()];
                data.get(b);
                bodyOut.write(b, 0, b.length);
            }
        }

        @Override
        public void endMessage() {
            synchronized (lock) {
                recorder.endMessage();
            }
            done.countDown();
        }

        @Override
        public void execute(Runnable task) {
            task.run();
        }

        @Override
        public void onWritable(Runnable callback) {
            if (callback != null) {
                callback.run();
            }
        }

        @Override
        public void pauseRequestBody() {
        }

        @Override
        public void resumeRequestBody() {
        }

        @Override
        public void startPushPromise(org.bluezoo.gumdrop.http.HttpMethod method, String target) {
        }

        @Override
        public boolean endPushPromise() {
            return false;
        }

        @Override
        public void upgradeToWebSocket(String subprotocol,
                WebSocketEventHandler handler) {
        }

        @Override
        public void cancel() {
            done.countDown();
        }

        @Override
        public SocketAddress getRemoteAddress() {
            return null;
        }

        @Override
        public SocketAddress getLocalAddress() {
            return null;
        }

        @Override
        public boolean isSecure() {
            return false;
        }

        @Override
        public SecurityInfo getSecurityInfo() {
            return null;
        }

        @Override
        public HttpVersion getVersion() {
            return HttpVersion.HTTP_1_1;
        }

        @Override
        public String getScheme() {
            return "http";
        }

        @Override
        public SelectorLoop getSelectorLoop() {
            return null;
        }

        @Override
        public Principal getPrincipal() {
            return null;
        }
    }
}
