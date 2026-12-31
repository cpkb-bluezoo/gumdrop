# RFC Compliance Matrix

## DNS

### Applicable RFCs

| RFC | Title | Status |
|-----|-------|--------|
| RFC 1035 | Domain Names: Implementation and Specification | Core |
| RFC 1034 | Domain Names: Concepts and Facilities | Referenced |
| RFC 3596 | DNS Extensions to Support IPv6 | Implemented (AAAA) |
| RFC 7858 | DNS over Transport Layer Security (DoT) | Implemented |
| RFC 9250 | DNS over Dedicated QUIC Connections (DoQ) | Implemented |
| RFC 8484 | DNS Queries over HTTPS (DoH) | Implemented |
| RFC 2308 | Negative Caching of DNS Queries | Implemented |
| RFC 8767 | Serving Stale DNS Data | Implemented |
| RFC 8198 | Aggressive Use of DNSSEC-Validated Cache | Implemented |
| RFC 8020 | NXDOMAIN: There Really Is Nothing Underneath | Implemented |
| RFC 8482 | Minimal-Sized Responses to DNS Queries That Have QTYPE=ANY | Implemented |
| RFC 6891 | Extension Mechanisms for DNS (EDNS0) | Implemented |
| RFC 8305 | Happy Eyeballs v2 | Concept (parallel A/AAAA) |
| RFC 5452 | Measures for Making DNS More Resilient against Forged Answers | Implemented |
| RFC 2782 | A DNS RR for specifying the location of services (SRV) | Implemented |
| RFC 7873 | Domain Name System (DNS) Cookies | Implemented |
| RFC 7766 | DNS Transport over TCP | Implemented |
| RFC 4033 | DNS Security Introduction and Requirements | Implemented |
| RFC 4034 | Resource Records for the DNS Security Extensions | Implemented |
| RFC 4035 | Protocol Modifications for the DNS Security Extensions | Implemented |
| RFC 5155 | DNS Security (DNSSEC) Hashed Authenticated Denial of Existence | Implemented |
| RFC 8624 | Algorithm Implementation Requirements and Usage Guidance for DNSSEC | Referenced |

---

### RFC 1035 - Domain Names: Implementation and Specification

#### Section 3 - Domain Name Space and RR Definitions

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| TYPE values (A, NS, CNAME, SOA, PTR, MX, TXT) | 3.2.2 | Compliant | All standard types implemented in `DnsType` |
| QTYPE values (AXFR, MAILB, MAILA, ANY) | 3.2.3 | Partial | Only ANY(255) implemented; AXFR/MAILB/MAILA omitted (zone transfer not supported) |
| CLASS values (IN, CH, HS) | 3.2.4 | Compliant | CS(2) omitted as explicitly obsolete |
| QCLASS ANY | 3.2.5 | Compliant | ANY(255) implemented |
| RR format (NAME, TYPE, CLASS, TTL, RDLENGTH, RDATA) | 3.2.1 | Compliant | `DnsResourceRecord` stores all fields |
| A RDATA (4-octet IPv4) | 3.4.1 | Compliant | Factory method and accessor |
| CNAME RDATA (domain name) | 3.3.1 | Compliant | |
| NS RDATA (domain name) | 3.3.11 | Compliant | |
| PTR RDATA (domain name) | 3.3.12 | Compliant | |
| MX RDATA (preference + exchange) | 3.3.9 | Compliant | |
| TXT RDATA (character-strings) | 3.3.14 | Compliant | Proper 255-byte chunking |
| SOA RDATA (MNAME, RNAME, SERIAL, REFRESH, RETRY, EXPIRE, MINIMUM) | 3.3.13 | Compliant | |
| Label length limit (63 octets) | 2.3.4 | Compliant | Validated in `encodeName()` |
| Total name length limit (255 octets) | 2.3.4 | Compliant | Validated in `encodeName()` and `decodeName()` |
| Case-insensitive name comparison | 2.3.3 | Compliant | `DnsQuestion.equals()`, `DnsResourceRecord.equals()`, `CacheKey` |

#### Section 4 - Messages

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Header format (12 octets: ID, FLAGS, counts) | 4.1.1 | Compliant | All fields parsed/serialised correctly |
| QR flag (bit 15) | 4.1.1 | Compliant | `FLAG_QR = 0x8000` |
| OPCODE (bits 14-11) | 4.1.1 | Compliant | Extracted correctly via shift |
| AA, TC, RD, RA flags | 4.1.1 | Compliant | All defined and tested |
| Z bits MUST be zero | 4.1.1 | Compliant | Masked on parse (lenient), cleared on serialisation |
| RCODE (bits 3-0) | 4.1.1 | Compliant | All standard codes defined |
| Question section format (QNAME, QTYPE, QCLASS) | 4.1.2 | Compliant | |
| Resource record format | 4.1.3 | Compliant | |
| Name compression (decoding) | 4.1.4 | Compliant | Pointer following with loop limit |
| Name compression (encoding) | 4.1.4 | Compliant | `serialize()` uses `writeNameCompressed()` with suffix-based compression table |
| UDP transport on port 53 | 4.2.1 | Compliant | `DnsListener`, `UdpDnsClientTransport` |
| UDP message size limit (512 octets) | 4.2.1 | Compliant | Server proxy uses 512-byte buffer |
| TCP 2-byte length prefix | 4.2.2 | Compliant | `DoTProtocolHandler`, `TcpDnsClientTransport` |
| TCP max message size (65535) | 4.2.2 | Compliant | |
| Unknown type handling | 4.1.3 | Compliant | RFC 3597: raw type/class values preserved in `DnsResourceRecord` |
| Unknown class handling | 4.1.3 | Compliant | RFC 3597: raw type/class values preserved in `DnsResourceRecord` |

#### Section 6 - Name Server Implementation

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Standard query processing | 6.2 | Compliant | `DnsServer.processQuery()` handles standard queries |
| OPCODE validation | 6.2 | Compliant | Non-query opcodes return NOTIMP |
| RCODE responses | 6.2 | Compliant | FORMERR, SERVFAIL, NXDOMAIN used appropriately |

#### Section 7 - Resolver Implementation

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Transform user request into query | 7.1 | Compliant | `DnsResolver.query()` |
| Sending queries to multiple servers | 7.2 | Compliant | Timeout/retry across server list |
| Processing responses (ID matching) | 7.3 | Compliant | `handleResponse()` matches by ID |
| Using the cache (TTL-based) | 7.4 | Compliant | `DnsCache` with TTL expiry |
| Serve stale on upstream failure | RFC 8767 | Compliant | `DnsCache` stale retention; `UpstreamRelayHandler` + `ServeStalePolicy` |
| Aggressive NSEC/NSEC3 cache use | RFC 8198 | Compliant | `DnsNsecProofCache`; `UpstreamRelayHandler.tryAggressiveNsec()` + `AggressiveNsecPolicy` |
| NXDOMAIN cut for subdomains | RFC 8020 | Compliant | `DnsCache.isNegativelyCached`; `NxDomainCutPolicy` on relay |
| Minimal ANY responses | RFC 8482 | Compliant | `MinimalAnyResponse`; `MinimalAnyPolicy` on relay and zone handler |
| RD flag set in queries | 4.1.1 | Compliant | Stub resolver sets `FLAG_RD` |
| Truncation → TCP retry (resolver) | 4.2.1 | Compliant | `retryOverTcpAsync()` |
| Truncation → TCP retry (server proxy) | 4.2.1 | Compliant | `DnsServer.retryOverTcp()` retries upstream query over TCP when TC bit is set |

---

### RFC 5452 - Measures for Making DNS More Resilient against Forged Answers

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Verify response Message ID matches query | 3 | Compliant | `proxyToUpstream()` validates ID before accepting upstream response |

---

### RFC 2782 - A DNS RR for specifying the location of services (SRV)

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| SRV record type (33) | All | Compliant | `DnsType.SRV`, `DnsResourceRecord.srv()` factory, accessors for priority/weight/port/target |
| SRV query support | All | Compliant | `DnsResolver.querySRV()` |

---

### RFC 7766 - DNS Transport over TCP

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Connection reuse for multiple queries | 6.2.1 | Compliant | `TCPDNSConnectionPool` maintains persistent connections per server |
| Idle connection timeout | 6.2.3 | Compliant | `idleTimeoutMs()` (default 30s) |
| Maximum connection lifetime | 7 | Compliant | `setMaxLifetimeMs()` (default 5 min) |

---

### RFC 7873 - Domain Name System (DNS) Cookies

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Client cookie (8 octets) in EDNS0 option 10 | 4, 5.1 | Compliant | `DnsCookie.getClientCookie()` - 8-byte random value included in queries |
| Server cookie generation via HMAC | 5.2 | Compliant | `DnsCookie.generateServerCookie()` - HMAC-SHA256 of client IP + client cookie |
| Server cookie validation | 5.2 | Compliant | `DnsCookie.validateServerCookie()` |
| Client caches server cookie per server | 5.1 | Compliant | `DnsCookie.processResponseCookie()` per-server cache |
| EDNS0 option parsing | 4 | Compliant | `DnsCookie.findEdnsOption()` |

---

### RFC 7858 - DNS over TLS (DoT)

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Server MUST listen on port 853 | 3.1 | Compliant | `DoTListener` default port 853 |
| TLS MUST be the first data exchange | 3.1 | Compliant | `DoTListener` sets `secure = true` |
| Port 853 MUST NOT carry cleartext | 3.1 | Compliant | TLS is mandatory |
| MUST use 2-octet length field | 3.3 | Compliant | Length-prefixed framing in handler |
| SHOULD pipeline queries | 3.3 | Compliant | Multiple messages per connection |
| MUST match responses by Message ID | 3.3 | Compliant | Client resolver matches by ID |
| SHOULD reuse connections | 3.4 | Compliant | Persistent TCP connections |
| SHOULD NOT close immediately after response | 3.4 | Compliant | |
| MUST be robust to idle termination | 3.4 | Compliant | Disconnect handler present |
| SHOULD enable TLS session resumption | 3.4 | Compliant | `TcpTransportFactory.configureTlsSessionCache()` sets cache size and timeout on both server and client session contexts |
| SHOULD use TCP Fast Open for re-establishment | 3.4 | Compliant | `TcpTransportFactory.setTcpFastOpen()` enabled for DoT in `TcpDnsClientTransport` |
| Clients SHOULD use Strict usage profile | 4.2 | Compliant | `SpkiPinnedCertTrustManager` verifies SPKI SHA-256 hash; `TcpDnsClientTransport.setPinnedSPKIFingerprints()` |

---

### RFC 9250 - DNS over Dedicated QUIC Connections (DoQ)

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| ALPN token "doq" | 4.1 | Compliant | Set in `QuicTransportFactory` |
| MUST listen on port 853 | 4.1.1 | Compliant | Default port 853 |
| MUST NOT use port 53 | 4.1.1 | Compliant | |
| One stream per query | 4.2 | Compliant | `DoQStreamHandler` per stream |
| MUST use 2-octet length prefix | 4.2 | Compliant | Length-prefixed framing in `DoQStreamHandler` and `DoQClientTransport` |
| Client MUST indicate STREAM FIN | 4.2 | Compliant | `stream.close()` after send |
| Server MUST indicate STREAM FIN | 4.2 | Compliant | `endpoint.close()` after response |
| Message ID MUST be 0 | 4.2.1 | Compliant | `DoQClientTransport.send()` rewrites ID to 0 |
| DoQ error codes | 4.3 | Compliant | `DoQStreamHandler` defines DOQ_NO_ERROR through DOQ_EXCESSIVE_LOAD; `resetWithError()` sends RESET_STREAM with appropriate code |
| SHOULD negotiate idle timeout | 4.4 | Partial | Relies on QUIC engine defaults |
| 0-RTT early data for QUERY/NOTIFY | 4.5 | Compliant | `QuicTransportFactory.setEarlyDataEnabled(true)` with session tickets cached by `SessionTicketCache`; `DoQClientTransport` caches session tickets per server |
| MUST use padding | 5.4 | Compliant | EDNS(0) padding (RFC 7830) with 128-byte block alignment |
| Client SHOULD reuse connections | 5.5.1 | Compliant | `DoQConnectionPool` maintains per-server persistent QUIC connections; queries use new streams on shared connections |
| SHOULD process queries in parallel | 5.6 | Compliant | Separate streams |

---

### RFC 8484 - DNS Queries over HTTPS (DoH)

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| HTTP POST with `application/dns-message` | 4.1 | Compliant | `DoHClientTransport.send()` sends POST to configured path with correct Content-Type and Accept headers |
| Accept: `application/dns-message` | 4.1 | Compliant | Set on every request |
| URI template path | 4.1 | Compliant | Default `/dns-query`, configurable via `setPath()` |
| DNS wire format in request/response body | 4.1 | Compliant | Raw DNS message bytes in POST body; response accumulated and delivered via `onReceive()` |
| HTTPS (port 443) | 5.1 | Compliant | Default port 443 with TLS enabled |

---

### RFC 2308 - Negative Caching of DNS Queries

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Cache NXDOMAIN responses | 3 | Compliant | `DnsCache.cacheNegative()` |
| Negative TTL from SOA MINIMUM | 5 | Compliant | `min(SOA.TTL, SOA.MINIMUM)` with configurable fallback |
| Discard expired negative entries | 5 | Compliant | TTL-based expiry |

---

### RFC 8767 - Serving Stale DNS Data

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Retain expired cache entries for stale window | 4 | Compliant | `DnsCache` `staleRetentionSeconds` (default 86400) |
| Serve stale when refresh fails | 4 | Compliant | `UpstreamRelayHandler.tryServeStale()` on upstream timeout/error |
| Cap stale answer TTL | 4 | Compliant | Default 30s via `staleAnswerTtl` / `lookupStale()` |
| Background refresh after stale serve | 4 | Compliant | `scheduleBackgroundRefresh()` |
| Configurable policy | - | Compliant | `ServeStalePolicy`, builder toggles; metric `dns.server.cache.stale_served` |

---

### RFC 8198 - Aggressive Use of DNSSEC-Validated Cache

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Cache validated NSEC/NSEC3 proofs | 5 | Compliant | `DnsNsecProofCache` keyed by signer zone; populated after `DnssecChainValidator` reports SECURE |
| Synthesise NXDOMAIN/NODATA before upstream | 5 | Compliant | `UpstreamRelayHandler.tryAggressiveNsec()`; `DnsNsecSynthesisCollector` builds wire response from events |
| Requires DNSSEC validation | 5 | Compliant | Only when `dnssecEnabled`; proofs ingested via `DnsNsecProofIngester` |
| Configurable policy | - | Compliant | `AggressiveNsecPolicy`, builder toggles; metric `dns.server.cache.aggressive_nsec` |

---

### RFC 6891 - Extension Mechanisms for DNS (EDNS0)

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| OPT pseudo-RR type (41) | 6.1.1 | Compliant | `DnsResourceRecord.opt()` factory, `getUdpPayloadSize()` accessor |
| EDNS0 in queries | 6.1.1 | Compliant | `DnsResolver.query()` and `DnsServer.proxyToUpstream()` include OPT record |
| EDNS0 UDP payload size | 6.2.3 | Compliant | `DnsMessage.DEFAULT_EDNS_UDP_SIZE` (4096), upstream buffer sized accordingly |
| DO bit (DNSSEC OK) | 6.1.3 | Compliant | `DnsResourceRecord.EDNS_FLAG_DO`, `opt(size, flags, data)` factory, `getEDNSFlags()` |

---

### RFC 4033 - DNS Security Introduction and Requirements

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Trust anchor management | 5 | Compliant | `DnssecTrustAnchor` with IANA root KSK DS records and custom anchors |
| Validation states (secure/insecure/bogus/indeterminate) | 5 | Compliant | `DnssecStatus` enum |

---

### RFC 4034 - Resource Records for the DNS Security Extensions

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| DNSKEY record type (48) | 2 | Compliant | `DnsType.DNSKEY`, RDATA accessors for flags/protocol/algorithm/public key |
| RRSIG record type (46) | 3 | Compliant | `DnsType.RRSIG`, full RDATA accessors for all fields |
| NSEC record type (47) | 4 | Compliant | `DnsType.NSEC`, next domain name and type bit map parsing |
| DS record type (43) | 5 | Compliant | `DnsType.DS`, key tag/algorithm/digest type/digest accessors |
| Key tag computation | Appendix B | Compliant | `DnsResourceRecord.computeKeyTag()` running sum algorithm |
| Canonical DNS name ordering | 6.1 | Compliant | `DnssecValidator.compareCanonical()` label-by-label from root |
| Canonical RRset form | 6.3 | Compliant | `DnssecValidator.buildCanonicalRRset()` - lowercase, original TTL, sorted |
| RRSIG verification | 3.1.8.1 | Compliant | `DnssecValidator.verifyRRSIG()` - signed data = RRSIG header + canonical RRset |
| DS verification | 5.2 | Compliant | `DnssecValidator.verifyDS()` - hash(owner name + DNSKEY RDATA) |
| Type bit map encoding | 4.1.2 | Compliant | `DnsResourceRecord.parseTypeBitMaps()` - window block + bitmap |

---

### RFC 4035 - Protocol Modifications for the DNS Security Extensions

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| DO bit in EDNS0 | 3.2.1 | Compliant | Set in resolver and server upstream queries when DNSSEC enabled |
| AD flag (Authenticated Data) | 3.2.3 | Compliant | `DnsMessage.FLAG_AD`, `isAuthenticatedData()` |
| CD flag (Checking Disabled) | 3.2.2 | Compliant | `DnsMessage.FLAG_CD`, `isCheckingDisabled()` |
| RRSIG signature validation | 5.3 | Compliant | RSA-SHA256/512, ECDSA P-256/P-384, Ed25519, Ed448 via JCA |
| Chain of trust validation | 5.3.1 | Compliant | `DnssecChainValidator` - async DNSKEY/DS fetching to trust anchor |
| Validating caching forwarder | 5.3 | Compliant | `UpstreamRelayHandler` validates upstream responses when `dnssecEnabled`; BOGUS → SERVFAIL, SECURE sets AD |
| NSEC denial-of-existence | 5.4 | Compliant | `DnssecValidator.verifyNSEC()` - name-between and type absence |
| Strip DNSSEC records when DO not set | 3.2.1 | Compliant | `DnsServer.stripDNSSECRecords()` |

---

### RFC 5155 - DNSSEC Hashed Authenticated Denial of Existence

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| NSEC3 record type (50) | 3 | Compliant | `DnsType.NSEC3`, full RDATA accessors |
| NSEC3PARAM record type (51) | 4 | Compliant | `DnsType.NSEC3PARAM`, RDATA accessors |
| NSEC3 hash computation | 5 | Compliant | `DnssecValidator.nsec3Hash()` - iterated SHA-1 with salt |
| NSEC3 denial-of-existence | 8 | Compliant | `DnssecValidator.verifyNSEC3()` - hash comparison |
| Base32hex encoding | 3.3 | Compliant | `DnssecValidator.base32HexEncode()` (RFC 4648 section 7) |

---

## TLS and DTLS

Gumdrop implements TLS and DTLS in `org.bluezoo.gumdrop.tls` with JCA-backed
primitives in `org.bluezoo.gumdrop.crypto`. TCP (`TlsRecordEngine` /
`Tls12RecordEngine`), UDP (`Dtls12RecordEngine` / `Dtls13RecordEngine`), and QUIC
(`QuicTlsClientEngine` / `QuicTlsServerEngine`) share credential, ALPN, and
trust configuration via `TransportFactory` but use version-specific handshake
engines. See [web/tls.html](web/tls.html) for scope, configuration, and security
practices.

### Applicable RFCs

| RFC | Title | Status |
|-----|-------|--------|
| RFC 5246 | The Transport Layer Security (TLS) Protocol Version 1.2 | Implemented (narrow profile; see notes) |
| RFC 8446 | The Transport Layer Security (TLS) Protocol Version 1.3 | Implemented |
| RFC 6347 | Datagram Transport Layer Security Version 1.2 | Implemented |
| RFC 9147 | The Datagram Transport Layer Security (DTLS) Protocol Version 1.3 | Implemented |
| RFC 7301 | Transport Layer Security (TLS) Application-Layer Protocol Negotiation Extension | Implemented |
| RFC 5077 | Transport Layer Security (TLS) Session Resumption without Server-Side State | Implemented (TLS 1.2 tickets) |
| RFC 7627 | TLS Session Hash and Extended Master Secret Extension | Mandatory (TLS 1.2) |
| RFC 5746 | Transport Layer Security (TLS) Renegotiation Indication Extension | Indication only; renegotiation not performed |
| RFC 5289 / RFC 7905 | AES-GCM / ChaCha20-Poly1305 TLS 1.2 cipher suites | Implemented (ECDHE only) |
| RFC 4492 / RFC 8422 | ECDHE key exchange | Implemented (TLS 1.2 / DTLS 1.2: x25519, secp256r1, secp384r1 and secp521r1) |
| RFC 9001 | Using TLS to Secure QUIC | Implemented (QUIC + DTLS 1.3 record crypto) |
| RFC 10024 | Hybrid post-quantum key exchange | Implemented (TLS 1.3 / DTLS 1.3 / QUIC named groups; SecP384r1MLKEM1024 is preferred, then X25519MLKEM768) |
| draft-ietf-tls-mldsa | ML-DSA signatures in TLS 1.3 | Implemented (`mldsa44`, `mldsa65`, `mldsa87` in `CertificateVerify`, server and client certificates; not in TLS 1.2) |
| RFC 9180 | Hybrid Public Key Encryption (HPKE) | Implemented (base mode for ECH: DHKEM(X25519, HKDF-SHA256) + HKDF-SHA256 with AES-128-GCM, AES-256-GCM or ChaCha20Poly1305) |
| RFC 9849 | TLS Encrypted Client Hello (ECH) | Partial |

### TLS 1.3 - RFC 8446

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Full handshake (ClientHello → Finished) | 4 | Compliant | `HandshakeEngine` reactive state machine |
| HelloRetryRequest | 4.1.4 | Compliant | Group retry; no early data after HRR |
| AEAD record protection (AES-GCM, ChaCha20-Poly1305) | 5.2 | Compliant | `CipherSuite` enum; three suites |
| Key schedule / HKDF-Expand-Label | 7.1 | Compliant | `KeySchedule`, `Hkdf` |
| ALPN | 4.2.11 + RFC 7301 | Compliant | `HandshakeConfig` application protocol list |
| SNI / server credential dispatch | 4.2.2 | Compliant | `ServerCredentialsResolver`, `SniCredentialsResolver` |
| Client authentication (mTLS) | 4.3.2 | Compliant | `ClientAuthPolicy`; PKIX via `CertificateVerifier` |
| Session tickets / PSK resumption | 4.6.1 | Compliant | `TicketPayload`, `Tls12TicketPayload` (1.2) |
| 0-RTT early data | 4.2.10 | Compliant | When enabled; anti-replay in config |
| Post-handshake NewSessionTicket | 4.6.1 | Compliant | Server emission after handshake |
| KeyUpdate (TCP record layer) | 4.6.3 | Compliant | `TlsRecordEngine`; QUIC uses its own key update instead (RFC 9001 §6, `QuicConnection.requestKeyUpdate`) |
| NSS key log (`SSLKEYLOGFILE`) | - | Implemented | `KeyLog`: handshake, application (per key update generation), early and exporter secrets keyed by the on-the-wire ClientHello random; TLS 1.2 `CLIENT_RANDOM`; opt-in per `HandshakeConfig` or process-wide |
| Downgrade protection (SCSV / version checks) | 4.1.3 | Compliant | Legacy version fields handled in engine |
| Named groups (X25519, P-256, P-384, hybrid PQ) | 4.2.7 | Compliant | `NamedGroup`; configured by IANA registry name; server preference order |
| Signature algorithms / CertificateVerify | 4.2.3, 4.4.3 | Compliant | `SignatureScheme`; RSA-PSS, ECDSA (curve-bound), Ed25519, ML-DSA; signs only with a scheme the peer offered; rejects PKCS#1 v1.5 and a scheme that does not match the certificate key |
| Record size limit | RFC 8449 | Compliant | `record_size_limit` extension; enforced in TCP/DTLS record layers; QUIC negotiates but uses QUIC frame sizing |
| Certificate compression | RFC 8879 | Compliant | `compress_certificate` extension; Brotli (micula) and zlib (`Deflater`/`Inflater`); `CompressedCertificate` handshake message; TLS 1.3+ only (RFC 8879 section 3) |
| Encrypted Client Hello (ECH) | RFC 9849 | Partial | `HandshakeEngine` client offer and server decrypt (X25519 + HKDF-SHA256 with AES-128-GCM, AES-256-GCM or ChaCha20Poly1305, selected from `ECHConfig.cipher_suites` by `EchConfig.selectHpkeCipherSuite`; other KEMs/KDFs unsupported); acceptance confirmations; HelloRetryRequest follow-up; multiple configs and keys (opened by `config_id`, `ech-private-key-file` may list several keys for rotation); rejection via `retry_configs` (full published list with GREASE list prefix) and `ech_required` alert; client `TlsConfig.clientEchRequired` aborts with `ech_required` after authenticating the offered `public_name`, trusts `retry_configs` only after that and never retries automatically; client GREASE ECH; QUIC/TCP listener `ech-config-list-file` / `ech-private-key-file` in `server.xml`; DTLS 1.3 UDP listeners load the same server keys and `ech-required` (`UdpTransportFactory`); outbound clients apply DNS HTTPS `ech` (HTTP-family clients always; SMTP/IMAP/POP3/FTP/Redis/LDAP/MQTT when `TlsConfig.clientEchDnsDiscovery` is set, via `ClientConnect.discoverEch`) and optional `TlsConfig.clientEchConfigListFile` (fallback when DNS supplies none) on HTTP/3 and TCP |

