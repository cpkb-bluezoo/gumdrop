/*
 * DmarcValidator.java
 * Copyright (C) 2025 Chris Burdess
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

import java.util.ArrayList;
import java.util.List;
import java.security.SecureRandom;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bluezoo.gumdrop.dns.DnsMessage;
import org.bluezoo.gumdrop.dns.DnsQueryCallback;
import org.bluezoo.gumdrop.dns.client.DnsResolver;
import org.bluezoo.gumdrop.dns.DnsResourceRecord;
import org.bluezoo.gumdrop.dns.DnsType;

/**
 * DMARC (Domain-based Message Authentication, Reporting and Conformance)
 * validator, originally defined in RFC 7489 and updated by RFC 9989
 * ("DMARCbis", FEAT-001) - largely additive and backward-compatible, so
 * existing {@code v=DMARC1} records continue to work unchanged.
 *
 * @see <a href="https://www.rfc-editor.org/rfc/rfc7489">RFC 7489 - DMARC</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9989">RFC 9989 - DMARCbis</a>
 *
 * <p>DMARC combines SPF and DKIM authentication results with domain alignment
 * checks to determine whether a message should be accepted, quarantined, or
 * rejected. This implementation is fully asynchronous and event-driven.
 *
 * <p>RFC 9989 additions implemented here: the {@code t=} testing-mode tag
 * (downgrades the enforced policy by one level without changing what's
 * published), the {@code np=} policy for non-existent subdomains, the
 * {@code psd=} Public Suffix Domain flag and a corresponding one-hop PSD
 * policy lookup when the Organizational Domain has no record of its own
 * (see {@link #lookupPsd}), and strict validation that {@code v=DMARC1}
 * is the first tag in the record.
 *
 * <p>This class implements both {@link SpfCallback} and {@link DkimCallback},
 * allowing it to aggregate results from both validators. When the DKIM result
 * arrives (always last, after end-of-data), DMARC evaluation is triggered
 * automatically and the registered {@link DmarcCallback} is invoked.
 *
 * <p>DMARC alignment requires that:
 * <ul>
 *   <li>SPF passes AND the envelope domain aligns with the From domain, OR</li>
 *   <li>DKIM passes AND the signing domain aligns with the From domain</li>
 * </ul>
 *
 * <p>Event-driven usage (recommended):
 * <pre><code>
 * DnsResolver resolver = new DnsResolver();
 * resolver.useSystemResolvers();
 * resolver.open();
 *
 * DmarcValidator dmarc = new DmarcValidator(resolver, dmarcCallback);
 *
 * // Wire up SPF validator to report to DMARC
 * spfValidator.check(sender, clientIP, heloHost, dmarc);
 *
 * // Set From domain when parsed from message headers
 * // (typically via DmarcMessageHandler)
 * dmarc.setFromDomain("example.com");
 *
 * // Wire up DKIM validator to report to DMARC
 * // When dkimResult() is called, DMARC evaluates and calls dmarcCallback
 * dkimValidator.verify(dmarc);
 * </code></pre>
 *
 * <p>Direct usage (for testing or manual orchestration):
 * <pre><code>
 * dmarc.evaluate("example.com", SpfResult.PASS, "example.com",
 *     DkimResult.PASS, "example.com", callback);
 * </code></pre>
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 * @see <a href="https://www.rfc-editor.org/rfc/rfc7489">RFC 7489 - DMARC</a>
 * @see DmarcMessageHandler
 */
public class DmarcValidator implements SpfCallback, DkimCallback {


    private static final Logger LOGGER = Logger.getLogger(DmarcValidator.class.getName());

    private final DnsResolver resolver;
    private final SecureRandom random;

    // Callback for delivering DMARC results
    private final DmarcCallback callback;

    // Accumulated state from SPF and message parsing
    private SpfResult spfResult;
    private String spfDomain;
    private final List<String> passingDkimDomains = new ArrayList<String>();
    private String fromDomain;
    private boolean fromRejected;

    /** The last parsed DMARC record, retained for aggregate reporting (RFC 7489 section 7.1). */
    private DmarcRecord lastRecord;

    // FEAT-002: additional state retained for RFC 9990/9991 reporting.
    private boolean lastSpfAligned;
    private boolean lastDkimAligned;
    /** How the effective DMARC record was found: "author", "psl", or "treewalk". */
    private String lastDiscoveryMethod;

    /** Validated ARC chain for optional {@link ArcDmarcPolicy} integration. */
    private ArcValidationResult arcValidationResult;

    /** When non-null, may override local SPF/DKIM for alignment. */
    private ArcDmarcPolicy arcDmarcPolicy;

    /**
     * Creates a new DMARC validator using the specified DNS resolver.
     *
     * <p>Use this constructor for direct/manual evaluation via
     * {@link #evaluate(String, SpfResult, String, DkimResult, String, DmarcCallback)}.
     *
     * @param resolver the DNS resolver to use for policy lookups
     */
    public DmarcValidator(DnsResolver resolver) {
        this(resolver, null);
    }

