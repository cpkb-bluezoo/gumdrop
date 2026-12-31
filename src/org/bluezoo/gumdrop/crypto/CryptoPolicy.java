/*
 * CryptoPolicy.java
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

package org.bluezoo.gumdrop.crypto;

import java.security.Key;
import java.security.interfaces.ECKey;
import java.security.interfaces.EdECKey;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * What NIST disallows, and from when, applied to a configuration.
 *
 * <p>NIST has announced that elliptic-curve cryptography on curves smaller
 * than 384 bits, among them P-256, X25519 and Ed25519, is disallowed after
 * 31 December 2027, except for legacy use: verifying signatures and
 * recomputing keys for information already protected. This class reports
 * what a <em>server</em> would use for new protection that falls under
 * that: a standalone key exchange group on such a curve, and a certificate
 * key on one. A hybrid group such as {@code X25519MLKEM768} is not
 * reported: NIST allows an elliptic-curve scheme as one input to an
 * approved hybrid key establishment. A key that only verifies, such as a
 * trusted CA's, is not asked about.
 *
 * <p>The dates live in this class alone, so that a change NIST makes to
 * them is a change to one constant. The clock is a parameter so that a test
 * can ask what the answer will be on a later day. Only what is
 * <em>disallowed</em> is reported; what is merely deprecated is not.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://csrc.nist.gov/projects/crypto-transitions/timelines">NIST transition timelines</a>
 */
public final class CryptoPolicy {

    /** Curves below 384 bits are disallowed for new protection after this day. */
    private static final LocalDate SMALL_CURVES_DISALLOWED_AFTER = LocalDate.of(2027, 12, 31);

    /** The standalone key exchange groups on curves below 384 bits. */
    private static final Set<NamedGroup> SMALL_CURVE_GROUPS =
            EnumSet.of(NamedGroup.X25519, NamedGroup.SECP256R1);

    private static final int CURVE_BITS_DISALLOWED_BELOW = 384;

    private final Clock clock;

    /**
     * Creates a policy that reads the date from a clock.
     *
     * @param clock the clock giving today's date
     */
    public CryptoPolicy(Clock clock) {
        this.clock = clock;
    }

    /**
     * Returns the policy for today, by the system clock in UTC.
     *
     * @return the policy
     */
    public static CryptoPolicy system() {
        return new CryptoPolicy(Clock.systemUTC());
    }

    /**
     * Returns the last day on which a curve below 384 bits may still be used
     * for new protection.
     *
     * @return the date
     */
    public LocalDate getDisallowedAfter() {
        return SMALL_CURVES_DISALLOWED_AFTER;
    }

    /**
     * Returns whether the date has passed after which curves below 384 bits
     * are disallowed.
     *
     * @return true from the day after {@link #getDisallowedAfter()}
     */
    public boolean isInForce() {
        return LocalDate.now(clock).isAfter(SMALL_CURVES_DISALLOWED_AFTER);
    }

    /**
     * Returns the groups of a list that are disallowed today, in the order
     * given, each once.
     *
     * @param groups the groups a server offers
     * @return the disallowed ones, empty before the date
     */
    public List<NamedGroup> disallowedGroups(List<NamedGroup> groups) {
        if (!isInForce()) {
            return Collections.emptyList();
        }
        List<NamedGroup> found = new ArrayList<NamedGroup>();
        for (int i = 0; i < groups.size(); i++) {
            NamedGroup group = groups.get(i);
            if (SMALL_CURVE_GROUPS.contains(group) && !found.contains(group)) {
                found.add(group);
            }
        }
        return found;
    }

    /**
     * Describes a signing or certificate key if it is disallowed today.
     *
     * @param key a public or private key
     * @return a description such as {@code ECDSA P-256} or {@code Ed25519},
     *         or null if the key is allowed or the date has not passed
     */
    public String describeDisallowedKey(Key key) {
        if (!isInForce()) {
            return null;
        }
        if (key instanceof ECKey) {
            int bits = ((ECKey) key).getParams().getCurve().getField().getFieldSize();
            if (bits < CURVE_BITS_DISALLOWED_BELOW) {
                return "ECDSA P-" + bits;
            }
            return null;
        }
        if (key instanceof EdECKey && "Ed25519".equalsIgnoreCase(((EdECKey) key).getParams().getName())) {
            return "Ed25519";
        }
        return null;
    }

}