### TLS 1.2 - RFC 5246 (profile)

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| ECDHE key exchange | 7.4 / RFC 4492 | Compliant | x25519 (default), secp256r1, secp384r1 and secp521r1 |
| AEAD cipher suites | Appendix A.5 | Compliant | Six ECDHE AEAD suites; **no CBC** |
| Extended Master Secret | RFC 7627 | Compliant | Mandatory |
| Secure renegotiation indication | RFC 5746 | Compliant | Sent; **renegotiation never performed** |
| Session tickets (resumption) | RFC 5077 | Compliant | Stateless tickets; **no session-ID cache** |
| ALPN | RFC 7301 | Compliant | Same as TLS 1.3 path |
| SNI / mTLS | 3 / 7.4.4 | Compliant | Shared credential types with TLS 1.3 engine |
| Static RSA key transport | 7.4.3 | **Not implemented** | By design |
| CBC / non-AEAD suites | Appendix A.5 | **Not implemented** | By design |
| Renegotiation | 7.4 | **Not implemented** | Indication only |
| Configurable ECDHE curves | RFC 8422 | Partial | `named-groups` selects among x25519, secp256r1, secp384r1 and secp521r1 (default x25519, then secp256r1); X448 and hybrids are TLS 1.3 only |
| Certificate compression | RFC 8879 | **N/A** | Extension MUST be ignored on TLS 1.2 (RFC 8879 section 3); no `CompressedCertificate` message |

### DTLS 1.2 - RFC 6347

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Datagram record framing | 4.1 | Compliant | `Dtls12RecordEngine` |
| Handshake fragmentation / reassembly | 4.2.3 | Compliant | `DtlsReassembler` |
| Epoch and replay detection | 4.1.2.6 | Compliant | `DtlsReplayWindow` |
| HelloVerifyRequest cookie exchange | 4.2.1 | Compliant | Optional via `require-cookie` |
| Flight retransmission | 4.2.4 | Compliant | `DtlsRetransmitState` in session |
| Underlying TLS 1.2 handshake | 4 | Compliant | `Tls12HandshakeEngine` profile above |

### DTLS 1.3 - RFC 9147

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Unified header record format | 5.1 | Compliant | `Dtls13RecordEngine` |
| TLS 1.3 handshake in DTLS mode | 5 | Compliant | `HandshakeEngine` + `HandshakeMode.DTLS` |
| ACK frames (minimal) | 7.3 | Compliant | Content type 26 |
| HelloRetryRequest cookie | 5.2 | Compliant | `CookieValidator` hook |
| AEAD + header protection | 5 | Compliant | Reuses QUIC `PacketProtection` with `dtls13` labels |
| Certificate compression | RFC 8879 | Compliant | Same `HandshakeEngine` as TLS 1.3; `compressed_certificate` is DTLS-OK (RFC 8879 section 7.2) |

### Deployment and version selection

| Requirement | Status | Notes |
|-------------|--------|-------|
| TLS 1.2 and 1.3 on same port with negotiation | **Not supported** | `TlsVersion` / `DtlsVersion` pin one version per listener |
| SSL 3.0 / TLS 1.0 / TLS 1.1 | **Not supported** | Removed with in-tree engine |

---

## FTP

### Applicable RFCs

| RFC | Title | Status |
|-----|-------|--------|
| RFC 959 | File Transfer Protocol | Core |
| RFC 4217 | Securing FTP with TLS | Implemented |
| RFC 2428 | FTP Extensions for IPv6 and NATs | Implemented |
| RFC 2389 | Feature Negotiation for the FTP | Implemented (FEAT) |
| RFC 3659 | Extensions to FTP | Implemented |
| RFC 2640 | Internationalization of FTP | Implemented (UTF-8) |

---

### RFC 959 - File Transfer Protocol

#### Section 3 - Data Types, Structures, and Modes

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| TYPE A (ASCII, default) MUST be accepted | 3.1.1.1 | Compliant | Default type in `FtpConnectionMetadata` |
| TYPE I (Image/Binary) SHOULD be accepted | 3.1.1.3 | Compliant | Mapped to `BINARY` enum |
| TYPE E (EBCDIC) | 3.1.1.2 | Accepted | Type set in metadata but no actual EBCDIC conversion |
| TYPE L requires mandatory byte-size parameter | 3.1.1.4 | Compliant | `doType()` parses byte-size, stores in `FtpConnectionMetadata.localByteSize`; 501 if missing |
| Format control parameter (N/T/C) for ASCII/EBCDIC | 3.1.1.5 | Partial | Not parsed; NON-PRINT assumed - acceptable as it is the default |
| STRU F (File, default) MUST be accepted | 3.1.2.1 | Compliant | Default in `doStru()` |
| STRU R (Record) MUST be accepted for text types | 3.1.2.2 | Compliant | Accepted (200) when transfer type is ASCII or EBCDIC; 504 for IMAGE/LOCAL |
| STRU P (Page) - optional | 3.1.2.3 | Not implemented | 504 correct for optional feature |
| MODE S (Stream, default) MUST be accepted | 3.4.1 | Compliant | Default in `FtpConnectionMetadata` |
| MODE B (Block) - optional | 3.4.2 | Not implemented | 504 correct |
| MODE C (Compressed) - optional | 3.4.3 | Not implemented | 504 correct |
| ASCII transfer CRLF line endings | 3.1.1.1 | Compliant | `FtpAsciiLineEndings`: bare LF expanded to CRLF on download, CR stripped on upload; wired into the async download/upload handlers |
| Stream mode EOF by closing connection | 3.4.1 | Compliant | Data connection closed after transfer |

#### Section 4.1.1 - Access Control Commands

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| USER command | 4.1.1 | Compliant | `doUser()` delegates to `FtpConnectionHandler` |
| PASS command | 4.1.1 | Compliant | `doPass()` requires prior USER |
| ACCT command | 4.1.1 | Compliant | `doAcct()` supports 3-stage authentication |
| CWD command | 4.1.1 | Compliant | `doCwd()` with authorisation check |
| CDUP command | 4.1.1 | Compliant | `doCdup()` delegates to CWD ".." |
| SMNT command (optional) | 4.1.1 | Not implemented | 502 correct for optional command |
| REIN command | 4.1.1 | Compliant | Resets all session state and replies 220 |
| QUIT command | 4.1.1 | Compliant | Sends 221 and closes |
| Commands case-insensitive | 5.4 | Compliant | `lineRead()` uppercases before dispatch |

#### Section 4.1.2 - Transfer Parameter Commands

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| PORT command (h1,h2,h3,h4,p1,p2) | 4.1.2 | Compliant | Parses 6-field address/port |
| PASV command | 4.1.2 | Compliant | Opens server socket, returns 227 (h1,h2,h3,h4,p1,p2) |
| TYPE command | 4.1.2 | Compliant | A, I, E, L all handled; TYPE L byte-size parsed |
| STRU command | 4.1.2 | Compliant | F always accepted; R accepted for text types (ASCII/EBCDIC) |
| MODE command | 4.1.2 | Compliant | Stream only; Block/Compressed correctly return 504 |

#### Section 4.1.3 - FTP Service Commands

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| RETR command | 4.1.3 | Compliant | Async download with restart offset support |
| STOR command | 4.1.3 | Compliant | Async upload with quota checking |
| STOU command | 4.1.3 | Compliant | Generates unique filename via `FtpFileSystem` |
| APPE command | 4.1.3 | Compliant | Append mode supported |
| ALLO command | 4.1.3 | Compliant | Delegates to `FtpFileSystem.allocateSpace()` |
| REST command | 4.1.3 | Compliant | Sets restart offset for next RETR |
| RNFR/RNTO sequence | 4.1.3 | Compliant | Validates source exists before accepting rename |
| ABOR command | 4.1.3 | Compliant | Sends 426 then 226 when transfer in progress; 226 only otherwise |
| DELE command | 4.1.3 | Compliant | |
| RMD command | 4.1.3 | Compliant | |
| MKD command | 4.1.3 | Compliant | Replies 257 with pathname |
| PWD command | 4.1.3 | Compliant | Replies 257 with quoted pathname |
| LIST command | 4.1.3 | Compliant | Unix ls -l format via `FtpFileInfo.formatAsListingLine()` |
| NLST command | 4.1.3 | Compliant | Returns file names only (one per line) via `TransferType.NAME_LIST` |
| SITE command | 4.1.3 | Compliant | QUOTA and SETQUOTA sub-commands implemented |
| SYST command | 4.1.3 | Compliant | Returns system type |
| STAT command (no args) | 4.1.3 | Compliant | Returns server status |
| STAT command (with directory) | 4.1.3 | Compliant | Directory listing over control connection (no data connection) |
| STAT command (with file) | 4.1.3 | Compliant | Returns file status |
| HELP command | 4.1.3 | Compliant | |
| NOOP command | 4.1.3 | Compliant | |

#### Section 4.2 - FTP Replies

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Reply format "code SP text CRLF" | 4.2 | Compliant | `reply()` method |
| Multi-line format "code-text" | 4.2 | Compliant | `replyMultiLine()` method |
| All reply codes per spec | 4.2 | Compliant | 150, 200, 220, 221, 226, 227, 230, 250, 257, 331, 350, 421, 425, 500–553 |

#### Section 3.2 - Data Connection Management

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Active mode (server connects to client) | 3.2 | Compliant | `FtpDataConnectionCoordinator.connectActiveModeAsync()` (blocking connect offloaded to the storage pool, never the selector loop) |
| Passive mode (server listens) | 3.2 | Compliant | `FtpDataConnectionCoordinator.setupPassiveMode()` |
| Connection opened per transfer | 3.3 | Compliant | `cleanup()` called after each transfer |
| Default port 21 | 5.2 | Compliant | `FtpListener.FTP_DEFAULT_PORT` |

---

### RFC 4217 - Securing FTP with TLS

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| AUTH TLS command | 4 | Compliant | `doAuth()` initiates TLS handshake |
| AUTH re-negotiation | 4 | Compliant | No re-AUTH guard; `isSecure()` check prevents double-TLS |
| AUTH resets data protection state | 4 | Compliant | Clears `pbszSet` and `dataProtection` |
| PBSZ 0 for TLS | 8 | Compliant | Always responds PBSZ=0 |
| PROT C (Clear) | 9 | Compliant | Disables data channel TLS |
| PROT P (Private) | 9 | Compliant | Enables data channel TLS |
| PROT S/E not required | 9 | Compliant | Returns 536 |
| CCC - server MAY refuse | 6 | Compliant | Returns 533 |
| PBSZ required before PROT | 9 | Compliant | `doProt()` checks `pbszSet` flag |
| AUTH requires TLS availability | 4 | Compliant | Checks `server.isSTARTTLSAvailable()` |
| Certificate-based authentication | 10 | Compliant | `securityEstablished()` uses `SaslUtils.authenticateExternal()` |
| Data connection IP verification | 10 | Compliant | `acceptDataConnection()` rejects connections whose source IP differs from the control connection |
| Implicit FTPS on port 990 | - | Compliant | `FtpListener.getPort()` returns 990 when `secure=true` and no explicit port set |

---

### RFC 2428 - FTP Extensions for IPv6 and NATs

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| EPRT command format | 2 | Compliant | Parses delimiter, net-prt, address, port |
| EPRT IPv4 (net-prt=1) | 2 | Compliant | Validates `Inet4Address` |
| EPRT IPv6 (net-prt=2) | 2 | Compliant | Validates `Inet6Address` |
| EPRT protocol mismatch check | 2 | Compliant | Returns 522 if address family doesn't match |
| EPSV command | 3 | Compliant | Response format `229 (|||port|)` |
| EPSV with net-prt argument | 3 | Compliant | Validates net-prt 1 or 2 |
| EPSV ALL | 4 | Compliant | Sets `epsvAllMode`, rejects PORT/PASV/EPRT |

---

### RFC 2389 - Feature Negotiation

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| FEAT response format (multi-line 211) | 3.2 | Compliant | Proper `211-`/`211 ` format |
| MUST NOT advertise unsupported features | 3 | Compliant | Only advertises implemented features |
| Feature lines space-prefixed | 3.2 | Compliant | Each feature line starts with space |

---

### RFC 3659 - Extensions to FTP

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| REST STREAM | 5 | Compliant | `doRest()` stores byte offset for next RETR |
| TVFS (Trivial Virtual File Store) | 6 | Compliant | `BasicFTPFileSystem` uses "/" convention |
| SIZE command | 4 | Compliant | `doSize()` returns 213 with file size; rejects directories |
| MDTM command | 3 | Compliant | `doMdtm()` returns 213 with `YYYYMMDDhhmmss` UTC timestamp |
| MLST command | 7 | Compliant | Single entry over control connection; facts: size, modify, type, perm |
| MLSD command | 7 | Compliant | Directory listing over data connection via `TransferType.MACHINE_LISTING` |
| MLST fact advertisement in FEAT | 7.8 | Compliant | `MLST size*;modify*;type*;perm*;` advertised in FEAT response |
| Time values in UTC | 2.3 | Compliant | `DateTimeFormatter` with `ZoneOffset.UTC` |

### RFC 2640 - Internationalization of FTP

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| UTF-8 support via OPTS | 4 | Compliant | `OPTS UTF8 ON` switches control connection encoding to UTF-8 |
| UTF8 advertised in FEAT | 3 | Compliant | `UTF8` listed in FEAT response |

---

## HTTP/1.1

### Applicable RFCs

| RFC | Title | Status |
|-----|-------|--------|
| RFC 9112 | HTTP/1.1 (Message Syntax and Routing) | Core |
| RFC 9110 | HTTP Semantics | Core |
| RFC 7617 | HTTP Basic Authentication | Implemented |
| RFC 7616 | HTTP Digest Authentication | Implemented |
| RFC 6750 | OAuth 2.0 Bearer Token Usage | Implemented |
| RFC 6455 | The WebSocket Protocol | Implemented (upgrade) |

---

### RFC 9112 - HTTP/1.1 Message Syntax and Routing

#### Section 2-3 - Message Format and Request Line

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Request-line format: method SP request-target SP HTTP-version | 3 | Compliant | `processRequestLine()` in `HttpProtocolHandler` |
| US-ASCII decoding of request-line | 2.1 | Compliant | `US_ASCII_DECODER` used |
| 414 URI Too Long for oversized request-target | 3 | Compliant | `MAX_LINE_LENGTH` check |
| 400 Bad Request for malformed request-line | 3 | Compliant | Multiple validation checks |
| 501 Not Implemented for unrecognised method | 3 | Compliant | `isMethodSupported()` |
| 505 HTTP Version Not Supported | 3 | Compliant | `HttpVersion.UNKNOWN` case |
| HTTP-version parsing | 2.3 | Compliant | `HttpVersion.fromString()` |

#### Section 5 - Field Syntax

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| field-line = field-name ":" OWS field-value OWS | 5.1 | Compliant | `processHeaderLine()` |
| No whitespace between field-name and colon | 5.1 | Compliant | `Header` constructor validates via `HttpUtils.isValidHeaderName()` |
| obs-fold handling: reject or replace with SP | 5.2 | Compliant | Replaces obs-fold with SP (replaces leading HTAB with SP) |
| ISO-8859-1 decoding for field values | 5.5 | Compliant | `ISO_8859_1_DECODER` used |
| 431 Request Header Fields Too Large | 5 | Compliant | `MAX_LINE_LENGTH` check |
| Host header MUST be present in HTTP/1.1 | 3.2 | Compliant | `endHeaders()` validates |
| Duplicate Host header MUST be rejected (400) | 3.2 | Compliant | `endHeaders()` checks `hostCount != 1` |
| Case-insensitive header name lookup | 5.1 | Compliant | `HeaderFields.getValue()` uses `equalsIgnoreCase()` |
| Token character validation | 5.6.2 | Compliant | `HttpUtils.TOKEN_CHARS` lookup table (updated to RFC 9110) |

#### Section 6-7 - Message Body and Transfer Coding

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Body length precedence: Transfer-Encoding > Content-Length > close | 6.3 | Compliant | `endHeaders()` follows correct precedence |
| Chunked encoding format | 7.1 | Compliant | `processChunkSizeLine()`, `receiveChunkedData()` |
| Chunk extensions (semicolon) | 7.1.1 | Compliant | Parsed and ignored after semicolon |
| Last chunk (0 CRLF) + trailer section | 7.1, 7.1.2 | Compliant | `processTrailerLine()` handles |
| Content-Length delimited body | 6.2 | Compliant | `receiveBody()` |
| Read-until-close for HTTP/1.0 | 6.3 | Compliant | `receiveBodyUntilClose()` |
| Request with neither Content-Length nor Transfer-Encoding has no body | 6.3 | Compliant | `streamEndHeaders()` resolves the length to zero for any method; 411 is not sent |
| Reject requests with both Transfer-Encoding and Content-Length | 6.3 | Compliant | `streamEndHeaders()` detects both TE and CL present and sends 400 Bad Request |

#### Section 4 - Status Line

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| status-line = HTTP-version SP status-code SP reason-phrase CRLF | 4 | Compliant | `writeStatusLineAndHeaders()` |
| Reason phrases per RFC 9110 | 4 | Compliant | `HttpConstants.messages` (updated to RFC 9110 section 15) |

#### Section 9 - Connection Management

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Persistent connections default for HTTP/1.1 | 9.3 | Compliant | Default behaviour |
| Connection: close ends persistence | 9.6 | Compliant | `closeConnection` flag in `Stream` |
| HTTP/1.0 defaults to close | 9.3 | Compliant | Set in `processRequestLine()` |
| Pipelining: respond in order | 9.3.2 | Compliant | Sequential state machine ensures order |
| Connection: close echoed in response | 9.6 | Compliant | Added in `sendResponseHeaders()` |
| Graceful shutdown via Connection: close | 9.6 | Compliant | `maxRequestsPerConnection` triggers `closeConnection` after configured limit |
| Idle connection timeout | 9.8 | Compliant | Configurable `idleTimeoutMs` in `Http2Listener`; timer resets on each `receive()` |

---

### RFC 9110 - HTTP Semantics

#### Section 5 - Fields

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| field-name is case-insensitive | 5.1 | Compliant | `HeaderFields` lookups use `equalsIgnoreCase()` |
| token = 1*tchar | 5.6.2 | Compliant | `HttpUtils.TOKEN_CHARS` (updated reference from RFC 7230) |
| field-value validation | 5.5 | Compliant | `HttpUtils.HEADER_VALUE_CHARS` |

#### Section 6.6 - Date and Server

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Date header SHOULD be sent in responses | 6.6.1 | Compliant | Added in `Stream.sendResponseHeaders()` |
| Server header | 10.2.4 | Compliant | "gumdrop/VERSION" added in responses |
| IMF-fixdate format for Date header | 5.6.7 | Compliant | `HttpDateFormat` outputs "GMT" (fixed from numeric offset) |
| Parse all three date formats | 5.6.7 | Compliant | IMF-fixdate, RFC 850, asctime all parsed |

#### Section 9 - Methods

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Method = token | 9.1 | Compliant | `HttpUtils.isValidMethod()` |
| GET (safe, idempotent) | 9.3.1 | Compliant | |
| HEAD: response MUST NOT contain a body | 9.3.2 | Compliant | `sendResponseBody()` suppresses body data when method is HEAD |
| POST | 9.3.3 | Compliant | |
| PUT (idempotent) | 9.3.4 | Compliant | |
| DELETE (idempotent) | 9.3.5 | Compliant | |
| CONNECT (tunnel) | 9.3.6 | Compliant | Method supported |
| OPTIONS * targets server itself | 9.3.7 | Compliant | `handleOptionsAsterisk()` returns 200 with `Allow` header listing supported methods |
| OPTIONS for resources | 9.3.7 | Compliant | Delegated to handler |
| TRACE: client MUST NOT send content | 9.3.8 | Compliant | Added to `isNoBodyMethod()` |
| TRACE: echo request as message/http | 9.3.8 | Compliant | `handleTrace()` echoes request with Content-Type `message/http`; disabled by default for security |
| 501 for unrecognised methods | 15.6.2 | Compliant | |

#### Section 10 - Request Header Fields

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Expect: 100-continue | 10.1.1 | Compliant | `streamEndHeaders()` sends `100 Continue` interim response when Expect header present |

#### Section 8.6 - Content-Length

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Content-Length SHOULD be sent when known | 8.6 | Compliant | `sendResponseHeaders()` logs FINE warning when response lacks both Content-Length and Transfer-Encoding |

#### Section 11 - Authentication

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| 401 MUST include WWW-Authenticate | 11.6.1 | Compliant | `HttpAuthenticationProvider.generateChallenge()` produces challenge |
| Basic authentication | 11.7.1 | Compliant | RFC 7617 |
| Digest authentication | 11.7.1 | Compliant | RFC 7616 |
| Bearer authentication | 11.7.1 | Compliant | RFC 6750 |

#### Section 7.8 - Upgrade

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Upgrade header field | 7.8 | Compliant | Parsed in `Stream.streamEndHeaders()` |
| 101 Switching Protocols | 15.2.2 | Compliant | Sent for h2c and WebSocket upgrades |
| h2c upgrade | 7.8 | Compliant | `completeH2cUpgrade()` in `HttpProtocolHandler` |
| WebSocket upgrade (RFC 6455) | 7.8 | Compliant | `Stream.upgradeToWebSocket()` |

#### Section 15 - Status Codes

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| All standard status codes defined | 15 | Compliant | `HttpStatus` enum covers all RFC 9110 codes |
| Reason phrases match RFC 9110 | 15 | Compliant | `HttpConstants` updated (413, 414, 416, 422 reason phrases corrected) |
| 103 Early Hints (RFC 8297) | 15.2 | Compliant | `HttpResponse.status()` with a 1xx code followed by `endHeaders()` sends an interim response before the final response; implemented for HTTP/1.1, HTTP/2, and HTTP/3; 1xx headers skip Server/Date/Connection per RFC 9110 section 15.2; HTTP/1.0 silently no-ops |
| 418 I'm a Teapot | 15.5.19 | Compliant | |

---

## HTTP/2 - RFC 9113 (obsoletes RFC 7540)

### HPACK - RFC 7541

#### Section 3 - Starting HTTP/2

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| ALPN negotiation with "h2" | 3.2 | Compliant | `Http2Listener.configureTransportFactory()` sets ALPN |
| h2c cleartext upgrade | 3.1 | Compliant | `completeH2cUpgrade()` - deprecated by RFC 9113, intentionally retained |
| Prior knowledge (cleartext) | 3.3 | Compliant | PRI preface parsed in `processRequestLine()` |
| Client connection preface (24-octet magic) | 3.4 | Compliant | Validated in `receivePri()` and `receiveFrameData()` |
| Server connection preface (SETTINGS) | 3.4 | Compliant | Sent in `securityEstablished()` and `receivePri()` |

#### Section 4 - Frame Format

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| 9-octet frame header: Length(24) Type(8) Flags(8) R(1) StreamId(31) | 4.1 | Compliant | `H2Parser.receive()`, `H2Writer.writeFrameHeader()` |
| Frame size limits (SETTINGS_MAX_FRAME_SIZE) | 4.2 | Compliant | Validated in `H2Parser`; default 16,384; range 2^14 to 2^24-1 |
| Unknown frame types MUST be ignored | 4.1 | Compliant | Default case in `H2Parser.dispatchFrame()` |
| Field block fragmentation (HEADERS + CONTINUATION) | 4.3 | Compliant | `sendResponseHeaders()` fragments; parser tracks `continuationExpectedStream` |

