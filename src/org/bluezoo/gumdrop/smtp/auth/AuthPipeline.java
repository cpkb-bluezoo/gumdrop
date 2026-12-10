/*
 * AuthPipeline.java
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

package org.bluezoo.gumdrop.smtp.auth;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.dns.client.DnsResolver;
import org.bluezoo.gumdrop.mime.MimeParseException;
import org.bluezoo.gumdrop.mime.rfc5322.EmailAddress;
import org.bluezoo.gumdrop.mime.rfc5322.MessageHandler;
import org.bluezoo.gumdrop.smtp.SmtpPipeline;

/**
 * Authentication pipeline for SPF, DKIM, DMARC, and optional ARC checks.
 * Integrates RFC 7208 (SPF), RFC 6376 (DKIM), RFC 7489 (DMARC), RFC 8617 (ARC).
 *
 * <p>AuthPipeline implements {@link SmtpPipeline} to integrate with
 * SMTPConnection. Configure it with callbacks for the checks you want,
 * then associate it with the connection.
 *
 * <p>The pipeline is purely event-driven:
 * <ul>
 *   <li>SPF check runs at MAIL FROM, delivers result via {@link SpfCallback}</li>
 *   <li>DKIM verification runs at end-of-data, delivers result via {@link DkimCallback}</li>
 *   <li>DMARC evaluation runs when DKIM completes (using accumulated SPF result
 *       and From domain), delivers result via {@link DmarcCallback}</li>
 * </ul>
 *
 * <p>Example usage:
 *
 * <pre><code>
 * AuthPipeline pipeline = new AuthPipeline.Builder(resolver, clientIP, heloHost)
 *     .onSPF((result, explanation) -&gt; {
 *         if (result == SpfResult.FAIL) {
 *             // Log or take action
 *         }
 *     })
 *     .onDMARC((result, policy, domain, verdict) -&gt; {
 *         if (verdict == AuthVerdict.REJECT) {
 *             // Reject message
 *         }
 *     })
 *     .build();
 * </code></pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see SmtpPipeline
 * @see DmarcValidator
 * @see DmarcMessageHandler
 * @see <a href="https://www.rfc-editor.org/rfc/rfc7208">RFC 7208 - SPF</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc6376">RFC 6376 - DKIM</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc7489">RFC 7489 - DMARC</a>
 */
@SuppressWarnings("removal") // uses value classes that are deprecated for removal
public class AuthPipeline implements SmtpPipeline {

    private static final Logger LOGGER = Logger.getLogger(AuthPipeline.class.getName());

    private static final ResourceBundle L10N =
            ResourceBundle.getBundle("org.bluezoo.gumdrop.smtp.auth.L10N");

    private final DnsResolver resolver;
    private final InetAddress clientIP;
    private final String heloHost;

    // User callbacks
    private final SpfCallback spfCallback;
    private final DkimCallback dkimCallback;
    private final DmarcCallback dmarcCallback;
    private final ArcCallback arcCallback;
    private final ArcDmarcPolicy arcDmarcPolicy;

    // User's message handler for teed content
    private final MessageHandler messageHandler;

    // Validators
    private final SpfValidator spfValidator;
    private final DkimValidator dkimValidator;
    private final ArcValidator arcValidator;

    // Per-message state
    private DkimMessageParser parser;

    /** The channel the message is written to, which holds an incomplete header line. */
    private ParserChannel channel;
    private DmarcValidator dmarcValidator;

    /**
     * Creates a pipeline from the builder.
     */
    private AuthPipeline(Builder builder) {
        this.resolver = builder.resolver;
        this.clientIP = builder.clientIP;
        this.heloHost = builder.heloHost;

        this.spfCallback = builder.spfCallback;
        this.dkimCallback = builder.dkimCallback;
        this.dmarcCallback = builder.dmarcCallback;
        this.arcCallback = builder.arcCallback;
        this.arcDmarcPolicy = builder.arcDmarcPolicy;
        this.messageHandler = builder.messageHandler;

        // Create validators
        this.spfValidator = new SpfValidator(resolver);
        this.dkimValidator = new DkimValidator(resolver);
        if (builder.arcCallback != null || builder.arcDmarcPolicy != null) {
            this.arcValidator = new ArcValidator(resolver);
        } else {
            this.arcValidator = null;
        }
    }

    // -- SmtpPipeline implementation --

