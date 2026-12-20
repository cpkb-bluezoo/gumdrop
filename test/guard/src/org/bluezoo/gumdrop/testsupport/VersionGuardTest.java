/*
 * VersionGuardTest.java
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

package org.bluezoo.gumdrop.testsupport;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The version the server reports about itself ({@code Gumdrop.VERSION}, in
 * the {@code Server} field and telemetry) must be the major and minor number
 * of the version being built.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class VersionGuardTest {

    @Test
    public void reportedVersionFollowsTheBuildVersion() throws IOException {
        String built = find("build.xml", "name='version' value='(\\d+\\.\\d+)\\.\\d+'");
        String reported = find("src/org/bluezoo/gumdrop/Gumdrop.java",
                "String VERSION = \"([^\"]*)\"");
        assertEquals("Gumdrop.VERSION", built, reported);
    }

    private static String find(String file, String pattern) throws IOException {
        Path path = Paths.get(System.getProperty("user.dir")).resolve(file);
        String text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile(pattern).matcher(text);
        assertTrue(pattern + " not found in " + file, matcher.find());
        return matcher.group(1);
    }
}
