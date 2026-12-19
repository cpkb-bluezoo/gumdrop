/*
 * NewToken.java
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

package org.bluezoo.gumdrop.quic.packet;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.bluezoo.gumdrop.crypto.CryptoServices;

/**
 * The token a server sends in a NEW_TOKEN frame for a client to present on
 * a later connection, showing that it can be reached at its address (RFC
 * 9000 section 8.1.3). It is sealed with AES-256-GCM to the client's IP
 * address (not its port), and holds the QUIC version it was issued in and
 * the time of issue. The first byte, in the clear and authenticated, tells
 * it apart from a {@link RetryToken}.
 *
 * <p>The server keeps no record of the tokens it has issued, so one that is
 * captured can be presented again, from the same address, until it expires.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
public final class NewToken {

    private static final byte TYPE_NEW_TOKEN = 2;
    private static final int TYPE_LENGTH = 1;
    private static final int NONCE_LENGTH = 12;
    private static final int GCM_TAG_LENGTH = 16;
    private static final int PLAINTEXT_LENGTH = 4 + 8;
    private static final int TOKEN_LENGTH = TYPE_LENGTH + NONCE_LENGTH + PLAINTEXT_LENGTH + GCM_TAG_LENGTH;

    private NewToken() {
    }

    /**
     * Seals a new token.
     *
     * @param key the sealing key (32 bytes, AES-256)
     * @param clientAddress the client's address
     * @param version the QUIC version of the connection issuing it
     * @param issuedAtMillis the issue time, {@link System#currentTimeMillis()}
     * @param crypto the services the cipher and nonce come from
     * @return the opaque token bytes
     */
    public static byte[] seal(byte[] key, InetAddress clientAddress, QuicVersion version, long issuedAtMillis,
            CryptoServices crypto) {
        byte[] nonce = new byte[NONCE_LENGTH];
        crypto.nextBytes(nonce);
        ByteBuffer plaintext = ByteBuffer.allocate(PLAINTEXT_LENGTH);
        plaintext.putInt(version.getWireValue());
        plaintext.putLong(issuedAtMillis);
        try {
            Cipher cipher = crypto.cipher("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(GCM_TAG_LENGTH * 8, nonce));
            cipher.updateAAD(new byte[] { TYPE_NEW_TOKEN });
            cipher.updateAAD(clientAddress.getAddress());
            ByteBuffer token = ByteBuffer.allocate(TOKEN_LENGTH);
            token.put(TYPE_NEW_TOKEN);
            token.put(nonce);
            token.put(cipher.doFinal(plaintext.array()));
            return token.array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Token sealing failed", e);
        }
    }

    /**
     * Returns whether a token received in an Initial packet shows that its
     * sender has been at this address recently.
     *
     * @param key the sealing key, as passed to {@link #seal}
     * @param token the received token bytes
     * @param clientAddress the source address of the Initial packet
     * @param version the QUIC version of the Initial packet
     * @param nowMillis the current time
     * @param lifetimeMillis how long after issue a token is accepted
     * @param crypto the services the cipher comes from
     * @return true if it was sealed with this key, for this address and
     *         version, and has not expired
     */
    public static boolean isValid(byte[] key, byte[] token, InetAddress clientAddress, QuicVersion version,
            long nowMillis, long lifetimeMillis, CryptoServices crypto) {
        if (token.length != TOKEN_LENGTH || token[0] != TYPE_NEW_TOKEN) {
            return false;
        }
        byte[] nonce = new byte[NONCE_LENGTH];
        System.arraycopy(token, TYPE_LENGTH, nonce, 0, NONCE_LENGTH);
        try {
            Cipher cipher = crypto.cipher("AES/GCM/NoPadding");
            // the decrypt side: the nonce is the random one read back from the token
            // codeql[java/static-initialization-vector]
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(GCM_TAG_LENGTH * 8, nonce));
            cipher.updateAAD(new byte[] { TYPE_NEW_TOKEN });
            cipher.updateAAD(clientAddress.getAddress());
            ByteBuffer plaintext = ByteBuffer.wrap(cipher.doFinal(token, TYPE_LENGTH + NONCE_LENGTH,
                    PLAINTEXT_LENGTH + GCM_TAG_LENGTH));
            int issuedVersion = plaintext.getInt();
            long issuedAtMillis = plaintext.getLong();
            return issuedVersion == version.getWireValue() && nowMillis - issuedAtMillis <= lifetimeMillis;
        } catch (GeneralSecurityException e) {
            return false;
        }
    }
}