    @Override
    public void mailFrom(EmailAddress sender) {
        // Create DmarcValidator for this message (it aggregates SPF + DKIM results)
        // Asynchronous answers capture this message's validator: a reset
        // while DNS is in flight clears the field and the answer is dropped
        final DmarcValidator dmarc = new DmarcValidator(resolver, dmarcCallback);
        dmarcValidator = dmarc;
        if (arcDmarcPolicy != null) {
            dmarc.setArcDmarcPolicy(arcDmarcPolicy);
        }

        // Set SPF domain on DmarcValidator
        String spfDomain = (sender != null) ? sender.getDomain() : heloHost;
        dmarc.setSpfDomain(spfDomain);

        // Create SPF callback that forwards to both user callback and DmarcValidator
        SpfCallback effectiveSpfCallback = new SpfCallback() {
            @Override
            public void spfResult(SpfResult result, String explanation) {
                if (dmarcValidator != dmarc) {
                    return;
                }
                // Forward to DmarcValidator for DMARC evaluation
                dmarc.spfResult(result, explanation);
                // Forward to user callback if registered
                if (spfCallback != null) {
                    spfCallback.spfResult(result, explanation);
                }
            }
        };

        // Run SPF check
        spfValidator.check(sender, clientIP, heloHost, effectiveSpfCallback);

        // Create DKIM message parser
        parser = new DkimMessageParser();

        // Create DmarcMessageHandler that:
        // 1. Extracts From domain for DMARC
        // 2. Tees to user's MessageHandler
        DmarcMessageHandler.FromDomainCallback fromDomainCallback =
                new DmarcMessageHandler.FromDomainCallback() {
                    @Override
                    public void onFromDomain(String domain) {
                        dmarc.setFromDomain(domain);
                    }
                };
        DmarcMessageHandler dmarcHandler = new DmarcMessageHandler(fromDomainCallback, messageHandler);
        parser.setMessageHandler(dmarcHandler);
        if (arcValidator != null) {
            arcValidator.resetForMessage();
            parser.setArcHeaderParser(arcValidator.getArcHeaderParser());
        }
    }

    @Override
    public void rcptTo(EmailAddress recipient) {
        // Authentication doesn't care about recipients
    }

    @Override
    public WritableByteChannel getMessageChannel() {
        if (parser == null) {
            return null;
        }
        channel = new ParserChannel(parser);
        return channel;
    }

    @Override
    public void endData() {
        if (parser == null) {
            return;
        }

        // Close parser, giving it what the channel still holds of the
        // last header line
        try {
            if (channel != null) {
                channel.finish();
            } else {
                parser.close();
            }
        } catch (MimeParseException e) {
            LOGGER.log(Level.WARNING, L10N.getString("err.close_parser"), e);
        }

        final byte[] bodyHash = parser.getBodyHash();
        final DmarcValidator dmarc = dmarcValidator;

        if (arcValidator != null) {
            arcValidator.setMessageParser(parser);
            arcValidator.setBodyHash(bodyHash);
            arcValidator.verify(new ArcCallback() {
                @Override
                public void arcResult(ArcValidationResult result) {
                    if (dmarcValidator != dmarc) {
                        return;
                    }
                    dmarc.setArcValidationResult(result);
                    if (arcCallback != null) {
                        arcCallback.arcResult(result);
                    }
                    verifyDkim(dmarc);
                }
            });
        } else {
            verifyDkim(dmarc);
        }
    }

    // Every signature is verified, as which of them is aligned with the
    // author is not known until the DMARC record has been read
    private void verifyDkim(DmarcValidator dmarc) {
        dkimValidator.setMessageParser(parser);
        verifySignature(dmarc, parser.getSignatureHeaders(), 0, new ArrayList<DkimOutcome>());
    }

    private void verifySignature(final DmarcValidator dmarc,
                                 final List<DkimMessageParser.RawHeader> signatures,
                                 final int index, final List<DkimOutcome> outcomes) {
        if (index >= signatures.size()) {
            reportDkim(dmarc, outcomes);
            return;
        }
        dkimValidator.verify(signatures.get(index), new DkimCallback() {
            @Override
            public void dkimResult(DkimResult result, String signingDomain,
                                   String selector) {
                if (dmarcValidator != dmarc) {
                    return;
                }
                outcomes.add(new DkimOutcome(result, signingDomain, selector));
                verifySignature(dmarc, signatures, index + 1, outcomes);
            }
        });
    }

    // One result stands for the message: a pass if there is one, otherwise a
    // temporary error, which a later try might turn into a pass
    private void reportDkim(DmarcValidator dmarc, List<DkimOutcome> outcomes) {
        DkimOutcome chosen = outcomes.isEmpty()
                ? new DkimOutcome(DkimResult.NONE, null, null) : outcomes.get(0);
        for (int i = outcomes.size() - 1; i >= 0; i--) {
            if (outcomes.get(i).result == DkimResult.TEMPERROR) {
                chosen = outcomes.get(i);
            }
        }
        for (int i = outcomes.size() - 1; i >= 0; i--) {
            DkimOutcome outcome = outcomes.get(i);
            if (outcome.result == DkimResult.PASS) {
                chosen = outcome;
                dmarc.addPassingDkimDomain(outcome.domain);
            }
        }
        if (dkimCallback != null) {
            dkimCallback.dkimResult(chosen.result, chosen.domain, chosen.selector);
        }
        dmarc.dkimResult(chosen.result, chosen.domain, chosen.selector);
    }

    private static final class DkimOutcome {
        final DkimResult result;
        final String domain;
        final String selector;

        DkimOutcome(DkimResult result, String domain, String selector) {
            this.result = result;
            this.domain = domain;
            this.selector = selector;
        }
    }