    /**
     * Creates a new DMARC validator for event-driven usage.
     *
     * <p>This validator will implement {@link SpfCallback} and {@link DkimCallback},
     * accumulating results. When {@link #dkimResult} is called, DMARC evaluation
     * triggers automatically.
     *
     * @param resolver the DNS resolver to use for policy lookups
     * @param callback the callback to receive DMARC results
     */
    public DmarcValidator(DnsResolver resolver, DmarcCallback callback) {
        this.resolver = resolver;
        this.callback = callback;
        this.random = new SecureRandom();
    }

    // -- Event-driven interface (SpfCallback, DkimCallback) --

    /**
     * Receives the SPF result.
     *
     * <p>Called by {@link SpfValidator} when SPF check completes. The result
     * is stored for later DMARC evaluation.
     *
     * @param result the SPF result
     * @param explanation optional explanation (for FAIL results)
     */
    @Override
    public void spfResult(SpfResult result, String explanation) {
        this.spfResult = result;
    }

    /**
     * Sets the SPF domain (envelope sender domain).
     *
     * <p>This should be called at the same time as SPF check is initiated,
     * since the domain is known at MAIL FROM time.
     *
     * @param domain the envelope sender domain
     */
    public void setSpfDomain(String domain) {
        this.spfDomain = domain;
    }

    /**
     * Sets the RFC5322.From domain.
     *
     * <p>This is typically called by {@link DmarcMessageHandler} when the
     * From header is parsed.
     *
     * @param domain the From header domain, or null if the message's From
     *        addresses are ambiguous, which fails the message
     */
    public void setFromDomain(String domain) {
        this.fromDomain = domain;
        this.fromRejected = domain == null;
    }

    /**
     * Supplies the outcome of {@link ArcValidator} for this message.
     * Call before {@link #dkimResult} when ARC validation runs in the
     * pipeline ahead of DMARC evaluation.
     *
     * @param result ARC validation outcome, or null if not checked
     */
    public void setArcValidationResult(ArcValidationResult result) {
        this.arcValidationResult = result;
    }

    /**
     * Registers a policy that may substitute authentication identifiers
     * from a validated ARC chain during DMARC alignment.
     *
     * <p>The policy is consulted in {@link #evaluateAlignment} only when
     * {@link #setArcValidationResult} reports {@link ArcCvResult#PASS}.
     *
     * @param policy the policy, or null for local SPF/DKIM only
     * @see ArcDmarcPolicy#authSnapshot
     */
    public void setArcDmarcPolicy(ArcDmarcPolicy policy) {
        this.arcDmarcPolicy = policy;
    }

    /**
     * Receives the DKIM result and triggers DMARC evaluation.
     *
     * <p>Called by {@link DkimValidator} when DKIM verification completes.
     * Since DKIM is always the last result (at end-of-data), this triggers
     * DMARC evaluation with all accumulated state.
     *
     * @param result the DKIM result
     * @param signingDomain the DKIM signing domain (d= tag)
     * @param selector the DKIM selector (s= tag)
     */
    // Other domains whose signature on this message verified
    void addPassingDkimDomain(String domain) {
        passingDkimDomains.add(domain);
    }

    @Override
    public void dkimResult(DkimResult result, String signingDomain, String selector) {
        if (callback == null) {
            return;
        }

        if (fromRejected) {
            // mail clients differ in which author they show, so none can be
            // vouched for
            callback.dmarcResult(DmarcResult.PERMERROR, null, null, AuthVerdict.REJECT);
            return;
        }

        // DKIM result triggers DMARC evaluation
        evaluate(fromDomain, spfResult, spfDomain, result, signingDomain, callback);
    }

    /**
     * Resets the accumulated state for a new message.
     *
     * <p>Call this between messages when reusing the validator.
     */
    public void reset() {
        this.passingDkimDomains.clear();
        this.spfResult = null;
        this.spfDomain = null;
        this.fromDomain = null;
        this.fromRejected = false;
        this.lastRecord = null;
        this.lastSpfAligned = false;
        this.lastDkimAligned = false;
        this.lastDiscoveryMethod = null;
        this.arcValidationResult = null;
    }

    /**
     * RFC 7489 section 7.1 - returns the aggregate report URIs (rua= tag) from the
     * last evaluated DMARC record, or null if not available.
     *
     * <p>The addresses come from the sender's DNS record, and are not checked.
     * Pass them to {@link #authorizedReportAddresses} before sending anything.
     *
     * @return the list of rua= URIs, or null
     */
    public List<String> getLastRua() {
        return lastRecord != null ? lastRecord.rua : null;
    }

    /**
     * Receives the report addresses that may be used.
     */
    public interface ReportAddressCallback {

        /**
         * Called once, with the {@code mailto:} addresses that may be sent
         * reports, in the order given.
         *
         * @param addresses the addresses, possibly none
         */
        void reportAddresses(List<String> addresses);
    }

    /** The most report addresses checked, since the record is the sender's. */
    private static final int MAX_REPORT_ADDRESSES = 10;

