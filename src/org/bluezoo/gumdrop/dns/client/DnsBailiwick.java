/*
 * DnsBailiwick.java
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

package org.bluezoo.gumdrop.dns.client;

import org.bluezoo.gumdrop.dns.DnsType;
import java.util.Set;
import java.util.HashSet;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;

import java.util.ArrayList;
import java.util.List;

/**
 * Bailiwick checks for DNS responses.
 *
 * <p>Prevents trusting records from a child zone when resolving a parent
 * name (cache poisoning class attacks).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class DnsBailiwick {

    private static final int TYPE_DNAME = 39;

    private DnsBailiwick() {
    }

    /**
     * Normalizes a domain name for comparison (lowercase, no trailing dot).
     */
    public static String normalize(String name) {
        if (name == null) {
            return "";
        }
        String n = name.toLowerCase();
        if (n.endsWith(".")) {
            n = n.substring(0, n.length() - 1);
        }
        return n;
    }

    /**
     * Case-insensitive domain name equality.
     */
    public static boolean namesEqual(String a, String b) {
        return normalize(a).equals(normalize(b));
    }

    /**
     * Returns true if {@code recordOwner} is the same as {@code qname} or a
     * subdomain of it (record owner is within the bailiwick of the query).
     */
    public static boolean isWithinBailiwick(String recordOwner, String qname) {
        String owner = normalize(recordOwner);
        String query = normalize(qname);
        if (owner.isEmpty() || query.isEmpty()) {
            return false;
        }
        if (owner.equals(query)) {
            return true;
        }
        return owner.endsWith("." + query);
    }

    /**
     * Filters answer records to those owned within the query name's bailiwick.
     */
    public static List<DnsResourceRecord> filterAnswersInBailiwick(
            String qname, List<DnsResourceRecord> answers) {
        if (answers == null || answers.isEmpty()) {
            return answers;
        }
        List<DnsResourceRecord> filtered = new ArrayList<>();
        for (DnsResourceRecord rr : answers) {
            if (isWithinBailiwick(rr.getName(), qname)) {
                filtered.add(rr);
            }
        }
        return filtered;
    }

    /**
     * Filters authority records to those owned within the query name's bailiwick.
     */
    public static List<DnsResourceRecord> filterAuthoritiesInBailiwick(
            String qname, List<DnsResourceRecord> authorities) {
        if (authorities == null || authorities.isEmpty()) {
            return authorities;
        }
        List<DnsResourceRecord> filtered = new ArrayList<>();
        for (DnsResourceRecord rr : authorities) {
            if (isWithinBailiwick(rr.getName(), qname)) {
                filtered.add(rr);
            }
        }
        return filtered;
    }

    /**
     * Returns the answer records that have to do with a question: those for
     * the name asked about, those for the names its CNAMEs lead to, and the
     * DNAMEs above any of these, each with its signatures.
     *
     * @param qname the name asked about
     * @param answers the answer section
     * @return the records that belong to the answer, in their order
     */
    public static List<DnsResourceRecord> filterAnswerChain(
            String qname, List<DnsResourceRecord> answers) {
        if (answers == null || answers.isEmpty()) {
            return answers;
        }
        Set<String> names = new HashSet<String>();
        String name = normalize(qname);
        // a name already seen ends a loop
        while (name != null && names.add(name)) {
            String next = null;
            for (DnsResourceRecord rr : answers) {
                if (rr.getType() == DnsType.CNAME && name.equals(normalize(rr.getName()))) {
                    next = normalize(rr.getTargetName());
                }
            }
            name = next;
        }
        List<DnsResourceRecord> filtered = new ArrayList<>();
        for (DnsResourceRecord rr : answers) {
            String owner = normalize(rr.getName());
            boolean dname = rr.getRawType() == TYPE_DNAME || rr.getType() == DnsType.RRSIG
                    && rr.getRRSIGTypeCovered() == TYPE_DNAME;
            if (names.contains(owner) || dname && isAbove(owner, names)) {
                filtered.add(rr);
            }
        }
        return filtered;
    }

    private static boolean isAbove(String owner, Set<String> names) {
        for (String name : names) {
            if (name.endsWith("." + owner)) {
                return true;
            }
        }
        return false;
    }

}