#### Section 5 - Streams and Multiplexing

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Stream states: idle, open, half-closed, closed, reserved | 5.1 | Compliant | `Stream.State` enum |
| Client-initiated streams use odd IDs | 5.1.1 | Compliant | Validated in `headersFrameReceived()` |
| Server-initiated streams use even IDs | 5.1.1 | Compliant | `getNextServerStreamId()` increments by 2 |
| Stream IDs monotonically increasing | 5.1.1 | Compliant | `lastClientStreamId` check in `headersFrameReceived()` |
| SETTINGS_MAX_CONCURRENT_STREAMS | 5.1.2 | Compliant | Enforced; excess streams get RST_STREAM REFUSED_STREAM |
| Flow control: connection and stream windows | 5.2 | Compliant | `H2FlowControl` tracks both levels |
| Default initial window size 65,535 | 5.2.1 | Compliant | `H2FlowControl.DEFAULT_INITIAL_WINDOW_SIZE` |
| WINDOW_UPDATE increments | 5.2.2 | Compliant | `H2FlowControl.onDataReceived()` / `onWindowUpdate()` |
| Priority signaling deprecated | 5.3 | Compliant | `StreamPriorityTree` and `StreamPriorityScheduler` annotated `@Deprecated`; not wired into handler |

#### Section 5.4 and 7 - Error Handling

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Connection errors → GOAWAY | 5.4.1 | Compliant | `sendGoaway()` sends GOAWAY and closes |
| Graceful two-phase GOAWAY shutdown | 5.4.1 | Compliant | `sendGracefulGoaway()` sends GOAWAY with MAX_VALUE last-stream-ID, then final GOAWAY after 1s delay |
| Stream errors → RST_STREAM | 5.4.2 | Compliant | `sendRstStream()` |
| All 14 error codes (0x0–0xd) defined | 7 | Compliant | `H2FrameHandler` constants |

#### Section 6 - Frame Definitions

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| DATA frame parsing and writing | 6.1 | Compliant | `H2Parser.parseDataFrame()`, `H2Writer.writeData()` |
| HEADERS frame parsing and writing | 6.2 | Compliant | Includes PADDED and PRIORITY flags |
| PRIORITY frame parsing | 6.3 | Compliant | Parsed for wire compat; semantics deprecated |
| RST_STREAM frame parsing and writing | 6.4 | Compliant | 4-octet error code |
| SETTINGS frame parsing, validation, ACK | 6.5 | Compliant | All 6 parameters handled; ACK/empty payload validated |
| SETTINGS_ENABLE_PUSH validated (0 or 1) | 6.5.2 | Compliant | `H2Parser.parseSettingsFrame()` |
| SETTINGS_MAX_FRAME_SIZE validated (2^14 to 2^24-1) | 6.5.2 | Compliant | Range check in parser |
| SETTINGS_INITIAL_WINDOW_SIZE validated (≤ 2^31-1) | 6.5.2 | Compliant | Overflow check in parser |
| SETTINGS ACK timeout enforcement | 6.5.3 | Compliant | 5s timer via `startSettingsTimeout()`; fires GOAWAY SETTINGS_TIMEOUT |
| PUSH_PROMISE frame parsing and writing | 6.6 | Compliant | |
| PING frame parsing and ACK | 6.7 | Compliant | 8-octet opaque data; ACK response |
| PING keep-alive (server-initiated) | 6.7 | Compliant | Configurable `pingIntervalMs`; periodic non-ACK PINGs sent on idle HTTP/2 connections |
| GOAWAY frame parsing and writing | 6.8 | Compliant | Last-stream-ID + error code; `sendGoaway(int, String)` overload includes UTF-8 debug data |
| WINDOW_UPDATE frame parsing (increment ≠ 0) | 6.9 | Compliant | Zero increment → PROTOCOL_ERROR |
| WINDOW_UPDATE overflow → FLOW_CONTROL_ERROR | 6.9.1 | Compliant | `H2FlowControl.onWindowUpdate()` |
| SETTINGS_INITIAL_WINDOW_SIZE adjusts all streams | 6.9.2 | Compliant | `H2FlowControl.onSettingsInitialWindowSize()` |
| CONTINUATION frame parsing | 6.10 | Compliant | Locked to same stream; `continuationExpectedStream` |

#### RFC 7541 - HPACK

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Static table (61 entries) | Appendix A | Compliant | `HpackConstants.STATIC_TABLE` |
| Dynamic table management | 4 | Compliant | Encoder/Decoder maintain per-connection dynamic tables |
| Entry size = name_len + value_len + 32 | 4.1 | Compliant | `HpackConstants.headerSize()` |
| Dynamic table size update | 6.3 | Compliant | Decoder handles 0x20 opcode |
| Integer representation | 5.1 | Compliant | `encodeInteger()` / `decodeInteger()` |
| String literal / Huffman encoding | 5.2 | Compliant | `Huffman.encode()` / `Huffman.decode()` |
| Indexed header field (0x80) | 6.1 | Compliant | |
| Literal with incremental indexing (0x40) | 6.2.1 | Compliant | |
| Literal without indexing (0x00) | 6.2.2 | Compliant | |
| Literal never indexed (0x10) | 6.2.3 | Compliant | |

#### Section 8 - HTTP Message Semantics

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Pseudo-headers before regular headers | 8.3 | Compliant | `validateH2Headers()` |
| Each pseudo-header at most once | 8.3 | Compliant | `seenPseudo` set check |
| :method, :scheme, :path required (non-CONNECT) | 8.3.1 | Compliant | Validated in `validateH2Headers()` |
| CONNECT needs only :method | 8.3.1 | Compliant | Special case in `validateH2Headers()` |
| :status response pseudo-header | 8.3.2 | Compliant | Added in `sendResponseHeaders()` |
| Connection-specific headers MUST NOT appear | 8.2.2 | Compliant | Stripped in `sendResponseHeaders()`; rejected in `validateH2Headers()` |
| Content-Length MUST equal the DATA bytes | 8.1.1 | Compliant | Handler-set value is sent; a mismatch resets the stream with INTERNAL_ERROR (not checked for HEAD, 204, 304) |
| Transfer-Encoding MUST NOT appear | 8.2.2 | Compliant | Rejected in `validateH2Headers()` |
| TE only with "trailers" value | 8.2.2 | Compliant | Validated in `validateH2Headers()` |
| Server push via PUSH_PROMISE | 8.4 | Compliant | `Stream.startPushPromise()` / `endPushPromise()` + `sendPushPromise()` both gated by `isEnablePush()` |

#### Section 9 - Connection Management and TLS

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| TLS 1.2+ required for h2 | 9.2 | Compliant | Listeners pin `TlsVersion.TLS_1_2` or `TLS_1_3`; only AEAD suites offered |
| TLS 1.3 RECOMMENDED | 9.2 | Compliant | Default TCP TLS version is TLS 1.3 |
| TLS 1.2 cipher suite blocklist (server) | 9.2.2 | Compliant | `isBlockedH2CipherSuite()` in `securityEstablished()`; GOAWAY INADEQUATE_SECURITY |
| ALPN configured in Http2Listener | 3.2 | Compliant | `setApplicationProtocols("h2", "http/1.1")` |
| Idle connection timeout (server) | 9.1 | Compliant | Graceful GOAWAY for HTTP/2; configurable via `idleTimeoutMs` |

## HTTP/2 Client - RFC 9113

### HTTP/1.1 Client - RFC 9112, RFC 9110

#### Request Sending - RFC 9112 sections 3 and 7

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Request-line format: method SP request-target SP HTTP-version | 9112 s3.1 | Compliant | `sendHTTP11Request()` |
| Host header required | 9112 s3.2 / 9110 s7.2 | Compliant | Always emitted with port normalisation |
| Chunked transfer coding for request body | 9112 s7.1 | Compliant | `sendHTTP11Data()` / `endHTTP11Data()` |
| Final zero-length chunk terminates body | 9112 s7.1 | Compliant | `endHTTP11Data()` sends `0\r\n\r\n` |
| Connection: keep-alive header | 9112 s9.6 | Compliant | Sent when no explicit Connection header |

#### Response Parsing - RFC 9112 sections 4-7

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Status-line parsing | 9112 s4 | Compliant | `parseStatusLine()` |
| Header field parsing (CRLF-terminated) | 9112 s5 | Compliant | `parseHeaders()` |
| obs-fold handling (continuation lines) | 9112 s5.2 | Compliant | Lines starting with SP/HTAB appended to previous header value |
| Content-Length body framing | 9112 s6.3 | Compliant | `parseBody()` |
| Read-until-close when no Content-Length | 9112 s6.3 | Compliant | `parseBody()` with `contentLength == -1` |
| Transfer-Encoding priority over Content-Length | 9112 s6.3 | Compliant | Chunked preferred when both present |
| Content-Length vs Transfer-Encoding conflict | 9112 s6.2 | Compliant | Logs warning and ignores Content-Length when both present (client); server rejects with 400 |
| Chunked transfer coding (receiving) | 9112 s7.1 | Compliant | `parseChunkSize()` / `parseChunkData()` |
| Chunk extensions stripped | 9112 s7.1.1 | Compliant | Semicolon and after removed |
| Trailer section parsing | 9112 s7.1.2 | Compliant | `parseChunkTrailer()` delivers to handler |

#### HTTP Semantics - RFC 9110

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| HEAD response has no body | 9110 s9.3.2 | Compliant | Detected via method; `completeResponse()` called |
| 204 No Content has no body | 9110 s15.3.5 | Compliant | |
| 304 Not Modified has no body | 9110 s15.4.5 | Compliant | |
| 1xx informational responses | 9110 s15.2 | Compliant | `parseHeaders()` detects 1xx status, discards headers, and resets to STATUS_LINE for the final response |
| 101 Switching Protocols (h2c, WebSocket) | 9110 s15.2.2 | Compliant | `handleProtocolSwitch()` hook |
| Content-Length validation (multiple values, negative) | 9110 s8.6 | Compliant | `validateContentLength()` rejects differing multiples and negatives |
| 401 + WWW-Authenticate triggers auth retry | 9110 s11.6.1 | Compliant | `attemptAuthentication()` via `startBodyDiscard()` - response body (including chunked) fully consumed before retry |
| 407 + Proxy-Authenticate triggers auth retry | 9110 s11.7.1 | Compliant | Parallel code path using `Proxy-Authorization` header |
| Max response header size protection | 9112 s5 | Compliant | Configurable `maxResponseHeaderSize` (default 1 MB); connection closed when exceeded |

#### Connection Management - RFC 9112 section 9

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Persistent connections default for HTTP/1.1 | 9112 s9.3 | Compliant | `Connection: keep-alive` sent |
| Response `Connection: close` handling | 9112 s9.6 | Compliant | `completeResponse()` detects `Connection: close` and closes the connection |

#### Authentication - RFC 7617, RFC 7616

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| HTTP Basic Authentication | RFC 7617 | Compliant | `computeBasicAuth()` |
| HTTP Digest Authentication (SHA-256, SHA-256-sess) | RFC 7616 | Compliant | `computeDigestAuth()`; MD5 challenges (named or implied by an absent algorithm) are refused |
| Digest SHA-256/SHA-256-sess | RFC 7616 s3.4 | Compliant | `MessageDigest` maps algorithm name; `userhash` parameter supported |
| 407 Proxy-Authenticate | RFC 9110 s11.7.1 | Compliant | `Proxy-Authorization` sent for 407 responses |

### HTTP/2 Client Connection Startup - RFC 9113 section 3

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| ALPN "h2" negotiation | 3.2 | Compliant | `securityEstablished()` checks ALPN |
| h2c cleartext upgrade (deprecated, intentionally retained) | 3.1 | Compliant | `sendHTTP11Request()` sends Upgrade headers; `completeH2cUpgrade()` handles 101 |
| Prior knowledge | 3.3 | Compliant | `connected()` sends preface when `h2WithPriorKnowledge` |
| Client connection preface (24-octet magic + SETTINGS) | 3.4 | Compliant | `sendConnectionPreface()` |
| HTTP2-Settings header (Base64url SETTINGS payload) | 3.1 | Compliant | `createHTTP2SettingsHeaderValue()` |

### HTTP/2 Client Frame Handling - RFC 9113 section 6

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| DATA frame reception with flow control | 6.1, 6.9 | Compliant | `dataFrameReceived()` + WINDOW_UPDATE |
| HEADERS + CONTINUATION reassembly | 6.2, 6.10 | Compliant | `headersFrameReceived()` / `continuationFrameReceived()` |
| PRIORITY frame (deprecated, no-op) | 6.3 | Compliant | `priorityFrameReceived()` is a no-op |
| RST_STREAM reception | 6.4 | Compliant | `rstStreamFrameReceived()` fails the stream |
| SETTINGS reception, processing, ACK | 6.5 | Compliant | `settingsFrameReceived()` processes all 6 params and sends ACK |
| SETTINGS_INITIAL_WINDOW_SIZE adjustment | 6.9.2 | Compliant | Adjusts all stream windows; overflow → FLOW_CONTROL_ERROR |
| PUSH_PROMISE reception | 6.6 | Compliant | Decodes headers via HPACK, delivers `PushPromise` to handler; accept registers stream, reject sends RST_STREAM REFUSED_STREAM |
| PING ACK | 6.7 | Compliant | Echoes non-ACK pings |
| GOAWAY reception | 6.8 | Compliant | Fails streams above lastStreamId, closes connection |
| GOAWAY sending with debug data | 6.8 | Compliant | `sendGoaway(int, String)` overload includes UTF-8 debug data in all GOAWAY frames |
| WINDOW_UPDATE reception | 6.9 | Compliant | Updates flow control; overflow → GOAWAY/RST_STREAM |
| WINDOW_UPDATE overflow detection | 6.9.1 | Compliant | Connection-level → GOAWAY; stream-level → RST_STREAM |

### HTTP/2 Client Stream Management - RFC 9113 section 5

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Client-initiated streams use odd IDs | 5.1.1 | Compliant | `nextStreamId` starts at 1, incremented by 2 |
| SETTINGS_MAX_CONCURRENT_STREAMS enforcement | 5.1.2 | Compliant | `sendRequest()` queues requests exceeding limit; `drainPendingRequests()` dispatches when capacity available |
| Flow control: connection and stream windows | 5.2 | Compliant | Via shared `H2FlowControl` |
| Error handling: GOAWAY for connection errors | 5.4.1 | Compliant | `sendGoaway()` reports highest server-initiated stream ID / `frameError()` |
| Error handling: RST_STREAM for stream errors | 5.4.2 | Compliant | `sendRstStream()` / `frameError()` |

### HTTP/2 Client Connection Management - RFC 9113 section 9

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Idle connection timeout | 9.1 | Compliant | Configurable `idleTimeoutMs`; fires GOAWAY NO_ERROR on expiry |
| TLS 1.2 cipher suite blocklist | 9.2.2 | Compliant | `isBlockedH2CipherSuite()` rejects non-AEAD suites; GOAWAY INADEQUATE_SECURITY |

### HTTP/2 Client Message Semantics - RFC 9113 section 8

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Request pseudo-headers (:method, :scheme, :authority, :path) | 8.3.1 | Compliant | `encodeRequestHeaders()` emits all four before regular headers |
| Connection-specific headers stripped | 8.2.2 | Compliant | `connection`, `transfer-encoding`, `upgrade`, `host` filtered |
| HPACK header compression | RFC 7541 | Compliant | Shared Encoder/Decoder |
| HPACK decompression failure → COMPRESSION_ERROR | 4.3 | Compliant | `processHeaders()` sends GOAWAY with COMPRESSION_ERROR |
| Server push refusal | 8.4 | Compliant | RST_STREAM REFUSED_STREAM when push disabled |
| HEADERS/CONTINUATION fragmentation (sending) | 4.3 / 6.2 | Compliant | `SendHeadersTask` fragments at SETTINGS_MAX_FRAME_SIZE |
| DATA frame splitting at SETTINGS_MAX_FRAME_SIZE | 4.2 | Compliant | `writeDataFrames()` |
| DATA frame flow control with pending queue | 6.9 | Compliant | `SendDataTask` + `drainPendingData()` |

---

## HTTP/3 Server - RFC 9114

The HTTP/3 implementation is pure Java: HTTP/3 framing (RFC 9114 section 7),
QPACK header compression (RFC 9204), and QUIC transport (RFC 9000) are
implemented in `org.bluezoo.gumdrop.http.h3` and `org.bluezoo.gumdrop.quic`,
with TLS 1.3 handled by the in-tree `org.bluezoo.gumdrop.tls` engine via
`QuicTlsClientEngine`/`QuicTlsServerEngine`.

### HTTP/3 Server Connection Setup - RFC 9114 section 3

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| ALPN "h3" negotiation | 3.1 | Compliant | `Http3Listener.createTransportFactory()` sets ALPN "h3" |
| TLS 1.3 mandatory | 3 | Compliant | QUIC mandates TLS 1.3 via the in-tree engine |
| SETTINGS frame exchange | 7.2.4 | Compliant | SETTINGS is required first and only-once on the control stream (`H3_MISSING_SETTINGS` / `H3_FRAME_UNEXPECTED`); unknown identifiers ignored |
| SETTINGS_MAX_FIELD_SECTION_SIZE | 4.2.2 / 7.2.4.1 | Compliant | Advertised as 8192 (matching HTTP/2); inbound HEADERS over the ceiling abort the stream with `H3_EXCESSIVE_LOAD`; outbound HEADERS honour the peer's advertised value |
| SETTINGS_H3_DATAGRAM | RFC 9297 2.1.1 | Compliant | Always advertised as 1; value > 1 is `H3_SETTINGS_ERROR`; `=1` without peer `max_datagram_frame_size > 0` is `H3_SETTINGS_ERROR` |
| QPACK dynamic table capacity | RFC 9204 3.2.3 | Compliant | `DEFAULT_QPACK_MAX_TABLE_CAPACITY = 4096` in `H3ControlStream` |
| Unidirectional control streams | 6.2 | Compliant | `H3ControlStream` and QPACK encoder/decoder streams |

### HTTP/3 Server Request Handling - RFC 9114 section 4

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| HEADERS frame initiates request | 4.1 | Compliant | `Http3ServerHandler.onHeaders()` creates `H3Stream` |
| DATA frame carries body | 4.1 | Compliant | `Http3ServerHandler.onData()` dispatches to `H3Stream` |
| FIN completes message | 4.1 | Compliant | `H3Stream.onFinished()` calls `handler.endMessage()` |
| Request pseudo-headers (:method, :scheme, :path) | 4.3.1 | Compliant | `H3Stream.onHeaders()` validates mandatory pseudo-headers; CONNECT exempted from :scheme/:path |
| Malformed request detection | 4.1.2 | Compliant | A missing mandatory pseudo-header resets the stream with `H3_MESSAGE_ERROR` (`FieldSectionAdapter`) |
| Connection-specific header stripping | 4.2 | Compliant | `H3Stream.flushHeaders()` strips Connection, Keep-Alive, Proxy-Connection, Transfer-Encoding, Upgrade |
| Trailer headers (subsequent HEADERS) | 4.1 | Compliant | `H3Stream.headersFrameReceived()` delivers post-body HEADERS as `header` events (typed like header fields; framing, routing and authentication fields dropped; a pseudo-header is malformed) |
| Request body backpressure | 4.1 | Compliant | `H3Stream.pauseRequestBody()` / `resumeRequestBody()` with deferred read set |

### HTTP/3 Server Response Sending - RFC 9114 section 4

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Response HEADERS with :status pseudo-header | 4.3.2 | Compliant | `H3Stream.flushHeaders()` |
| Response DATA frames | 4.1 | Compliant | `H3Stream.sendBody()` |
| FIN to complete response | 4.1 | Compliant | `H3Stream.endMessage()` sends empty buffer with fin=true |
| Flow control buffering | RFC 9000 4 | Compliant | `H3Stream` buffers when QUIC send window is exhausted; `resumeWrite()` drains on ACK |

### HTTP/3 Server Push, GOAWAY, Error Handling

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Server push (PUSH_PROMISE) | 4.6 | Not implemented | `H3Stream.endPushPromise()` returns false |
| GOAWAY reception (from client) | 5.2 | Compliant | Records the ID, rejects a later GOAWAY with a greater identifier (`H3_ID_ERROR`), rejects new streams beyond the announced ID, sends a server GOAWAY in response |
| GOAWAY sending (graceful shutdown) | 5.2 | Compliant | `Http3ServerHandler.close()` sends GOAWAY with highest client-initiated stream ID before resetting streams |
| Stream reset handling | 8 | Compliant | `onReset()` ends span and cleans up stream |
| Request cancellation | 8 | Compliant | `H3Stream.cancel()` resets stream |
| HTTP/3 error codes | 8.1 | Compliant | `H3ErrorCode` constants; unpermitted push frames and premature control/QPACK closure use the RFC 9114 codes |
| Premature closure of control/QPACK streams | 6.2.1 / RFC 9204 4.2 | Compliant | `H3ControlStream.disconnected()`/`error()` close with `H3_CLOSED_CRITICAL_STREAM`; unknown/GREASE uni streams are ignored |

### HTTP/3 Server Extended Features

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| WebSocket over HTTP/3 | RFC 9220 | Implemented | Extended CONNECT with `:protocol = "websocket"`, `SETTINGS_ENABLE_CONNECT_PROTOCOL = 1`, `H3Stream.upgradeToWebSocket()` bridges to `WebSocketConnection`, `WebSocketRequestHandler` for application-level integration |
| 103 Early Hints (RFC 8297) | RFC 9114 s4 | Implemented | `H3Stream.endHeaders()` after a 1xx `status()` sends 1xx HEADERS; state tracked by `responseStarted`; `flushHeaders()` sends the final response after 1xx |
| Extensible priorities (server) | RFC 9218 4 | Compliant | `Priority` header passed through to handler in request headers |
| QUIC transport parameter tuning | RFC 9000 18 | Compliant | `Http3Listener` exposes `setQuicMax*()` setters that delegate to `QuicTransportFactory` |
| Authentication | RFC 9110 11 | Compliant | `H3Stream.onHeaders()` checks Authorization header via `HttpAuthenticationProvider` |
| Telemetry / tracing | - | Compliant | `H3Stream.initTelemetrySpan()` / `endTelemetrySpan()` with OpenTelemetry attributes |
| HTTP Datagrams | RFC 9297 | Compliant | `SETTINGS_H3_DATAGRAM=1`; quarter-stream-ID demux of QUIC DATAGRAM; Capsule Protocol (`DATAGRAM` capsule + `Capsule-Protocol`) on H1/H2/H3 data streams |

---

## HTTP/3 Client - RFC 9114

### HTTP/3 Client Connection Setup - RFC 9114 section 3

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| ALPN "h3" negotiation | 3.1 | Compliant | `HttpClient.connectH3()` sets ALPN "h3" on `QuicTransportFactory` |
| TLS 1.3 mandatory | 3 | Compliant | QUIC mandates TLS 1.3 via the in-tree engine |
| SETTINGS frame exchange | 7.2.4 | Compliant | SETTINGS is required first and only-once on the control stream (`H3_MISSING_SETTINGS` / `H3_FRAME_UNEXPECTED`); unknown identifiers ignored |
| SETTINGS_MAX_FIELD_SECTION_SIZE | 4.2.2 / 7.2.4.1 | Compliant | Advertised as 8192; inbound response HEADERS over the ceiling abort the stream with `H3_EXCESSIVE_LOAD`; outbound request HEADERS honour the peer's advertised value |
| SETTINGS_H3_DATAGRAM | RFC 9297 2.1.1 | Compliant | Always advertised as 1; same SETTINGS validation as the server |
| QPACK dynamic table capacity | RFC 9204 3.2.3 | Compliant | `DEFAULT_QPACK_MAX_TABLE_CAPACITY = 4096` in `H3ControlStream` |
| Alt-Svc discovery | 3.1 | Compliant | `HttpClient.altSvcReceived()` parses `h3="host:port"` and initiates QUIC connection |