    /**
     * RFC 7489 section 7.1 - selects, from the {@code rua=} or {@code ruf=}
     * addresses, those that a report may be sent to. A report to an address in
     * a different organisational domain from the sender's is only sent if that
     * domain has published a {@code <policyDomain>._report._dmarc.<domain>}
     * TXT record saying it agrees; without that, a sender could have reports,
     * which can be large, sent to anyone. Other kinds of address than
     * {@code mailto:} are not returned, and neither are addresses beyond the
     * first ten.
     *
     * @param uris the addresses, from {@link #getLastRua} or {@link #getLastRuf}
     * @param policyDomain the domain the policy applies to, normally the From domain
     * @param callback receives the addresses that may be used
     */
    public void authorizedReportAddresses(List<String> uris, String policyDomain,
                                          ReportAddressCallback callback) {
        List<String> candidates = new ArrayList<String>();
        if (uris != null) {
            for (int i = 0; i < uris.size() && candidates.size() < MAX_REPORT_ADDRESSES; i++) {
                if (reportDomain(uris.get(i)) != null) {
                    candidates.add(uris.get(i));
                }
            }
        }
        checkReportAddress(candidates, 0, new ArrayList<String>(),
                policyDomain.toLowerCase(), callback);
    }

    // The domain of a mailto: report address, or null
    private static String reportDomain(String uri) {
        if (uri == null || uri.length() < 8
                || !uri.regionMatches(true, 0, "mailto:", 0, 7)) {
            return null;
        }
        String address = uri.substring(7);
        int end = address.length();
        int bang = address.indexOf('!');
        if (bang >= 0) {
            end = bang;
        }
        int query = address.indexOf('?');
        if (query >= 0 && query < end) {
            end = query;
        }
        int at = address.lastIndexOf('@', end);
        if (at < 0 || at + 1 >= end) {
            return null;
        }
        return address.substring(at + 1, end).toLowerCase();
    }

