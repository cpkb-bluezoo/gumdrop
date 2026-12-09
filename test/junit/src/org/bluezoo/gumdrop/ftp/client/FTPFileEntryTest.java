/*
 * FTPFileEntryTest.java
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

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Unit tests for {@link FtpFileEntry}'s NLST/MLSD/LIST line parsers.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class FTPFileEntryTest {

    @Test
    public void testParseNlstLine() {
        FtpFileEntry entry = FtpFileEntry.parseNlstLine("readme.txt");
        assertEquals("readme.txt", entry.getName());
        assertEquals(-1, entry.getSize());
        assertFalse(entry.isDirectory());
    }

    @Test
    public void testParseMlsdFile() {
        FtpFileEntry entry = FtpFileEntry.parseMlsdLine(
                "Type=file;Size=1234;Modify=20260101120000; readme.txt");
        assertEquals("readme.txt", entry.getName());
        assertEquals(1234, entry.getSize());
        assertFalse(entry.isDirectory());
        assertEquals("20260101120000", entry.getFact("modify"));
        assertEquals("file", entry.getFact("type"));
    }

    @Test
    public void testParseMlsdDirectory() {
        FtpFileEntry entry = FtpFileEntry.parseMlsdLine("Type=dir;Sizd=0; pub");
        assertEquals("pub", entry.getName());
        assertTrue(entry.isDirectory());
    }

    @Test
    public void testParseMlsdFilenameWithSpaces() {
        FtpFileEntry entry = FtpFileEntry.parseMlsdLine(
                "Type=file;Size=10; my file.txt");
        assertEquals("my file.txt", entry.getName());
    }

    @Test
    public void testParseListFile() {
        FtpFileEntry entry = FtpFileEntry.parseListLine(
                "-rw-r--r-- 1 owner group 1234 Jan 01 00:00 readme.txt");
        assertEquals("readme.txt", entry.getName());
        assertEquals(1234, entry.getSize());
        assertFalse(entry.isDirectory());
    }

    @Test
    public void testParseListDirectory() {
        FtpFileEntry entry = FtpFileEntry.parseListLine(
                "drwxr-xr-x 2 owner group 4096 Jan 01 00:00 pub");
        assertEquals("pub", entry.getName());
        assertTrue(entry.isDirectory());
    }

    @Test
    public void testParseListUnrecognisedFormatFallsBackToWholeLine() {
        FtpFileEntry entry = FtpFileEntry.parseListLine("not a normal listing line");
        assertEquals("not a normal listing line", entry.getName());
        assertEquals(-1, entry.getSize());
    }

    @Test
    public void testToStringReturnsRawLine() {
        String raw = "-rw-r--r-- 1 owner group 1234 Jan 01 00:00 readme.txt";
        FtpFileEntry entry = FtpFileEntry.parseListLine(raw);
        assertEquals(raw, entry.toString());
        assertEquals(raw, entry.getRawLine());
    }

    // A listing comes from the server, which may be hostile: a name that
    // would leave the directory it is saved in is not passed on.

    @Test
    public void testNlstTraversalIsRejected() {
        assertNull(FtpFileEntry.parseNlstLine("../../.ssh/authorized_keys"));
        assertNull(FtpFileEntry.parseNlstLine("a/../../b"));
        assertNull(FtpFileEntry.parseNlstLine(".."));
        assertNull(FtpFileEntry.parseNlstLine("a\\..\\b"));
        assertNull(FtpFileEntry.parseNlstLine("x\u0000.txt"));
        assertNull(FtpFileEntry.parseNlstLine("x\ny"));
    }

    @Test
    public void testNlstPathsWithinTheDirectoryAreKept() {
        assertEquals("dir/file.txt", FtpFileEntry.parseNlstLine("dir/file.txt").getName());
        assertEquals("/pub/file.txt", FtpFileEntry.parseNlstLine("/pub/file.txt").getName());
        assertEquals("a b.txt", FtpFileEntry.parseNlstLine("a b.txt").getName());
    }

    @Test
    public void testMlsdNameWithSeparatorIsRejected() {
        assertNull(FtpFileEntry.parseMlsdLine("Type=file;Size=1; ../../x"));
        assertNull(FtpFileEntry.parseMlsdLine("Type=file;Size=1; a/b"));
        assertNull(FtpFileEntry.parseMlsdLine("Type=file;Size=1; a\\b"));
        assertNull(FtpFileEntry.parseMlsdLine("Type=file;Size=1; x\u0000"));
    }

    @Test
    public void testMlsdCurrentAndParentDirectoryEntriesAreKept() {
        assertEquals(".", FtpFileEntry.parseMlsdLine("Type=cdir; .").getName());
        assertEquals("..", FtpFileEntry.parseMlsdLine("Type=pdir; ..").getName());
    }

    @Test
    public void testListNameWithSeparatorIsRejected() {
        assertNull(FtpFileEntry.parseListLine("-rw-r--r-- 1 o g 5 Jan 01 00:00 ../../x"));
        assertNull(FtpFileEntry.parseListLine("-rw-r--r-- 1 o g 5 Jan 01 00:00 a/b"));
        assertNull(FtpFileEntry.parseListLine("-rw-r--r-- 1 o g 5 Jan 01 00:00 x\u0007y"));
        assertEquals("a b", FtpFileEntry.parseListLine("-rw-r--r-- 1 o g 5 Jan 01 00:00 a b").getName());
    }
}
