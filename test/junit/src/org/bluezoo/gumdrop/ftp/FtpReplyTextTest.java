/*
 * FtpReplyTextTest.java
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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.
 * If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.ftp;

import org.junit.Test;

import java.util.Locale;
import java.util.ResourceBundle;

import static org.junit.Assert.assertFalse;

/**
 * The server adds the reply code to each message, so no message may carry one.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public class FtpReplyTextTest {

    @Test
    public void noReplyTextStartsWithACode() {
        String[] languages = { "en", "de", "fr", "es" };
        for (int i = 0; i < languages.length; i++) {
            ResourceBundle bundle = ResourceBundle.getBundle(
                    "org.bluezoo.gumdrop.ftp.L10N", new Locale(languages[i]));
            for (String key : bundle.keySet()) {
                if (key.startsWith("ftp.")) {
                    String text = bundle.getString(key);
                    assertFalse(languages[i] + " " + key + ": " + text, startsWithCode(text));
                }
            }
        }
    }

    private static boolean startsWithCode(String text) {
        return text.length() > 3 && Character.isDigit(text.charAt(0))
                && Character.isDigit(text.charAt(1)) && Character.isDigit(text.charAt(2))
                && (text.charAt(3) == ' ' || text.charAt(3) == '-');
    }
}