    private void checkReportAddress(final List<String> candidates, final int index,
                                    final List<String> accepted, final String policyDomain,
                                    final ReportAddressCallback callback) {
        if (index >= candidates.size()) {
            callback.reportAddresses(accepted);
            return;
        }
        final String uri = candidates.get(index);
        String domain = reportDomain(uri);
        String own = getOrganizationalDomain(policyDomain);
        if (domain.equals(policyDomain) || domain.endsWith("." + policyDomain)
                || (own != null && own.equals(getOrganizationalDomain(domain)))) {
            accepted.add(uri);
            checkReportAddress(candidates, index + 1, accepted, policyDomain, callback);
            return;
        }
        resolver.queryTXT(policyDomain + "._report._dmarc." + domain, new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage response) {
                if (response.getRcode() == DnsMessage.RCODE_NOERROR) {
                    List<DnsResourceRecord> answers = response.getAnswers();
                    for (int i = 0; i < answers.size(); i++) {
                        String txt = answers.get(i).getType() == DnsType.TXT
                                ? answers.get(i).getText() : null;
                        if (txt != null && txt.startsWith("v=DMARC1")) {
                            accepted.add(uri);
                            break;
                        }
                    }
                }
                checkReportAddress(candidates, index + 1, accepted, policyDomain, callback);
            }

            @Override
            public void onError(String error) {
                checkReportAddress(candidates, index + 1, accepted, policyDomain, callback);
            }
        });
    }

    /**
     * Returns the DKIM alignment mode from the last evaluated record.
     *
     * @return "r" (relaxed) or "s" (strict), or null
     */
    public String getLastAdkim() {
        return lastRecord != null ? lastRecord.adkim : null;
    }

    /**
     * Returns the SPF alignment mode from the last evaluated record.
     *
     * @return "r" (relaxed) or "s" (strict), or null
     */
    public String getLastAspf() {
        return lastRecord != null ? lastRecord.aspf : null;
    }

    /**
     * RFC 9989 section 4.2 - returns the non-existent-subdomain policy (np= tag)
     * from the last evaluated record.
     *
     * @return the np= policy, or null if not present
     */
    public DmarcPolicy getLastNp() {
        return lastRecord != null ? lastRecord.np : null;
    }

    /**
     * RFC 9989 section 4.2 - returns the testing mode (t= tag) from the last
     * evaluated record.
     *
     * @return "y" or "n" (default), or null if no record was evaluated
     */
    public String getLastT() {
        return lastRecord != null ? lastRecord.t : null;
    }

    /**
     * RFC 9989 section 4.2 - returns the Public Suffix Domain flag (psd= tag)
     * from the last evaluated record.
     *
     * @return "y", "n", or "u" (undetermined, default), or null if no
     *         record was evaluated
     */
    public String getLastPsd() {
        return lastRecord != null ? lastRecord.psd : null;
    }

    /**
     * FEAT-002: returns whether SPF produced an aligned identifier in the
     * last evaluation - distinct from a raw SPF pass, which can occur
     * without the checked domain aligning to the From domain. Used for
     * RFC 9991's {@code Identity-Alignment} forensic report field.
     *
     * @return true if SPF passed and aligned
     */
    public boolean isLastSpfAligned() {
        return lastSpfAligned;
    }

    /**
     * FEAT-002: returns whether DKIM produced an aligned identifier in the
     * last evaluation. See {@link #isLastSpfAligned()}.
     *
     * @return true if DKIM passed and aligned
     */
    public boolean isLastDkimAligned() {
        return lastDkimAligned;
    }

    /**
     * FEAT-002: RFC 9990 section ... - returns how the effective DMARC record for
     * the last evaluation was located.
     *
     * @return {@code "author"} (a record existed at the Author Domain
     *         itself), {@code "psl"} (found at the Organizational Domain,
     *         computed via {@link PublicSuffixList}), {@code "treewalk"}
     *         (found via the one-hop PSD lookup, see {@link #lookupPsd}),
     *         or null if no record was found at all
     */
    public String getLastDiscoveryMethod() {
        return lastDiscoveryMethod;
    }

    /**
     * RFC 7489 section 7.2 - returns the forensic report URIs (ruf= tag) from the
     * last evaluated DMARC record, or null if not available.
     *
     * <p>The addresses are not checked; see {@link #authorizedReportAddresses}.
     *
     * @return the list of ruf= URIs, or null
     */
    public List<String> getLastRuf() {
        return lastRecord != null ? lastRecord.ruf : null;
    }

    /**
     * RFC 7489 section 6.3 - returns the failure reporting options (fo= tag) from
     * the last evaluated DMARC record.
     *
     * @return the fo= value ("0", "1", "d", "s", or colon-separated), or null
     */
    public String getLastFo() {
        return lastRecord != null ? lastRecord.fo : null;
    }

    /**
     * RFC 7489 section 6.3 - returns the failure report format (rf= tag) from
     * the last evaluated DMARC record.
     *
     * @return the rf= value (typically "afrf"), or null
     */
    public String getLastRf() {
        return lastRecord != null ? lastRecord.rf : null;
    }

    /**
     * Evaluates DMARC for a message.
     * RFC 7489 section 6 - policy discovery and evaluation.
     *
     * @param fromDomain the RFC5322.From domain
     * @param spfResult the SPF check result
     * @param spfDomain the domain checked by SPF (envelope sender domain)
     * @param dkimResult the DKIM verification result
     * @param dkimDomain the DKIM signing domain (d= tag)
     * @param callback the callback to receive the result
     */
    public void evaluate(final String fromDomain,
                         final SpfResult spfResult, final String spfDomain,
                         final DkimResult dkimResult, final String dkimDomain,
                         final DmarcCallback callback) {

        if (fromDomain == null || fromDomain.isEmpty()) {
            callback.dmarcResult(DmarcResult.NONE, null, fromDomain, AuthVerdict.NONE);
            return;
        }

        // Look up DMARC record
        String dmarcDomain = "_dmarc." + fromDomain;
        resolver.queryTXT(dmarcDomain, new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage response) {
                handleDMARCResponse(response, fromDomain, spfResult, spfDomain,
                        dkimResult, dkimDomain, callback);
            }

            @Override
            public void onError(String error) {
                callback.dmarcResult(DmarcResult.TEMPERROR, null, fromDomain, AuthVerdict.NONE);
            }
        });
    }

    /**
     * Handles the DNS response for a DMARC lookup.
     */
    private void handleDMARCResponse(DnsMessage response, String fromDomain,
                                      SpfResult spfResult, String spfDomain,
                                      DkimResult dkimResult, String dkimDomain,
                                      DmarcCallback callback) {

        int rcode = response.getRcode();
        if (rcode == DnsMessage.RCODE_NXDOMAIN) {
            lookupAbove(fromDomain, spfResult, spfDomain, dkimResult, dkimDomain, callback);
            return;
        }

        if (rcode != DnsMessage.RCODE_NOERROR) {
            callback.dmarcResult(DmarcResult.TEMPERROR, null, fromDomain, AuthVerdict.NONE);
            return;
        }

        // Find DMARC record
        String dmarcRecord = null;
        List<DnsResourceRecord> answers = response.getAnswers();
        for (int i = 0; i < answers.size(); i++) {
            DnsResourceRecord rr = answers.get(i);
            if (rr.getType() == DnsType.TXT) {
                String txt = rr.getText();
                if (txt != null && txt.startsWith("v=DMARC1")) {
                    if (dmarcRecord != null) {
                        // Multiple DMARC records is a permanent error
                        callback.dmarcResult(DmarcResult.PERMERROR, null, fromDomain, AuthVerdict.NONE);
                        return;
                    }
                    dmarcRecord = txt;
                }
            }
        }

        if (dmarcRecord == null) {
            // RFC 7489 section 6.6.3: the name existing without a record
            // is no different from its not existing
            lookupAbove(fromDomain, spfResult, spfDomain, dkimResult, dkimDomain, callback);
            return;
        }

        // Parse DMARC record
        DmarcRecord record = parseDMARCRecord(dmarcRecord);
        if (record == null) {
            callback.dmarcResult(DmarcResult.PERMERROR, null, fromDomain, AuthVerdict.NONE);
            return;
        }
        this.lastRecord = record;
        this.lastDiscoveryMethod = "author";

        // Evaluate alignment
        DmarcResult result = evaluateAlignment(fromDomain, spfResult, spfDomain,
                dkimResult, dkimDomain, record);

        AuthVerdict verdict = computeVerdict(result, record);
        callback.dmarcResult(result, record.policy, fromDomain, verdict);
    }

    // Where the author domain has no record, its organisational domain's applies
    private void lookupAbove(String fromDomain, SpfResult spfResult, String spfDomain,
                             DkimResult dkimResult, String dkimDomain,
                             DmarcCallback callback) {
        String orgDomain = getOrganizationalDomain(fromDomain);
        if (orgDomain != null && !orgDomain.equals(fromDomain)) {
            lookupOrgDomain(orgDomain, fromDomain, spfResult, spfDomain,
                    dkimResult, dkimDomain, callback);
            return;
        }
        callback.dmarcResult(DmarcResult.NONE, null, fromDomain, AuthVerdict.NONE);
    }

    /**
     * Looks up DMARC at the organizational domain.
     */
    private void lookupOrgDomain(final String orgDomain, final String fromDomain,
                                  final SpfResult spfResult, final String spfDomain,
                                  final DkimResult dkimResult, final String dkimDomain,
                                  final DmarcCallback callback) {

        String dmarcDomain = "_dmarc." + orgDomain;
        resolver.queryTXT(dmarcDomain, new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage response) {
                handleOrgDMARCResponse(response, orgDomain, fromDomain,
                        spfResult, spfDomain, dkimResult, dkimDomain, callback);
            }

            @Override
            public void onError(String error) {
                callback.dmarcResult(DmarcResult.TEMPERROR, null, fromDomain, AuthVerdict.NONE);
            }
        });
    }

    /**
     * Handles the DNS response for organizational domain DMARC lookup.
     */
    private void handleOrgDMARCResponse(DnsMessage response, String orgDomain,
                                         String fromDomain,
                                         SpfResult spfResult, String spfDomain,
                                         DkimResult dkimResult, String dkimDomain,
                                         DmarcCallback callback) {

        int rcode = response.getRcode();
        if (rcode != DnsMessage.RCODE_NOERROR && rcode != DnsMessage.RCODE_NXDOMAIN) {
            callback.dmarcResult(DmarcResult.TEMPERROR, null, fromDomain, AuthVerdict.NONE);
            return;
        }
        if (rcode == DnsMessage.RCODE_NXDOMAIN) {
            lookupPsd(orgDomain, fromDomain, spfResult, spfDomain, dkimResult, dkimDomain, callback);
            return;
        }

        // Find DMARC record
        String dmarcRecord = null;
        List<DnsResourceRecord> answers = response.getAnswers();
        for (int i = 0; i < answers.size(); i++) {
            DnsResourceRecord rr = answers.get(i);
            if (rr.getType() == DnsType.TXT) {
                String txt = rr.getText();
                if (txt != null && txt.startsWith("v=DMARC1")) {
                    dmarcRecord = txt;
                    break;
                }
            }
        }

        if (dmarcRecord == null) {
            // FEAT-001: RFC 9989 section 5 - no record at the Organizational Domain
            // either; check one level up for a Public Suffix Domain (PSD)
            // record before giving up.
            lookupPsd(orgDomain, fromDomain, spfResult, spfDomain, dkimResult, dkimDomain, callback);
            return;
        }

        // Parse and evaluate
        DmarcRecord record = parseDMARCRecord(dmarcRecord);
        if (record == null) {
            callback.dmarcResult(DmarcResult.PERMERROR, null, fromDomain, AuthVerdict.NONE);
            return;
        }
        this.lastRecord = record;
        this.lastDiscoveryMethod = "psl";

        // Use subdomain policy if available
        DmarcRecord effectiveRecord = record;
        if (record.subdomainPolicy != null) {
            // Create a copy with subdomain policy as the main policy for verdict computation
            effectiveRecord = new DmarcRecord();
            effectiveRecord.policy = record.subdomainPolicy;
            effectiveRecord.subdomainPolicy = record.subdomainPolicy;
            effectiveRecord.adkim = record.adkim;
            effectiveRecord.aspf = record.aspf;
            effectiveRecord.pct = record.pct;
            effectiveRecord.t = record.t;
        }

        DmarcResult result = evaluateAlignment(fromDomain, spfResult, spfDomain,
                dkimResult, dkimDomain, record);

        AuthVerdict verdict = computeVerdict(result, effectiveRecord);
        callback.dmarcResult(result, effectiveRecord.policy, fromDomain, verdict);
    }

    /**
     * FEAT-001: RFC 9989 section 5 - Public Suffix Domain (PSD) policy lookup.
     *
     * <p>Called when neither the Author Domain nor its Organizational
     * Domain (as computed via {@link PublicSuffixList}, see SEC-048)
     * published a DMARC record. Queries one label above the
     * Organizational Domain; if a valid record is found there with
     * {@code psd=y}, its {@code np=} tag (falling back to {@code sp=},
     * then {@code p=}) governs - the PSD operator is declaring policy for
     * non-existent subdomains under it, which is exactly the situation
     * here (nothing published at the Organizational Domain).
     *
     * <p>This covers the common, spec-intended case of a PSD declaring
     * itself directly one level above the Organizational Domain (e.g. a
     * registry publishing {@code psd=y} at its own TLD/SLD). It does not
     * implement RFC 9989's full generic N-level DNS Tree Walk (which
     * keeps climbing indefinitely, up to 8 queries, looking for a
     * {@code psd=y}/{@code psd=n} record at any height) - that walk has
     * negligible practical value today given how recently {@code psd=}
     * was standardized, and {@link PublicSuffixList} already gives the
     * correct Organizational Domain for the overwhelming majority of
     * real-world domains without it.
     */
    private void lookupPsd(String orgDomain, final String fromDomain,
                            final SpfResult spfResult, final String spfDomain,
                            final DkimResult dkimResult, final String dkimDomain,
                            final DmarcCallback callback) {

        int dot = orgDomain.indexOf('.');
        if (dot < 0) {
            // No further label to walk up to.
            callback.dmarcResult(DmarcResult.NONE, null, fromDomain, AuthVerdict.NONE);
            return;
        }
        String psdCandidate = orgDomain.substring(dot + 1);

        String dmarcDomain = "_dmarc." + psdCandidate;
        resolver.queryTXT(dmarcDomain, new DnsQueryCallback() {
            @Override
            public void onResponse(DnsMessage response) {
                handlePsdResponse(response, fromDomain, spfResult, spfDomain,
                        dkimResult, dkimDomain, callback);
            }

            @Override
            public void onError(String error) {
                callback.dmarcResult(DmarcResult.NONE, null, fromDomain, AuthVerdict.NONE);
            }
        });
    }

    /**
     * Handles the DNS response for a PSD-level DMARC lookup (see
     * {@link #lookupPsd}).
     */
    private void handlePsdResponse(DnsMessage response, String fromDomain,
                                    SpfResult spfResult, String spfDomain,
                                    DkimResult dkimResult, String dkimDomain,
                                    DmarcCallback callback) {

        if (response.getRcode() != DnsMessage.RCODE_NOERROR) {
            callback.dmarcResult(DmarcResult.NONE, null, fromDomain, AuthVerdict.NONE);
            return;
        }

        String dmarcRecord = null;
        List<DnsResourceRecord> answers = response.getAnswers();
        for (int i = 0; i < answers.size(); i++) {
            DnsResourceRecord rr = answers.get(i);
            if (rr.getType() == DnsType.TXT) {
                String txt = rr.getText();
                if (txt != null && txt.startsWith("v=DMARC1")) {
                    dmarcRecord = txt;
                    break;
                }
            }
        }

        if (dmarcRecord == null) {
            callback.dmarcResult(DmarcResult.NONE, null, fromDomain, AuthVerdict.NONE);
            return;
        }

        DmarcRecord record = parseDMARCRecord(dmarcRecord);
        if (record == null || !"y".equals(record.psd)) {
            // Not a declared PSD - RFC 9989 section 5 only applies np= when the
            // record found explicitly opts in with psd=y.
            callback.dmarcResult(DmarcResult.NONE, null, fromDomain, AuthVerdict.NONE);
            return;
        }
        this.lastRecord = record;
        this.lastDiscoveryMethod = "treewalk";

        DmarcPolicy effectivePolicy = record.np != null ? record.np
                : record.subdomainPolicy != null ? record.subdomainPolicy
                : record.policy;

        DmarcRecord effectiveRecord = new DmarcRecord();
        effectiveRecord.policy = effectivePolicy;
        effectiveRecord.adkim = record.adkim;
        effectiveRecord.aspf = record.aspf;
        effectiveRecord.pct = record.pct;
        effectiveRecord.t = record.t;

        DmarcResult result = evaluateAlignment(fromDomain, spfResult, spfDomain,
                dkimResult, dkimDomain, record);

        AuthVerdict verdict = computeVerdict(result, effectiveRecord);
        callback.dmarcResult(result, effectivePolicy, fromDomain, verdict);
    }

    /**
     * Evaluates SPF and DKIM alignment with the From domain.
     */
    private DmarcResult evaluateAlignment(String fromDomain,
                                           SpfResult spfResult, String spfDomain,
                                           DkimResult dkimResult, String dkimDomain,
                                           DmarcRecord record) {

        SpfResult effectiveSpf = spfResult;
        String effectiveSpfDomain = spfDomain;
        DkimResult effectiveDkim = dkimResult;
        String effectiveDkimDomain = dkimDomain;

        if (arcDmarcPolicy != null && arcValidationResult != null
                && arcValidationResult.getChainCv() == ArcCvResult.PASS) {
            ArcAuthSnapshot snapshot = arcDmarcPolicy.authSnapshot(
                    arcValidationResult, fromDomain, spfResult, spfDomain,
                    dkimResult, dkimDomain);
            if (snapshot != null) {
                if (snapshot.getSpfResult() != null) {
                    effectiveSpf = snapshot.getSpfResult();
                }
                if (snapshot.getSpfDomain() != null) {
                    effectiveSpfDomain = snapshot.getSpfDomain();
                }
                if (snapshot.getDkimResult() != null) {
                    effectiveDkim = snapshot.getDkimResult();
                }
                if (snapshot.getDkimDomain() != null) {
                    effectiveDkimDomain = snapshot.getDkimDomain();
                }
            }
        }

        boolean spfAligned = false;
        boolean dkimAligned = false;

        // Check SPF alignment
        if (effectiveSpf == SpfResult.PASS && effectiveSpfDomain != null) {
            spfAligned = checkAlignment(fromDomain, effectiveSpfDomain, record.aspf);
        }

        // Check DKIM alignment
        if (effectiveDkim == DkimResult.PASS && effectiveDkimDomain != null) {
            dkimAligned = checkAlignment(fromDomain, effectiveDkimDomain, record.adkim);
        }

        // any one aligned signature will do (RFC 7489 section 4.2)
        for (int i = 0; i < passingDkimDomains.size() && !dkimAligned; i++) {
            dkimAligned = checkAlignment(fromDomain, passingDkimDomains.get(i), record.adkim);
        }

        // FEAT-002: retained for RFC 9991 Identity-Alignment reporting
        // (DmarcForensicReport) - distinct from the raw spfResult/dkimResult
        // pass/fail, since a mechanism can pass without its identifier
        // aligning to the From domain.
        this.lastSpfAligned = spfAligned;
        this.lastDkimAligned = dkimAligned;

        // DMARC passes if either mechanism is aligned
        if (spfAligned || dkimAligned) {
            return DmarcResult.PASS;
        }

        return DmarcResult.FAIL;
    }

    /**
     * Computes the authentication verdict based on DMARC result, policy, and
     * the pct= percentage tag.
     * RFC 7489 section 6.3 - policy evaluation and verdict.
     *
     * <p>When pct is less than 100, the policy is only applied to that percentage
     * of failing messages. Messages outside the percentage are treated as if the
     * policy were "none".
     *
     * <p>FEAT-001: RFC 9989 section 4.2 - the t= tag ("testing mode") downgrades
     * the declared policy by one level before it's applied: reject becomes
     * quarantine, and quarantine becomes none. This lets a domain owner
     * observe what a policy would do without actually enforcing it yet.
     *
     * @param result the DMARC evaluation result
     * @param record the parsed DMARC record containing policy and pct
     * @return the computed verdict
     */
    private AuthVerdict computeVerdict(DmarcResult result, DmarcRecord record) {
        if (result == DmarcResult.PASS) {
            return AuthVerdict.PASS;
        }

        DmarcPolicy policy = record.policy;
        if ("y".equals(record.t)) {
            if (policy == DmarcPolicy.REJECT) {
                policy = DmarcPolicy.QUARANTINE;
            } else if (policy == DmarcPolicy.QUARANTINE) {
                policy = DmarcPolicy.NONE;
            }
        }

        if (result == DmarcResult.FAIL && policy != null) {
            // Apply pct= sampling
            if (record.pct < 100) {
                int roll = random.nextInt(100);
                if (roll >= record.pct) {
                    // Outside the percentage - don't apply policy
                    return AuthVerdict.NONE;
                }
            }

            if (policy == DmarcPolicy.REJECT) {
                return AuthVerdict.REJECT;
            }
            if (policy == DmarcPolicy.QUARANTINE) {
                return AuthVerdict.QUARANTINE;
            }
        }
        return AuthVerdict.NONE;
    }

    /**
     * Checks domain alignment.
     * RFC 7489 section 3.1 - identifier alignment.
     *
     * @param fromDomain the From header domain
     * @param authDomain the authenticated domain (SPF or DKIM)
     * @param mode alignment mode: "r" (relaxed) or "s" (strict)
     * @return true if domains align
     */
    private boolean checkAlignment(String fromDomain, String authDomain, String mode) {
        String from = fromDomain.toLowerCase();
        String auth = authDomain.toLowerCase();

        if ("s".equals(mode)) {
            // Strict: exact match required
            return from.equals(auth);
        } else {
            // Relaxed (default): organizational domain match
            String fromOrg = getOrganizationalDomain(from);
            String authOrg = getOrganizationalDomain(auth);
            if (fromOrg == null) {
                fromOrg = from;
            }
            if (authOrg == null) {
                authOrg = auth;
            }
            return fromOrg.equals(authOrg);
        }
    }

    /**
     * Gets the organizational domain (registered domain).
     * RFC 7489 section 3.2 - organizational domain.
     *
     * <p>SEC-048: computed against the real Mozilla Public Suffix List via
     * {@link PublicSuffixList} rather than a hardcoded set of common
     * two-level TLDs, so this is correct for any TLD the PSL covers.
     *
     * @param domain the domain to find the organizational domain for
     * @return the organizational domain, or the input domain if it's already
     *         at or below the organizational level
     */
    private String getOrganizationalDomain(String domain) {
        if (domain == null) {
            return null;
        }
        int lastDot = domain.lastIndexOf('.');
        if (lastDot <= 0) {
            // Single label or starts with dot - return as-is
            return domain;
        }
        return PublicSuffixList.getInstance().getRegistrableDomain(domain.toLowerCase());
    }

    /**
     * Parses a DMARC record.
     * RFC 7489 section 6.3 / RFC 9989 section 4 - TXT record format.
     *
     * <p>FEAT-001: RFC 9989 section 4.1 requires the {@code v} tag to be the
     * first tag in the record; a record where it is missing, not first,
     * or not exactly {@code DMARC1} MUST be discarded entirely. This is
     * validated here against the split, trimmed tag list (not just a raw
     * string prefix check, which wouldn't handle whitespace variations
     * correctly).
     */
    private DmarcRecord parseDMARCRecord(String record) {
        DmarcRecord result = new DmarcRecord();

        String[] parts = splitOnSemicolons(record);
        if (parts.length == 0) {
            return null;
        }
        String firstTag = parts[0].trim();
        if (!firstTag.equals("v=DMARC1")) {
            return null;
        }

        for (int i = 1; i < parts.length; i++) {
            String part = parts[i].trim();
            int eqPos = part.indexOf('=');
            if (eqPos <= 0) {
                continue;
            }

            String tag = part.substring(0, eqPos).trim();
            String value = part.substring(eqPos + 1).trim();

            if ("p".equals(tag)) {
                result.policy = DmarcPolicy.parse(value);
            } else if ("sp".equals(tag)) {
                result.subdomainPolicy = DmarcPolicy.parse(value);
            } else if ("np".equals(tag)) {
                // RFC 9989 section 4.2 - policy for non-existent subdomains
                result.np = DmarcPolicy.parse(value);
            } else if ("adkim".equals(tag)) {
                result.adkim = value;
            } else if ("aspf".equals(tag)) {
                result.aspf = value;
            } else if ("pct".equals(tag)) {
                result.pct = parseInt(value, 100);
            } else if ("t".equals(tag)) {
                // RFC 9989 section 4.2 - testing mode ("y"/"n", default "n")
                result.t = value;
            } else if ("psd".equals(tag)) {
                // RFC 9989 section 4.2 - Public Suffix Domain flag ("y"/"n"/"u")
                result.psd = value;
            } else if ("rua".equals(tag)) {
                // RFC 7489 section 6.2 - aggregate report destination(s)
                result.rua = parseUriList(value);
            } else if ("ruf".equals(tag)) {
                // RFC 7489 section 6.2 - forensic report destination(s)
                result.ruf = parseUriList(value);
            } else if ("fo".equals(tag)) {
                // RFC 7489 section 6.3 - failure reporting options
                result.fo = value;
            } else if ("rf".equals(tag)) {
                // RFC 7489 section 6.3 - failure report format
                result.rf = value;
            }
        }

        if (result.policy == null) {
            return null;
        }

        return result;
    }

    // -- Helper Methods --

    private static String[] splitOnSemicolons(String s) {
        List<String> parts = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == ';') {
                parts.add(s.substring(start, i));
                start = i + 1;
            }
        }
        if (start < s.length()) {
            parts.add(s.substring(start));
        }
        return parts.toArray(new String[0]);
    }

    /**
     * Parses a comma-separated list of DMARC report URIs.
     * RFC 7489 section 6.2 - each URI may have an optional size limit suffix.
     */
    private static List<String> parseUriList(String value) {
        List<String> uris = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) == ',') {
                String uri = value.substring(start, i).trim();
                if (!uri.isEmpty()) {
                    uris.add(uri);
                }
                start = i + 1;
            }
        }
        String last = value.substring(start).trim();
        if (!last.isEmpty()) {
            uris.add(last);
        }
        return uris;
    }

    private static int parseInt(String s, int defaultValue) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    // -- Inner Classes --

    /**
     * Parsed DMARC record.
     * RFC 7489 section 6.3 - contains all parsed tags from the DNS TXT record.
     */
    static class DmarcRecord {
        DmarcPolicy policy;
        DmarcPolicy subdomainPolicy;
        /** RFC 9989 section 4.2 - policy for non-existent subdomains (np= tag). */
        DmarcPolicy np;
        String adkim = "r"; // relaxed by default
        String aspf = "r";  // relaxed by default
        int pct = 100;
        /** RFC 9989 section 4.2 - testing mode (t= tag): "y" or "n", default "n". */
        String t = "n";
        /** RFC 9989 section 4.2 - Public Suffix Domain flag (psd= tag): "y", "n", or "u" (undetermined, default). */
        String psd = "u";
        /** RFC 7489 section 6.2 - aggregate report URIs (rua= tag). */
        List<String> rua;
        /** RFC 7489 section 6.2 - forensic report URIs (ruf= tag). */
        List<String> ruf;
        /** RFC 7489 section 6.3 - failure reporting options (fo= tag, default "0"). */
        String fo = "0";
        /** RFC 7489 section 6.3 - failure report format (rf= tag, default "afrf"). */
        String rf = "afrf";
    }

}