    @Override
    public void reset() {
        parser = null;
        channel = null;
        dmarcValidator = null;
    }

    /**
     * WritableByteChannel that forwards bytes to the DkimMessageParser.
     */
    private static class ParserChannel implements WritableByteChannel {

        private final DkimMessageParser parser;
        private boolean open = true;

        /** Header data the parser has not consumed, with the data after it. */
        private final ByteBuffer pending = ByteBuffer.allocate(8192);

        ParserChannel(DkimMessageParser parser) {
            this.parser = parser;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            if (!open) {
                throw new IOException("Channel is closed");
            }
            int count = src.remaining();
            try {
                // The parser leaves an incomplete header line unconsumed, so
                // it is kept here with what comes after it
                while (src.hasRemaining()) {
                    int n = Math.min(src.remaining(), pending.remaining());
                    if (n == 0) {
                        throw new IOException("Header line too long");
                    }
                    int limit = src.limit();
                    src.limit(src.position() + n);
                    pending.put(src);
                    src.limit(limit);
                    pending.flip();
                    parser.receive(pending);
                    pending.compact();
                }
            } catch (MimeParseException e) {
                throw new IOException("Parse error", e);
            }
            return count;
        }

        /** Ends the input, giving the parser what is left of the last line. */
        void finish() throws MimeParseException {
            pending.flip();
            parser.close(pending);
            pending.clear();
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() throws IOException {
            open = false;
        }
    }

    // -- Builder --

    /**
     * Builder for AuthPipeline.
     */
    public static class Builder {

        private final DnsResolver resolver;
        private final InetAddress clientIP;
        private final String heloHost;

        private SpfCallback spfCallback;
        private DkimCallback dkimCallback;
        private DmarcCallback dmarcCallback;
        private ArcCallback arcCallback;
        private ArcDmarcPolicy arcDmarcPolicy;
        private MessageHandler messageHandler;

        /**
         * Creates a new builder.
         *
         * @param resolver the DNS resolver to use for lookups
         * @param clientIP the IP address of the connecting client
         * @param heloHost the HELO/EHLO hostname from the client
         */
        public Builder(DnsResolver resolver, InetAddress clientIP, String heloHost) {
            if (resolver == null) {
                throw new NullPointerException(L10N.getString("err.null_resolver"));
            }
            this.resolver = resolver;
            this.clientIP = clientIP;
            this.heloHost = heloHost;
        }

        /**
         * Registers a callback for SPF results.
         *
         * <p>The callback will be invoked during MAIL FROM processing,
         * as soon as the SPF check completes.
         *
         * @param callback the SPF result callback
         * @return this builder
         */
        public Builder onSPF(SpfCallback callback) {
            this.spfCallback = callback;
            return this;
        }

        /**
         * Registers a callback for DKIM results.
         *
         * <p>The callback will be invoked at end-of-data, after the
         * DKIM signature has been verified.
         *
         * @param callback the DKIM result callback
         * @return this builder
         */
        public Builder onDKIM(DkimCallback callback) {
            this.dkimCallback = callback;
            return this;
        }

        /**
         * Registers a callback for DMARC results.
         *
         * <p>The callback will be invoked at end-of-data, after both
         * SPF and DKIM results are available.
         *
         * @param callback the DMARC result callback
         * @return this builder
         */
        public Builder onDMARC(DmarcCallback callback) {
            this.dmarcCallback = callback;
            return this;
        }

        /**
         * Registers a callback for ARC chain validation (RFC 8617).
         *
         * <p>Enables {@link ArcValidator} at end-of-data before DKIM verification.
         * The validation result is also passed to {@link DmarcValidator} when
         * {@link #arcDmarcPolicy} is set.
         *
         * @param callback the ARC result callback
         * @return this builder
         */
        public Builder onARC(ArcCallback callback) {
            this.arcCallback = callback;
            return this;
        }

        /**
         * Registers a policy for ARC-aware DMARC alignment.
         *
         * <p>When the ARC chain validates with {@link ArcCvResult#PASS}, the
         * policy may supply alternate SPF/DKIM inputs for
         * {@link DmarcValidator} via {@link ArcAuthSnapshot}. Enabling a policy
         * also activates {@link ArcValidator} even if {@link #onARC} is not used.
         *
         * @param policy the trust policy, or null for local SPF/DKIM only
         * @return this builder
         */
        public Builder arcDmarcPolicy(ArcDmarcPolicy policy) {
            this.arcDmarcPolicy = policy;
            return this;
        }

        /**
         * Registers a message handler to receive parsed message events.
         *
         * <p>The raw message bytes will be parsed and events forwarded
         * to this handler.
         *
         * @param handler the message handler to receive parsed events
         * @return this builder
         */
        public Builder messageHandler(MessageHandler handler) {
            this.messageHandler = handler;
            return this;
        }

        /**
         * Builds the AuthPipeline.
         *
         * @return the configured pipeline
         */
        public AuthPipeline build() {
            return new AuthPipeline(this);
        }

    }

}
