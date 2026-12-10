/*
 * SharedCoderGuardTest.java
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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * A {@code CharsetDecoder} or {@code CharsetEncoder} keeps state while it
 * works, so one held in a static field and used from several event loop
 * threads fails, or garbles text, under load. Each user needs its own.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class SharedCoderGuardTest {

    @Test
    public void noSourceSharesACharsetCoderBetweenThreads() throws IOException {
        File root = new File("src");
        if (!root.isDirectory()) {
            root = new File("../src");
        }
        assertTrue("source tree not found", root.isDirectory());
        List<String> violations = new ArrayList<String>();
        scan(root, violations);
        assertTrue("static charset coders: " + violations, violations.isEmpty());
    }

    private static void scan(File file, List<String> violations) throws IOException {
        File[] children = file.listFiles();
        if (children != null) {
            for (int i = 0; i < children.length; i++) {
                scan(children[i], violations);
            }
            return;
        }
        if (!file.getName().endsWith(".java")) {
            return;
        }
        List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            int equals = line.indexOf('=');
            String declaration = equals < 0 ? line : line.substring(0, equals);
            if (declaration.contains("static ") && declaration.indexOf('(') < 0
                    && (declaration.contains(" CharsetDecoder ")
                            || declaration.contains(" CharsetEncoder "))) {
                violations.add(file.getName() + ":" + (i + 1));
            }
        }
    }
}