### HTTP/3 Client Request Sending - RFC 9114 section 4

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Request pseudo-headers (:method, :scheme, :authority, :path) | 4.3.1 | Compliant | `H3Request.buildHeaders()` emits all four pseudo-headers in order |
| HEADERS frame sent on new stream | 4.1 | Compliant | `Http3ClientHandler.sendRequest()` |
| DATA frames for request body | 4.1 | Compliant | `sendRequestBody()` via `H3Stream.sendBody()`; buffers in `PendingWrite` when send window is exhausted and drains in `resumePendingWrites()` |
| FIN to complete request | 4.1 | Compliant | `H3Request.endMessage()` sends the last body piece (or an empty buffer) with fin=true, after any trailer HEADERS |
| GOAWAY rejection of new requests | 5.2 | Compliant | `sendRequest()` returns -1 with IOException when goaway is set |
| Priority (RFC 9218) | RFC 9218 4, 5, 7, 10 | Compliant | `Priority` header and `PRIORITY_UPDATE` frames; HTTP/2 advertises `SETTINGS_NO_RFC7540_PRIORITIES`; response DATA scheduled by urgency with non-incremental serialisation |

### HTTP/3 Client Response Parsing - RFC 9114 section 4

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| :status pseudo-header extraction | 4.3.2 | Compliant | `H3ClientStream.extractStatus()` extracts :status; returns -1 if absent |
| :status mandatory validation | 4.3.2 | Compliant | Missing :status causes stream failure with IOException (malformed response) |
| Informational responses (1xx) | 4.1 | Compliant | 1xx HEADERS dispatch headers to handler, return to OPEN for final response |
| Response headers dispatched | 4.1 | Compliant | `H3ClientStream.onHeaders()` dispatches non-pseudo headers to handler |
| Response body data | 4.1 | Compliant | `H3ClientStream.onData()` dispatches body content to handler |
| Response completion (FIN) | 4.1 | Compliant | `H3ClientStream.onFinished()` calls `responseHandler.endMessage()` |
| Stream reset handling | 8 | Compliant | `H3ClientStream.onReset()` calls `handler.failed()` with IOException |

### HTTP/3 Client GOAWAY and Connection Management

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| GOAWAY reception | 5.2 | Compliant | Validates client-initiated bidi stream ID and monotonicity (`H3_ID_ERROR`); fails unprocessed streams (ID > last) with retryable IOException |
| Connection readiness callback | 3 | Compliant | `Http3ClientHandler.onConnectionReady()` fires readyCallback then polls |
| Resource cleanup | - | Compliant | `close()` resets all streams and closes the QUIC connection |

---

## QUIC Transport - RFC 9000

The QUIC transport layer is pure Java (`org.bluezoo.gumdrop.quic`): packet
protection, loss detection, congestion control, and stream management are
implemented in Java, with TLS 1.3 integrated via the in-tree engine
(`QuicTlsClientEngine`/`QuicTlsServerEngine`).

