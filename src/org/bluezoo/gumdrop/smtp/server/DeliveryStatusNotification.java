/*
 * DeliveryStatusNotification.java
 * Copyright (C) 2025, 2026 Chris Burdess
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

package org.bluezoo.gumdrop.smtp.server;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Writes the message telling a sender which recipients were not reached: a
 * delivery status notification (RFC 3464) in a multipart/report (RFC 6522).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class DeliveryStatusNotification {

    private DeliveryStatusNotification() {
    }

    /**
     * @param hostname the reporting host
     * @param sender the address the notification is for
     * @param recipients the addresses that failed
     * @param statuses an enhanced status code for each
     * @param diagnostics what went wrong with each
     * @param full whether to return the whole message, not just its header
     * @param original the message that could not be delivered
     * @return the notification, with CRLF line endings
     */
    static byte[] build(String hostname, String sender, List<String> recipients,
                        List<String> statuses, List<String> diagnostics,
                        boolean full, byte[] original) {
        String boundary = "dsn-" + UUID.randomUUID();
        String date = DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.US)
                .format(ZonedDateTime.now());
        StringBuilder sb = new StringBuilder();
        sb.append("From: Mail Delivery System <MAILER-DAEMON@").append(hostname).append(">\r\n");
        sb.append("To: <").append(sender).append(">\r\n");
        sb.append("Subject: Undelivered Mail Returned to Sender\r\n");
        sb.append("Date: ").append(date).append("\r\n");
        sb.append("Message-ID: <").append(UUID.randomUUID()).append('@')
                .append(hostname).append(">\r\n");
        sb.append("Auto-Submitted: auto-replied\r\n");
        sb.append("MIME-Version: 1.0\r\n");
        sb.append("Content-Type: multipart/report; report-type=delivery-status;\r\n");
        sb.append("\tboundary=\"").append(boundary).append("\"\r\n\r\n");

        sb.append("--").append(boundary).append("\r\n");
        sb.append("Content-Type: text/plain; charset=utf-8\r\n\r\n");
        sb.append("Your message could not be delivered to:\r\n\r\n");
        for (int i = 0; i < recipients.size(); i++) {
            sb.append("  ").append(recipients.get(i)).append(": ")
                    .append(printable(diagnostics.get(i))).append("\r\n");
        }
        sb.append("\r\nNo further attempt will be made.\r\n");

        sb.append("\r\n--").append(boundary).append("\r\n");
        sb.append("Content-Type: message/delivery-status\r\n\r\n");
        sb.append("Reporting-MTA: dns; ").append(hostname).append("\r\n");
        for (int i = 0; i < recipients.size(); i++) {
            sb.append("\r\nFinal-Recipient: rfc822; ").append(recipients.get(i)).append("\r\n");
            sb.append("Action: failed\r\n");
            sb.append("Status: ").append(statuses.get(i)).append("\r\n");
            sb.append("Diagnostic-Code: smtp; ")
                    .append(printable(diagnostics.get(i))).append("\r\n");
        }

        sb.append("\r\n--").append(boundary).append("\r\n");
        sb.append("Content-Type: ").append(full ? "message/rfc822" : "text/rfc822-headers")
                .append("\r\n\r\n");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] head = sb.toString().getBytes(StandardCharsets.UTF_8);
        out.write(head, 0, head.length);
        out.write(original, 0, full ? original.length : headerLength(original));
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        out.write(tail, 0, tail.length);
        return out.toByteArray();
    }

    // up to the empty line that ends the header section
    private static int headerLength(byte[] message) {
        for (int i = 0; i + 3 < message.length; i++) {
            if (message[i] == '\r' && message[i + 1] == '\n'
                    && message[i + 2] == '\r' && message[i + 3] == '\n') {
                return i + 2;
            }
        }
        return message.length;
    }

    // what a server said goes into a header field
    private static String printable(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length() && i < 500; i++) {
            char c = text.charAt(i);
            sb.append(c >= ' ' && c <= '~' ? c : '?');
        }
        return sb.toString();
    }
}
