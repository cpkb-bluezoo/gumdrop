/*
 * DnssecChainValidator.java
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

import java.util.List;

import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.dns.DnsType;

/**
 * Decides whether a set of already verified NSEC or NSEC3 records denies a
 * particular name or type (RFC 4035 section 5.4, RFC 5155 section 8).
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class DnssecDenial {

    /** What the records prove. */
    enum Result {
        PROVEN,
        /** Covered only by an opt-out span, which may hide unsigned names. */
        OPT_OUT,
        UNPROVEN
    }

    private DnssecDenial() {
    }

    static Result check(String name, DnsType type, boolean noSuchName, String zone,
                        List<DnsResourceRecord> proofs) {
        String n = DnssecValidator.canonicalizeName(name);
        if (proofs.get(0).getType() == DnsType.NSEC) {
            return nsec(n, type, noSuchName, proofs);
        }
        return nsec3(n, type, noSuchName,
                DnssecValidator.canonicalizeName(zone), proofs);
    }

    /** Whether a proven NODATA for DS shows a zone cut: NS there, and no SOA. */
    static boolean isDelegation(String name, String zone, List<DnsResourceRecord> proofs) {
        DnsResourceRecord match = proofs.get(0).getType() == DnsType.NSEC
                ? matchingNsec(name, proofs)
                : matchingNsec3(name, DnssecValidator.canonicalizeName(zone), proofs);
        if (match == null) {
            return false;
        }
        List<Integer> types = match.getType() == DnsType.NSEC
                ? match.getNSECTypeBitMaps() : match.getNSEC3TypeBitMaps();
        return types.contains(Integer.valueOf(DnsType.NS.getValue()))
                && !types.contains(Integer.valueOf(DnsType.SOA.getValue()));
    }

    /**
     * Whether a wildcard may answer for a name: the name is not there
     * (NSEC), or nothing is at the next name below the wildcard's parent
     * (NSEC3).
     */
    static Result noCloserName(String name, String nextCloser, String zone,
                               List<DnsResourceRecord> proofs) {
        if (proofs.get(0).getType() == DnsType.NSEC) {
            return coveringNsec(name, proofs) != null ? Result.PROVEN : Result.UNPROVEN;
        }
        DnsResourceRecord cover = coveringNsec3(nextCloser,
                DnssecValidator.canonicalizeName(zone), proofs);
        if (cover == null) {
            return Result.UNPROVEN;
        }
        return (cover.getRData()[1] & 0x01) != 0 ? Result.OPT_OUT : Result.PROVEN;
    }

    private static Result nsec(String name, DnsType type, boolean noSuchName,
                               List<DnsResourceRecord> proofs) {
        DnsResourceRecord match = matchingNsec(name, proofs);
        if (match != null) {
            return !noSuchName && lacks(match.getNSECTypeBitMaps(), type)
                    ? Result.PROVEN : Result.UNPROVEN;
        }
        DnsResourceRecord cover = coveringNsec(name, proofs);
        if (cover == null) {
            return Result.UNPROVEN;
        }
        String owner = DnssecValidator.canonicalizeName(cover.getName());
        String next = DnssecValidator.canonicalizeName(cover.getNSECNextDomainName());
        if (next.endsWith("." + name)) {
            // an empty non-terminal: the name exists and has no records
            return noSuchName ? Result.UNPROVEN : Result.PROVEN;
        }
        // the closest name that does exist, and the wildcard below it
        String encloser = name;
        while (!encloser.isEmpty() && !isSuffix(owner, encloser) && !isSuffix(next, encloser)) {
            encloser = parent(encloser);
        }
        String wildcard = encloser.isEmpty() ? "*" : "*." + encloser;
        if (noSuchName) {
            return coveringNsec(wildcard, proofs) != null ? Result.PROVEN : Result.UNPROVEN;
        }
        DnsResourceRecord wild = matchingNsec(wildcard, proofs);
        return wild != null && lacks(wild.getNSECTypeBitMaps(), type)
                ? Result.PROVEN : Result.UNPROVEN;
    }

    private static DnsResourceRecord matchingNsec(String name, List<DnsResourceRecord> proofs) {
        for (DnsResourceRecord rr : proofs) {
            if (name.equals(DnssecValidator.canonicalizeName(rr.getName()))) {
                return rr;
            }
        }
        return null;
    }

    private static DnsResourceRecord coveringNsec(String name, List<DnsResourceRecord> proofs) {
        for (DnsResourceRecord rr : proofs) {
            if (DnssecValidator.isNameBetween(
                    DnssecValidator.canonicalizeName(rr.getName()), name,
                    DnssecValidator.canonicalizeName(rr.getNSECNextDomainName()))) {
                return rr;
            }
        }
        return null;
    }

    private static Result nsec3(String name, DnsType type, boolean noSuchName, String zone,
                                List<DnsResourceRecord> proofs) {
        DnsResourceRecord match = matchingNsec3(name, zone, proofs);
        if (match != null) {
            return !noSuchName && lacks(match.getNSEC3TypeBitMaps(), type)
                    ? Result.PROVEN : Result.UNPROVEN;
        }
        // RFC 5155 section 8.3: an ancestor that exists, and nothing at the
        // next name down from it towards the one asked about
        String nextCloser = name;
        while (!nextCloser.equals(zone) && !nextCloser.isEmpty()) {
            String encloser = parent(nextCloser);
            if (matchingNsec3(encloser, zone, proofs) != null) {
                DnsResourceRecord cover = coveringNsec3(nextCloser, zone, proofs);
                if (cover == null) {
                    return Result.UNPROVEN;
                }
                if ((cover.getRData()[1] & 0x01) != 0) {
                    return Result.OPT_OUT;
                }
                String wildcard = encloser.isEmpty() ? "*" : "*." + encloser;
                if (noSuchName) {
                    return coveringNsec3(wildcard, zone, proofs) != null
                            ? Result.PROVEN : Result.UNPROVEN;
                }
                DnsResourceRecord wild = matchingNsec3(wildcard, zone, proofs);
                return wild != null && lacks(wild.getNSEC3TypeBitMaps(), type)
                        ? Result.PROVEN : Result.UNPROVEN;
            }
            nextCloser = encloser;
        }
        return Result.UNPROVEN;
    }

    private static DnsResourceRecord matchingNsec3(String name, String zone,
                                                   List<DnsResourceRecord> proofs) {
        for (DnsResourceRecord rr : proofs) {
            String hash = hash(name, rr);
            String owner = DnssecValidator.canonicalizeName(rr.getName());
            if (hash != null && owner.equals(zone.isEmpty()
                    ? hash.toLowerCase() : hash.toLowerCase() + "." + zone)) {
                return rr;
            }
        }
        return null;
    }

    private static DnsResourceRecord coveringNsec3(String name, String zone,
                                                   List<DnsResourceRecord> proofs) {
        for (DnsResourceRecord rr : proofs) {
            String hash = hash(name, rr);
            String owner = DnssecValidator.canonicalizeName(rr.getName());
            int dot = owner.indexOf('.');
            if (hash == null || dot < 0 && !zone.isEmpty()
                    || dot >= 0 && !owner.substring(dot + 1).equals(zone)) {
                continue;
            }
            String from = (dot < 0 ? owner : owner.substring(0, dot)).toUpperCase();
            String to = DnssecValidator.base32HexEncode(rr.getNSEC3NextHashedOwner());
            boolean after = hash.compareTo(from) > 0;
            boolean before = hash.compareTo(to) < 0;
            // the last span of the chain wraps round to the first
            if (to.compareTo(from) > 0 ? after && before : after || before) {
                return rr;
            }
        }
        return null;
    }

    private static String hash(String name, DnsResourceRecord rr) {
        byte[] hash = DnssecValidator.nsec3Hash(name, rr.getNSEC3HashAlgorithm(),
                rr.getNSEC3Iterations(), rr.getNSEC3Salt());
        return hash == null ? null : DnssecValidator.base32HexEncode(hash);
    }

    private static boolean lacks(List<Integer> types, DnsType type) {
        return !types.contains(Integer.valueOf(type.getValue()))
                && !types.contains(Integer.valueOf(DnsType.CNAME.getValue()));
    }

    private static boolean isSuffix(String name, String suffix) {
        return name.equals(suffix) || name.endsWith("." + suffix);
    }

    static String parent(String name) {
        int dot = name.indexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1);
    }
}