### QUIC Connection Management - RFC 9000

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Connection ID generation (up to 20 bytes) | 5.1 | Compliant | `QuicEngine.generateConnectionId()` with SecureRandom |
| Version negotiation | 6.1, 6.2, 17.2.1 | Compliant | Server answers an unsupported-version datagram of at least 1200 bytes with a Version Negotiation packet advertising every configured version (`QuicEngine.sendVersionNegotiation`, `VersionNegotiationPacket`); smaller datagrams and Version Negotiation packets are dropped without reply; responses are capped at 100 per second. Client ignores a Version Negotiation packet that does not echo both connection IDs, lists the version in use, or arrives after any other server packet; otherwise it restarts in the first configured version the server also offers (`QuicConnection.restartWithVersion`), or abandons the attempt with `QuicVersionNegotiationException` when there is none (`QuicConnection.handleVersionNegotiation`) |
| QUIC v1 support | 15 | Compliant | QUIC version 1 (RFC 9000) |
| QUIC v2 support | RFC 9369 | Compliant | Client and server speak version 2 (`0x6b3343cf`): Initial salt, `quicv2` HKDF labels, long-header type bits and Retry Integrity Tag key/nonce come from `QuicVersion`; verified against the RFC 9369 Appendix A vectors. A Retry is sent in, and accepted only in, the original version. 0-RTT stays in the original version. Session tickets are bound to the version that issued them (client cache entry, server `acceptsTicketFrom` check). `QuicTransportFactory.setVersions` selects the versions and their preference (default `1,2`). The Retry token does not encode the version (a MAY in section 4.1) |
| Compatible version negotiation | RFC 9368 | Compliant | `version_information` transport parameter (0x11) is sent, parsed and validated by both roles (`TransportParameters`, `QuicConnection.processPeerVersionInformation`). A client opens in its oldest configured version and lists the compatible ones; the server picks its own most preferred version among those the client offers (the client's order is advisory, section 2.3) and switches the connection, re-deriving Initial keys and keeping the original version's Initial receive keys until a Handshake packet arrives. A client acting on Version Negotiation starts a new attempt with a fresh ClientHello (`QuicEngine.restartClientAttempt`) and validates the server's Available Versions against forged Version Negotiation. Errors use VERSION_NEGOTIATION_ERROR (0x11) and TRANSPORT_PARAMETER_ERROR. A Version Negotiation packet is not acted on if 0-RTT data was already queued on the attempt |
| Handshake (server accepts) | 7 | Compliant | `QuicEngine` constructs `QuicTlsServerEngine` + `QuicConnection` per Initial |
| Handshake (client initiates) | 7 | Compliant | `QuicEngine.connectTo()` sends Initial packet |
| Retry-based address validation | 8.1.2 | Compliant | `QuicEngine.sendRetry`; `Http3Listener` / `DoQListener` enable Retry by default; `require-retry=false` opts into the permissive (no-Retry) mode for trusted networks |
| HANDSHAKE_DONE confirmation | 7.3 | Compliant | `QuicConnection.checkEstablished()` detects established state |
| TLS 1.3 via in-tree engine | RFC 9001 | Compliant | `HandshakeEngine` integrated via `QuicTlsClientEngine`/`QuicTlsServerEngine` |
| Key update | RFC 9001 §6 | Compliant | `QuicConnection.requestKeyUpdate` initiates once the handshake is confirmed and the previous update is acknowledged; a peer's update is followed on the first packet of the new phase; next-phase keys are kept ready and previous-phase keys for 3 PTO (reordered packets); header protection keys are not updated; `quic ku` / `quicv2 ku` labels |
| Preferred address | RFC 9000 §9.6 | Compliant | Server: `QuicTransportFactory.setPreferredAddress` advertises `preferred_address` (connection ID sequence 1 and its reset token) and listens on the preferred ports; client: migrates there after handshake confirmation from a new socket, validating the path first and retiring the previous connection ID (`setMigrateToPreferredAddress` to opt out) |
| Path identification | RFC 9000 §9 | Compliant | A path is the local socket plus the peer address (`QuicConnection.PathKey`); PATH_CHALLENGE/PATH_RESPONSE are sent on the socket the peer's packet arrived at, and a validated path becomes the connection's send path |
| Idle timeout | 10.1 | Compliant | `QuicConnection` idle timeout handling |
| Immediate close (CONNECTION_CLOSE) | 10.2 | Compliant | `QuicConnection.close()` sends CONNECTION_CLOSE with H3_NO_ERROR (0x100) or NO_ERROR (0x0) and flushes |

### QUIC Stream Management - RFC 9000 section 2

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Bidirectional streams | 2.1 | Compliant | Client-initiated bidi streams (IDs 0, 4, 8, ...) |
| Unidirectional streams | 2.1 | Compliant | Used by HTTP/3 for control and QPACK streams |
| Stream ID assignment | 2.1 | Compliant | `findNextStreamId()` uses even IDs for client-initiated |
| Flow control | 4 | Compliant | `QuicConnection` connection and stream-level flow control |
| Stream accept handler | - | Compliant | `QuicConnection.acceptStream()` for server-side new streams |

### QUIC Transport Parameters - RFC 9000 section 18

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| max_idle_timeout | 18.2 | Compliant | `DEFAULT_MAX_IDLE_TIMEOUT = 30000` ms |
| initial_max_data | 18.2 | Compliant | `DEFAULT_MAX_DATA = 10_000_000` |
| initial_max_stream_data_bidi_local | 18.2 | Compliant | `DEFAULT_MAX_STREAM_DATA = 1_000_000` |
| initial_max_stream_data_bidi_remote | 18.2 | Compliant | `DEFAULT_MAX_STREAM_DATA = 1_000_000` |
| initial_max_stream_data_uni | 18.2 | Compliant | `DEFAULT_MAX_STREAM_DATA = 1_000_000` |
| initial_max_streams_bidi | 18.2 | Compliant | `DEFAULT_MAX_STREAMS_BIDI = 100` |
| initial_max_streams_uni | 18.2 | Compliant | `DEFAULT_MAX_STREAMS_UNI = 100` |
| Congestion control algorithm | - | Compliant | CUBIC (RFC 9438: beta 0.7, cubic window function with the Reno-friendly region and fast convergence), the default, or NewReno (RFC 9002 section 7), chosen per factory with `setCongestionControl()` |
| Slow start exit | RFC 9406 | Compliant | HyStart++: conservative slow start on a sustained RTT rise of an eighth (4 to 16 ms) over eight or more samples, exit after five conservative rounds, resume on a fall back; no per-ACK growth limit since sends are paced |
| Pacing | RFC 9002 7.7 | Compliant | Stream data paced at 1.25 windows per RTT (2 in slow start), bursts capped at the initial window or one millisecond of credit; ACKs, probes and close unpaced |
| Receive window tuning | 4.2 | Compliant | Window doubles, up to a configurable ceiling, when half of it is filled within two round trips |

### QUIC Unreliable Datagrams - RFC 9221

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| DATAGRAM frame types 0x30/0x31 | 4 | Compliant | `QuicFrameParser`/`QuicFrameWriter`; production sends 0x31 (Length present) so DATAGRAM can share a packet |
| `max_datagram_frame_size` transport parameter (0x20) | 3 | Compliant | Advertised by default (`QuicTransportFactory.setMaxDatagramFrameSize`); 0/absent means DATAGRAM is not supported |
| Do not send DATAGRAM if peer omitted the parameter or sent 0 | 3 | Compliant | `QuicConnection.sendDatagram` returns false; queued payloads dropped when the peer's parameters arrive |
| DATAGRAM only in 1-RTT packets | 5 | Compliant | Receipt in Initial/Handshake/0-RTT is `PROTOCOL_VIOLATION` |
| Receipt without advertising support → PROTOCOL_VIOLATION | 4 | Compliant | Same if the received frame exceeds the advertised max |
| Ack-eliciting, congestion-controlled, not retransmitted | 5 | Compliant | Packed into 1-RTT packets; lost DATAGRAMs are not requeued |
| Application API | - | Compliant | `Endpoint.sendDatagram` / `QuicConnection.sendDatagram`; `ProtocolHandler.datagramReceived` via `QuicConnection.setDatagramHandler` |

### QUIC ACK Frequency - draft-ietf-quic-ack-frequency-14

The draft is not an RFC. Codepoints are kept in `AckFrequencyDraft`. The sender side is on by default and switchable with `QuicTransportFactory.setAckFrequencyEnabled`; it never affects what this endpoint accepts.

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Delayed ACKs without the extension | RFC 9000 13.2.1 | Compliant | Initial/Handshake at once; application data after two ack-eliciting packets, on `max_ack_delay` expiry, or at once for a reordered packet |
| `min_ack_delay` transport parameter (0xff04de1b) | 3 | Compliant | Advertised (1 ms); peer value above its `max_ack_delay` is `TRANSPORT_PARAMETER_ERROR`; not stored with the session ticket |
| `ACK_FREQUENCY` frame (0xaf) | 4 | Compliant | Thresholds and delay applied; stale sequence numbers ignored; Requested Max Ack Delay below `min_ack_delay` or 2^14 ms or more, or a frame outside 1-RTT, is `PROTOCOL_VIOLATION` |
| Reordering Threshold | 4 | Partial | 0 disables the reordering ACK; N acknowledges a packet N or more below the largest or a new gap of N or more; the ECN CE rule has nothing to act on because the UDP path does not expose the codepoint |
| `IMMEDIATE_ACK` frame (0x1f) | 5 | Compliant | ACK on the next flush; 1-RTT only |
| Send `ACK_FREQUENCY` | 6 | Compliant | Only to a peer that advertised `min_ack_delay`, once the handshake is confirmed and an RTT sample exists: Requested Max Ack Delay no more than the smoothed RTT (capped at 25 ms) and no less than the peer's `min_ack_delay`, threshold a quarter of the congestion window in packets, Reordering Threshold 1. Sent again after a migration, and with a new sequence number when the frame is lost |
| Send `IMMEDIATE_ACK` | 6 | Compliant | In Probe Timeout packets, and in any 1-RTT packet sent when no ACK has arrived for more than a smoothed RTT while ack-eliciting data is in flight (once per silence) |
| Recovery follows the requested delay | 6 | Compliant | Until the latest frame is acknowledged the larger of the old and new value is used for the Probe Timeout and the RTT ACK Delay clamp, then the requested value; the delay term is left out of the Probe Timeout while more packets than the threshold are in flight. Reordering Threshold 0 is never requested, so the rule that it needs a Probe Timeout above the peer's `max_ack_delay` has nothing to act on |

### HTTP Datagrams and Capsule Protocol - RFC 9297

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| `SETTINGS_H3_DATAGRAM` (0x33) | 2.1.1 / 4 | Compliant | Always advertised as 1 (client and server) so the setting does not stick out; value > 1 is `H3_SETTINGS_ERROR` |
| Require QUIC DATAGRAM support | 2.1.1 | Compliant | `SETTINGS_H3_DATAGRAM=1` without peer `max_datagram_frame_size > 0` is `H3_SETTINGS_ERROR` |
| HTTP/3 Datagram format | 2.1 | Compliant | QUIC DATAGRAM payload is Quarter Stream ID varint + HTTP Datagram payload (`H3Datagram`); stream ID must be client-initiated bidi (0 mod 4) |
| Demultiplex by stream ID | 2.1 | Compliant | `Http3ServerHandler` / `Http3ClientHandler` `setDatagramHandler`; unknown stream ID is dropped; a known stream whose handler does not `wantsDatagrams()` is reset with `H3_DATAGRAM_ERROR` |
| Datagrams before SETTINGS | 2.1.1 | Compliant | HTTP Datagram received before `SETTINGS_H3_DATAGRAM=1` closes the connection with `H3_DATAGRAM_ERROR` |
| Capsule Protocol | 3 | Compliant | `Capsule-Protocol: ?1` (`?1` / `1` / `true`) parses DATA as capsules; `DATAGRAM` capsule type 0x00; other types via `capsuleReceived`; truncated capsule on FIN is a stream error |
| Send path | 2.1 / 3.5 | Compliant | HTTP/3 uses QUIC DATAGRAM when the peer advertised SETTINGS; otherwise a DATAGRAM capsule if capsule mode is on. HTTP/1.1 and HTTP/2 send capsules only |

## IMAP Server - RFC 9051

### Connection and State Model

| Requirement | RFC 9051 Section | Status | Notes |
|-------------|---------|--------|-------|
| Server greeting (OK/PREAUTH/BYE) | 7.1 | Compliant | `sendGreeting()` sends OK with CAPABILITY |
| State machine (NOT_AUTHENTICATED → AUTHENTICATED → SELECTED → LOGOUT) | 3 | Compliant | `dispatchCommand()` routes by `ImapState` |
| Tag validation | 2.2.1 | Compliant | `isValidTag()` checks ASTRING-CHAR excluding `+` |
| Command-tag matching in responses | 7.1 | Compliant | `sendTaggedOk/No/Bad()` echo the command tag |

### Any-State Commands

| Requirement | RFC 9051 Section | Status | Notes |
|-------------|---------|--------|-------|
| CAPABILITY | 6.1.1 | Compliant | `handleCapability()`, capability string built in `ImapListener.getCapabilities()` |
| NOOP | 6.1.2 | Compliant | `handleNoop()`, sends mailbox updates if selected |
| LOGOUT | 6.1.3 | Compliant | `handleLogout()`, sends BYE then OK |

### Not-Authenticated Commands

| Requirement | RFC 9051 Section | Status | Notes |
|-------------|---------|--------|-------|
| STARTTLS | 6.2.1 | Compliant | `handleStartTLS()`, checks already-TLS and availability |
| AUTHENTICATE (SASL) | 6.2.2 | Compliant | `handleAuthenticate()`, dispatches to per-mechanism handlers |
| SASL initial response (inline) | RFC 4959 | Compliant | Parsed in `handleAuthenticate()` when `args` contains a space |
| LOGIN | 6.2.3 | Compliant | `handleLogin()`, PRIVACYREQUIRED on cleartext |
| LOGINDISABLED capability | 6.2.3 | Compliant | Advertised when `!secure && !allowPlaintextLogin` |
| SASL PLAIN | RFC 4616 | Compliant | `handleAuthPLAIN()` |
| SASL LOGIN | draft-murchison | Compliant | `handleAuthLOGIN()` |
| SASL SCRAM-SHA-* | RFC 5802 | Compliant | `handleAuthSCRAM()` |
| SASL OAUTHBEARER | RFC 7628 | Compliant | `handleAuthOAUTHBEARER()` |
| SASL GSSAPI | RFC 4752 | Compliant | `handleAuthGSSAPI()` - §3.1 token exchange, §3.1 security layer (no-layer only), §3.2 service name, §3.3 mutual auth |
| SASL EXTERNAL | RFC 4422 App A | Compliant | `handleAuthEXTERNAL()`, TLS client cert |

### Authenticated Commands

| Requirement | RFC 9051 Section | Status | Notes |
|-------------|---------|--------|-------|
| SELECT | 6.3.1 | Compliant | `handleSelect()`, sends EXISTS/RECENT/FLAGS/UIDVALIDITY/UIDNEXT |
| EXAMINE | 6.3.2 | Compliant | `handleSelect(readOnly=true)` |
| CREATE | 6.3.3 | Compliant | `handleCreate()` |
| DELETE | 6.3.4 | Compliant | `handleDelete()` |
| RENAME | 6.3.5 | Compliant | `handleRename()` |
| SUBSCRIBE | 6.3.6 | Compliant | `handleSubscribe()` |
| UNSUBSCRIBE | 6.3.7 | Compliant | `handleUnsubscribe()` |
| LIST | 6.3.8 | Compliant | `handleList()`, includes mailbox attributes |
| LSUB (deprecated) | 6.3.9 | Compliant | `handleLsub()`, backward compatibility |
| NAMESPACE | RFC 2342 | Compliant | `handleNamespace()`, gated by `enableNAMESPACE` |
| STATUS | 6.3.11 | Compliant | `handleStatus()`, parses all StatusItem values |
| APPEND | 6.3.12 | Compliant | `handleAppend()` - `parseInternalDate()` parses IMAP date-time format `dd-Mon-yyyy HH:mm:ss ±hhmm` |
| IDLE | RFC 2177 | Compliant | `handleIdle()` - periodic timer polls mailbox and pushes untagged EXISTS/EXPUNGE during IDLE |
| GETQUOTA | RFC 9208 §3.1 | Compliant | `handleGetQuota()`, gated by `enableQUOTA` |
| GETQUOTAROOT | RFC 9208 §3.2 | Compliant | `handleGetQuotaRoot()` |
| SETQUOTA | RFC 9208 §3.3 | Compliant | `handleSetQuota()` |

### Selected Commands

| Requirement | RFC 9051 Section | Status | Notes |
|-------------|---------|--------|-------|
| CLOSE | 6.4.1 | Compliant | `handleClose()`, implicit expunge |
| UNSELECT | 6.4.2 | Compliant | `handleUnselect()`, no expunge |
| EXPUNGE | 6.4.3 | Compliant | `handleExpunge()`, sends per-message EXPUNGE |
| SEARCH | 6.4.4 | Compliant | `handleSearch()` + `SearchParser` |
| FETCH | 6.4.5 | Compliant | `handleFetch()`, supports FLAGS/ENVELOPE/BODY/RFC822 etc. |
| STORE | 6.4.6 | Compliant | `handleStore()`, supports FLAGS/+FLAGS/-FLAGS with .SILENT |
| COPY | 6.4.7 | Compliant | `handleCopy()` |
| MOVE | RFC 6851 | Compliant | `handleMove()`, gated by `enableMOVE` |
| UID prefix | 6.4.9 | Compliant | `handleUid()`, routes FETCH/SEARCH/STORE/COPY/MOVE/EXPUNGE |

### Server Responses

| Requirement | RFC 9051 Section | Status | Notes |
|-------------|---------|--------|-------|
| Untagged responses (* ...) | 7.1 | Compliant | `sendUntagged()` |
| Tagged OK/NO/BAD | 7.1 | Compliant | `sendTaggedOk/No/Bad()` |
| Continuation (+ ...) | 7.5 | Compliant | `sendContinuation()` |
| EXISTS / EXPUNGE unsolicited | 7.3.1 / 7.5 | Compliant | `sendMailboxUpdates()` compares UID snapshots to detect expunged messages and sends EXPUNGE before EXISTS |
| Response codes ([CAPABILITY], [TRYCREATE], etc.) | 7.1.1 | Compliant | Used in login, append, select responses |

### Extension Capabilities

| Capability | RFC | Status | Notes |
|-------------|---------|--------|-------|
| IMAP4rev2 | RFC 9051 | Compliant | Always advertised |
| IDLE | RFC 2177 | Compliant | `handleIdle()` - periodic timer polls mailbox and pushes untagged EXISTS/EXPUNGE during IDLE |
| NAMESPACE | RFC 2342 | Compliant | Personal, shared, and other-users namespaces |
| MOVE | RFC 6851 | Compliant | Atomic move with EXPUNGE |
| QUOTA | RFC 9208 | Compliant | GETQUOTA/GETQUOTAROOT/SETQUOTA |
| UNSELECT | RFC 9051 §6.4.2 | Compliant | Always advertised |
| UIDPLUS | RFC 4315 | Compliant | Always advertised |
| CHILDREN | RFC 3348 | Compliant | Always advertised |
| LIST-EXTENDED | RFC 5258 | Compliant | Always advertised |
| LIST-STATUS | RFC 5819 | Compliant | Always advertised |
| LITERAL- | RFC 7888 | Compliant | `LITERAL-` advertised; non-sync literals ({N+}) up to 4096 bytes accepted in all commands; `processLine()` buffers partial commands and consumes literal data; APPEND uses its own specialized binary path |
| ID | RFC 2971 | Compliant | `handleId()`, configurable server fields via `serverIdFields()` |
| CONDSTORE/QRESYNC | RFC 7162 | Implemented | Per-message MODSEQ via `Mailbox`, ENABLE CONDSTORE/QRESYNC, HIGHESTMODSEQ in SELECT, MODSEQ in FETCH/SEARCH/STORE (UNCHANGEDSINCE), VANISHED (EARLIER) on QRESYNC SELECT, session-wide VANISHED instead of EXPUNGE |
| STATUS=SIZE | RFC 8438 | Compliant | Advertised; STATUS returns SIZE from `Mailbox.getMailboxSize()` |
| COMPRESS=DEFLATE | RFC 4978 | Compliant | Advertised when authenticated; `COMPRESS DEFLATE` enables `ImapDeflateLayer` on send/receive |
| UTF8=ACCEPT | RFC 6855 | Compliant | Advertised when authenticated; `ENABLE UTF8=ACCEPT` switches command/response wire encoding to UTF-8 |
| SORT | RFC 5256 | Compliant | Advertised when authenticated; `SORT` / `UID SORT` with mandatory charset (US-ASCII, UTF-8), untagged `SORT` |
| THREAD | RFC 5256 | Compliant | `THREAD=ORDEREDSUBJECT`, `THREAD=REFERENCES`; `THREAD` / `UID THREAD`, untagged `THREAD` |
| I18NLEVEL=1 | RFC 5255 | Compliant | Advertised with SORT; string sort keys use `i;unicode-casemap` |

## IMAP Client - RFC 9051

### Connection Setup

| Requirement | RFC | Status | Notes |
|-------------|---------|--------|-------|
| Plaintext (port 143) | RFC 9051 | Compliant | `ImapClient` with default port |
| Implicit TLS (IMAPS, port 993) | RFC 8314 §3.3 | Compliant | `setSecure(true)` |
| STARTTLS upgrade | RFC 9051 §6.2.1 | Compliant | `starttls()` sends STARTTLS, handler upgrades |
| Server greeting parsing (OK/PREAUTH/BYE) | RFC 9051 §7.1 | Compliant | `dispatchGreeting()` |
| CAPABILITY from greeting | RFC 9051 §6.1.1 | Compliant | Parsed from OK [CAPABILITY ...] response code |
| COMPRESS=DEFLATE | RFC 4978 | Compliant | `compress()` sends COMPRESS DEFLATE; `ImapDeflateLayer` on send/receive after OK |
| UTF8=ACCEPT | RFC 6855 | Compliant | `enable(new String[]{"UTF8=ACCEPT"}, …)`; UTF-8 command encoding after ENABLED |
| SORT | RFC 5256 | Compliant | `sort()` / `uidSort()`; untagged `SORT` parsed like SEARCH |
| THREAD | RFC 5256 | Compliant | `thread()` / `uidThread()`; untagged `THREAD` body delivered to `ThreadReplyHandler` |

### Authentication

| Requirement | RFC | Status | Notes |
|-------------|---------|--------|-------|
| LOGIN command | RFC 9051 §6.2.3 | Compliant | `login()` |
| AUTHENTICATE with SASL | RFC 9051 §6.2.2 | Compliant | `authenticate()` |
| SASL initial response | RFC 4959 | Compliant | Sent inline in `authenticate()` |
| SASL challenge/response exchange | RFC 4422 | Compliant | `respond()` in ClientAuthExchange |
| SASL abort (*) | RFC 9051 §6.2.2 | Compliant | `abort()` sends `*` line |
| SASL OAUTHBEARER (client) | RFC 7628 | Compliant | `SaslUtils.createClient("OAUTHBEARER", account, token, host)`; `authenticateWithAccessToken()` sends the GS2 initial response and acknowledges an error challenge with `%x01` (§3.2.3) |
| SASL XOAUTH2 (client, Gmail) | Google XOAUTH2 | Compliant | `user=<account>^Aauth=Bearer <token>^A^A`; mechanism chosen from `AUTH=` capabilities (XOAUTH2 preferred over OAUTHBEARER) or given explicitly |

### Mailbox Operations

| Requirement | RFC 9051 Section | Status | Notes |
|-------------|---------|--------|-------|
| SELECT | 6.3.1 | Compliant | `select()`, populates `MailboxInfo` |
| EXAMINE | 6.3.2 | Compliant | `examine()` |
| CREATE | 6.3.3 | Compliant | `create()` |
| DELETE | 6.3.4 | Compliant | `delete()` |
| RENAME | 6.3.5 | Compliant | `rename()` |
| SUBSCRIBE | 6.3.6 | Compliant | `subscribe()` |
| UNSUBSCRIBE | 6.3.7 | Compliant | `unsubscribe()` |
| LIST | 6.3.8 | Compliant | `list()` |
| LSUB (deprecated) | 6.3.9 | Compliant | `lsub()` |
| STATUS | 6.3.11 | Compliant | `status()` |
| NAMESPACE | RFC 2342 | Compliant | `namespace()` |
| APPEND | 6.3.12 | Compliant | `append()` with literal streaming |

### Message Operations

| Requirement | RFC 9051 Section | Status | Notes |
|-------------|---------|--------|-------|
| CLOSE | 6.4.1 | Compliant | `close()` |
| UNSELECT | 6.4.2 | Compliant | `unselect()` |
| EXPUNGE | 6.4.3 | Compliant | `expunge()` |
| SEARCH / UID SEARCH | 6.4.4 | Compliant | `search()`, `uidSearch()` |
| FETCH / UID FETCH | 6.4.5 | Compliant | `fetch()`, `uidFetch()`, literal streaming via `LiteralTracker` |
| STORE / UID STORE | 6.4.6 | Compliant | `store()`, `uidStore()` |
| COPY / UID COPY | 6.4.7 | Compliant | `copy()`, `uidCopy()` |
| MOVE / UID MOVE | RFC 6851 | Compliant | `move()`, `uidMove()` |
| NOOP | 6.1.2 | Compliant | `noop()` |
| LOGOUT | 6.1.3 | Compliant | `logout()` |
| IDLE | RFC 2177 | Compliant | `idle()`, DONE to exit |
| GETQUOTA | RFC 9208 §3.1 | Compliant | `getQuota()`, `ServerQuotaReplyHandler` callbacks |
| GETQUOTAROOT | RFC 9208 §3.2 | Compliant | `getQuotaRoot()`, `ServerQuotaReplyHandler` callbacks |

### Response Parsing

| Requirement | RFC 9051 Section | Status | Notes |
|-------------|---------|--------|-------|
| Tagged responses (OK/NO/BAD) | 7.1 | Compliant | `ImapResponse.parse()` |
| Untagged responses (* ...) | 7.2–7.5 | Compliant | `dispatchUntagged()` |
| Continuation requests (+ ...) | 7.5 | Compliant | `dispatchContinuation()` |
| Literal data ({count}CRLF data) | 4.3 | Compliant | `LiteralTracker` byte-counting |
| Response codes ([CAPABILITY], [UIDVALIDITY], etc.) | 7.1.1 | Compliant | Parsed in `dispatchGreeting()` / `dispatchUntaggedStatus()` |
| Unsolicited EXISTS/EXPUNGE/FETCH | 7.3–7.4 | Compliant | `MailboxEventListener` delivery |

---

## POP3 Server - RFC 1939

### Connection and State Model

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| Three-state model (AUTHORIZATION, TRANSACTION, UPDATE) | 1939 §3 | Compliant | `Pop3State` enum, `handleCommand()` dispatch |
| Server greeting (+OK) | 1939 §4 | Compliant | `sendGreeting()` |
| 512-octet maximum command length | 1939 §4 | Compliant | `MAX_LINE_LENGTH = 512` enforced by LineParser |
| Auto-logout inactivity timer (≥10 min recommended) | 1939 §3 | Compliant | `transactionTimeoutMs` (default 10 min) |
| +OK / -ERR status indicators | 1939 §3 | Compliant | `sendOK()` / `sendERR()` |
| Multi-line response termination (CRLF.CRLF) | 1939 §3 | Compliant | `MessageContentWriter` sends terminating "." |
| Dot-stuffing for lines beginning with "." | 1939 §3 | Compliant | `MessageContentWriter` byte-stuffing in sync/async paths |

### AUTHORIZATION Commands

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| USER command | 1939 §7 | Compliant | `handleUSER()` - stores username |
| PASS command (requires prior USER) | 1939 §7 | Compliant | `handlePASS()` - enforces USER→PASS sequence |
| AUTH (SASL authentication) | 5034 §4 | Compliant | `handleAUTH()` - dispatches to mechanism handlers |
| AUTH initial response in same command | 5034 §4 | Compliant | Parsed from space-separated argument |
| AUTH cancellation with "*" | 5034 §4 | Compliant | `handleAuthContinuation()` checks for "*" |
| STLS (STARTTLS upgrade) | 2595 §4 | Compliant | `handleSTLS()` - rejects if already secure |
| UTF8 command | 6816 §2 | Compliant | `handleUTF8()` - configurable via `enableUTF8` |

### SASL Mechanisms

| Mechanism | RFC | Status | Notes |
|---|---|---|---|
| PLAIN | 4616 | Compliant | `handleAuthPLAIN()` |
| LOGIN | draft-murchison-sasl-login | Compliant | `handleAuthLOGIN()` |
| SCRAM-SHA-256 | 5802/7677 | Compliant | `handleAuthSCRAM()` |
| OAUTHBEARER | 7628 | Compliant | `handleAuthOAUTHBEARER()` |
| GSSAPI | 4752 | Compliant | `handleAuthGSSAPI()` - §3.1 token exchange + security layer, §3.2 service name |
| EXTERNAL | 4422 App A | Compliant | `handleAuthEXTERNAL()` - TLS client cert |

### TRANSACTION Commands

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| STAT (message count + total size) | 1939 §5 | Compliant | `handleSTAT()` |
| LIST (all messages or single) | 1939 §5 | Compliant | `handleLIST()` - multi-line or single-line |
| RETR (retrieve message) | 1939 §5 | Compliant | `handleRETR()` - chunked async write with dot-stuffing |
| DELE (mark for deletion) | 1939 §5 | Compliant | `handleDELE()` - checks already-deleted |
| NOOP | 1939 §5 | Compliant | `handleNOOP()` |
| RSET (undelete all) | 1939 §5 | Compliant | `handleRSET()` |
| TOP (headers + n lines of body) | 1939 §7 | Compliant | `handleTOP()` - optional command |
| UIDL (unique-id listing) | 1939 §7 | Compliant | `handleUIDL()` - optional command |

### UPDATE State

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| QUIT in TRANSACTION → UPDATE | 1939 §6 | Compliant | `handleQUIT()` closes mailbox with commit |
| QUIT in AUTHORIZATION → close | 1939 §5 | Compliant | `handleQUIT()` closes connection |
| Deleted messages removed during UPDATE | 1939 §6 | Compliant | `mailbox.close(true)` commits deletions |

### Extensions (RFC 2449)

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| CAPA command | 2449 §5 | Compliant | `handleCAPA()` - multi-line capability listing |
| USER capability advertised | 2449 §6.3 | Compliant | Always advertised |
| UIDL capability advertised | 2449 §6.3 | Compliant | Always advertised |
| TOP capability advertised | 2449 §6.3 | Compliant | Always advertised |
| SASL capability with mechanism list | 2449 §6.3 | Compliant | Conditional on Realm configuration |
| STLS capability | 2449 §6.3 | Compliant | Conditional on TLS context and not already secure |
| UTF8 capability | 6816 §2 | Compliant | Conditional on `enableUTF8` |
| PIPELINING capability | 2449 §6.8 | Compliant | Conditional on `enablePipelining` |
| IMPLEMENTATION capability | 2449 §6.9 | Compliant | "gumdrop" |
| RESP-CODES capability | 2449 §8 | Compliant | `[AUTH]`, `[SYS/TEMP]`, `[SYS/PERM]` codes in -ERR replies |
| AUTH-RESP-CODE capability | 3206 | Compliant | `[AUTH]` code for authentication failures |
| EXPIRE capability | 2449 §6.5 | Compliant | Configurable via `expireDays()` (NEVER, 0+, or suppressed) |
| LOGIN-DELAY capability | 2449 §6.6 | Compliant | Computed from `loginDelayMs`, advertised in seconds |

### Security

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| Implicit TLS (POP3S, port 995) | 8314 §3.3 | Compliant | `Pop3Listener` secure mode |
| STLS before authentication | 2595 §4 | Compliant | STLS only in AUTHORIZATION state |
| SASL TLS-only mechanism gating | 5034 | Compliant | `mech.requiresTLS()` check in CAPA and AUTH |
| Login delay after failed auth | - | Compliant | `enforceLoginDelay()` with configurable delay |

---

## POP3 Client - RFC 1939

### Connection Setup

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| Parse server greeting (+OK / -ERR) | 1939 §4 | Compliant | `dispatchGreeting()` |
| Implicit TLS (POP3S, port 995) | 8314 §3.3 | Compliant | `Pop3Client.secure(true)` |
| STLS upgrade (STARTTLS) | 2595 §4 | Compliant | `stls()` → `endpoint.startTLS()` |

### Authentication

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| USER / PASS | 1939 §7 | Compliant | `user()` / `pass()` |
| AUTH (SASL) | 5034 §4 | Compliant | `auth()` with initial response support |
| SASL continuation (+ challenge) | 5034 §4 | Compliant | `respond()` / `abort()` |
| CAPA (capability discovery) | 2449 §5 | Compliant | `capa()` - parses multi-line response |

### Mailbox Operations

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| STAT | 1939 §5 | Compliant | `stat()` |
| LIST (all or single) | 1939 §5 | Compliant | `list()` / `list(msgNum)` |
| RETR (retrieve message) | 1939 §5 | Compliant | `retr()` - streaming via DotUnstuffer |
| DELE | 1939 §5 | Compliant | `dele()` |
| RSET | 1939 §5 | Compliant | `rset()` |
| TOP (headers + n lines) | 1939 §7 | Compliant | `top()` - streaming via DotUnstuffer |
| UIDL (all or single) | 1939 §7 | Compliant | `uidl()` / `uidl(msgNum)` |
| NOOP | 1939 §5 | Compliant | `noop()` |
| QUIT | 1939 §6 | Compliant | `quit()` |

### Response Parsing

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| +OK status indicator | 1939 §3 | Compliant | `Pop3Response.parse()` |
| -ERR status indicator | 1939 §3 | Compliant | `Pop3Response.parse()` |
| SASL continuation (+ ...) | 5034 §4 | Compliant | `Pop3Response.parse()` |
| Multi-line response termination | 1939 §3 | Compliant | `DotUnstuffer` state machine |
| Dot-unstuffing | 1939 §3 | Compliant | `DotUnstuffer` - handles cross-buffer splits |
| Streaming content delivery | - | Compliant | `RetrReplyHandler.handleMessageContent()` with backpressure |

---

## NNTP Server - RFC 3977

Reader mode only. Streaming of articles and the line-oriented command channel
follow the other mail protocols; see `NntpProtocolHandler`.

### Commands

| Requirement | RFC Section | Status | Notes |
|---|---|---|---|
| Greeting 200 / 201 | 3977 §5.1 | Compliant | 200 if posting is advertised, else 201 |
| CAPABILITIES | 3977 §5.2 | Compliant | VERSION 2 first; READER, LIST, OVER, HDR |
| MODE READER | 3977 §5.3 | Compliant | Always in reader mode |
| QUIT | 3977 §5.4 | Compliant | 205 |
| GROUP | 3977 §6.1.1 | Compliant | Count is the mailbox's message count (an estimate) |
| LISTGROUP | 3977 §6.1.2 | Compliant | Optional group and range; selects the group |
| LAST, NEXT | 3977 §6.1.3, §6.1.4 | Compliant | Skip articles marked deleted |
| ARTICLE, HEAD, BODY, STAT | 3977 §6.2 | Compliant | By number, message-id or current article |
| Article number 0 for a message-id | 3977 §6.2 | Compliant | Current article is not changed |
| POST | 3977 §6.3.1 | Compliant | Streamed to the newsgroups' asynchronous writers in constant memory (header block held, 64 KiB at most); refused (441) by a store without asynchronous append, such as mbox |
| IHAVE | 3977 §6.3.2 | Not implemented | Reader mode only |
| DATE | 3977 §7.1 | Compliant | UTC, yyyymmddhhmmss |
| HELP | 3977 §7.2 | Compliant | |
| NEWGROUPS | 3977 §7.3 | Partial | Mailboxes have no creation time, so no group is new |
| NEWNEWS | 3977 §7.4 | Not implemented | Optional |
| LIST ACTIVE | 3977 §7.6.3 | Compliant | Wildmat argument |
| LIST NEWSGROUPS | 3977 §7.6.6 | Partial | Descriptions are empty |
| LIST OVERVIEW.FMT | 3977 §8.4 | Compliant | |
| OVER | 3977 §8.3 | Compliant | Range, message-id or current article; XOVER accepted |
| HDR | 3977 §8.5 | Compliant | Any header field and `:bytes`; XHDR accepted |
| Command line at most 512 octets | 3977 §3.1 | Compliant | Longer lines are refused and discarded unbuffered |
| Multi-line responses dot-stuffed, ended by "." | 3977 §3.1.1 | Compliant | |
| Lines end in CRLF | 3977 §3.1.1 | Compliant | Article line endings are normalised |
| Wildmat | 3977 §4.2 | Compliant | `Wildmat` |
| Message-ID syntax | 3977 §3.6 | Compliant | 3 to 250 octets, angle brackets, no spaces |
| Overview fields unfolded, tab and line breaks replaced | 3977 §8.3.2 | Compliant | |
| STARTTLS | 4642 | Compliant | 382, then `startTLS()`; state is reset; 502 if already secure, 580 if unavailable |
| AUTHINFO USER/PASS | 4643 §2.3 | Compliant | 381, 281, 481, 482, 483 (encryption required), 480 when authentication is required |
| AUTHINFO SASL | 4643 §2.4 | Partial | PLAIN, LOGIN and EXTERNAL (secure connections only) and SCRAM-SHA-256; 383 challenges, `=` and `*`, 283 with final data, 504, 483 |
| Implicit TLS (NNTPS, port 563) | 8143 | Compliant | `NntpListener` secure mode |

## NNTP Client - RFC 3977

`NntpClient` and `NntpSession`: one command at a time, in the order issued.

| Feature | RFC | Status | Notes |
|---------|-----|--------|-------|
| Greeting 200 / 201 | 3977 §5.1 | Compliant | Other codes fail the connection |
| CAPABILITIES | 3977 §5.2 | Compliant | Read before and after STARTTLS; a server without it is tolerated |
| STARTTLS | 4642 | Compliant | `NEVER`, `IF_OFFERED` or `REQUIRED`; capabilities re-read afterwards |
| AUTHINFO USER/PASS | 4643 §2.3 | Compliant | 381 then 281, or 281 at once |
| AUTHINFO SASL | 4643 §2.4 | Partial | SCRAM-SHA-256, PLAIN, EXTERNAL, OAUTHBEARER and XOAUTH2 through `saslMechanism()`; no GSSAPI |
| GROUP, STAT | 3977 §6.1.1, §6.2.4 | Compliant | Typed results |
| ARTICLE, HEAD, BODY | 3977 §6.2 | Compliant | Dot-unstuffed, streamed in chunks |
| LIST ACTIVE | 3977 §7.6.3 | Compliant | One callback per newsgroup |
| OVER | 3977 §8.3 | Compliant | One callback per article; standard fields |
| POST | 3977 §6.3.1 | Compliant | Dot-stuffing and CRLF added by the client |
| Attachments as uuencoded blocks in the body | de facto (Usenet) | Supported | `articleWithAttachments()` decodes as the article arrives (a block cut short is reported as incomplete); `postWithAttachments()` encodes |
| Any other command | 3977 | Compliant | `command()`, with an optional multi-line block |
| Implicit TLS (NNTPS, port 563) | 8143 | Compliant | `NntpClient.secure(true)` |

## LDAP Client - RFC 4511

### Connection and Message Envelope

| Requirement | RFC | Status | Implementation |
|---|---|---|---|
| LDAPv3 protocol version | 4511 §4.2 | Compliant | `bind()` sends version=3 |
| BER encoding (ITU-T X.690) | 4511 §5.1 | Compliant | `BerEncoder` / `BerDecoder` |
| LDAPMessage envelope (messageID + protocolOp) | 4511 §4.2 | Compliant | `processMessage()` - decode sequence, extract messageID and tag |
| Message ID correlation | 4511 §4.1.1 | Compliant | `pendingCallbacks` map keyed by messageID |
| Incremental message IDs | 4511 §4.1.1.1 | Compliant | `AtomicInteger nextMessageId` |
| LDAPS (implicit TLS, port 636) | 4513 §3.1.3 | Compliant | `LdapClient.secure(true)` → `TcpTransportFactory.setSecure()` |
| STARTTLS extended operation | 4511 §4.14, 4513 §3 | Compliant | `startTLS()` sends ExtendedRequest with OID `1.3.6.1.4.1.1466.20037` |
| TLS handshake after STARTTLS | 4513 §3 | Compliant | `securityEstablished()` → `handleTLSEstablished()` callback |

### Authentication

| Requirement | RFC | Status | Implementation |
|---|---|---|---|
| Simple bind (DN + password) | 4511 §4.2, 4513 §5.1 | Compliant | `bind()` - context tag 0 (simple auth) |
| Anonymous bind | 4511 §4.2.1 | Compliant | `bindAnonymous()` - empty DN and password |
| BindResponse handling | 4511 §4.2.2 | Compliant | `handleBindResponse()` - dispatches success/failure; handles `serverSaslCreds` [7] |
| Rebind on existing connection | 4511 §4.2 | Compliant | `rebind()` / `rebindSASL()` delegate to `bind()` / `bindSASL()` |
| SASL bind | 4513 §5.2 | Compliant | `bindSASL(SaslClientMechanism)` - context tag [3], multi-step `SASL_BIND_IN_PROGRESS` (code 14) handled internally via native `SaslUtils` crypto (non-blocking); GSSAPI (RFC 4752) supported with worker-thread offloading for KDC contact |

### Search Operations

| Requirement | RFC | Status | Implementation |
|---|---|---|---|
| SearchRequest encoding | 4511 §4.5.1 | Compliant | `search()` - BER-encodes all fields (baseDN, scope, deref, limits, filter, attrs) |
| Search scope (base/one/subtree) | 4511 §4.5.1.2 | Compliant | `SearchScope` enum with values 0/1/2 |
| Deref aliases (never/searching/finding/always) | 4511 §4.5.1.3 | Compliant | `DerefAliases` enum with values 0–3 |
| Size and time limits | 4511 §4.5.1 | Compliant | `SearchRequest` - `sizeLimit` / `timeLimit` fields |
| Types-only flag | 4511 §4.5.1 | Compliant | `SearchRequest.typesOnly` |
| Filter encoding - equality (=) | 4515 §3 | Compliant | `encodeFilter()` - equality match |
| Filter encoding - substring (*) | 4515 §3 | Compliant | `encodeFilter()` - initial/any/final substrings |
| Filter encoding - presence (=*) | 4515 §3 | Compliant | `encodeFilter()` - present filter |
| Filter encoding - >=, <= | 4515 §3 | Compliant | `encodeFilter()` - greaterOrEqual / lessOrEqual |
| Filter encoding - AND (&), OR (\|), NOT (!) | 4515 §3 | Compliant | `encodeFilter()` - compound filters |
| Filter encoding - approximate (~=) | 4515 §4 | Compliant | `encodeFilter()` - context tag 8, AttributeValueAssertion |
| Filter encoding - extensible match (:=) | 4515 §4 | Compliant | `encodeExtensibleMatchFilter()` - context tag 9, MatchingRuleAssertion |
| SearchResultEntry handling | 4511 §4.5.2 | Compliant | `handleSearchResultEntry()` - parses DN + attributes |
| SearchResultDone handling | 4511 §4.5.2 | Compliant | `handleSearchResultDone()` - parses LdapResult |
| SearchResultReference handling | 4511 §4.5.3 | Compliant | `handleSearchResultReference()` - parses referral URLs |

### Modify Operations

| Requirement | RFC | Status | Implementation |
|---|---|---|---|
| ModifyRequest encoding | 4511 §4.6 | Compliant | `modify()` - encodes modifications list (op + attr + values) |
| Modification operations (add/delete/replace) | 4511 §4.6 | Compliant | `Modification.Operation` enum |
| ModifyResponse handling | 4511 §4.6 | Compliant | `handleModifyResponse()` |
| AddRequest encoding | 4511 §4.7 | Compliant | `add()` - encodes DN + attribute list |
| AddResponse handling | 4511 §4.7 | Compliant | `handleAddResponse()` |
| DelRequest encoding | 4511 §4.8 | Compliant | `delete()` - application tag 10, primitive |
| DelResponse handling | 4511 §4.8 | Compliant | `handleDeleteResponse()` |
| CompareRequest encoding | 4511 §4.10 | Compliant | `compare()` - encodes DN + AttributeValueAssertion |
| CompareResponse handling (TRUE/FALSE) | 4511 §4.10 | Compliant | `handleCompareResponse()` - dispatches compareTrue/compareFalse |
| ModifyDNRequest encoding | 4511 §4.9 | Compliant | `modifyDN()` - encodes DN, newRDN, deleteOldRDN, optional newSuperior |
| ModifyDNResponse handling | 4511 §4.9 | Compliant | `handleModifyDNResponse()` |

### Extended Operations

| Requirement | RFC | Status | Implementation |
|---|---|---|---|
| ExtendedRequest encoding | 4511 §4.12 | Compliant | `extended()` - application tag 23, context tags 0/1 |
| ExtendedResponse handling | 4511 §4.12 | Compliant | `handleExtendedResponse()` - parses responseName/responseValue |
| STARTTLS ExtendedRequest | 4511 §4.14 | Compliant | `startTLS()` → `extended(OID_STARTTLS)` |
| UnbindRequest | 4511 §4.3 | Compliant | `unbind()` - application tag 2, no response expected |

### LdapResult Parsing

| Requirement | RFC | Status | Implementation |
|---|---|---|---|
| Result code | 4511 §4.1.9 | Compliant | `parseResult()` - maps to `LdapResultCode` enum |
| Matched DN | 4511 §4.1.9 | Compliant | `parseResult()` - extracted from response |
| Diagnostic message | 4511 §4.1.9 | Compliant | `parseResult()` - extracted from response |
| Referrals | 4511 §4.1.9 | Compliant | `parseResult()` - context tag 3, parsed as URL list |

### Abandon, Controls, Notifications

| Requirement | RFC | Status | Implementation |
|---|---|---|---|
| AbandonRequest | 4511 §4.11 | Compliant | `abandon()` - application tag 16, removes pending callback |
| Controls (request) | 4511 §4.1.11 | Compliant | `setRequestControls()` - encoded as context tag 0 in LDAPMessage |
| Controls (response) | 4511 §4.1.11 | Compliant | `parseControls()` / `getResponseControls()` - parsed from message envelope |
| IntermediateResponse | 4511 §4.13 | Compliant | `handleIntermediateResponse()` - dispatched to `IntermediateResponseHandler` |
| Unsolicited Notification (messageID 0) | 4511 §4.4 | Compliant | `handleUnsolicitedNotification()` - Notice of Disconnection triggers close |

---

## Redis Client - RESP Protocol

### RESP Wire Format

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| Command encoding (array of bulk strings) | RESP spec - Sending commands | Compliant | `RespEncoder.encodeCommand()` - `*N\r\n$len\r\narg\r\n...`; a streamed argument is `encodeStreamedHead()`, its bytes, then `encodeStreamedTail()` |
| Simple String response (`+`) | RESP spec - Simple Strings | Compliant | `RespDecoder` reports `+...\r\n` as `simpleString()` |
| Error response (`-`) | RESP spec - Errors | Compliant | `RespDecoder` reports `-...\r\n` as `error()`; an error that is the whole reply is only `handleComplete(error)` |
| Integer response (`:`) | RESP spec - Integers | Compliant | `RespDecoder` reports `:N\r\n` as `integer()` (signed 64-bit) |
| Bulk String response (`$`) | RESP spec - Bulk Strings | Compliant | `RespDecoder` reports `$len\r\ndata\r\n` as `beginString()`, `stringChunk()`s and `endString()`; no payload is held |
| Array response (`*`) | RESP spec - Arrays | Compliant | `RespDecoder` reports `*N\r\n...` as `beginAggregate()`, its elements and `endAggregate()`, with an explicit stack of counts (no recursion) |
| Null Bulk String (`$-1\r\n`) | RESP spec - Bulk Strings | Compliant | `RespDecoder` reports `nullValue()`; `BulkResultHandler.handleNull()` |
| Null Array (`*-1\r\n`) | RESP spec - Arrays | Compliant | `RespDecoder` reports `nullValue()` |
| Incremental decode (partial data) | RESP spec | Compliant | `RespDecoder.receive()` consumes the buffer it is given in any split; only an unfinished header line (at most `maxLine`) is kept |
| Pipelining (multiple commands in-flight) | RESP spec - Pipelining | Compliant | FIFO `pendingCommands` queue correlates replies to handlers; each reply is routed as it is read |
| RESP3 Map (`%`) | RESP3 spec - Map | Compliant | `RespDecoder` reports `%N\r\n...` as an aggregate of kind `RespType.MAP` (N counts pairs); `MapResultHandler` takes a map or flat pairs |
| RESP3 Set (`~`) | RESP3 spec - Set | Compliant | `RespDecoder` reports `~N\r\n...` as an aggregate of kind `RespType.SET` |
| RESP3 Double (`,`) | RESP3 spec - Double | Compliant | `RespDecoder` reports `,value\r\n` as `doubleValue()` including inf/nan |
| RESP3 Boolean (`#`) | RESP3 spec - Boolean | Compliant | `RespDecoder` reports `#t`/`#f` as `booleanValue()` |
| RESP3 Null (`_`) | RESP3 spec - Null | Compliant | `RespDecoder` reports `_\r\n` as `nullValue()` |
| RESP3 Push (`>`) | RESP3 spec - Push | Compliant | `RespDecoder` reports `>N\r\n...` as a reply with `push` true; `PubSubReader` sends deliveries to the `MessageHandler`, other pushes to the `PushHandler` |
| RESP3 Verbatim String (`=`) | RESP3 spec - Verbatim String | Compliant | `RespDecoder` reports `=len\r\nenc:data\r\n` as a string with its three-letter format; a string with no format is refused |
| RESP3 Big Number (`(`) | RESP3 spec - Big Number | Compliant | `RespDecoder` reports `(value\r\n` as `bigNumber()` |
| RESP3 Blob Error (`!`) | RESP3 spec - Blob Error | Compliant | `RespDecoder` reports `!len\r\ndata\r\n` as a string of kind `RespType.BLOB_ERROR`; the connection reads it as an error, truncated to the maximum field length |
| RESP3 Streamed strings (`$?`, `;N`) | RESP3 spec - Streamed strings | Compliant | `RespDecoder` reports a string of unknown length and its chunks |
| RESP3 Streamed aggregates (`*?`, `%?`, `~?`, `.`) | RESP3 spec - Streamed aggregates | Compliant | `RespDecoder` reports an aggregate of unknown length closed by `endAggregate()` |
| RESP3 Attributes (`\|`) | RESP3 spec - Attribute | Compliant | `RespDecoder` reads and drops them, counted against the skip limit |

### Connection and Authentication

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| AUTH (legacy, password-only) | Redis command - AUTH | Compliant | `auth(password, handler)` |
| AUTH (ACL, username + password) | Redis 6+ - AUTH | Compliant | `auth(username, password, handler)` |
| PING | Redis command - PING | Compliant | `ping(handler)` and `ping(message, handler)` |
| SELECT (database index) | Redis command - SELECT | Compliant | `select(index, handler)` |
| ECHO | Redis command - ECHO | Compliant | `echo(message, handler)` |
| QUIT | Redis command - QUIT | Compliant | `quit()` - sends QUIT then closes |
| TLS connection | Redis 6+ TLS | Compliant | `RedisClient.secure(true)` → `TcpTransportFactory.setSecure()` |
| HELLO (RESP3 negotiation) | Redis 6+ - HELLO | Compliant | `hello(protover, handler)` and `hello(protover, user, pass, handler)` |
| CLIENT SETNAME | Redis command - CLIENT SETNAME | Compliant | `clientSetName(name, handler)` |
| CLIENT GETNAME | Redis command - CLIENT GETNAME | Compliant | `clientGetName(handler)` |
| CLIENT ID | Redis command - CLIENT ID | Compliant | `clientId(handler)` |
| RESET | Redis 6.2+ - RESET | Compliant | `reset(handler)` - clears Pub/Sub state and sends RESET |

### String Commands

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| GET / SET | Redis command | Compliant | `get()`, `set()` (string and byte[] overloads) |
| SETEX / PSETEX | Redis command | Compliant | `setex()`, `psetex()` |
| SETNX / GETSET | Redis command | Compliant | `setnx()`, `getset()` |
| MGET / MSET | Redis command | Compliant | `mget()`, `mset()` |
| INCR / DECR / INCRBY / DECRBY | Redis command | Compliant | `incr()`, `decr()`, `incrby()`, `decrby()` |
| INCRBYFLOAT | Redis command | Compliant | `incrbyfloat()` |
| APPEND / STRLEN | Redis command | Compliant | `append()`, `strlen()` |

### Key Commands

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| DEL / EXISTS | Redis command | Compliant | `del()`, `exists()` (single + multi-key) |
| EXPIRE / PEXPIRE / EXPIREAT | Redis command | Compliant | `expire()`, `pexpire()`, `expireat()` |
| TTL / PTTL / PERSIST | Redis command | Compliant | `ttl()`, `pttl()`, `persist()` |
| KEYS / RENAME / RENAMENX / TYPE | Redis command | Compliant | `keys()`, `rename()`, `renamenx()`, `type()` |
| SCAN / HSCAN / SSCAN / ZSCAN | Redis command - SCAN | Compliant | `scan()`, `hscan()`, `sscan()`, `zscan()` with MATCH/COUNT via `ScanResultHandler` |

### Hash Commands

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| HGET / HSET / HSETNX | Redis command | Compliant | `hget()`, `hset()` (string + byte[]), `hsetnx()` |
| HMGET / HMSET | Redis command | Compliant | `hmget()`, `hmset()` |
| HGETALL / HKEYS / HVALS | Redis command | Compliant | `hgetall()`, `hkeys()`, `hvals()` |
| HDEL / HEXISTS / HLEN | Redis command | Compliant | `hdel()`, `hexists()`, `hlen()` |
| HINCRBY / HINCRBYFLOAT | Redis command | Compliant | `hincrby()`, `hincrbyfloat()` |

### List Commands

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| LPUSH / RPUSH | Redis command | Compliant | `lpush()`, `rpush()` (variadic) |
| LPOP / RPOP | Redis command | Compliant | `lpop()`, `rpop()` |
| LRANGE / LLEN / LINDEX | Redis command | Compliant | `lrange()`, `llen()`, `lindex()` |
| LSET / LTRIM / LREM | Redis command | Compliant | `lset()`, `ltrim()`, `lrem()` |
| BLPOP / BRPOP | Redis command - BLPOP/BRPOP | Compliant | `blpop()`, `brpop()` with timeout and multiple keys |
| BLMOVE | Redis 6.2+ - BLMOVE | Compliant | `blmove(source, dest, whereFrom, whereTo, timeout, handler)` |

### Set Commands

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| SADD / SREM | Redis command | Compliant | `sadd()`, `srem()` (variadic) |
| SMEMBERS / SISMEMBER / SCARD | Redis command | Compliant | `smembers()`, `sismember()`, `scard()` |
| SPOP / SRANDMEMBER | Redis command | Compliant | `spop()`, `srandmember()` |

### Sorted Set Commands

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| ZADD / ZSCORE / ZRANK | Redis command | Compliant | `zadd()`, `zscore()`, `zrank()` |
| ZRANGE / ZRANGE WITHSCORES / ZREVRANGE | Redis command | Compliant | `zrange()`, `zrangeWithScores()`, `zrevrange()` |
| ZREM / ZCARD / ZINCRBY | Redis command | Compliant | `zrem()`, `zcard()`, `zincrby()` |

### Pub/Sub

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| SUBSCRIBE / PSUBSCRIBE | RESP spec - Pub/Sub | Compliant | `subscribe()`, `psubscribe()` - enters Pub/Sub mode |
| UNSUBSCRIBE / PUNSUBSCRIBE | RESP spec - Pub/Sub | Compliant | `unsubscribe()`, `punsubscribe()` - exits when count=0 |
| PUBLISH | Redis command - PUBLISH | Compliant | `publish()` (string + byte[] overloads) |
| message push dispatch | RESP spec - Pub/Sub | Compliant | `handlePubSubMessage()` - message, pmessage, subscribe, unsubscribe |
| Pattern message dispatch | RESP spec - Pub/Sub | Compliant | `handlePubSubMessage()` - psubscribe, punsubscribe |

### Transactions

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| MULTI / EXEC / DISCARD | Redis command | Compliant | `multi()`, `exec()`, `discard()` |
| WATCH / UNWATCH | Redis command | Compliant | `watch()`, `unwatch()` |

### Scripting

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| EVAL | Redis command - EVAL | Compliant | `eval(script, numKeys, keys, args, handler)` |
| EVALSHA | Redis command - EVALSHA | Compliant | `evalsha(sha1, numKeys, keys, args, handler)` |

### Server Commands

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| INFO / DBSIZE | Redis command | Compliant | `info()`, `info(section)`, `dbsize()` |
| FLUSHDB / FLUSHALL | Redis command | Compliant | `flushdb()`, `flushall()` |
| TIME | Redis command | Compliant | `time()` |
| Generic command passthrough | - | Compliant | `command(handler, cmd, args)` - string and byte[] overloads |

### Stream Commands

| Requirement | Spec | Status | Implementation |
|---|---|---|---|
| XADD | Redis command - XADD | Compliant | `xadd(key, id, handler, fieldsAndValues...)` |
| XLEN | Redis command - XLEN | Compliant | `xlen(key, handler)` |
| XRANGE / XREVRANGE | Redis command - XRANGE | Compliant | `xrange()`, `xrevrange()` with optional COUNT |
| XREAD | Redis command - XREAD | Compliant | `xread(count, blockMillis, handler, keysAndIds...)` with COUNT and BLOCK |
| XTRIM | Redis command - XTRIM | Compliant | `xtrim(key, maxLen, handler)` |
| XACK | Redis command - XACK | Compliant | `xack(key, group, handler, ids...)` |
| XGROUP CREATE / DESTROY | Redis command - XGROUP | Compliant | `xgroupCreate()`, `xgroupDestroy()` with MKSTREAM |
| XPENDING | Redis command - XPENDING | Compliant | `xpending(key, group, handler)` |

---

## SMTP Server - RFC 5321

### Core Commands

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| 220 greeting on connection | §4.2 | **Compliant** | Via ConnectedState or default |
| HELO command | §4.1.1.1 | **Compliant** | Hostname validation |
| EHLO command | §4.1.1.1 | **Compliant** | Multi-line 250 with extensions |
| MAIL FROM command | §4.1.1.2 | **Compliant** | Address parsing, parameter handling |
| RCPT TO command | §4.1.1.3 | **Compliant** | Max recipients enforced |
| DATA command | §4.1.1.4 | **Compliant** | Dot transparency (§4.5.2) |
| RSET command | §4.1.1.5 | **Compliant** | Transaction state reset |
| QUIT command | §4.1.1.10 | **Compliant** | 221 and close |
| NOOP command | §4.1.1.9 | **Compliant** | 250 OK |
| HELP command | §4.1.1.8 | **Compliant** | Per-command help |
| VRFY command | §4.1.1.6 | **Compliant** | 252 (information hiding, §7.3) |
| EXPN command | §4.1.1.7 | **Compliant** | 502 (not implemented, optional) |
| Command sequencing | §4.5.1 | **Compliant** | State machine enforced |
| Multi-line responses | §4.2 | **Compliant** | Hyphen continuation |
| Max command line length | §4.5.3 | **Compliant** | 1000 octet limit |
| Enhanced status codes | RFC 2034 | **Compliant** | X.Y.Z format throughout |
| Pipelined commands | RFC 2920 | **Compliant** | PIPELINING advertised |

### SMTP Extensions (Server)

| Extension | RFC | Status | Notes |
|-----------|-----|--------|-------|
| SIZE | RFC 1870 | **Compliant** | Advertised in EHLO, enforced in DATA/BDAT |
| 8BITMIME | RFC 6152 | **Compliant** | BODY=8BITMIME parameter |
| SMTPUTF8 | RFC 6531 | **Compliant** | UTF-8 addresses and headers |
| PIPELINING | RFC 2920 | **Compliant** | Advertised, pipelined processing |
| CHUNKING | RFC 3030 | **Compliant** | BDAT command with LAST |
| BINARYMIME | RFC 3030 | **Compliant** | BODY=BINARYMIME requires BDAT |
| ENHANCEDSTATUSCODES | RFC 2034 | **Compliant** | All replies include ESC |
| DSN (RET, ENVID) | RFC 3461 §4.3–4.4 | **Compliant** | MAIL FROM envelope params |
| DSN (NOTIFY, ORCPT) | RFC 3461 §4.1–4.2 | **Compliant** | RCPT TO recipient params |
| LIMITS (RCPTMAX, MAILMAX) | RFC 9422 | **Compliant** | Configurable limits |
| REQUIRETLS | RFC 8689 | **Compliant** | Enforced when TLS active |
| MT-PRIORITY | RFC 6710 | **Compliant** | MIXER, STANAG4406, NSEP |
| FUTURERELEASE | RFC 4865 | **Compliant** | HOLDFOR/HOLDUNTIL |
| DELIVERBY | RFC 2852 | **Compliant** | BY=seconds;R/N |
| STARTTLS | RFC 3207 | **Compliant** | State reset after TLS |
| AUTH (PLAIN) | RFC 4954 / RFC 4616 | **Compliant** | Base64 initial-response |
| AUTH (LOGIN) | draft-murchison-sasl-login | **Compliant** | Multi-round username/password |
| AUTH (EXTERNAL) | RFC 4422 | **Compliant** | TLS client certificate |
| AUTH (SCRAM-SHA-256) | RFC 5802 / RFC 7677 | **Compliant** | Multi-round: client-first → server-first → client-final → server-final |
| AUTH (OAUTHBEARER) | RFC 7628 | **Compliant** | Bearer token validation via Realm, JSON error challenge |
| AUTH (GSSAPI) | RFC 4752 | **Compliant** | §3.1 token exchange + security layer negotiation, §3.2 service name, §3.3 mutual auth |
| AUTH abort ("*") | RFC 4954 §4 | **Compliant** | Returns 501 and resets auth state |
| Implicit TLS (SMTPS) | RFC 8314 | **Compliant** | Port 465, greeting after TLS |
| Message Submission | RFC 6409 | **Compliant** | Port 587, auth required mode |
| XCLIENT | Postfix | **Compliant** | NAME, ADDR, PORT, PROTO, HELO, LOGIN, DESTADDR, DESTPORT |
| ETRN | RFC 1985 | **Compliant** | Recognised command, returns 458 (no relay queue) |

---

## SMTP Client - RFC 5321

### Core Client Operations

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| TCP connection / 220 greeting | §3.1, §4.2 | **Compliant** | State machine driven |
| EHLO command | §4.1.1.1 | **Compliant** | Full capability parsing (15 extensions) |
| HELO fallback | §4.1.1.1 | **Compliant** | When EHLO unsupported (502) |
| MAIL FROM command | §4.1.1.2 | **Compliant** | Full extension parameters |
| RCPT TO command | §4.1.1.3 | **Compliant** | 250/251/252 accepted, DSN params |
| VRFY command | §4.1.1.6 | **Compliant** | Generic reply handler |
| EXPN command | §4.1.1.7 | **Compliant** | Generic reply handler |
| DATA command | §4.1.1.4 | **Compliant** | Dot stuffing (§4.5.2) |
| RSET command | §4.1.1.5 | **Compliant** | Transaction reset |
| QUIT command | §4.1.1.10 | **Compliant** | Connection close |
| STARTTLS | RFC 3207 | **Compliant** | TLS upgrade, state reset |
| AUTH (generic) | RFC 4954 | **Compliant** | Any mechanism, base64 encoding |
| AUTH abort | RFC 4954 §4 | **Compliant** | Sends "*" |
| 421 service closing | §4.2.1 | **Compliant** | Handled in all states |
| Multi-line response parsing | §4.2 | **Compliant** | Continuation lines |
| Dot stuffing | §4.5.2 | **Compliant** | DotStuffer state machine |
| BDAT (CHUNKING) | RFC 3030 | **Compliant** | Automatic when server advertises |
| Implicit TLS (SMTPS) | RFC 8314 | **Compliant** | setSecure(true) |

### Client EHLO Capability Parsing

| Keyword | RFC | Status | Notes |
|---------|-----|--------|-------|
| STARTTLS | RFC 3207 | **Parsed** | ehloStarttls flag |
| SIZE | RFC 1870 | **Parsed** | ehloMaxSize value |
| AUTH | RFC 4954 | **Parsed** | ehloAuthMethods list |
| PIPELINING | RFC 2920 | **Parsed** | ehloPipelining flag |
| CHUNKING | RFC 3030 | **Parsed** | ehloChunking flag |
| 8BITMIME | RFC 6152 | **Parsed** | ehlo8BitMime flag |
| SMTPUTF8 | RFC 6531 | **Parsed** | ehloSmtpUtf8 flag |
| DSN | RFC 3461 | **Parsed** | ehloDsn flag |
| ENHANCEDSTATUSCODES | RFC 2034 | **Parsed** | ehloEnhancedStatusCodes flag |
| BINARYMIME | RFC 3030 | **Parsed** | ehloBinaryMime flag |
| REQUIRETLS | RFC 8689 | **Parsed** | ehloRequireTls flag |
| MT-PRIORITY | RFC 6710 | **Parsed** | ehloMtPriority flag |
| FUTURERELEASE | RFC 4865 | **Parsed** | ehloFutureRelease flag |
| DELIVERBY | RFC 2852 | **Parsed** | ehloDeliverBy flag |
| LIMITS | RFC 9422 | **Parsed** | RCPTMAX and MAILMAX values |

### Client MAIL FROM / RCPT TO Parameters

| Parameter | RFC | Status | Notes |
|-----------|-----|--------|-------|
| SIZE | RFC 1870 | **Supported** | Passed when size > 0 and server advertises |
| BODY | RFC 6152 / RFC 3030 | **Supported** | 7BIT, 8BITMIME, BINARYMIME via MailFromParams |
| SMTPUTF8 | RFC 6531 | **Supported** | Via MailFromParams when server advertises |
| RET / ENVID | RFC 3461 §4.3–4.4 | **Supported** | DSN envelope params via MailFromParams |
| REQUIRETLS | RFC 8689 | **Supported** | Via MailFromParams when server advertises |
| MT-PRIORITY | RFC 6710 | **Supported** | Via MailFromParams when server advertises |
| HOLDFOR / HOLDUNTIL | RFC 4865 | **Supported** | Via MailFromParams when server advertises |
| BY | RFC 2852 | **Supported** | Via MailFromParams when server advertises |
| NOTIFY / ORCPT | RFC 3461 §4.1–4.2 | **Supported** | rcptTo() DSN params when server advertises DSN |

---

## SPF - RFC 7208

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| check_host() function | §4 | **Compliant** | Async with DNS callbacks |
| Mechanism evaluation | §5 | **Compliant** | Ordered evaluation |
| `all` mechanism | §5.1 | **Compliant** | Matches any IP |
| `include` mechanism | §5.2 | **Compliant** | Recursive SPF lookup |
| `a` mechanism | §5.3 | **Compliant** | A/AAAA lookup |
| `mx` mechanism | §5.4 | **Compliant** | MX then A/AAAA lookup |
| `ptr` mechanism (deprecated) | §5.5 | **Compliant** | Implemented despite deprecation |
| `ip4` / `ip6` mechanism | §5.6 | **Compliant** | CIDR matching |
| `exists` mechanism | §5.7 | **Compliant** | A lookup existence check |
| `redirect` modifier | §6.1 | **Compliant** | Domain redirect |
| `exp` modifier | §6.2 | **Compliant** | Explanation string via DNS |
| Macro processing | §7 | **Compliant** | Macro expansion |
| DNS lookup limit (10) | §4.6.4 | **Compliant** | Enforced |
| Result codes | §2.6 | **Compliant** | PASS, FAIL, SOFTFAIL, NEUTRAL, NONE, TEMPERROR, PERMERROR |

---

## DKIM - RFC 6376

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| Verifier actions | §6 | **Compliant** | Full verification flow |
| Signature extraction | §6.1 | **Compliant** | DKIM-Signature header parsing |
| Key retrieval via DNS TXT | §6.1.2 | **Compliant** | Async DNS lookup |
| Header canonicalization | §3.4.1–3.4.2 | **Compliant** | relaxed/simple |
| Body canonicalization | §3.4.3–3.4.4 | **Compliant** | relaxed/simple |
| DKIM-Signature field parsing | §3.5 | **Compliant** | All required tags |
| RSA-SHA256 algorithm | §3.3 | **Compliant** | Default algorithm |
| Raw header byte capture | §3.4 | **Compliant** | DkimMessageParser |
| Body hash computation | §3.7 | **Compliant** | From raw bytes |
| DKIM signing | §5 | **Compliant** | DkimSigner - full signing with body/header canonicalization |
| Ed25519-SHA256 | RFC 8463 | **Compliant** | Signing and verification; raw 32-byte key parsing (§4) |
| Result codes | §6.1 | **Compliant** | PASS, FAIL, NONE, TEMPERROR, PERMERROR, POLICY, NEUTRAL |

---

## ARC - RFC 8617

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| ARC header fields (AAR, AMS, AS) | §4 | **Compliant** | Grouped by `i=` via push-parser |
| Incremental header capture | §4 | **Compliant** | `ArcHeaderParser` + `ArcHeaderHandler` on `DkimMessageParser` |
| AMS / AS signature verification | §5.2 | **Compliant** | `ArcValidator` reuses DKIM machinery (`DkimValidator.verifyHeaderSignature`) |
| Chain validation (`cv=`) | §5.2 | **Compliant** | Instances verified in order; `ArcCvResult` |
| Intermediary sealing | §5.1 | **Compliant** | `ArcSealer` emits AAR, AMS, AS for a new hop |
| `ARC-Authentication-Results` | §5.1.1 | **Compliant** | `ArcAuthenticationResults` (RFC 8601 format) |
| AuthPipeline integration | - | **Compliant** | ARC at end-of-data before DKIM; result to `DmarcValidator` |
| DMARC identifier override | §4.2 | **Compliant** | Optional `ArcDmarcPolicy` when chain `cv=pass` |

---

## DMARC - RFC 7489

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| Policy discovery | §6 | **Compliant** | DNS TXT _dmarc lookup |
| TXT record parsing | §6.3 | **Compliant** | p=, sp=, adkim=, aspf=, pct= tags |
| Identifier alignment | §3.1 | **Compliant** | SPF and DKIM alignment |
| Organizational domain | §3.2 | **Compliant** | Domain hierarchy resolution |
| SPF result aggregation | §6 | **Compliant** | Via SpfCallback |
| DKIM result aggregation | §6 | **Compliant** | Via DkimCallback |
| Policy evaluation / verdict | §6.3 | **Compliant** | PASS, FAIL, NONE, TEMPERROR, PERMERROR |
| Policy actions | §6.3 | **Compliant** | NONE, QUARANTINE, REJECT |
| From domain extraction | §6 | **Compliant** | DmarcMessageHandler |
| AuthPipeline integration | - | **Compliant** | SPF at MAIL FROM; optional ARC then DKIM/DMARC at end-of-data |
| ARC-aware alignment | RFC 8617 §4.2 | **Compliant** | `ArcDmarcPolicy` when validated chain present |
| Aggregate reporting (rua=) | §7.1 | **Compliant** | DmarcAggregateReport - XML report per Appendix C schema |
| Forensic / failure reporting | §7.2 | **Compliant** | DmarcForensicReport - ARF format per RFC 5965/6591; fo=/rf= parsing |

---

## WebDAV Server - RFC 4918

### HTTP Methods (RFC 9110)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| GET | RFC 9110 §9.3.1 | **Compliant** | Static files, directory listings |
| HEAD | RFC 9110 §9.3.2 | **Compliant** | Headers only |
| OPTIONS | RFC 9110 §9.3.7 | **Compliant** | Allow header, DAV: 1,2 |
| PUT | RFC 9110 §9.3.4 | **Compliant** | 201 Created / 204 No Content |
| DELETE (files) | RFC 9110 §9.3.5 | **Compliant** | Single file deletion |
| DELETE (collections) | RFC 4918 §9.6.1 | **Compliant** | Recursive depth-first delete with 207 Multi-Status on partial failure |
| If-Modified-Since | RFC 9110 §13.1.3 | **Compliant** | 304 Not Modified |
| ETag generation | RFC 9110 §8.8.3 | **Compliant** | Weak ETag derived from SHA-256 |
| Content-Type detection | RFC 9110 §8.3 | **Compliant** | Extension-based mapping |

### WebDAV Methods (RFC 4918)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| PROPFIND - allprop | §9.1 | **Compliant** | All live + dead properties |
| PROPFIND - propname | §9.1 | **Compliant** | Property name enumeration (live + dead) |
| PROPFIND - named props | §9.1 | **Compliant** | Requested properties (live + dead) |
| PROPPATCH - set/remove | §9.2 | **Compliant** | Per-property set/remove with 200/403 status via DeadPropertyStore |
| MKCOL | §9.3 | **Compliant** | Parent-must-exist, 409, 415 if body |
| COPY (files) | §9.8 | **Compliant** | Destination, Overwrite |
| COPY (collections) | §9.8 | **Compliant** | Recursive with Depth |
| MOVE | §9.9 | **Compliant** | Destination, Overwrite, lock checks |
| LOCK (new) | §9.10 | **Compliant** | Exclusive + shared write locks |
| LOCK (refresh) | §9.10.2 | **Compliant** | By Lock-Token + Timeout |
| UNLOCK | §9.11 | **Compliant** | By Lock-Token |
| 207 Multi-Status | §13 | **Compliant** | PROPFIND / PROPPATCH responses |

### WebDAV Headers (RFC 4918 §10)

| Header | RFC Section | Status | Notes |
|--------|-------------|--------|-------|
| DAV | §10.1 | **Compliant** | Compliance classes 1,2 |
| Depth | §10.2 | **Compliant** | 0, 1, infinity |
| Destination | §10.3 | **Compliant** | URI resolution and validation |
| If (basic) | §10.4 | **Compliant** | Full grammar: tagged-list, no-tag-list, Not, state-tokens, ETags |
| If (tagged-list / ETag) | §10.4 | **Compliant** | IfHeaderParser - OR/AND semantics, weak ETag comparison |
| Lock-Token | §10.5 | **Compliant** | opaquelocktoken: scheme |
| Overwrite | §10.6 | **Compliant** | T (default) / F |
| Timeout | §10.7 | **Compliant** | Second-N, Infinite, max cap |

### Live Properties (RFC 4918 §15)

| Property | RFC Section | Status | Notes |
|----------|-------------|--------|-------|
| creationdate | §15.1 | **Compliant** | ISO 8601 format |
| displayname | §15.2 | **Compliant** | File name |
| getcontentlength | §15.3 | **Compliant** | File size (non-directories) |
| getcontenttype | §15.5 | **Compliant** | Extension-based MIME type |
| getetag | §15.6 | **Compliant** | ETag derived from SHA-256 |
| getlastmodified | §15.7 | **Compliant** | HTTP-date format |
| lockdiscovery | §15.8 | **Compliant** | Active locks enumeration |
| resourcetype | §15.9 | **Compliant** | collection or empty |
| supportedlock | §15.10 | **Compliant** | Exclusive + shared write |
| Dead properties | §4 | **Compliant** | xattr primary with sidecar fallback; async I/O; configurable via `setDeadPropertyStorage()` |

### Locking (RFC 4918 §6–7)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| Exclusive write lock | §6.2 | **Compliant** | Scope EXCLUSIVE, Type WRITE |
| Shared write lock | §6.2 | **Compliant** | Scope SHARED, Type WRITE |
| Lock token (opaquelocktoken) | §6.5 | **Compliant** | UUID-based |
| Lock-null resources | §7.3 | **Compliant** | Empty file created on LOCK |
| Lock conflict detection | §6.1–6.2 | **Compliant** | Exclusive vs shared checks |
| Lock timeout | §10.7 | **Compliant** | Second-N, Infinite, max 604800s |
| Lock refresh | §9.10.2 | **Compliant** | By token + new timeout |
| Depth-infinity locks | §14.4 | **Compliant** | Covers child resources |
| Expired lock cleanup | §6.6 | **Compliant** | Automatic on access |

---

## WebSocket Server and Client - RFC 6455

### Opening Handshake - Server (§4.2)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| Upgrade: websocket header | §4.2.1 | **Compliant** | Case-insensitive check |
| Connection: Upgrade header | §4.2.1 | **Compliant** | Case-insensitive, comma-separated |
| Sec-WebSocket-Key validation | §4.2.1 | **Compliant** | 16-byte base64 nonce verified |
| Sec-WebSocket-Version: 13 | §4.2.1 | **Compliant** | Exact match required |
| Sec-WebSocket-Accept calculation | §4.2.2 | **Compliant** | GUID + SHA-1 + Base64 |
| 101 Switching Protocols response | §4.2.2 | **Compliant** | Via HttpResponse.upgradeToWebSocket() |
| Sec-WebSocket-Protocol negotiation | §4.2.2 | **Compliant** | Via WebSocketServer.selectSubprotocol() |
| Sec-WebSocket-Extensions | §9.1 | **Compliant** | Extension negotiation framework; permessage-deflate (RFC 7692) |

### Opening Handshake - Client (§4.1)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| 16-byte SecureRandom key generation | §4.1 step 7 | **Compliant** | WebSocketHandshake.generateKey() |
| Upgrade request headers | §4.1 | **Compliant** | Upgrade, Connection, Version, Key |
| Sec-WebSocket-Protocol header | §4.1 | **Compliant** | Optional subprotocol via setSubprotocol() |
| 101 response validation | §4.1 step 5 | **Compliant** | Upgrade, Connection, Accept checked |
| Sec-WebSocket-Accept verification | §4.1 step 5 | **Compliant** | Recomputed and compared |
| wss:// TLS support | §11.1.2 | **Compliant** | Via setSecure(true) |

### Frame Format (§5.2)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| FIN bit | §5.2 | **Compliant** | Parsed and used for fragmentation |
| RSV1-3 bits | §5.2 | **Compliant** | Non-zero RSV triggers close 1002 (no extensions negotiated) |
| Opcode (4-bit) | §5.2 | **Compliant** | 0x0–0xA handled, unknown → close 1002 |
| MASK bit + masking key | §5.2, §5.3 | **Compliant** | Applied via XOR algorithm |
| 7-bit payload length | §5.2 | **Compliant** | 0–125 bytes |
| 16-bit extended length | §5.2 | **Compliant** | 126 → 2-byte length |
| 64-bit extended length | §5.2 | **Compliant** | 127 → 8-byte length |

### Masking (§5.3)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| Client-to-server masking | §5.1 | **Compliant** | clientMode flag controls masking |
| Server-to-client unmasked | §5.1 | **Compliant** | Server frames not masked |
| XOR masking algorithm | §5.3 | **Compliant** | Correct 4-byte rotating key XOR |
| Strong entropy for masking key | §5.3 | **Compliant** | SecureRandom used for masking key generation |

### Data Frames (§5.6)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| Text frame (opcode 0x1) | §5.6 | **Compliant** | UTF-8 encoded |
| Binary frame (opcode 0x2) | §5.6 | **Compliant** | Raw bytes |
| Message delivery | §5.6 | **Compliant** | Dispatched to textMessageReceived/binaryMessageReceived |

### Fragmentation (§5.4)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| Continuation frame (opcode 0x0) | §5.4 | **Compliant** | Assembled into complete message |
| FIN tracking | §5.4 | **Compliant** | Message complete when FIN=1 |
| Interleaved control frames | §5.4 | **Compliant** | Control frames handled during fragmentation |
| Unexpected continuation rejection | §5.4 | **Compliant** | Close 1002 if no message in progress |
| Unexpected data during fragment | §5.4 | **Compliant** | Close 1002 if already fragmenting |
| Max message size enforcement | §7.4.1 | **Compliant** | Configurable via setMaxMessageSize(); close 1009 on exceed |

### Control Frames (§5.5)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| Close frame (opcode 0x8) | §5.5.1 | **Compliant** | 2-byte code + UTF-8 reason |
| Ping frame (opcode 0x9) | §5.5.2 | **Compliant** | Dispatched to pingReceived() |
| Pong frame (opcode 0xA) | §5.5.3 | **Compliant** | Auto-pong on ping; dispatched to pongReceived() |
| Control frame max 125 bytes | §5.5 | **Compliant** | Validated in WebSocketFrame |
| Control frame must be FIN | §5.5 | **Compliant** | Validated in WebSocketFrame |

### Closing Handshake (§7)

| Feature | RFC Section | Status | Notes |
|---------|-------------|--------|-------|
| Close frame exchange | §7.1 | **Compliant** | Bidirectional close handshake |
| CONNECTING → OPEN → CLOSING → CLOSED | §7.1 | **Compliant** | State enum tracks lifecycle |
| Close code in payload | §7.1.5 | **Compliant** | 2-byte big-endian code extracted |
| Close reason in payload | §7.1.6 | **Compliant** | UTF-8 string after code |
| Close code validation | §7.4 | **Compliant** | Codes 1004/1005/1006/1015 and out-of-range rejected → close 1002 |
| Close code 1000 (Normal) | §7.4.1 | **Compliant** | Defined in CloseCodes |
| Close code 1001 (Going Away) | §7.4.1 | **Compliant** | Defined in CloseCodes |
| Close code 1002 (Protocol Error) | §7.4.1 | **Compliant** | Used for protocol violations |
| Close code 1003 (Unsupported Data) | §7.4.1 | **Compliant** | Defined in CloseCodes |
| Close code 1009 (Message Too Big) | §7.4.1 | **Compliant** | Sent when max message size exceeded |
| Close code 1010 (Missing Extension) | §7.4.1 | **Compliant** | Defined in CloseCodes |
| Close code 1011 (Internal Error) | §7.4.1 | **Compliant** | Defined in CloseCodes |

---

## MIME - RFC 2045 / 2046 / 2047 / 2183 / 2231 / 5322

### Core Parsing (RFC 2045 / RFC 2046)

| Requirement | Section | Status | Notes |
|---|---|---|---|
| MIME-Version header parsing | RFC 2045 §4 | **Compliant** | `MimeParser.handleMIMEVersionHeader()` → `MimeHandler.mimeVersion()` |
| Content-Type header parsing | RFC 2045 §5 | **Compliant** | `MimeParser.handleContentTypeHeader()` → `ContentTypeParser` |
| Content-Type parameter list (token, quoted-string) | RFC 2045 §5.1 | **Compliant** | `ContentTypeParser.parseParameterList()` with `MimeUtils.isToken()` |
| Content-Transfer-Encoding header | RFC 2045 §6.1 | **Compliant** | `MimeParser.handleContentTransferEncodingHeader()` handles 7bit/8bit/binary/base64/qp |
| Quoted-Printable decoding | RFC 2045 §6.7 | **Compliant** | `QuotedPrintableDecoder.decode()` - soft line breaks, hex escape, end-of-stream |
| Base64 decoding | RFC 2045 §6.8 | **Compliant** | `Base64Decoder.decode()` - streaming, handles incomplete quads, skips whitespace |
| Base64 line length validation | RFC 2045 §6.8 | **Compliant** | Optional strict mode rejects lines exceeding 76 characters |
| Content-ID header | RFC 2045 §7 | **Compliant** | `MimeParser.handleContentIDHeader()` → `ContentID` / `ContentIDParser` |
| Content-Description header | RFC 2045 §8 | **Compliant** | `MimeParser.handleContentDescriptionHeader()` with RFC 2047 decoding |
| Multipart boundary detection | RFC 2046 §5.1.1 | **Compliant** | `MimeParser.detectBoundary()` / `checkBoundary()` - delimiter, close-delimiter, LWSP after |
| Boundary validation (1–70 chars) | RFC 2046 §5.1.1 | **Compliant** | `MimeUtils.isValidBoundary()` |
| Multipart preamble/epilogue | RFC 2046 §5.1.1 | **Compliant** | `MimeHandler.unexpectedContent()` delivers preamble/epilogue to handler |
| Nested multipart entities | RFC 2046 §5.1 | **Compliant** | `MimeParser` tracks boundary stack, `startEntity()`/`endEntity()` lifecycle |
| Header line folding (obs-fold) | RFC 5322 §2.2 | **Compliant** | `MimeParser.headerLine()` handles continuation lines |

### Content-Type / Content-Disposition / Content-ID

| Requirement | Section | Status | Notes |
|---|---|---|---|
| Content-Type structured value | RFC 2045 §5.1 | **Compliant** | `ContentType` - type, subtype, parameters |
| Content-Disposition structured value | RFC 2183 | **Compliant** | `ContentDisposition` - disposition-type, parameters |
| Content-ID structured value | RFC 2045 §7 / RFC 5322 §3.6.4 | **Compliant** | `ContentID` with `ContentIDParser` |
| Parameter continuations (name*0, name*1) | RFC 2231 §3 | **Compliant** | `ContentTypeParser.parseParameterList()` with RFC 2231 decoding |
| Extended parameter values (charset''encoded) | RFC 2231 §4 | **Compliant** | `ContentTypeParser.parseParameterList()` / `Rfc2231Decoder` |

### Encoded Words (RFC 2047)

| Requirement | Section | Status | Notes |
|---|---|---|---|
| Encoded-word decoding (=?charset?encoding?text?=) | RFC 2047 §2 | **Compliant** | `Rfc2047Decoder` - B and Q encodings |
| Encoded-word encoding | RFC 2047 §2 | **Compliant** | `Rfc2047Encoder` - encoded-words limited to 75 characters per RFC 2047 §2 |
| RFC 2231 language in encoded words | RFC 2231 §5 | **Compliant** | `Rfc2047Decoder` handles `=?charset*lang?...?=` |

### Internet Message Format (RFC 5322)

| Requirement | Section | Status | Notes |
|---|---|---|---|
| Email message parsing (headers + body) | RFC 5322 §2 | **Compliant** | `MessageParser` extends `MimeParser` |
| Email address parsing (addr-spec, name-addr) | RFC 5322 §3.4 | **Compliant** | `EmailAddressParser` - mailbox, group, display-name |
| Group email addresses | RFC 5322 §3.4 | **Compliant** | `GroupEmailAddress` |
| Date/time formatting | RFC 5322 §3.3 | **Compliant** | `MessageDateTimeFormatter` |
| Message-ID parsing | RFC 5322 §3.6.4 | **Compliant** | `MessageIDParser` |
| Obsolete syntax tolerance | RFC 5322 §4 | **Compliant** | `ObsoleteParserUtils` - obsolete addresses, message-IDs |

---

## Auth/SASL - RFC 4422

### SASL Mechanisms

| Requirement | Section | Status | Notes |
|---|---|---|---|
| SASL mechanism enumeration | RFC 4422 | **Compliant** | `SaslMechanism` enum; `Realm.getSupportedSASLMechanisms()`. CRAM-MD5 and DIGEST-MD5 (historic per RFC 6331) are intentionally unsupported |
| PLAIN mechanism | RFC 4616 §2 | **Compliant** | `SaslUtils.parsePlainCredentials()` - authzid NUL authcid NUL password |
| LOGIN mechanism | draft-murchison-sasl-login | **Compliant** | `SaslMechanism.LOGIN` declared; server handlers support it |
| SCRAM-SHA-256 mechanism | RFC 5802 §5 / RFC 7677 | **Compliant** | `SaslUtils.generateScramServerFirst()`; `Realm.getScramCredentials()` with PBKDF2 derivation |
| OAUTHBEARER mechanism | RFC 7628 §3.1 | **Compliant** | `SaslUtils.parseOAuthBearerCredentials()` - GS2 header + Bearer token |
| EXTERNAL mechanism | RFC 4422 Appendix A | **Compliant** | `SaslUtils.authenticateExternal()` - certificate extraction + authzid handling |
| Proxy authorisation (authzid) | RFC 4422 §4.2 | **Compliant** | `Realm.authorizeAs()` |

### Cryptographic Primitives

| Requirement | Section | Status | Notes |
|---|---|---|---|
| Base64 encoding/decoding | RFC 4648 §4 | **Compliant** | `SaslUtils.encodeBase64()` / `decodeBase64()` |
| HMAC-SHA256 | RFC 2104 | **Compliant** | `SaslUtils.hmacSHA256()` |
| SHA-256 hash | FIPS 180-4 | **Compliant** | `SaslUtils.sha256()` |

### Realm Implementations

| Requirement | Section | Status | Notes |
|---|---|---|---|
| BasicRealm - XML-based credential store | - | **Compliant** | Supports PLAIN, LOGIN, SCRAM-SHA-256, EXTERNAL; HTTP Digest (SHA-256) via `getDigestHA1()`; password hash formats {PBKDF2}, {SHA256}, {SSHA256} ({SHA} and {SSHA} are not supported) |
| LdapRealm - LDAP simple bind | RFC 4513 §5.1.1 | **Compliant** | `LdapRealm.passwordMatch()` performs search-then-bind |
| LdapRealm - LDAP search filter | RFC 4515 | **Compliant** | `LdapRealm.userFilter()` with placeholder substitution |
| LdapRealm - SASL bind | RFC 4513 §5.2 | **Compliant** | `saslMechanism()` enables SASL for service and user binds via `SaslUtils.createClient()` (PLAIN, EXTERNAL, GSSAPI; CRAM-MD5 and DIGEST-MD5 are rejected) |

---

## OAuth 2.0 - RFC 6749 / RFC 7662 / RFC 6750

| Requirement | Section | Status | Notes |
|---|---|---|---|
| Token introspection request | RFC 7662 §2.1 | **Compliant** | `OAuthRealm.validateOAuthToken()` - POST with token + client credentials |
| Token introspection response parsing | RFC 7662 §2.2 | **Compliant** | `IntrospectionResponseHandler` - active, username, sub, scope, exp |
| Bearer token validation | RFC 6750 §2.1 | **Compliant** | `OAuthRealm.validateBearerToken()` delegates to introspection |
| Scope checking | RFC 6749 §3.3 | **Compliant** | `OAuthRealm.hasRequiredScopes()` / `hasRoleByScopes()` with configurable scope-to-role mapping |
| Token caching | - | **Compliant** | Configurable TTL cache with size limits and cleanup |
| Client credential authentication to introspection endpoint | RFC 7662 §2.1 | **Compliant** | Basic auth with client_id / client_secret |
| Local JWT validation | RFC 7519 | **Compliant** | `OAuthRealm.validateJWT()` - HS256, RS256, ES256; exp/nbf/iss/aud claims |
| Token expiration check | RFC 7662 §2.2 (exp field) | **Compliant** | `TokenValidationResult.isExpired()` checks exp timestamp |

### Out of scope (documented non-goals)

Gumdrop validates bearer access tokens as a **resource server** only. It is
not an OAuth 2.0 authorisation server and does not implement the grants or
extensions below. This is intentional; see `web/security.html#oauth-non-goals`.

| RFC | Title | Status | Notes |
|-----|-------|--------|-------|
| RFC 6749 §4.1 | Authorisation code grant (issuer) | N/A | No in-tree authorise/token endpoints; use an external AS |
| RFC 7636 | PKCE | Won't implement | No authorisation-code issuance in gumdrop |
| RFC 9449 | DPoP | Won't implement | No planned sender-constrained bearer expansion |

---

## SOCKS Proxy

### Applicable RFCs

| RFC | Title | Status |
|-----|-------|--------|
| RFC 1928 | SOCKS Protocol Version 5 | Core |
| RFC 1929 | Username/Password Authentication for SOCKS V5 | Implemented |
| RFC 1961 | GSS-API Authentication Method for SOCKS Version 5 | Implemented |
| - | SOCKS4 Protocol (de facto standard) | Implemented |
| - | SOCKS4a Extension (de facto standard) | Implemented |

---

### RFC 1928 - SOCKS Protocol Version 5

#### Section 3 - Procedure for TCP-based Clients (Method Negotiation)

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Client sends VER + NMETHODS + METHODS | §3 | **Compliant** | `SocksProtocolHandler.handleSOCKS5MethodNegotiation()` parses client greeting; `SocksClientHandler.sendSOCKS5MethodRequest()` sends it |
| Server selects one method and responds VER + METHOD | §3 | **Compliant** | `SocksProtocolHandler.sendSOCKS5MethodSelection()` |
| VER must be 0x05 | §3 | **Compliant** | `handleVersionDetect()` checks first byte |
| Method 0x00 - NO AUTHENTICATION REQUIRED | §3 | **Compliant** | `SOCKS5_AUTH_NONE` accepted when no Realm configured |
| Method 0x01 - GSSAPI | §3 | **Compliant** | `SOCKS5_AUTH_GSSAPI` selected when GssapiServer available; see RFC 1961 |
| Method 0x02 - USERNAME/PASSWORD | §3 | **Compliant** | `SOCKS5_AUTH_USERNAME_PASSWORD` selected when Realm configured; see RFC 1929 |
| Method 0xFF - NO ACCEPTABLE METHODS | §3 | **Compliant** | Sent when no client-offered methods are supported |
| Method selection priority | §3 | **Compliant** | GSSAPI > USERNAME/PASSWORD > NONE (mirrors server security preference) |

#### Section 4 - Requests

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Request format: VER + CMD + RSV + ATYP + DST.ADDR + DST.PORT | §4 | **Compliant** | `SocksProtocolHandler.handleSOCKS5Request()` parses full request; `SocksClientHandler.sendSOCKS5ConnectRequest()` constructs it |
| CMD 0x01 CONNECT | §4 | **Compliant** | Full CONNECT flow: resolve → filter → upstream connect → relay |
| CMD 0x02 BIND | §4 | **Compliant** | `SocksProtocolHandler.handleBind()` creates `SocksBindRelay` for single-use accept; see BIND procedure below |
| CMD 0x03 UDP ASSOCIATE | §4, §7 | **Compliant** | `SocksProtocolHandler.handleUDPAssociate()` creates `SocksUdpRelay` with per-association UDP ports; see §7 below |
| RSV byte MUST be 0x00 | §4 | **Compliant** | Consumed and ignored on parse; set to 0x00 on send |
| Reply after CONNECT success: relay data bidirectionally | §4 | **Compliant** | `SocksRelay` handles bidirectional forwarding after success reply |

#### Section 4 - BIND procedure

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| BIND request uses same format as CONNECT (VER + CMD + RSV + ATYP + DST.ADDR + DST.PORT) | §4 | **Compliant** | Parsed by the same `handleSOCKS5Request()` / `handleSOCKS4Request()` code paths |
| DST.ADDR and DST.PORT used to evaluate the BIND request | §4 | **Compliant** | DST.ADDR used for incoming peer IP validation; custom `BindHandler` receives the full request |
| First reply: BND.ADDR/BND.PORT of the listen socket | §4 | **Compliant** | `SocksBindRelay.start()` binds ephemeral port; reply sent via `sendSOCKS5ReplyWithPort` / `sendSOCKS4ReplyWithAddr` |
| Second reply: BND.ADDR/BND.PORT of the connecting peer | §4 | **Compliant** | Sent in `onBindAccepted()` with the accepted peer's address and port |
| After second reply: bidirectional relay | §4 | **Compliant** | Standard `SocksRelay` handles data forwarding with backpressure and metrics |
| Server validates incoming peer IP against DST.ADDR | §4 | **Compliant** | `SocksBindRelay.accepted()` validates source IP unless DST.ADDR was 0.0.0.0 |

#### Section 5 - Addressing

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| ATYP 0x01 - IPv4 (4 octets) | §5 | **Compliant** | Server and client both handle IPv4 addresses |
| ATYP 0x03 - DOMAINNAME (1-octet length + FQDN) | §5 | **Compliant** | Server resolves via async `DnsResolver`; client sends for proxy-side resolution |
| ATYP 0x04 - IPv6 (16 octets) | §5 | **Compliant** | Server and client both handle IPv6 addresses |
| Unrecognized ATYP | §5 | **Compliant** | Server replies REP=0x08 (address type not supported); client reports error |

#### Section 6 - Replies

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Reply format: VER + REP + RSV + ATYP + BND.ADDR + BND.PORT | §6 | **Compliant** | `SocksProtocolHandler.sendSOCKS5Reply()` constructs full reply |
| REP 0x00 - succeeded | §6 | **Compliant** | Sent after upstream connection established |
| REP 0x01 - general SOCKS server failure | §6 | **Compliant** | Used when max relays exceeded or upstream I/O error |
| REP 0x02 - connection not allowed by ruleset | §6 | **Compliant** | Used when CIDR destination filter blocks the request |
| REP 0x03 - network unreachable | §6 | **Defined** | Constant defined in `SocksConstants` |
| REP 0x04 - host unreachable | §6 | **Compliant** | Used when DNS resolution fails |
| REP 0x05 - connection refused | §6 | **Compliant** | Used when upstream connect fails |
| REP 0x06 - TTL expired | §6 | **Defined** | Constant defined in `SocksConstants` |
| REP 0x07 - command not supported | §6 | **Compliant** | Used for unrecognized command values |
| REP 0x08 - address type not supported | §6 | **Compliant** | Used for unrecognized ATYP values |
| BND.ADDR + BND.PORT in success reply | §6 | **Compliant** | Server-bound address and port included in reply |

#### Section 7 - Procedure for UDP-based clients

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| UDP ASSOCIATE reply contains BND.ADDR + BND.PORT for client-facing UDP | §7 | **Compliant** | `SocksProtocolHandler.handleUDPAssociate()` replies with the ephemeral port from `SocksUdpRelay` |
| UDP request header: RSV (2) + FRAG (1) + ATYP (1) + DST.ADDR (variable) + DST.PORT (2) + DATA | §7 | **Compliant** | `SocksUDPHeader.parse()` and `SocksUDPHeader.encode()` implement the full header codec |
| ATYP 0x01 (IPv4), 0x03 (DOMAINNAME), 0x04 (IPv6) in UDP header | §7 | **Compliant** | All three address types parsed and encoded |
| FRAG field: implementations not supporting fragmentation MUST drop datagrams with FRAG != 0x00 | §7 | **Compliant** | `SocksUdpRelay` silently drops fragmented datagrams per spec |
| Server MUST know expected source IP and drop datagrams from unexpected sources | §7 | **Compliant** | Source IP validated against DST.ADDR from request (or TCP remote address if 0.0.0.0) |
| Association terminates when TCP control connection terminates | §7 | **Compliant** | `SocksProtocolHandler.disconnected()` closes the `SocksUdpRelay` when TCP closes |
| Response datagrams encapsulated with UDP request header (source host as DST.ADDR/DST.PORT) | §7 | **Compliant** | `SocksUdpRelay.UpstreamHandler` encapsulates responses via `SocksUDPHeader.encode()` |
| Server relays datagrams silently, dropping those it cannot or will not relay | §7 | **Compliant** | Blocked destinations and DNS failures result in silent drop |
| DOMAINNAME resolution for UDP destinations | §7 | **Compliant** | Async resolution via `DnsResolver.forLoop()` |

---

### RFC 1929 - Username/Password Authentication for SOCKS V5

#### Section 2 - Sub-negotiation

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Sub-negotiation version 0x01 | §2 | **Compliant** | `SOCKS5_AUTH_USERPASS_VERSION = 0x01` |
| Client sends VER + ULEN + UNAME + PLEN + PASSWD | §2 | **Compliant** | `SocksProtocolHandler.handleSOCKS5UsernamePassword()` parses; `SocksClientHandler.sendUsernamePassword()` sends |
| ULEN: 1–255 octets | §2 | **Compliant** | Length read as unsigned byte |
| PLEN: 1–255 octets | §2 | **Compliant** | Length read as unsigned byte |
| Server responds VER + STATUS | §2 | **Compliant** | `SocksProtocolHandler.sendSOCKS5AuthResult()` |
| STATUS 0x00 = success | §2 | **Compliant** | Proceeds to SOCKS5 request phase |
| STATUS != 0x00 = failure, MUST close connection | §2 | **Compliant** | Server sends failure status and closes; client detects and reports error |
| Credentials verified against Realm | §2 | **Compliant** | `Realm.passwordMatch()` validates credentials |

---

### RFC 1961 - GSS-API Authentication Method for SOCKS Version 5

#### Section 3 - GSS-API Authentication Message Format

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Frame format: VER(0x01) + MTYP + LEN(2) + TOKEN(var) | §3 | **Compliant** | `SocksProtocolHandler.handleSOCKS5GSSAPI()` parses; `sendSOCKS5GSSAPIToken()` constructs |
| MTYP 0x01 - authentication message | §3 | **Compliant** | `SOCKS5_GSSAPI_MSG_AUTH = 0x01` |
| MTYP 0x02 - per-message encapsulation | §3, §5 | **Defined** | Constant defined for completeness; per-message encapsulation intentionally unsupported (see §5 below) |

#### Section 4 - Security Context Establishment

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Multi-round-trip token exchange | §4 | **Compliant** | Loop in `handleSOCKS5GSSAPI()` continues until `isContextEstablished()` |
| Server sends final token when context established | §4 | **Compliant** | Server token sent before transitioning to request phase |
| Failure indicated by 0xFF status | §4 | **Compliant** | `sendSOCKS5GSSAPIFailure()` sends VER + 0xFF + LEN=0 |
| Principal extracted after context establishment | §4 | **Compliant** | `Realm.mapKerberosPrincipal()` maps GSS principal to local user |

#### Section 5 - Per-message Encapsulation

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Per-message integrity/confidentiality protection | §5 | **Intentionally unsupported** | Server negotiates `SECURITY_LAYER_NONE` during GSSAPI setup (RFC 4752 §3.1); confidentiality and integrity are provided by TLS at the transport layer. Constant `SOCKS5_GSSAPI_MSG_ENCAPSULATION` defined for completeness. |

---

### SOCKS4 Protocol (de facto standard)

#### Request Format

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Request: VER(0x04) + CD + DSTPORT(2) + DSTIP(4) + USERID + NULL | §Request | **Compliant** | `SocksProtocolHandler.handleSOCKS4Request()` parses; `SocksClientHandler.sendSOCKS4Connect()` constructs |
| CD=1 CONNECT | §Request | **Compliant** | Full CONNECT flow supported |
| CD=2 BIND | §Request | **Compliant** | `SocksProtocolHandler.handleBind()` creates `SocksBindRelay` with `RawAcceptHandler`; two-reply flow with peer validation |
| USERID null-terminated | §Request | **Compliant** | `readNullTerminatedString()` in ISO 8859-1 encoding |
| USERID passed through in `SocksRequest` | §Request | **Compliant** | Available to `ConnectHandler` for custom authorisation |

#### Reply Format

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Reply: VN(0x00) + CD + DSTPORT(2) + DSTIP(4) | §Reply | **Compliant** | `SocksProtocolHandler.sendSOCKS4Reply()` |
| CD=0x5a (90) - request granted | §Reply | **Compliant** | Sent after successful upstream connection |
| CD=0x5b (91) - request rejected or failed | §Reply | **Compliant** | Used for all error cases |
| CD=0x5c (92) - identd not reachable | §Reply | **Defined** | Constant defined in `SocksConstants`; not sent (no identd integration) |
| CD=0x5d (93) - identd userid mismatch | §Reply | **Defined** | Constant defined in `SocksConstants`; not sent (no identd integration) |

---

### SOCKS4a Extension (de facto standard)

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| DSTIP = 0.0.0.x (x != 0) triggers server-side DNS | - | **Compliant** | `handleSOCKS4Request()` detects magic IP; hostname follows after userid NULL |
| Hostname appended after USERID NULL terminator | - | **Compliant** | `readNullTerminatedString()` reads hostname |
| Server resolves hostname before connecting | - | **Compliant** | Async resolution via `DnsResolver.forLoop()` |
| Client sends 0.0.0.1 + hostname for domain targets | - | **Compliant** | `SocksClientHandler.sendSOCKS4Connect()` uses SOCKS4a for unresolvable/IPv6 destinations |

---

### SOCKS Client (RFC 1928, RFC 1929, SOCKS4/4a)

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Client method negotiation (SOCKS5) | RFC 1928 §3 | **Compliant** | `SocksClientHandler.sendSOCKS5MethodRequest()` offers NO_AUTH and/or USERNAME_PASSWORD |
| Client username/password auth (SOCKS5) | RFC 1929 §2 | **Compliant** | `SocksClientHandler.sendUsernamePassword()` sends sub-negotiation |
| Client CONNECT request (SOCKS5) | RFC 1928 §4 | **Compliant** | `SocksClientHandler.sendSOCKS5ConnectRequest()` with IPv4/IPv6/DOMAINNAME |
| Client reply parsing (SOCKS5) | RFC 1928 §6 | **Compliant** | `SocksClientHandler.handleSOCKS5Reply()` handles all ATYP variants |
| Client CONNECT request (SOCKS4/4a) | SOCKS4 §Request | **Compliant** | `SocksClientHandler.sendSOCKS4Connect()` with SOCKS4a fallback |
| Client reply parsing (SOCKS4) | SOCKS4 §Reply | **Compliant** | `SocksClientHandler.handleSOCKS4Reply()` checks CD=0x5a |
| Composable handler wrapping | - | **Compliant** | `SocksClientHandler` wraps any `ProtocolHandler` for transparent tunneling |

---

## MASQUE - Proxying UDP in HTTP (RFC 9298)

### Applicable RFCs

| RFC | Title | Status |
|-----|-------|--------|
| RFC 9298 | Proxying UDP in HTTP | Implemented |

Server-side and client-side, across HTTP/1.1, HTTP/2, and HTTP/3. The
client is available both as a low-level API per transport
(`Http3ClientHandler#connectUdp`, `HttpClient#connectUdp`) and as the
high-level `ConnectUdpClient` facade, which negotiates the transport
automatically (DNS HTTPS-record discovery, cached Alt-Svc, HTTP/2 ALPN,
HTTP/1.1 fallback) the same way `WebSocketClient` does for WebSocket.

### RFC 9298 - Proxying UDP in HTTP

#### Section 3 - UDP Proxying Request

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| URI Template `/.well-known/masque/udp/{target_host}/{target_port}/` | §3 | **Compliant** | `ConnectUdpTarget.parse()` / `.encode()` |
| Percent-encoding of target_host (e.g. IPv6 literals) | §3 | **Compliant** | `ConnectUdpTarget` strict percent-decode/encode |
| HTTP/2 and HTTP/3: Extended CONNECT (`:method: CONNECT`, `:protocol: connect-udp`) | §3 | **Compliant** | `Stream.acceptConnectUdp()` (H2), `H3Stream.acceptConnectUdp()` (H3); mirrors RFC 8441 WebSocket |
| HTTP/1.1: HTTP Upgrade with `Upgrade: connect-udp` (RFC 9110 §7.8) | §3 | **Compliant** | `Stream.acceptConnectUdp()` HTTP/1.1 branch sends `101 Switching Protocols` and calls `HttpConnectionLike.switchToStreamTunnelMode()` |
| 2xx response accepts the request (H2/H3) | §3 | **Compliant** | `200` sent via `sendResponseHeaders`/`flushHeaders` before any datagram relay begins |
| `Capsule-Protocol: ?1` request header required | §3 | **Compliant** | `Capsule.capsuleProtocolEnabled()`; missing/false header rejected with `400` |
| Non-2xx / malformed request rejected | §3 | **Compliant** | `ConnectUdpRequestHandler.rejectRequest()`: `400` (malformed), `403` (policy-denied target), `502` (DNS failure or upstream socket error) |

#### Section 3 - Client

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| HTTP/3: Extended CONNECT request (`:method: CONNECT`, `:protocol: connect-udp`) | §3 | **Compliant** | `Http3ClientHandler.connectUdp()`; mirrors `connectWebSocket()`'s `SETTINGS_ENABLE_CONNECT_PROTOCOL` gate |
| HTTP/2: Extended CONNECT request | §3 | **Compliant** | `ConnectUdpClient` sends via the generic `HttpRequest` API (`:protocol` is just another header at that layer), same as `WebSocketClient#connectExtendedConnect`; response handled by `H2ConnectUdpResponseHandler` |
| HTTP/1.1: HTTP Upgrade request (`Upgrade: connect-udp`, RFC 9110 §7.8) | §3 | **Compliant** | `ConnectUdpClientProtocolHandler.handleProtocolSwitch()`, mirroring `WebSocketClientProtocolHandler`'s use of the same extension hook |
| `Capsule-Protocol: ?1` request header | §3 | **Compliant** | Sent on every transport's request |
| `2xx`/`101` response accepted, rejection reported as a failure | §3 | **Compliant** | `H3ClientConnectUdpResponseHandler`/`H2ConnectUdpResponseHandler` (ordinary `HttpResponseHandler`s), `ConnectUdpClientProtocolHandler` (H1.1) |
| Automatic transport negotiation | §3 | **Compliant** | `ConnectUdpClient`: DNS HTTPS-record discovery, cached Alt-Svc, HTTP/2 ALPN, HTTP/1.1 fallback - mirrors `WebSocketClient` |

#### Section 4 - Context IDs and Capsules

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Context ID prefix on every HTTP Datagram | §4 | **Compliant** | `HttpDatagramContext.encode()`/`.decode()` (see also RFC 9297) |
| Context ID 0 reserved for UDP payloads (no capsule type) | §4 | **Compliant** | `HttpDatagramContext.REGISTERED_CONTEXT_ID`; non-zero context IDs dropped |

#### Section 5 - UDP Proxying

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Client-to-target datagram relay | §5 | **Compliant** | `ConnectUdpRelay.receiveDatagram()` forwards decoded payload to a connected `UdpEndpoint` |
| Target-to-client datagram relay | §5 | **Compliant** | `ConnectUdpRelay.UpstreamHandler.receive()` re-encodes with Context ID 0 and calls `HttpResponse.sendDatagram()` |
| Client-side outbound datagrams | §5 | **Compliant** | `ConnectUdpSession.sendDatagram()`, capsule-framed (RFC 9297 §3.5) on every transport - for HTTP/3 this works whether or not native QUIC DATAGRAM is negotiated |
| Client-side inbound datagrams | §5 | **Compliant** | `H3ClientConnectUdpResponseHandler`/`H2ConnectUdpResponseHandler`/`ConnectUdpClientProtocolHandler`'s `datagramReceived()`; HTTP/3 delivers via either native QUIC DATAGRAM or the capsule fallback - `H3ClientStream` dispatches both identically |
| Target address/port fixed for the life of the request (single target, not per-datagram) | §5 | **Compliant** | One `UdpTransportFactory.connect()` upstream socket per accepted request |
| Idle relay teardown | §5 | **Compliant** (implementation choice, not RFC-mandated) | `ConnectUdpRelay` closes after a configurable idle timeout (default 5 minutes) with no traffic in either direction |
| Target approval before relaying | §9 (Security Considerations) | **Compliant** | `ConnectUdpPolicy` - deliberately no permissive default implementation, to avoid an open relay by default |

---

## MASQUE - Proxying IP in HTTP (RFC 9484)

### Applicable RFCs

| RFC | Title | Status |
|-----|-------|--------|
| RFC 9484 | Proxying IP in HTTP | Implemented |

Server-side and client-side, across HTTP/1.1, HTTP/2, and HTTP/3. The
client is available both as a low-level API per transport
(`Http3ClientHandler#connectIp`, `HttpClient#connectIp`) and as the
high-level `ConnectIpClient` facade, which negotiates the transport
automatically the same way `ConnectUdpClient`/`WebSocketClient` do.

### RFC 9484 - Proxying IP in HTTP

#### Section 3/4.6 - IP Proxying URI Template

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| URI Template `/.well-known/masque/ip/{target}/{ipproto}/` | §3 | **Compliant** | `ConnectIpTarget.parse()` / `.encode()` |
| Wildcard (`"*"`) target/ipproto for "unspecified" | §4.6 | **Compliant** | `ConnectIpTarget.WILDCARD`, `isTargetUnspecified()`/`isIpProtoUnspecified()` - the common case for IP proxying, unlike RFC 9298's always-concrete target |
| IPv6 prefix colons percent-encoded; prefix length's `"/"` percent-encoded as `"%2F"` | §4.6 | **Compliant** | `UriSegmentCodec` (shared with `ConnectUdpTarget`) - encodes/decodes any non-unreserved character, so both rules fall out of the same codec with no CONNECT-IP-specific logic |
| `ipproto` as decimal Internet Protocol Number `[0, 255]` | §4.6 | **Compliant** | `ConnectIpTarget` validates range; `target` itself is decoded but not further interpreted (a policy/forwarding-layer concern) |

#### Section 4.4/4.2 - Extended CONNECT / HTTP Upgrade Request

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| HTTP/2 and HTTP/3: Extended CONNECT (`:method: CONNECT`, `:protocol: connect-ip`) | §4.4/§4.5 | **Compliant** | `Stream.acceptConnectIp()` (H2), `H3Stream.acceptConnectIp()` (H3) - both share their implementation with `acceptConnectUdp()`, differing only in the `:protocol`/`Upgrade` token |
| HTTP/1.1: HTTP Upgrade with `Upgrade: connect-ip` (RFC 9110 §7.8) | §4.2 | **Compliant** | `Stream.acceptConnectIp()` HTTP/1.1 branch sends `101 Switching Protocols` and calls `HttpConnectionLike.switchToStreamTunnelMode()` |
| 2xx response accepts the request (H2/H3) | §4.4/§4.5 | **Compliant** | `200` sent via `sendResponseHeaders`/`flushHeaders` before any packet forwarding begins |
| `Capsule-Protocol: ?1` request header required | §4.2–4.5 | **Compliant** | `Capsule.capsuleProtocolEnabled()`; missing/false header rejected with `400` |
| Non-2xx / malformed request rejected | §4 | **Compliant** | `ConnectIpRequestHandler`: `400` (malformed), `403` (policy-denied target) |

#### Section 4 - Client

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| HTTP/3: Extended CONNECT request | §4.4 | **Compliant** | `Http3ClientHandler.connectIp()`; mirrors `connectUdp()`'s `SETTINGS_ENABLE_CONNECT_PROTOCOL` gate |
| HTTP/2: Extended CONNECT request | §4.4 | **Compliant** | `ConnectIpClient` sends via the generic `HttpRequest` API, same as `ConnectUdpClient#connectExtendedConnect`; response handled by `H2ConnectIpResponseHandler` |
| HTTP/1.1: HTTP Upgrade request (`Upgrade: connect-ip`) | §4.2 | **Compliant** | `ConnectIpClientProtocolHandler.handleProtocolSwitch()`, mirroring `ConnectUdpClientProtocolHandler`'s use of the same extension hook |
| `Capsule-Protocol: ?1` request header | §4.2–4.5 | **Compliant** | Sent on every transport's request |
| `2xx`/`101` response accepted, rejection reported as a failure | §4 | **Compliant** | `H3ClientConnectIpResponseHandler`/`H2ConnectIpResponseHandler` (ordinary `HttpResponseHandler`s), `ConnectIpClientProtocolHandler` (H1.1) |
| Automatic transport negotiation | §4 | **Compliant** | `ConnectIpClient`: DNS HTTPS-record discovery, cached Alt-Svc, HTTP/2 ALPN, HTTP/1.1 fallback - mirrors `ConnectUdpClient`/`WebSocketClient` |

#### Section 4.7 - Capsules

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| `ADDRESS_ASSIGN` (0x01): server-to-client, zero or more `Address` records | §4.7.1 | **Compliant** | `ConnectIpAddress.TYPE_ADDRESS_ASSIGN`, `.encodeList()`/`.decodeList()`; sent via `ConnectIpSession.sendAddressAssign()` |
| `ADDRESS_REQUEST` (0x02): client-to-server, one or more `Address` records, non-zero unique Request ID | §4.7.2 | **Compliant** | `ConnectIpAddress.TYPE_ADDRESS_REQUEST`; delivered to `IpPacketHandler.addressRequested()` via `ConnectIpRequestHandler.capsuleReceived()`, using `HttpRequestHandler`'s already-generic capsule-delivery path (RFC 9297) |
| `ROUTE_ADVERTISEMENT` (0x03): server-to-client, zero or more non-overlapping `IP Address Range` records | §4.7.3 | **Compliant** | `ConnectIpRoute.TYPE_ROUTE_ADVERTISEMENT`, `.encodeList()`/`.decodeList()`; sent via `ConnectIpSession.sendRouteAdvertisement()` |
| `Address`/`IP Address Range` wire format (Request ID varint, IP Version octet, 32/128-bit address, prefix length/protocol octet) | §4.7.1–4.7.3 | **Compliant** | Exact field widths/order per the RFC's packet diagrams |
| Unknown capsule types ignored | RFC 9297 §3.2 | **Compliant** | `ConnectIpRequestHandler.capsuleReceived()` only reacts to `ADDRESS_REQUEST`; `HttpRequestHandler.capsuleReceived()`'s own default is a no-op |
| Client-side `ADDRESS_ASSIGN`/`ROUTE_ADVERTISEMENT` delivery | §4.7.1/§4.7.3 | **Compliant** | `H3ClientConnectIpResponseHandler.capsuleReceived()` (via `H3ClientStream`'s already-generic per-capsule dispatch), `H2ConnectIpResponseHandler`/`ConnectIpClientProtocolHandler` (manual `CapsuleParser`, since H1.1/H2 have no such generic dispatch) |
| Client-side `ADDRESS_REQUEST` sending | §4.7.2 | **Compliant** | `ConnectIpClientSession.sendAddressRequest()` on every transport |

#### Section 6 - HTTP Datagram Payload Format

| Requirement | Section | Status | Notes |
|-------------|---------|--------|-------|
| Context ID 0 carries a full IP packet (IPv4 or IPv6) | §6 | **Compliant** | `HttpDatagramContext.REGISTERED_CONTEXT_ID`; shared codec with RFC 9298 (RFC 9484 §5 references RFC 9298 §5's Context ID mechanism directly) |
| Client-to-server packet delivery | §6 | **Compliant** | `ConnectIpRequestHandler.datagramReceived()` decodes and forwards to `IpPacketHandler.packetReceived()` |
| Server-to-client packet delivery | §6 | **Compliant** | `ConnectIpSession.sendPacket()` |
| Client-side outbound packets | §6 | **Compliant** | `ConnectIpClientSession.sendPacket()`, capsule-framed (RFC 9297 §3.5) on every transport - for HTTP/3 this works whether or not native QUIC DATAGRAM is negotiated |
| Client-side inbound packets | §6 | **Compliant** | `H3ClientConnectIpResponseHandler`/`H2ConnectIpResponseHandler`/`ConnectIpClientProtocolHandler`'s `datagramReceived()`/`packetReceived()`; HTTP/3 delivers via either native QUIC DATAGRAM or the capsule fallback - `H3ClientStream` dispatches both identically |

#### Forwarding backend

| Requirement | Status | Notes |
|-------------|--------|-------|
| Pluggable IP packet forwarding, no built-in kernel TUN/raw-socket dependency | **Compliant** (design choice per the filed issue) | `IpPacketHandler` is a pure SPI - gumdrop core supplies the HTTP-level tunnel accept/capsule/datagram plumbing only; a test echo, userspace forwarder, or out-of-tree TUN/raw-socket adapter all implement the same interface |
| Target scope approval before accepting | §9 (Security Considerations, by analogy with RFC 9298 §9) | **Compliant** | `ConnectIpPolicy` - deliberately no permissive default implementation |
