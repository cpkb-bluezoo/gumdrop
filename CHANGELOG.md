# Changelog

All notable changes to Gumdrop will be documented in this file.

This project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [3.6.0] - 2027-01-01

This release prepares for NIST's retirement of 256-bit elliptic curves, which
it disallows for new protection after 31 December 2027. It adds P-521, lets
TLS 1.2 avoid the 256-bit curves, warns at start-up once they are disallowed,
and offers FIPS deployments an opt-in to post-quantum key exchange.

Before upgrading, read **Changed**: the default key exchange groups and the key
shares a client sends are different, and HTTP/3 and DNS over QUIC servers no
longer ask every new client for a Retry.

### Changed

- **The default key exchange groups put 384-bit groups first**: now
  `SecP384r1MLKEM1024`, `X25519MLKEM768`, `secp384r1`, `x25519`, `secp256r1`,
  where they were `X25519MLKEM768`, `x25519`, `secp256r1`, `secp384r1`. NIST
  disallows 256-bit elliptic curves for new protection after
  31 December 2027. A server answers with its most preferred group among those
  the client sent a key share for, so a client that sends only
  `X25519MLKEM768`, as browsers do, still gets it without a retry. A client
  still advertises every group but sends key shares only for `X25519MLKEM768`
  and `secp384r1` (all of its groups if it is configured with neither), and
  generates another only if a server asks for it, which keeps its first
  message smaller; a server that accepts neither of those groups costs it one
  round trip. Set `named-groups` to restore the earlier order.
- **TLS and DTLS 1.3 servers now use a group the client sent a key share
  for**, as QUIC servers already did, before asking for a share of a more
  preferred group with a HelloRetryRequest.
- **`Http3Listener` and `DoQListener` no longer ask every new client for a
  Retry by default.** They ask for it only while connections that never prove
  their address pile up (below), which keeps a first connection one round trip
  shorter. A server that wants every new client asked sets `requireRetry(true)`,
  as it could before; with QUIC-LB configured it is still required, and
  `requireRetry(false)` is still refused. `Http3Listener.isRequireRetry` and
  `DoQListener.isRequireRetry` now answer false by default.

### Added

- **FIPS mode can admit the NIST-curve hybrid key exchange groups, as an
  opt-in.** The FIPS profile excludes every hybrid, because a hybrid's shared
  secret is combined outside the validated module, which leaves a FIPS
  deployment with no post-quantum key exchange while the NIST curves it relies
  on are retired. `GumdropConfig.fipsHybridKeyExchange(true)`, or
  `-Dgumdrop.fipsHybridKeyExchange=true`, admits `SecP256r1MLKEM768` and
  `SecP384r1MLKEM1024`; the provider must supply ML-KEM-768 and ML-KEM-1024,
  or the runtime does not boot. `X25519MLKEM768` stays excluded, TLS 1.2 never
  has a hybrid, and a client without `X25519MLKEM768` now sends a key share
  for the first other hybrid it lists. Off by default: nothing changes
  unless it is turned on.
- **A server warns, when it starts, if it is configured to use cryptography
  that NIST has disallowed.** NIST disallows elliptic curves below 384 bits
  (P-256, X25519, Ed25519) for new protection after 31 December 2027. From
  the following day a TCP, DTLS or QUIC server logs one warning if its key
  exchange groups include `x25519` or `secp256r1`, the default list
  included, and one if its certificate key is ECDSA on P-256 or Ed25519. A
  TLS 1.2 server warns unless it is limited to `secp384r1` or `secp521r1`.
  Hybrid groups, clients, keys that only verify and certificates chosen per
  name are not checked, and nothing is logged for what is only deprecated.
  `TransportFactory.setWarnDisallowedCrypto(false)` or
  `-Dgumdrop.warnDisallowedCrypto=false` turns it off. The messages are in
  the languages of the others.
- **`secp521r1` (P-521) is supported**, as a key exchange group and, with
  `ecdsa_secp521r1_sha512`, as a certificate key, so a server or client
  certificate on P-521 now completes a handshake where it used to be refused
  as an unsupported key type. It is not in the default group lists.
  FIPS mode permits it.
- **TLS 1.2 and DTLS 1.2 accept `secp384r1` and `secp521r1` in
  `named-groups`**, next to `x25519` and `secp256r1`, so a configuration can
  avoid 256-bit curves. The defaults are unchanged.
- **A QUIC server asks for Retry while forged addresses pile up.** With
  `requireRetry` off, a server engine counts the connections it serves that
  have not proved their address `retryStaleAfterMs` (three seconds) after they
  began; a real client proves it a round trip after its first Initial, by
  answering with a Handshake packet or showing a token, and one at a forged
  address never does. At `retryStaleLimit` of them (32) it answers every
  Initial that carries no valid token with a Retry, until there have been
  fewer for `retryHoldMs` (a minute). A line is logged, in the languages of
  the other messages, when it begins and when it ends. Each engine counts its
  own connections, once a second at most, and `QuicEngine.isRetryPressured`
  says whether it is asking. A client with a NEW_TOKEN is not asked. The three
  settings are on `QuicTransportFactory` (`setRetryStaleLimit`,
  `setRetryStaleAfterMs`, `setRetryHoldMs`; a limit of zero turns this off)
  and on `Http3Listener` and `DoQListener` (`retryStaleLimit`,
  `retryStaleAfterMs`, `retryHoldMs`; XML `retry-stale-limit`,
  `retry-stale-after-ms`, `retry-hold-ms`). The first few forged Initials are
  still answered with a handshake flight before enough have gone stale to be
  counted.

## [3.5.0] - 2026-12-20

This release fixes a way for any client to exhaust an HTTP server's memory,
present since 3.0.0, so upgrading is recommended. It also adds to QUIC and
raises HTTP/3 throughput considerably.

Before upgrading, note that HTTP/3 handlers may now run on any worker loop,
that `sendDatagram` refuses a payload too large for one packet, and that
`CongestionAlgorithm` has a new constant.

### Security

- **HTTP/1.1 connections kept something for every request they had carried.**
  A priority entry was recorded for each request and never removed, so a
  client could grow the server's memory without limit by keeping one
  connection open and sending requests on it. HTTP/2 removed its entries, but
  the table holding them still doubled however few were in use. Both affect
  3.0.0 to 3.4.0.

### Added

- **QUIC explicit congestion notification.** Datagrams are marked ECT(0) once
  the handshake is confirmed, each path is validated, and a rise in the peer's
  congestion count slows the sender as a loss would. On by default;
  `ecn(false)` on `Http3Listener` or `DoQListener` turns it off.
  The marks of received datagrams are read, and reported to the peer, on
  64-bit Linux (amd64, aarch64) when the JVM is run with
  `--enable-native-access` (`ALL-UNNAMED`, or `org.bluezoo.gumdrop.core` on the
  module path). Without it nothing is reported, and a peer's marking towards
  gumdrop stops.
- **QUIC BBR congestion control** (BBRv3, draft-ietf-ccwg-bbr-07), chosen with
  `congestionControl("bbr")` on `Http3Listener` or `DoQListener`, or
  `setCongestionControl(CC_BBR)` on the transport factory. CUBIC remains the
  default. `CongestionAlgorithm` has a new constant, `BBR`, so an exhaustive
  switch over it needs a case for it. See `docs/QUIC-BBR.md`.
- **QUIC client-initiated migration.** `QuicConnection.migrate(localAddress,
  handler)` moves a client connection to a new local address. The old path stays
  in use until the new one is validated.
- **QUIC connection IDs are replaced when retired**, so that a peer can migrate
  more than once.
- **QUIC path MTU discovery.** A connection probes its path once the handshake
  is confirmed and sends datagrams of up to 1452 bytes where they get through,
  instead of 1200. Sockets now send with don't-fragment, and nothing is probed
  where the platform cannot. A path that stops carrying the larger size drops
  back to 1200 and is searched again. `pathMtuDiscovery(false)` on
  `Http3Listener` or `DoQListener` turns probing off.
- **QUIC clients present NEW_TOKEN tokens.** The token a server sends is kept
  in a `QuicTokenStore` and presented once on the next connection to it, so a
  returning client needs no Retry. The default store is in memory and shared by
  the process; `QuicTransportFactory.setTokenStore` replaces it.
- **QUIC servers send NEW_TOKEN.** A client that presents the token on a later
  connection, from the same IP address, needs no Retry. `Http3Listener` and
  `DoQListener` gain `newTokenLifetimeMs` (default one day) and
  `addressTokenKeyFile`, which lets tokens survive a restart and work across a
  cluster.
- **QUIC listeners can ask clients not to migrate.** `disableActiveMigration`
  on `Http3Listener` and `DoQListener` (XML `disable-active-migration`) sends
  the `disable_active_migration` transport parameter, which is now also decoded.

### Fixed

- The `Server` field and telemetry gave the version as 3.1.

- TLS and DTLS treated a `user_canceled` alert as a failure: a warning was
  logged, the application was told of an error and the `close_notify` that
  follows was never read. Java's TLS closes this way, so ordinary
  disconnections were reported as errors.

- Scheduling a timer woke the timer thread even when the new timer was not the
  next one due. An HTTP/3 server arms several for every request, and waking the
  thread for each cost more than half its throughput.

- HTTP/3: a server under load kept every finished request in memory until a
  response stall timer expired, and most of its time went on managing those
  timers. A QUIC stream whose response was still queued when both directions
  closed was also never told that the data had gone, so its count of unsent
  bytes stayed above zero and an `onWriteReady` callback did not run.

- QUIC checks the final size of a stream (RFC 9000 section 4.5). A
  RESET_STREAM or FIN that changes it or falls below the data received now
  closes the connection with FINAL_SIZE_ERROR, and a RESET_STREAM's final size
  counts against flow control. Data for a stream reset before it was seen is
  no longer delivered, and a RESET_STREAM for a stream only the receiver sends
  on is refused.

- HTTP/3: a response already ended was never abandoned when the client stopped
  reading it, and stayed in memory for as long as the connection did. A QUIC
  RESET_STREAM also gave the number of bytes queued as the stream's final size
  instead of the number sent, which a peer may treat as a flow control error
  and close the connection.

- **A QUIC server recovers from a NAT rebinding during a transfer.** If more
  arrived from a client's new address before it had answered the challenge
  there, the server never accepted the address as validated, and went on
  sending it no more than three times what it received. A download then slowed
  to a crawl and ended in an idle timeout.

- **QUIC rejects bad tokens and frames.** A server closes on a NEW_TOKEN from a
  client, and answers an invalid Retry token with INVALID_TOKEN instead of
  another Retry. A malformed frame, such as an empty NEW_TOKEN, now closes the
  connection with FRAME_ENCODING_ERROR; it was only logged.
- **A QUIC connection moves to a new path only when the peer does.** A server
  now switches address only for the newest packet carrying a non-probing frame,
  so a path probe or a reordered packet no longer moves the connection. A client
  now discards packets from a server address it does not know.
- **QUIC sends to a client's new address while validating it.** It sends no more
  than three times what it has received from there, challenges the old path
  too, and goes back if validation fails.
- **QUIC starts congestion state again on a new path.** A migration now resets
  the RTT estimate and pacer along with the congestion window, and keeps all
  three when only the peer's port changed.
- **QUIC DATAGRAM frames no longer make oversized packets.** A large payload, or
  many queued ones, could produce a packet over 1200 bytes. `sendDatagram` now
  returns `false` for a payload that cannot fit in one packet (a little under
  1180 bytes, depending on the connection ID), and queued datagrams are spread
  over as many packets as they need.

### Changed

- On Linux an HTTP/3 listener spreads its connections over several worker
  loops, with a socket for each sharing the port, instead of serving them
  all on one: by default one loop for each processor, up to 16, and as many
  as `Http3Listener.loops` asks for. Give the listener a selector loop to
  keep them on one.
  Handlers for HTTP/3 may now run on any worker loop, as HTTP/1.1 and
  HTTP/2 handlers do.

- HTTP/3 and other QUIC servers read the datagrams waiting on a socket as
  a batch and reply once per connection, rather than after each datagram.
  Replies share datagrams, which raises throughput considerably under load.

- **QUIC DATAGRAM frames are congestion controlled and paced** (RFC 9221
  section 5.4), as stream data is. Up to 256 wait when the path is full, after
  which `sendDatagram` returns false.

## [3.4.0] - 2026-12-13

This release is mostly the result of reviewing Gumdrop against the
vulnerabilities reported in other HTTP servers over the past year. Upgrading is
recommended. Several fixes change behaviour; check the breaking changes first.

### Breaking changes

- **DNS over HTTPS is no longer used unless listed.** The resolver's protocols
  default to `"doq,dot,udp"`; add `doh` with `DnsResolver.protocols` to keep
  using it.
- **New interface methods for pausing.** An implementation or test double of
  `HttpRequest`, `WebSocketSession`, `GrpcClientCall` or
  `WebSocketConnection.WebSocketTransport` must provide the new pause and
  resume methods (listed under Added).
- **WebSocket sends are refused while the connection is backed up.**
  `sendText` and `sendBinary` throw `IllegalStateException` instead of
  queueing without limit. Check `WebSocketSession.isReady()` and wait with
  `onReady`. Ping, pong and close are always accepted. An implementation of
  `WebSocketConnection.WebSocketTransport` must now provide `isReady()` and
  `onReady()`.
- **gRPC sends one message at a time.** Sending a message while the previous
  one has not yet gone now throws `IllegalStateException`, on the server and
  the client, instead of queueing it. Check `isReady()` and wait with
  `onReady`. `GrpcClientCall` has both methods now.
- **The server's `HttpResponse.bodyContent` may take only part of the
  buffer**, as the client's `HttpRequest.bodyContent` does. A handler that
  writes once and ends the message now loses what was not taken: while data
  remains, call it again from `onWritable`, and end once it has all gone. It used to take everything, and a response over
  4 MiB written in one call was lost. `onWritable` is now also called when
  nothing was waiting to be sent. An implementation or test double of
  `HttpResponse` must advance the buffer's position over what it takes.
- **`HttpRequest.bodyContent` returns nothing and may take only part of the
  buffer.** It takes what there is room for and advances the buffer's
  position. If data remains, call it again with the same buffer from the new
  `HttpRequest.onWritable` callback. It used to take everything, and an
  HTTP/1.1 upload over 4 MiB written in one call dropped the connection,
  leaving the server with what looked like a complete request. This applies to HTTP/1.1,
  HTTP/2 and HTTP/3.
- **The HTTP client fails a response that runs until the connection closes if
  TLS ends without `close_notify`**, since it may have been cut off. Responses
  with `Content-Length` or chunked encoding are not affected.
- **The FTP client fails a `PROT P` download or listing that ends without TLS
  `close_notify`**, even if the server then replies 226, since it may have been
  cut off. `handleTransferFailed` is called.
- **The FTP server refuses a `PROT P` upload that ends without TLS
  `close_notify`** (reply 450), since it cannot be told from one that was cut
  off. Clients that close the data connection without sending it must be
  fixed or updated.
- **`LdapRealm` no longer sends passwords unencrypted to another machine.** If
  `host` is not `localhost` or a loopback address, set `secure` or `startTLS`,
  or `allowPlaintext(true)` to keep the old behaviour; otherwise every
  operation fails.
- **The LDAP client refuses a simple bind with a name and no password.** The
  callback is told of the failure and nothing is sent. This includes an
  `LdapRealm` given a `bindDN` without a `bindPassword`; leave both unset to
  bind anonymously.
- **`LdapRealm` matches roles by name, not by substring.** The role, with any
  `rolePrefix`, must equal a whole value of the role attribute, the first
  component of a DN, or that component's value. A configuration that relied on
  matching part of a group name, or a component other than the first, has to
  name the group.
- **A `MailboxStore` publishes its changes.** `addListener(MailboxListener)` and
  `removeListener(MailboxListener)` are new abstract methods: a listener is told,
  as each change is made, of messages added and expunged, flags changed,
  mailboxes created, deleted and renamed, and subscriptions, made through any
  store of the same factory for the same user. Changes made by other programs are
  not told. An implementation of `MailboxStore` outside Gumdrop has to add the two
  methods; `MailboxChangeHub` does the bookkeeping. Maildir and mbox publish.
- **A `Mailbox` applies changes made elsewhere.** `apply(MailboxChange)` is a new
  abstract method that brings an open mailbox's view up to date without
  rescanning. An implementation outside Gumdrop has to add it.
- **A `Mailbox` gives a message's IMAP UID with `getUid(int)`.** IMAP no longer
  reads it from `getUniqueId`, which is now only the POP3 unique id. An
  implementation outside Gumdrop has to add it.
- **A `MessageDescriptor` gives its internal date.** `getInternalDate()` is a
  new abstract method, which may return null. An implementation outside Gumdrop
  has to add it.
- **A `MessageContext` matches text itself.** `headersContain` and
  `bodyContains` are new abstract methods, used by `TEXT` and `BODY` search;
  `getHeadersText` and `getBodyText` are deprecated. An implementation outside
  Gumdrop has to add the two methods.
- **A `Mailbox` reserves removal with `reserveRemoval()`.** It is a new abstract
  method. POP3 calls it at login; until that view closes, no other can expunge
  the mailbox, and it cannot be renamed or deleted. An implementation outside
  Gumdrop has to add it.
- **A `Mailbox` must stream, and the blocking way in is deprecated.**
  `openAsyncContent(int)` and `openAsyncAppend(Set, OffsetDateTime)` are now
  abstract, and neither may return `null` (an append that cannot be taken throws
  `IOException`). `getMessageContent(int)` and `getMessageTop(int, int)` are
  deprecated and, unless an implementation overrides them, read through the
  asynchronous content; `startAppendMessage`, `appendMessageContent` and
  `endAppendMessage` are deprecated. An implementation of `Mailbox` outside
  Gumdrop has to add the two methods. For a reader that must pull its input, on a
  storage thread, `AsyncMessageContent.asChannel()` gives a blocking channel over
  the content. Maildir and mbox now stream on any file system: where the
  file system has no asynchronous channels (such as an in-memory one) they read
  and write on threads of their own, and so the callbacks run on those threads.
  The consequences for the protocols: SMTP local delivery no longer buffers a
  message when it cannot stream, and answers `450` (a temporary rejection) if a
  mailbox cannot be opened; IMAP `APPEND`, POP3 `RETR` and `TOP`, and the NNTP
  article commands have no buffering fallback; and an NNTP `POST` to an mbox
  store, which was refused with `441`, is now accepted.
- **IMAP answers `BAD` to a message sequence number past the end of the mailbox** in
  `FETCH`, `STORE`, `COPY` and `MOVE` (RFC 9051 section 9). Before, it was read as the
  last message. A client that relied on that, or on a sequence number it had not
  checked against `EXISTS`, gets an error and not another message. Ranges ending in
  `*`, and UIDs that do not exist, are not errors.
- **A successful login no longer clears the failure count that leads to a lockout.**
  A client with one valid account could otherwise interleave good logins with its
  guesses and never be locked out. The count now starts again only when a lockout
  ends. This applies to every protocol that sets `maxAuthFailures` or
  `authLockoutTimeMs`, which are still off unless set. The methods that cleared it
  are removed: `Listener.recordAuthSuccess` and the three
  `AuthenticationRateLimiter.recordSuccess` methods.
- **The IMAP client does not send credentials in the clear.** `LOGIN` and
  `AUTHENTICATE` now fail with an error unless the connection is encrypted, and so
  does a `PREAUTH` greeting, so a server (or anyone on the path) that hides
  `STARTTLS` can no longer make a client log in, or take a forged greeting for a
  login, over plain TCP. `SCRAM` sends no password and is still allowed. Use
  `secure(true)` or `STARTTLS`, or call `allowCleartextAuth(true)` on `ImapClient`
  to keep the old behaviour.
- **An IMAP connection is closed after 5 failed logins.** `LOGIN` and `AUTHENTICATE`
  failures are counted per connection, and the fifth is answered with `* BYE` before
  the connection closes, so guessing has to pay for a new connection each time. Set
  `maxLoginAttempts` to another number, or 0 for no limit, to change it. This is
  apart from `maxAuthFailures`, which locks out an address across connections and
  is still off unless set.
- SASL `PLAIN` with an authzid that differs from the authcid is refused (POP3, NNTP,
  IMAP, SMTP). A client that sent an authzid naming a different user, expecting it
  to be the login name or to be ignored, must send an empty authzid or the same name.
- **The NNTP client does not send credentials in the clear.** `AUTHINFO USER`/
  `PASS` and `AUTHINFO SASL` now fail the connection unless it is encrypted, so a
  server (or anyone on the path) that hides `STARTTLS` can no longer make
  `StartTls.IF_OFFERED` fall back to a plaintext login. Use `secure(true)` or
  `StartTls.REQUIRED`, or call `allowCleartextAuth(true)` to keep the old
  behaviour.
- **HTTP connections time out.** A listener now closes a connection idle for 60
  seconds (counted only while it is waiting on the client) and a request whose
  header section takes more than 30 seconds, and gives up on response data that
  makes no progress for 60 seconds, resetting an HTTP/2 stream left without a
  flow control window. Set `idleTimeoutMs`, `requestHeaderTimeoutMs` or
  `responseStallTimeoutMs` to 0 for the previous behaviour. HTTP/3 listeners
  apply the header and response timeouts to each request stream, resetting it;
  they had neither.
- **Idle connections are closed on every TCP protocol.** A connection that
  neither sends nor is sent anything for `idleTimeoutMs` is closed: 5 minutes by
  default (SMTP, NNTP, FTP, DNS, SOCKS before a relay); 10 minutes for POP3
  (`transactionTimeoutMs`); 60 seconds for IMAP until login
  (`loginTimeoutMs`) and 30 minutes after; 1.5 times the keep-alive for MQTT.
  Raise the timeout of a listener whose clients are quiet for longer, or set
  `idleTimeoutMs` to 0 to turn it off.
- **SMTP users who log in with a bare name need `senderDomains`.** Without it
  `alice` can no longer send as `alice@anything`, only as an address the realm's
  `authorizeAs` allows.
- **POP3 does not accept passwords in the clear where TLS is available.** A
  listener with TLS configured now answers `USER`, `PASS` and `AUTH` on a
  connection that has not yet used `STLS` with `-ERR [AUTH]`, and stops
  advertising `USER` and `SASL` in `CAPA`, as RFC 2595 section 4 recommends.
  Set `requireTlsForAuth(false)` to accept them.
- **POP3 closes a connection after 5 failed logins.** Guessing now costs a new
  connection each time, as well as the address lockout, which is still off unless
  `maxAuthFailures` is set. Set `maxLoginAttempts` to another number, or 0 for no
  limit.
- **The relay does not connect to private addresses.** Mail exchangers at
  loopback, link-local and private addresses are refused, since the sender of a
  message chooses them. A relay within a closed network needs
  `SimpleRelaySessionProvider.allowPrivateAddresses(true)`.
- **`LocalDeliveryHandler` requires a `Realm`.** Its constructors take one,
  `LocalDeliverySessionProvider` uses its own or the listener's, and mail for a
  name that `Realm.userExists` rejects is refused with 550. A custom realm that
  does not implement `userExists` refuses every recipient.
- **The cleartext upgrade to HTTP/2 is off by default.** Set `h2cUpgrade(true)`
  on a listener to accept `Upgrade: h2c`. HTTP/2 with prior knowledge and over
  TLS is unaffected. Gumdrop's client still offers the upgrade, so against a
  server with the default setting it stays on HTTP/1.1.
- **WebSocket upgrades from other origins are refused.**
  `WebSocketRequestHandler` answers 403 to an `Origin` that does not match the
  host and port the request was addressed to; requests without `Origin` are
  unaffected. List other origins, including the public one of a site behind a
  proxy that replaces `Host`, with `Builder.allowedOrigins()`.
- **Servlet sessions expire after 30 minutes of inactivity** where the
  application gives no timeout. Set `session-timeout` to 0 to keep them
  indefinitely. A `session-timeout` that was configured is now applied, and the
  context timeout is read in minutes, not seconds.
- **CLIENT-CERT: a configured realm decides.** With a realm name in the login
  configuration, a certificate is refused if the realm is missing, has no
  certificate mapping or does not accept it. The subject DN names the user only
  when no realm name is configured.
- **A user name is no longer a role.** Users named in an `auth-constraint` must
  be granted a role by the realm.
- **Uploads are limited and temporary.** A request with more than 1000 parts or
  10000 parameters is refused, and an uploaded part cannot be read once its
  request has finished; use `Part.write()` to keep one.
- **Encoded slashes are rejected.** A servlet request with `%2F` in its path is
  answered with 400. Pass such values in the query string or the body.
- **Listeners hold at most 10,000 connections by default.** Further clients are
  refused until one closes. Raise the limit with `maxConnections`, or set 0 for
  none.

### Added

- **Incoming WebSocket and gRPC messages can be paused**, with
  `WebSocketSession.pauseMessages()`/`resumeMessages()`, at either end, and
  `GrpcClientCall.pauseResponses()`/`resumeResponses()`. Implementations and
  test doubles of these interfaces and of `WebSocketTransport` must provide
  the new methods.
- **The HTTP client can pause a response body**, with
  `HttpRequest.pauseResponseBody()` and `resumeResponseBody()`, as a server
  can pause a request body. An implementation or test double of
  `HttpRequest` must provide both.
- `Endpoint.isInputTruncated`, true of a secure connection that has had no
  `close_notify` from its peer.
- `ClientDataSink.onWriteReady` in the FTP client, to write a large upload a
  piece at a time. `write` now accepts any amount; before, more than 4 MiB at
  once lost the upload.
- **mbox mailboxes store flags.** `\Seen`, `\Answered`, `\Flagged`,
  `\Deleted` and `\Draft` are kept in the `.uidlist` file, so IMAP clients can
  mark and delete mail; before, `STORE` failed and `APPEND` flags were lost. A
  Keywords are not stored, and other programs' `Status:` headers are not read.
  An older Gumdrop reading the new `.uidlist` assigns new UIDs.
- `ArcAuthenticationResults.formatAuthenticationResultsLine()` builds the plain
  `Authentication-Results` header (RFC 8601) for a message handler to prepend.
- `SimpleRelayHandler` passes the sender's DSN parameters (`RET`, `ENVID`,
  `NOTIFY`, `ORCPT`) on to a server that offers `DSN`.
- `requireTLSForLogin(boolean)` on `FtpListener`, `FtpServer` and its composer:
  `USER`, `PASS` and `ACCT` are refused with 534 on a control connection that
  is not secure.
- `Http2Listener.h2cUpgrade`, `requestHeaderTimeoutMs` and
  `responseStallTimeoutMs`.
- `WebSocketRequestHandler.Builder.allowedOrigins`.
- `Context.maxPartCount` and `maxParameterCount`.
- Servlet FORM login: `j_security_check` is implemented, the session id changes
  on login and the user is remembered until `logout()`.
- `HttpSessionIdListener` is supported: listeners registered in `web.xml`, by
  annotation or programmatically are told when a session's id changes, whether
  by `changeSessionId()`, login or a dispatch to another application.

### Changed

- DNS resolver: the public fallbacks used when the system has no nameserver
  are now Quad9, AdGuard (unfiltered), Cloudflare, then Google. Cloudflare and
  Google are no longer assumed to offer DNS over QUIC.
- **DNS relay: only local clients are served unless `allowedNetworks` is
  set** (breaking). `UpstreamRelayHandler` answered anyone who could reach it,
  making it usable for amplification attacks. Clients that are not on
  loopback, link-local or private addresses now receive REFUSED. **If your
  relay serves any other clients, set `allowedNetworks` on each of its
  listeners.**
- **DNS zone server: updates and transfers must be signed** (breaking).
  `AuthoritativeZoneHandler` accepted unsigned dynamic updates and zone
  transfers from anyone, even with a TSIG key set. `requireTsig` now defaults
  to true, so configure a `tsigKey`, or call `requireTsig(false)` to keep the
  old behaviour.
- Updated gonzalez-core to 1.4.0, and micula to 1.1.2, which `pom.xml` named
  but the build and the published POMs did not use.
- Dependency versions are now defined only in `pom.xml`;
  `boms/versions.properties` has gone.
- A filter that is to run on asynchronous dispatches now needs
  `<dispatcher>ASYNC</dispatcher>` in its mapping, as the Servlet specification
  requires.
- After `AsyncContext.dispatch(path)` the request describes the target, with the
  original values in the `jakarta.servlet.async` attributes. A cross-context
  dispatch moves the request to the target application.
- The servlet path of a request for the default servlet is the whole path, and
  repeated slashes in request paths are collapsed.
- Uploads and `Part.write()` with no location, or a relative one, use the
  context's temporary directory instead of the server's working directory.
- The HTTP client no longer resends a request that had a body after a 401 or
  407; the challenge is delivered to the response handler. It also fails a
  response in a transfer coding other than chunked.
- The server chooses the transfer coding of a response itself, and answers 501
  to a request coding it does not decode.

### Security

- **Commands sent in the same read as a TLS upgrade were run in cleartext.** A
  client or an attacker on the path could append commands to `AUTH TLS`
  (FTP), `STARTTLS` (SMTP, IMAP) or `STLS` (POP3) in one segment, and the
  server ran them as if they had arrived over the protected connection. Input
  that follows the command starting TLS is now discarded.
- **Servlet access control could be bypassed** for static and welcome files, for
  the path named by a `/a/*` pattern (constraints and filter mappings), with
  `.` and `..` segments in the path, and with a differently cased name on a
  case-insensitive filesystem.
- **Servlet authentication and sessions.** `invalidate()` did not end the
  session; `changeSessionId()` left earlier references on a dead copy;
  credentials were accepted from the parameters of any protected request; Digest
  authentication never succeeded and looked up whichever realm the client named.
- **LDAP realm:** an empty password could log in as any known user where the
  directory permits unauthenticated binds.
- **Response and request confusion.** Pipelined HTTP/1.x responses could be sent
  out of order; a request could name two hosts; chunk extensions were not
  validated; the `h2c` upgrade was honoured over TLS.
- **Memory and CPU exhaustion** by a remote peer, in HTTP/2 (SETTINGS changing
  the receiver's own limits, in server and client, and state for streams never
  opened), HTTP/3 and QPACK (frame size, decoded field section size, malformed
  instructions, priorities and unacknowledged sections), QUIC (credit given to
  paused streams), data held for an unaccepted WebSocket upgrade or while
  authenticating, compressed WebSocket messages, Digest nonces, request content
  decoders left open, and entity expansion in WebDAV request bodies, which may
  no longer contain a document type declaration.
- **HTTP/3 and DNS over QUIC listeners now apply their access controls.**
  `maxConnections`, `maxConnectionsPerIP`, `rateLimit`, `allowedNetworks` and
  `blockedNetworks` were accepted but not enforced.
- **A slow HTTP/3 client now holds back the response.** Unsent data was reported
  as none, so servlet and gRPC responses were buffered in memory as fast as they
  were produced.
- **A servlet user no longer follows a dispatch to another application.** The
  target saw the first application's user, with that application's roles, after
  a cross-context `forward`, `include` or asynchronous dispatch.
- **An application forwarded to or included has its own session.** It was given
  the caller's, and could read and change it. `getServletContext()` on the
  dispatched request now returns the target too.
- **LDAP realm: a role was granted by any value containing its name**, so
  `admin` was held by a member of `cn=notadmins`. See "Breaking changes".
- **LDAP realm: a login or role check took the first of several matching
  entries.** A user or certificate filter that matches more than one entry is
  now refused, and roles are not added up across them.
- **LDAP: one message could expand into millions of objects.** A message is
  now limited to 500,000 elements.
- **LDAP client: a reply could be forged across STARTTLS.** Data following the
  response in clear was read as part of the TLS session. STARTTLS now fails
  when anything follows it.
- **SMTP server: input held back during a delivery** was processed after
  `STARTTLS` although it arrived in clear.

### Fixed

- **The microservice examples no longer lose data.** They ignored that
  `bodyContent` takes only as much as there is room for, so a large response
  or request body was cut down without any error; and the XML example failed
  when a character was split between two chunks. The XML example now uses
  Gonzalez's `XMLHandler` interface instead of SAX and writes its answer while
  the request is still arriving. The streaming snippet in the HTTP page had
  the same loss.
- **Closing an HTTP/3 connection no longer logs control stream errors.**
  Losing the control streams with the connection was taken for the peer
  closing one of them.
- **A large `PUT` to the file and WebDAV handlers no longer corrupts the
  file.** Pieces of the body overwrote one another, and the request was
  answered as a success or failed with 500.
- **WebSocket messages over 4 MiB can be sent over HTTP/1.1.** The
  connection was closed, by client or server, as if the peer were not
  reading.
- **An empty WebSocket message is no longer corrupted by
  `permessage-deflate`.** The receiver got three bytes of rubbish.
- **A compressed WebSocket message may be as large as `maxMessageSize`.** It
  was limited to 4 MiB whatever that was set to.
- **A lost HTTP/3 connection or a reset stream no longer completes a
  request.** A server handler was told that a partly received request had
  ended; its `failed` is now called, as over HTTP/1.1 and HTTP/2.
- **A lost HTTP/3 connection no longer completes a response.** A response
  cut short by a timeout or a connection close was reported as whole; the
  handler's `failed` is now called.
- **An HTTP/3 request body sent with `onWritable` no longer stalls.** A
  first piece that did not take the whole body was held and never sent.
- **HTTP/3 requests support `scheduleTimer`**, as the other versions do.
- **An HTTP/3 response waiting its turn behind another could be buffered
  without limit.** It is now held to the same window as one being sent.
- **A compressed HTTP/3 response that had to wait its turn could arrive
  corrupted**: what had waited was compressed a second time.
- **CONNECT-UDP and CONNECT-IP datagrams were queued without limit** when
  sent faster than the connection could take them. They are now dropped
  while it is backed up.
- **HTTP client request bodies written from an application thread could
  fail** with a `ConcurrentModificationException`, racing the connection's
  thread over the request headers.
- **A large non-blocking servlet write could fail partway** with "Write not
  ready", though `isReady()` was true when it began.
- **WebDAV replies are generated as they are sent.** A file, directory
  listing or `PROPFIND` reply is read or written only as the response takes
  it, not queued in memory. A directory listing no longer has a
  `Content-Length`.
- **A WebDAV download could be cut off** when the end of the request arrived
  after the response had started: the handler closed the file then.
- **An HTTP/2 client request waiting for a free stream lost its body and its
  end.** Past the server's concurrent stream limit, data written was
  discarded with a warning and the request was never completed.
- **A connection that overflows its outbound buffer sends nothing more and is
  reset.** What was queued before the overflow used to be followed by
  whatever was written after it, so an HTTP response that had lost its body
  could arrive as a complete one.
- Most FTP server replies carried the reply code twice (`220 220 ...`), some
  with a second code that contradicted the first, and `PWD` answered with a
  literal `{0}`. Messages in the FTP bundles no longer include a code.
- The FTP server's replies to `EPSV` and `REST` wrote numbers with digit
  grouping (`(|||57,178|)`), which an FTP client cannot read.
- The resolver's protocols are now chosen with `DnsResolver.protocols`, for
  example `"doq,dot,udp"` or `"doq,doh"`, in order of preference; without
  `udp` nothing is sent in clear. **DNS over HTTPS is no longer used unless
  listed**: the default is `"doq,dot,udp"`. The timings can be set with
  `encryptedProbeMs`, `transportHeadStartMs`, `plaintextHeadStartMs` and
  `ipv6HeadStartMs`.
- With a nameserver that never answered, every lookup waited out its whole
  timeout before the next server was asked. For the built-in public servers
  the next is now asked after 750 ms, and the silent one is tried last for 30
  seconds. Configured server lists are still tried strictly in order, unless
  given a head start with `DnsResolver.serverHeadStartMs`.
- LDAP search filters did not decode escapes such as `\2a`, so values holding
  `*`, `(`, `)` or `\` never matched and binary certificate lookup did not
  work; a value containing `:=`, `~=`, `>=` or `<=` changed the kind of match.
  A filter that cannot be parsed is now rejected with an
  `IllegalArgumentException`; some were previously sent as "match anything".
- The FTP client reported an upload as complete when its own data connection
  had been closed with data unsent, leaving a short or empty file on the
  server. `handleTransferFailed` is now called.
- The DNS relay set the AD (authenticated data) flag on a validated answer
  the first time only. Answers and name denials served from its cache carry
  it too.
- DNSSEC validation asked for the keys and delegations of a chain one after
  another, and did the same to prove a zone unsigned. It now asks for them
  together.
- `HttpClient` waited out its HTTP/3 handshake deadline after a handshake had
  already failed. It now falls back to TCP, or reports the error, at once.
- QUIC clients, DNS over QUIC and HTTP/3 among them, ignored the
  `cipherSuites` and `namedGroups` set in their `TlsConfig`.
- A QUIC client that closed a connection while only Initial keys existed sent
  a datagram far under the 1200 bytes RFC 9000 requires, which a server may
  drop.
- A nameserver transport whose packets are silently dropped, as behind a
  blocked port, cost a two-second wait before the next was tried. The next is
  now tried alongside it after 250 ms, and plain UDP one second after the last
  encrypted attempt. A preferred transport that connects late is taken back.
- A nameserver refusing an encrypted transport cost a two-second wait for
  each one tried, six seconds in all, before a lookup was answered. The
  resolver now moves on as soon as the failure is reported, and DoQ reports a
  failed handshake, which it did not before (new
  `ConnectionAcceptedHandler.connectionFailed`).
- A QUIC connection whose TLS handshake failed on this side was only logged
  and left open until it timed out. It is now closed with the TLS alert, as
  RFC 9001 requires.
- AdGuard's IPv6 addresses refused every encrypted lookup, because no server
  name was sent. The built-in public resolvers are now asked for by name and
  their certificates checked against it. The same applies to any
  non-loopback `InetAddress` that carries a name, including in `HttpClient`, which
  previously used the address for the TLS name and `Host` header.
- A DNS query made from a thread other than the resolver's loop was sent by
  that thread, racing the loop for the connection. It is now handed to the
  loop, so an error such as the resolver not being open arrives from there too.
- The runtime could shut itself down while a DNS lookup was in flight, if the
  last client connection ended meanwhile, and the lookup's callback never ran.
  Such work now postpones it with the handle `Gumdrop.hold()` returns, and an
  explicit shutdown fails lookups still in flight with an error.
- QUIC never enforced its idle timeout, so a connection the peer had silently
  dropped stayed open for ever, and DNS over QUIC failed after a quiet spell. A
  connection with nothing received for the smaller of the two advertised
  timeouts (30 seconds by default) is now discarded, HTTP/3 included. A
  client sends a PING while a request or session stream is open, so that a slow
  response or a quiet WebSocket is not cut off.
- A DNS resolver kept using an encrypted connection after the server closed it, so
  every later query to that server failed, and an idle DNS over TLS connection
  closing marked DoT as unsupported. The connection is now reopened.
- The HTTP/2 client removed `Content-Length` from requests, so servers that
  require it rejected a POST (Cloudflare's DNS over HTTPS among them).
- The DoH client dropped a query sent before its connection was up, which
  included a resolver's first lookup. It is now held and sent once connected.
- The DoQ client accepted any trusted certificate, whoever it was issued to. The
  certificate must now carry the server's IP address, unless the transport is
  given a pinned certificate or peer verification is turned off.
- A TLS or QUIC connection made to an IP address could not be verified, because
  the certificate's IP address entries were ignored. An address is now matched
  against those entries only, never against a DNS name or the Common Name, and
  is no longer sent as the server name (SNI).
- A DNS query sent while a DoQ connection was still being established was
  lost. An encrypted transport that never answers is now abandoned after two
  seconds for the next one (DoQ, DoT, DoH, then plain) instead of failing
  every query. The IPv6 addresses of well-known public resolvers are now
  recognised, so they get encrypted transports too.
- DNS over QUIC got no reply from some servers (Quad9 among them), because a
  query and the end of its stream were sent in separate frames. Padding also
  added a second OPT record to messages that had one.
- The DNS relay passed on the upstream's AD (authenticated data) flag for
  answers it had not verified itself, including when its own validation could
  not be completed. AD is now set only when the relay's validation succeeds.
- The DNS relay asked for signatures only when a client sent no EDNS options,
  so with DNSSEC on, signed names failed for most clients. Its cache now also
  keeps the proof records, without which a validating client rejects cached
  wildcard answers and denials.
- A DNS relay with DNSSEC on could fail to start with a
  `NullPointerException` when an upstream was a well-known public resolver.
- DNSSEC validation rejected genuine answers synthesised from a wildcard as
  bogus. They now validate, given proof that the name itself does not exist.
- The DNS relay passed on and cached answer records that had nothing to do
  with the question. The resolver's cache also dropped the records a CNAME
  leads to outside the queried name.
- **Security:** the DNS resolver was easy to spoof: it used one source port
  for its lifetime and accepted a reply without checking the question. Each
  UDP query now has its own port, and the question must match.
- The DNS parser accepted truncated and reserved-type names, allowed names
  over 255 octets through compression pointers, and allocated space for any
  record count a message claimed.
- **Security:** DNSSEC validation accepted forged answers as secure. A
  signature from any signed zone was accepted for any name, only the first
  record set in an answer was checked, and a proof of non-existence was not
  matched against the name asked about.
- **Security:** DNSSEC validation treated a response with its signatures
  removed as merely unsigned. It now requires proof that the zone is unsigned.
  The relay also asks for signatures when fetching keys, so that signed
  answers can validate.
- DNSSEC validation reported some genuine record sets, such as several MX
  records with names of different lengths, as bogus.
- The MQTT server ignored an MQTT 5 client's Receive Maximum. Messages beyond
  it now wait until the client acknowledges earlier ones.
- **Security:** an MQTT client could still use memory without limit by not
  acknowledging messages, by subscribing to ever more topics, or by reading
  slowly over WebSocket. Unacknowledged messages and subscriptions are now
  limited to 1,000 per client, and `WebSocketSession.pendingWriteBytes` lets
  the queue limit apply over WebSocket.
- MQTT over WebSocket never enforced keep-alive, ignored the authentication
  lockout and started a thread for each connection. `WebSocketSession` gains
  `getRemoteAddress`, `getSelectorLoop` and `scheduleTimer`, which the server
  sessions implement.
- The MQTT server accepted QoS 3, wildcards or nothing as a topic to publish
  to, malformed topic filters and strings that were not well-formed UTF-8, and
  let clients publish to `$SYS`. It also went on reading packets after deciding
  to close a connection.
- **Security:** the MQTT server let clients use memory without limit. It now
  limits unreleased QoS 2 messages (100 per client), retained messages (10,000),
  sessions of disconnected clients (10,000), topic filters per `SUBSCRIBE` (100)
  and data queued for a slow subscriber (8 MB, then messages are dropped).
- **Security:** an MQTT client could take over another user's session, and
  receive its messages, by connecting with its client identifier. A session now
  belongs to the user name that made it.
- **Security:** an MQTT topic with very many levels overflowed the call stack.
- **Security:** MQTT will messages skipped publish authorisation. It is now
  asked when the client connects.
- When an MQTT client reconnected, the old connection closing removed the new
  session and could send the new will.
- **Security:** through a SOCKS proxy reached over TLS, the tunnel reported
  itself secure although the far end was reached in the clear, so clients could
  send passwords unprotected. It now reports itself not secure; a client that
  relied on this must allow cleartext authentication.
- SOCKS UDP associations could be used to send replies to another host, took
  datagrams from any host, and started name lookups without limit. They now
  take datagrams only from the client's address and first port, relay back only
  from hosts it has sent to, and allow 16 lookups at once. An address named in
  `UDP ASSOCIATE` no longer replaces the client's own.
- SOCKS GSSAPI logins ignored the authentication lockout.
- The SOCKS server stalled on a client that did not wait for each reply: a
  request sent with the greeting, or data sent before the tunnel opened, stayed
  unhandled until more arrived.
- **Security:** TLS started through a SOCKS tunnel (`STARTTLS` and the like)
  checked the certificate against the proxy's name, so a proxy with a valid
  certificate of its own could pose as the destination. The destination's name
  is now required.
- Starting an `mbox` append straight after aborting one could fail with
  "Append already in progress".
- SOCKS GSSAPI authentication skipped the protection level exchange of RFC
  1961 and checked the server's own message instead. The exchange is now made,
  and the server chooses level 0 (no encapsulation), as `curl` accepts.
- The SOCKS client resolved destination names itself, blocking the event loop
  and revealing them to the local DNS server. Names are now sent to the proxy,
  so a SOCKS4 proxy must support SOCKS4a to be given one.
- A SOCKS `BIND` naming its peer accepted a connection from anyone. The name
  is now resolved and only its addresses are accepted.
- SOCKS GSSAPI authentication accepted a Kerberos principal that maps to no
  user.
- The SOCKS client sent host names and credentials over 255 bytes, or with a
  NUL in SOCKS4, which the proxy would misread. It now reports an error.
- SOCKS relay slots were released twice after a failed upstream connect or a
  completed `BIND`, so a client could defeat `maxRelays`.
- A SOCKS client that left while its destination was being resolved or
  connected still got an upstream connection, which was then left open.
- SOCKS destination filtering allowed `0.0.0.0` and `::`, which can reach the
  local host past a block on the loopback ranges. They and the rest of
  `0.0.0.0/8` are now always refused.
- A SOCKS UDP datagram addressed by name could be forwarded with the contents
  of a later one.
- IMAP `SELECT` and `EXAMINE` advertised `\*` in `PERMANENTFLAGS`, inviting
  clients to create keywords, which were then silently dropped.
- Resuming a paused IMAP `APPEND` or client `FETCH` from another thread
  changed connection state off the event loop.
- The IMAP client decompressed everything one read contained in a single turn
  of the event loop, so a server using `COMPRESS` could hold the loop for a
  long time. It now does 64 KB a turn, keeping the rest compressed.
- With `COMPRESS`, the IMAP client went on delivering `FETCH` data after the
  handler had asked for a pause.
- POP3 `QUIT` also removed messages that an IMAP client had flagged `\Deleted`
  but not expunged. It now removes only the messages the session marked with
  `DELE` (RFC 1939).
- IMAP `COMPRESS` cut short any line or response that compressed to more than
  8 KB, sending the rest only with whatever came next, so a large `FETCH` or
  `APPEND` could stall.
- IMAP `COMPRESS=DEFLATE` expected a zlib header, where RFC 4978 uses raw
  DEFLATE, so it did not work with other implementations. Server and client now
  use raw DEFLATE, and neither can use compression with an earlier Gumdrop.
- A few kilobytes of compressed input could hold an IMAP server's event loop for
  seconds, and behind a command waiting on storage could be expanded in memory
  many hundreds of times over. Input is now inflated 64 KB at a time, with other
  connections served in between, and kept compressed while a command waits.
- IMAP `SEARCH BODY` and `TEXT` held the whole text of each message in memory.
  Text is now matched as the message is read, and reading stops at the first
  match. A non-ASCII character that fell across two reads was lost, so a search
  for it could fail.
- IMAP `FETCH INTERNALDATE` on a Maildir mailbox gave the current time, and
  `APPEND` with a date did not keep it. The date is now the message file's
  modification time. A date search could also place a message far in the past
  or future, as the file name's timestamp was misread. Existing search indexes
  are rebuilt.
- IMAP `FETCH INTERNALDATE` on an mbox mailbox gave the current time, and an
  expunge replaced every remaining message's `From ` line with a new one, losing
  its sender and arrival date. The date is now kept in `.uidlist`, `COPY` carries
  it over, and messages keep their `From ` lines.
- An mbox expunge, and the blocking append, held each whole message in memory.
  Both now go through a file a piece at a time.
- The IMAP client threw on an `AUTHENTICATE` challenge that was not base64 and
  left the exchange open. It now cancels it with `*` and reports the login as
  failed.
- Maildir threw `IllegalArgumentException` when an append or `replaceFlags` was
  given an empty set of flags that was not an `EnumSet`.
- A Maildir message whose flags another session changed could no longer be read
  by sessions that already had the mailbox open, and their expunge reported it
  removed while leaving it in place; a POP3 `DELE` and `QUIT` then appeared to
  succeed. The file is now found under its new name.
- Renaming an mbox mailbox changed its `MAILBOXID` (RFC 8474), and deleting one
  left the id to be taken by a new mailbox of the same name.
- `MboxMailbox` now implements `expungeMessages`.
- An mbox mailbox is no longer locked for as long as a session has it open. It
  is locked only while it is read through, appended to or expunged, so mail can
  be delivered to an `INBOX` that a client has selected; before, delivery waited
  30 seconds and failed. An appended message is gathered in a temporary file and
  copied on when complete.
- POP3 has the maildrop to itself for removal (RFC 1939), with Maildir as well
  as mbox: a second POP3 session for a user is refused with `-ERR [IN-USE]`, and
  an IMAP `EXPUNGE` or `MOVE` meanwhile answers `NO`. Delivery and reading carry
  on. IMAP `CLOSE` still succeeds, leaving the messages marked deleted.
- IMAP UIDs in an mbox mailbox now stay with their messages. A UID was the
  message's position and `UIDVALIDITY` was always 1, so after an expunge a
  client's UIDs named other messages. The UIDs are now kept in a
  `<mailbox>.uidlist` file beside the mailbox. Each mbox mailbox gets a new
  `UIDVALIDITY` once, so IMAP clients download it again. POP3 unique ids are
  unchanged.
- IMAP `NOTIFY` no longer polls. It acts on the store's change events, looking
  only at the mailbox that changed, off the event loop. It now also sends the
  `LIST` responses for `MailboxName` and `SubscriptionChange`, which it accepted
  and never sent. Only changes made through a mailbox store are reported. Before,
  the store was listed and up to 128 mailboxes opened on the event loop once a
  second for each subscribed connection. A subscription that spells out more than
  128 mailbox names is answered `NOTIFICATIONOVERFLOW`.
- An IMAP client is told of new, removed and re-flagged messages that other
  sessions or deliveries make in its selected Maildir mailbox. Before, the mailbox
  was never looked at again after `SELECT`, so `IDLE` and `NOOP` reported nothing.
  During `IDLE` each change is now sent as it happens, and the once-a-second
  `IDLE` timer is gone; otherwise it is sent at the next `NOOP`. Changes made by
  other programs are still not seen.
- IMAP keeps the client's message numbers right when the selected mailbox changes
  under it:
  - A message removed by another session was reported as expunged only when the
    mailbox had fewer messages than at the last report. If others had been added in
    the same time, nothing was reported, and the client's numbers then pointed at
    other messages, so a `STORE` or `COPY` could act on the wrong one. Removed
    messages are now reported whatever has been added, and with `QRESYNC` as
    `VANISHED`. Before, comparing from the end also reported a message that was
    still there as expunged when new ones had been added.
  - A message sequence number (not a UID) past the end of the mailbox in `FETCH`,
    `STORE`, `COPY` or `MOVE` is now answered `BAD`, as RFC 9051 section 9 requires,
    and is not read as the last message. A range ending in `*`, such as `4:*`, is not
    an error. A `STORE` or `COPY` of such a number used to act on the last message.
- IMAP `STATUS` and `APPEND` on the mailbox the session itself has selected opened it
  a second time. An `mbox` mailbox cannot be opened twice, so the second open waited
  for the first (the session's own) until it gave up after 30 seconds, holding a
  storage thread, and then failed. They now use the selected mailbox as it is. An
  `APPEND` to it no longer closes it afterwards.
- IMAP: a literal refused as too large, whether over the limit or past the share of
  the command, is now followed by closing the connection when it was sent without
  waiting for a go-ahead (`{n+}`). Its data was already on the way and was read as
  commands. A literal the client waited for is refused as before and the connection
  stays open.
- IMAP metadata: a mailbox named `.` or `..` used as it was in a path, so `..`
  reached the directory above the mailboxes, and `DELETE` or `RENAME` of it would
  have deleted or moved the metadata of every mailbox of the user. Those names, and
  control characters, are now percent-encoded like `/` and `:` already were.
- IMAP `STATUS (UNSEEN)` always answered 0. It now counts the messages without
  `\Seen`. `RECENT` is still 0, as it is at `SELECT`, since it is not tracked.
- IMAP `FETCH`:
  - A second literal in one `FETCH` was answered empty (`BODY[TEXT] {0}`) when the
    mailbox could stream its content, as the Maildir and `mbox` stores do on a real
    file system. Every `BODY[]`, `BODY[HEADER]`, `BODY[TEXT]`, `RFC822` and
    `RFC822.TEXT` item is now streamed in turn.
  - A partial fetch such as `BODY[TEXT]<3000000.16>` echoed the wrong offset
    (`<16>`) when the offset was larger than the length asked for.
  - `RFC822.HEADER` read the whole message to give its header; it now reads only as
    far as the blank line (at most 4 MiB). A mailbox without asynchronous channels
    read the whole message for every `FETCH`; it now reads a chunk at a time on a
    storage thread, and a partial fetch of a large message reads only what it needs.
- IMAP commands carrying literals: the literals of one command now share the size
  limit instead of each getting it, so a command can no longer chain any number of
  them, and before login the limit is 8192 bytes, since only `LOGIN` takes a literal
  there and it needs a few bytes.
- The IMAP client no longer trusts the server not to misbehave:
  - A response line of more than 16 MiB, a first word of more than 8192 bytes, or
    more than 1000 capabilities closes the connection. Before, there was no limit.
  - A command with a CR, LF or NUL in text that goes in as it is (an `AUTHENTICATE`
    mechanism, search criteria, fetch items) is not sent; the handler gets `onError`.
  - A command that gets no reply in five minutes, set with `commandTimeout` on
    `ImapClient`, closes the connection. Waiting in `IDLE` and for the data of an
    `APPEND` is not timed.
  - What a server offered in `CAPABILITY` before `STARTTLS` is forgotten once TLS is
    up, since it was said where it could have been changed.
- IMAP no longer logs passwords. The most detailed log level wrote every command as
  received, so `LOGIN` passwords and the responses of an `AUTHENTICATE` exchange
  (a `PLAIN` initial response, the base64 of a user name and password, a token)
  were in the log. They are now replaced by `<hidden>`; the tag, the command and the
  mechanism are still logged.
- IMAP replies cannot be split by what a message or a client put in them. A header
  holding a line break, such as a subject using the encoded form of CR LF, put it
  into an `ENVELOPE` or `BODYSTRUCTURE` string as it was, so it ended the line and
  began another that a client would take as the server's own, such as an untagged
  `EXPUNGE`. A command name with a bare line feed was echoed in the `BAD` reply the
  same way. CR, LF and NUL are now replaced by a space in quoted strings, and in
  every line sent.
- IMAP `LIST` and `LSUB` patterns are matched without backtracking. Each name was
  tried against a pattern by splitting it between the wildcards in every possible
  way, so a pattern of a few dozen `*a` or `%a` pairs took exponential time and
  held a storage thread for as long as the client liked. A pattern is now compiled
  once and each name read once, in the time of its length. `mbox` and Maildir share
  the new `MailboxPattern`.
- IMAP `SEARCH`, `SORT` and `THREAD` refuse a search that nests more than 100 levels
  of parentheses, `NOT` or `OR` with `BAD`, instead of overflowing the stack. A
  literal length close to the limit of an integer is a syntax error too, and so is a
  metadata `MAXSIZE` too large for one; both threw an unrelated exception before.
- IMAP `THREAD=REFERENCES` no longer depends on the stack or on the square of the
  number of messages. A reply chain of tens of thousands of messages, or a thread
  that branches at every level, overflowed the stack, and many separate threads
  made each of them search all the others for its subject. The tree is walked with
  stacks of its own, subjects are looked up in a table, and the answers are those
  of the old code on every small mailbox tried. As a departure from RFC 5256, a
  message is not made a child of one more than 1000 levels deep, and starts a
  thread of its own. A pair of threads whose missing parents had the same subject
  were also merged by moving every second child, which left a message out of the
  reply.
- IMAP `SORT` reads each message's keys once instead of for every comparison, and
  the base subject of a message (`Re:`, `Fwd:`, `(fwd)` and `[Fwd: ...]` removed) is
  worked out in the time of the subject, not its square, so a subject made of
  hundreds of thousands of `Re:` no longer takes minutes.
- A `FETCH`, `STORE`, `COPY` or `SEARCH` message set that names the same messages
  again and again, such as `1:*,1:*,1:*` a thousand times, is now resolved in the
  time of the mailbox, not of the mailbox times the repetitions.
- IMAP ran every command in the input it had been given at once, whatever the
  commands before it were waiting for. Pausing reads while the realm or the storage
  answered did not hold back what had already been read, so a client could send
  hundreds of `LOGIN` or `AUTHENTICATE PLAIN` guesses in one packet and have them all
  checked before the first answer was seen, past a lockout and any delay. A `SELECT`
  sent behind a `LOGIN` could also run before the login had finished, and two
  commands that each opened something could finish in either order. Input behind a
  command in flight is now kept until it has been answered, and then run in order,
  and STARTTLS drops what followed it in the clear whether or not it was kept back.
- A line too long in the middle of an IMAP `AUTHENTICATE` exchange did not end the
  exchange: the error was sent under the wrong tag and the next line was read as one
  more response. It now ends the exchange and is answered under the tag of the
  `AUTHENTICATE`. A long line was also answered with another `BAD` for each 65 bytes
  of it, and its remainder was left unread until more input arrived; it is now
  answered once and read through.
- IMAP leaked mailboxes and stores, and with `mbox` kept them locked for every later
  session. A mailbox or store that finished opening after the client had gone
  (`LOGIN`, `SELECT` or `APPEND`) was never closed. An `APPEND` that failed part-way,
  or whose client disconnected, left the mailbox it had opened and its temporary
  file behind, because only the selected mailbox and the store were closed on
  disconnect. Two `LOGIN` or `SELECT` commands sent together each opened a handle and
  the second overwrote the first. Each handle is now closed, off the event loop, by
  whichever step ends with no further use for it. A second `LOGIN` that loses the race
  is refused with `NO Already authenticated`.
- IMAP `COMPRESS DEFLATE` could be used to exhaust the server's memory and to
  stall every connection on its event loop. Decompression collected all the output
  of one read in a single array, so a client could send about 1 MB and have the
  server allocate about 1 GB, and a deflate stream that ended and was followed by
  one more byte made the decompression loop spin for ever. Decompression is now a
  push codec: compressed bytes go in and fixed-size chunks of plaintext come out
  as events, however far the data expands, and a stream that ends or asks for a
  dictionary closes the connection. The same layer is used by the IMAP client, so a
  hostile server could do the same to it. Bytes of an incomplete token left over at
  the end of one decompressed chunk were also dropped, so a command split across two
  compressed writes was lost; they are now kept for the next chunk.
- SASL `PLAIN` handled the authorisation identity (authzid) of RFC 4616 differently
  in each protocol: POP3 and NNTP logged in as the authzid and ignored the
  authentication identity, while IMAP and SMTP did the opposite and ignored the
  authzid. Failed-login counts and audit entries could therefore name someone other
  than the user who presented the password. A login that names a different authzid
  from its authentication identity is now refused in all four, and the login is
  always for the authentication identity (`SaslUtils.plainAuthenticationId`).
  Delegation (acting as another user) is not supported and is noted as a TODO there.
- A connection could be left open for ever if it was closed, or given output to
  send, in the moment between a server endpoint being connected (when its handler
  first runs) and its loop registering it with the selector. The close found no
  selector key to ask for a write on, and nothing revisited it once the key
  existed, so the peer never saw the connection end and the handler never heard
  `disconnected()`. A registration now asks for a write at once if a close or
  output is waiting, and the loop completes a registration before running any task
  queued after it (the task may have been meant for the registered handler). This
  was the cause of two integration tests that failed rarely under load.
- NNTP `LIST ACTIVE`, `LIST NEWSGROUPS` and similar commands matched a wildmat with a
  backtracking matcher, so a pattern of a few hundred characters made each group
  name cost a hundred microseconds or more to check, which over a large list could
  hold a storage thread for seconds. `Wildmat` is now compiled once for a command
  (`Wildmat.compile`) and matches a name by reading each of its characters once,
  whatever the pattern; `Wildmat.matches(String, String)` still works and gives the
  same answers.
- Every NNTP command that named an article by message-id read the headers of every
  article in the group until it found it, so a client could keep the storage
  threads busy by asking for ids that were not there. The stock handler now
  remembers the ids it has met in the selected group, reads each article's headers
  at most once per session, and answers a repeated or absent id from memory.
- A POP3 `DELE` that a custom handler confirmed with its own text
  (`MarkDeletedState.markedDeleted(String, TransactionHandler)`) left the message
  in the session's cached `LIST` and `UIDL` listing, so the client was still
  shown a message it had deleted. The cache now drops the message for both forms
  of the reply.
- Appending a message to an `mbox` mailbox (SMTP local delivery, IMAP `APPEND`)
  held the whole message in memory and copied it again to escape its `From `
  lines. `MboxMailbox` now has an asynchronous writer that escapes the message a
  chunk at a time as it arrives and writes it to the end of the file, cutting the
  file back if the append is aborted or fails, and the file it produces is byte
  for byte what the blocking append writes. NNTP `POST` can therefore store to an
  `mbox` mailbox, which it refused to before. On a file system without
  asynchronous channels the blocking append is still used.
- Reading a message from an `mbox` mailbox (POP3 `RETR` and `TOP`, IMAP `FETCH`,
  indexing) loaded the whole message into memory, several times over, so a few
  large messages could exhaust the heap. A message is now read from the file a
  chunk at a time, with the `>From ` escaping undone as the chunks go by, and
  the size or the end of a `TOP` found by reading it through once; memory no
  longer depends on the size of the message. The unique id of a message is also
  computed a chunk at a time. Appending and expunging still hold one message at
  a time.
- POP3 read the next command while a `RETR` or `TOP` was still being sent, so
  with pipelining the reply to the next command could be written into the middle
  of the message. Reading now waits until the message has been sent. A read that
  fails part-way through a message now closes the connection, as the reply can
  no longer be completed.
- `BasicRealm` answered an unknown user at once while a known user with a hashed
  password took a PBKDF2 computation, so the time taken showed which user names
  exist, over every protocol that uses it. An unknown user now costs the same
  hash (when the realm holds PBKDF2 passwords) and, like a known one, is checked
  off the event loop.
- NNTP `AUTHINFO SASL SCRAM-SHA-256` answered `481` at once for a user that does
  not exist, where a known user was sent a challenge, which let a client find
  valid user names. An unknown user is now challenged too and fails at the proof.
- Text from a peer in a log message, such as a user name, could carry line breaks
  and forge log lines on the default console and file output. Control characters
  are now escaped there.
- The NNTP client no longer sends a command built from text containing a line
  break (such as a user name), which would have added commands of its own.
- The NNTP client closes the connection when a server sends a status line over
  8192 bytes or more than 1000 capabilities, instead of buffering without limit,
  and times out a server that stalls part-way through a list or article.
- The NNTP client no longer accepts a bare `281` as success for `SCRAM` before
  the server has proved it knows the password.
- An NNTP line over the limit is now answered in order, after any command still
  running, instead of at once between its replies, and it ends an `AUTHINFO SASL`
  exchange instead of leaving the next line to be read as more of it.
- A stored `Message-ID` containing a line break or other control character could
  add lines of its own to the `220` to `223` replies. Spaces and control
  characters are now left out of the id shown.
- An NNTP `POST` had no size limit, and an article could name any number of
  newsgroups, each opening a mailbox. `DefaultNntpHandler` now refuses an article
  over 64 MiB (`maxArticleBytes`) as soon as it passes the limit, and one naming
  more than 20 groups (`maxPostGroups`), both with `441`. Both can be set on
  `MailboxStoreNntpSessionProvider`.
- NNTP `STARTTLS` now throws away everything read in the clear: bytes sent
  after the command in the same read are no longer run (after the `382`, they
  could be executed as commands once the upgrade began), and a half-read line
  left in the parser no longer joins the first command sent over TLS.
- The POP3 client no longer sends a command built from text containing a line
  break (a user name, password or mechanism name), which would have added
  commands of its own; it reports an error instead.
- The POP3 client now closes the connection when a server sends a line over 8192
  bytes or more than 1000 capability lines, rather than buffering without limit.
- A malformed base64 challenge from a server during `AUTH` no longer throws
  inside the client; the exchange is cancelled with `*` and reported as failed.
- POP3 refused a SASL line over 512 bytes, so `OAUTHBEARER` and `GSSAPI` tokens
  failed; lines in an authentication exchange and `AUTH` commands may now be up
  to 12288 bytes (RFC 5034), other commands stay at 512. A line that was too long
  in the middle of an exchange left the next line to be read as more of it.
- POP3 now rejects control characters in a command, so a bare line feed can no
  longer be echoed back in a reply or written into the log, and no longer logs
  `PASS` or `AUTH` arguments at the most detailed level.
- POP3 login delay could be got around by sending several `PASS` commands at
  once, which all went off when the delay ended, and did not apply to `SCRAM`,
  `OAUTHBEARER` or `GSSAPI` at all. Reading now stops until the delay has passed,
  a login sent meanwhile is refused, the lockout is checked again afterwards, and
  every mechanism waits.
- A POP3 login whose mailbox was still opening when the client went away left
  the mailbox open for good, and with an `mbox` mailbox its lock, so every later
  login to it hung. A second login on a connection (a pipelined `PASS`) leaked
  the first mailbox in the same way. Both are now closed.
- An `mbox` mailbox open waited for ever for another session to let go of the
  file, so one user opening it again and again could tie up every storage thread
  and stall the server. It now gives up after 30 seconds with
  `MailboxInUseException`, which POP3 reports as `-ERR [IN-USE]`.
- POP3 `RETR` and `TOP` replaced every byte of 0x80 or above with `?`, so UTF-8
  and other 8-bit messages were damaged on the way out. Bytes are now sent as
  stored, and a very long line no longer builds up in memory.
- `SimpleRelayHandler` only tried the mail exchanger with the lowest
  preference. If it could not be reached the message failed, though others
  were listed. It now tries up to five in order of preference.
- `DmarcValidator` gave the `rua=` and `ruf=` report addresses without any way
  to check that an address in another domain had agreed to receive reports
  (RFC 7489 section 7.1), so a sender could direct reports at a third party.
  `authorizedReportAddresses` now does the check.
- `SimpleRelayHandler` sent messages in the clear to servers offering
  `STARTTLS` unless the message required TLS. It now upgrades whenever it is
  offered, without verifying the certificate, and falls back to plaintext if TLS
  fails. `REQUIRETLS` messages are verified as before.
- Commands an SMTP client sent before a delayed greeting were carried out with
  the server's defaults, without the session handler. They are now held until
  the handler accepts or rejects the connection.
- An SMTP client that went on sending `DATA` past the maximum message size was
  read for as long as it cared to send. Once it is over by the limit again, or
  by 1 MiB if that is more, it is now answered `552` and disconnected.
- `HttpClient.blockPrivateAddresses(true)` did not check a host name connected
  to over TCP, only an `InetAddress` or an HTTP/3 target, so a name or address
  string leading to an internal service was connected to. The check now also
  covers the shared, "this network", protocol assignment and benchmarking
  ranges, and private IPv4 addresses carried by NAT64 and 6to4.
- The `quit()` method of the SMTP `HelloHandler`, `MailFromHandler` and
  `RecipientHandler` was never called. The one for the stage the session has
  reached is now told of `QUIT`.
- `ClientEndpoint.close()` could throw `NullPointerException` when the
  connection ended on its loop at the same moment.
- A valid ARC chain failed when its `ARC-Message-Signature` canonicalised the
  body differently from the message's `DKIM-Signature`.
- Only the first `DKIM-Signature` of a message was verified, so mail with a
  second signature that verifies, or that is the one aligned with the author,
  could fail DKIM and DMARC. `AuthPipeline` now verifies up to ten.
- SCRAM-SHA-256 (SMTP, IMAP and POP3) refused an unknown user before
  challenging, which told a client which names exist.
- `LocalDeliveryHandler` and `SimpleRelayHandler` now remove
  `Authentication-Results` header fields that name this host, so a sender can
  no longer supply them (RFC 8601 section 5).
- A message refused as its first `BDAT` chunk started was answered before the
  chunk had arrived, and again afterwards.
- SMTP server sessions:
  - Commands pipelined after `QUIT`, or after a reply that closes the
    connection, were still carried out.
  - The content of a refused `BDAT` chunk was read as commands. It is now
    discarded before the refusal is sent, and a `BDAT` with no usable size
    closes the connection.
  - Commands pipelined behind an `EHLO`, `MAIL` or `AUTH` that a handler
    answered later could overtake it; only `RCPT` was held.
  - A refused `OAUTHBEARER` token was not counted towards the lockout until
    the client acknowledged it, and further tokens could be tried in the same
    exchange without being counted.
  - `ClientConnected.disconnected()` was called twice after `QUIT`.
- SMTP relay (`SimpleRelayHandler`):
  - Mail that reached some recipients was answered with 250 and the failures
    were only logged. A delivery status notification is now sent to the
    sender for them. A refusal that is permanent for every recipient is now
    554 rather than 451.
  - The client was left waiting for ever if a downstream server disconnected
    or fell silent, and a client disconnecting during delivery changed the
    envelope sender to `<>`.
  - No `Received` header was added, so a mail loop went on indefinitely.
  - Null MX and nonexistent domains are now permanent failures, a failed MX
    lookup a temporary one, and other addresses of a mail exchanger are tried.
- DKIM, ARC and DANE:
  - A reused `DkimValidator`, as in `AuthPipeline`, verified every message
    against the first one's signature.
  - A signature with `l=` passed with content appended beyond that length. It
    now gives `policy`.
  - RSA keys shorter than 1024 bits were accepted, and a malformed body hash
    threw an exception.
  - ARC chains had no length limit (now 50), and
    `ArcAuthenticationResults` copied domains into the header unchecked.
  - `SmtpClient` connected without DANE when the TLSA answer failed DNSSEC
    validation or the lookup failed. It now reports an error.
- SPF (RFC 7208):
  - Lookups made by included records were lost from the count, so the limits
    on lookups and void lookups could be exceeded. An empty answer now counts
    as void.
  - `ip4:` and `ip6:` accepted a host name, looked up on the event loop
    outside the limits. A name there, and an unknown or malformed mechanism,
    is now `permerror`.
  - A single prefix length such as `a/24` was also applied to IPv6, matching
    far more addresses than published.
  - Failed lookups, and a missing record at an include or redirect target,
    now give `temperror` or `permerror` instead of carrying on.
  - Mechanism names and the version tag are case-insensitive.
  - `mx` and `ptr` addresses no longer count towards the ten-term limit; each
    mechanism looks at no more than ten names.
- SMTP client:
  - Content sent with `DATA` kept bare CR and LF, so a server that treats one
    as a line ending could read commands out of a message (SMTP smuggling).
    Both are now sent as CRLF. `BDAT` content is unchanged.
  - With `CHUNKING`, the reply to a chunk was taken for the reply to the
    message, so a refused message was reported as accepted. After a refused
    chunk the client now sends `RSET` before reporting the failure.
  - Server replies had no size limit.
  - Text arriving in the clear behind the `STARTTLS` go-ahead was read as if
    it had come through TLS. It now closes the connection.
  - An address or parameter containing spaces or angle brackets could add
    parameters to `MAIL` or `RCPT`, and a non-ASCII address was sent with `?`
    in place of its characters. These now throw `IllegalArgumentException`,
    and non-ASCII addresses are sent as UTF-8 to `SMTPUTF8` servers.
- DMARC and DKIM no longer let failures through as "nothing to check":
  - A second `From` field, or `From` addresses in different domains, gave
    DMARC `NONE`. It is now `PERMERROR` with a `REJECT` verdict.
  - A `From` header inside a MIME part counted as a second one, so mail with an
    attached message escaped the policy.
  - The organisational domain's policy was skipped when the author domain
    existed but had no DMARC record, and a failed lookup of it gave `NONE`
    rather than `TEMPERROR`.
  - A DKIM signature's body hash was not checked when the message had no
    body, and a last body line without a line ending was left out of it.
- The SMTP, IMAP, POP3, FTP and HTTP handlers, and IMAP threading, shared one
  `CharsetDecoder` between all connections. Decoders are not thread-safe, so
  connections on different threads could corrupt or fail each other's input.
- SMTP command syntax: a bare CR or LF, or other control character, in a
  command is refused with 500; `EHLO` and `HELO` arguments containing spaces,
  brackets used by headers or quotes are refused with 501; and `ENVID`,
  `ORCPT` and `XCLIENT` values must be well-formed xtext that decodes to
  printable ASCII.
- Local mail delivery:
  - A message cut off by disconnection left its mailbox writers and temporary
    files open.
  - The Maildir writer gave chunks written without waiting the same place in
    the file, so a delivered message could be garbled or truncated and still be
    answered with 250. A message with a failed write is now not delivered.
  - Any local part was accepted, and a mailbox directory made for it.
    Recipients must now be users of the realm.
  - A pipelined `RCPT` could overtake one the application had not yet
    answered.
- SMTP message transfer state:
  - A `.` on the first line of `DATA` was not recognised, so an empty message
    never ended and a stuffed first line kept its extra dot.
  - A very large `BDAT` size overflowed the message size check. An oversize
    `BDAT` now closes the connection, as the chunk's octets cannot be told from
    commands.
  - A second `BDAT` message in a session was given to the first message's
    handler and counted against its size. `DATA` after a `BDAT` chunk is now
    refused.
  - `messageAborted()` was never called. It now is when the client
    disconnects, resets, says `EHLO` again or sends too much, and the
    transaction ends.
- An authenticated SMTP user could send as its own name at any domain:
  `alice` could use `MAIL FROM:<alice@somewhere-else.example>`. Only the part
  before the `@` was compared. Name the domains at which user names are
  addresses with the new `senderDomains` option, or override
  `Realm.authorizeAs` for aliases and delegation. See Breaking changes.
- SMTP accepted `AUTH PLAIN`, `AUTH LOGIN` and `AUTH OAUTHBEARER` in clear text
  on a listener that offers STARTTLS: the check refused them only where
  STARTTLS was not configured at all, and EHLO's hiding of these mechanisms
  until TLS was not enforced. They are now refused with 538 until the
  connection is encrypted. `AUTH` is also refused with 503 during a mail
  transaction, and authentication does not survive STARTTLS.
- A client that sent a command a byte at a time was never timed out, as every
  byte moved the idle timeout on. On every TCP protocol, input that the server
  has not been able to use yet (a command line, a frame) must now be completed
  within `readTimeoutMs` (30 seconds by default) of its first byte, and the
  connection is closed if it is not. It does not apply while a response is
  being sent or a read is paused. This is also a change in behaviour: a client
  that takes longer than 30 seconds to send one command line or frame is closed;
  raise `readTimeoutMs`, or set it to 0, for such clients.
- A QUIC client could move to an address that the listener's `blockedNetworks`
  or `allowedNetworks` refuse. The lists were applied to the address a client
  connected from, not to the one it migrated to, so the server validated, and
  then sent to, a blocked address. The server now ignores such a migration and
  sends nothing to the address.
- An HTTP/3 response that a client abandoned by resetting its stream, or that
  was lost with its connection, left the servlet thread writing it blocked for
  30 seconds. The thread is now released as soon as the stream closes.
- A TCP connection that went quiet after its first byte was never closed, on
  any protocol but HTTP: `idleTimeoutMs`, documented as closing idle
  connections, was read only by the HTTP/2 and HTTP/3 code. A client could
  connect, send one byte and hold a slot against `maxConnections` and
  `maxConnectionsPerIP` for as long as it liked, before login as well as after.
  SMTP, POP3, IMAP, NNTP, FTP, DNS over TCP and TLS, and the rest now close a
  connection that neither sends nor is sent anything for `idleTimeoutMs`. It
  is one timer in the endpoint, which HTTP, SOCKS and MQTT now use as well, in
  place of timers of their own. An FTP control connection is not counted idle
  during a transfer, and each FTP data connection has the same limit.
- IMAP `loginTimeoutMs` and POP3 `transactionTimeoutMs` were documented, and
  never used. They are now the idle timeout before an IMAP login and of a POP3
  session. IMAP `commandTimeoutMs` was never enforced and still is not: it is
  documented as having no effect, and may be removed in a later release.
- FTP `PORT` and `EPRT` refuse a port below 1024, which the server would
  otherwise connect out to on the client's host (an SSH or SMTP port, say),
  unless `allowActiveModeBounce(true)` is set.
- `requireTLSForData` on the FTP server was never enforced. With it set,
  `PASV`, `EPSV`, `PORT` and `EPRT` are now refused with 522 until `PROT P`, and
  `PROT C` with 534.
- FTP lockout (`maxAuthFailures`) was checked only at `PASS`. `USER` and `ACCT`
  are now refused during a lockout, and a single connection that fails five
  logins is closed, whether or not lockout is configured.
- An FTP login that failed said whether the user exists: `USER` of an unknown
  user was refused, and `PASS` gave a different reply for an unknown user. The
  reply to `USER` is now 331 either way and `PASS` fails as for a wrong password.
  `STAT` before login no longer describes the server.
- `REIN` left the password and account handlers of the login it ended in
  place, as did a second `USER` after the first.
- A stranger could break a passive FTP transfer by connecting to the announced
  port before the client: the listener closed on the first connection, whatever
  its source. It now refuses a connection from another host and keeps listening
  for the client. A data connection is also refused when the control
  connection's address is unknown, where it was accepted.
- `PASV` no longer takes a port from the client (`PASV 22`), which bound it
  outside the configured passive range. It answers 501.
- `RNTO` checked only the source of a rename with a handler's authorisation.
  The target is checked too.
- A control character in an FTP command's argument (a bare CR or LF, NUL) is
  refused. It could otherwise appear in a reply as a line of its own. A quote
  in a path in a `257` reply is doubled (RFC 959).
- The FTP client followed the address in a `PASV` reply, so a malicious server
  could send it to another host: a request into the client's own network, or a
  bounce. It now connects to the server it is connected to, as for `EPSV`. In
  active mode it accepts the data connection only from that server.
- File names in FTP client listings that could leave the directory a download
  is saved in (`../`, a path separator in a `LIST` or `MLSD` name, control
  characters) are dropped. A listing is also decoded as a whole, so a name is
  no longer damaged where a multi-byte character spans two reads.
- The FTP client limits a reply line to 64 KiB, a multi-line reply to 1 MiB and
  a listing to 32 MiB, where a hostile server could previously grow them
  without limit.
- FTP storage quotas were checked before an upload but never charged or
  enforced during it, so a user could fill the disk with one large upload or
  many small ones. Uploads are now counted as they arrive and stopped with 552
  when they would pass the quota; replacing or deleting a file gives its size
  back.
- A connection that could not be set up after being accepted stayed counted
  towards the listener's connection limits.
- A truncated compressed request body was accepted as complete over HTTP/1.1 and
  HTTP/2.
- A WebSocket protocol error or oversized message now fails the connection at
  once (RFC 6455 section 7.1.7) instead of waiting for the peer to echo the
  Close frame, as a decompression error already did.
- Chunk extensions in an HTTP/1.1 message are limited to 16 KiB plus one octet
  for every eight octets of body, as the limit on each line alone let a client
  send long ones on tiny chunks for ever. Signed uploads, which carry a short
  extension on each chunk, are unaffected.
- WebSocket frames spanning two HTTP/2 or HTTP/3 DATA frames were lost.
- Split `Cookie` fields in HTTP/2 and HTTP/3 are joined, so the session cookie
  is no longer missed.
- A malformed cookie made every servlet request from that client fail.
- `AsyncContext.dispatch()` ended in a 404.
- A QPACK entry larger than the dynamic table is reported as an error instead of
  being acknowledged.

## [3.3.0] - 2026-11-21

### Added

- **Redis client: streamed requests.** A request argument can be an
  `ArgumentSource`, whose bytes are pulled as the connection can take them, so
  a value larger than memory can be written without being held.
  `RedisSession.set(key, ArgumentSource, ...)` takes one; RESP announces the
  length of each argument before its bytes, so a source declares its
  `length()`. The value is written in 16 KiB blocks, each pulled only while the
  endpoint holds under 64 KiB unsent (waiting on `onWriteReady`), and a stream
  with nothing to give returns 0 and calls `ArgumentSink.ready()` when it has.
  A source is opened afresh for each attempt (a cluster follows MOVED and ASK,
  a connection can be redialled); one that cannot be read again fails its
  command with `NOT_REPEATABLE` rather than sending a short value. A source
  that fails or ends short closes the connection, since the only way to
  resynchronise is to start again. The command timeout, and those of the
  commands queued behind, start when the value has been written, and the
  health check does not run while the client is sending. Keys stay in memory,
  as a cluster reads them to route. `ArgumentSource.of(bytes)` is a repeatable
  source for bytes in memory.
- **Redis client: limits on what a server can send.** `RedisClient` and
  `RedisClusterClient` (which applies them to every connection it makes) gain
  `maxLine` (the longest header or simple-string line, default 64 KiB; a
  longer one closes the connection), `maxField` (the longest identifier or
  scalar string delivered whole, default 64 KiB; a longer one fails that reply
  with `TOOLARGE` or drops that Pub/Sub message, and the connection is not
  affected) and `maxSkip` (the most read only to be discarded, default
  256 MiB; past it the connection is closed). They bound what a server, or
  anyone who can write a key it returns, can make the client hold or spend.
  Payloads are not subject to them, as they are delivered as chunks.
- **Redis client: flow control and skipping.** Every streaming callback that
  can continue returns a `ReplyFlow`: `PAUSE` stops all reads on the
  connection until `ReplyStream.resume()` (the connection costs no more
  memory however much the server has to send, and neither the command timeout
  nor the health check runs against a paused consumer), and `SKIP` discards the
  rest of that reply as it arrives, in constant memory, completing the
  command with a `CANCELLED` error without disturbing the replies around it.
  `ReplyStream.cancel()` does the same from outside an event. The timeout of a
  streamed reply is a wait for its first byte followed by an inactivity
  timeout, reset on every chunk. A connection lost mid-reply completes the
  handler with `CONNLOST` and the command is not repeated.
- **Redis client: `ReplyEventAdapter`, `InvalidationHandler`.**
  `ReplyEventAdapter` is a no-op `ReplyEventHandler` to override only the
  events wanted. `InvalidationHandler` reads the `invalidate` pushes of
  client-side caching for a cache (`invalidate(key)`, `invalidateAll()`); a key
  too long to deliver is reported as everything changed, since invalidating
  too much of a cache is safe and too little is not.
- `ParserLimits.maxNestingDepth` limits how deeply multiparts may nest in the
  MIME parser (default 64; zero or less for no limit). The parser keeps one
  boundary per open level, so a message of nothing but nested multiparts made
  it hold memory in proportion to the message size.
- A RESP codec micro-benchmark (`run_redis_codec_bench.sh`) and a benchmark of
  the Redis client against a live server (`run_redis_bench.sh`), under
  `test/benchmark`.

### Changed

- **Redis client: replies stream, and no call returns a value whose size
  depends on the server's data** (breaking). Until now the decoder assembled a
  tree of values and handlers were given whole `byte[]` and `List<RespValue>`
  values, so memory per connection was set by the largest value a server would
  ever send, and a reply over a limit closed the connection and failed every
  command pipelined behind it. The rule now: *payloads stream; protocol
  identifiers are bounded and delivered whole.* A payload (a value, a list
  element, a hash value, a published message) is only ever delivered as
  chunks; an identifier (a key, field name, channel, pattern or cursor) is
  delivered whole up to `maxField`; a scalar is delivered as a value. A
  connection costs at most its receive buffer, one line, one identifier and a
  stack of 32 counts, whatever the data. In detail:
  - `RespDecoder` is an incremental event source:
    `receive(ByteBuffer, RespEventHandler)` reports scalars, aggregates and
    strings (as chunks that are views onto the buffer it was given) and holds
    none of them. `next()` and `setMaxCollectionElements`, `setMaxBulkLength`
    and `setMaxAccumulatorBytes` are removed; `setMaxLine` and `setMaxSkip`
    are added. `RespValue` and `RespValueBuilder` are no longer public: the
    handshake and `CLUSTER SLOTS` are read by a private builder under a fixed
    4 MiB cap.
  - `BulkResultHandler`, `ArrayResultHandler` and `ScanResultHandler` take
    streaming callbacks (`handleBegin`, `handleContent`, `handleEnd`, and for
    an array `handleElementBegin` and so on) and end with
    `handleComplete(error, session)`. `handleResult(byte[], ...)` and
    `handleResult(List<RespValue>, ...)` are gone. New handlers:
    `KeyArrayResultHandler` (`KEYS`, `HKEYS`), `MapResultHandler`
    (`HGETALL`, a RESP3 map or flat pairs) and `ReplyEventHandler` (`EXEC`,
    `EVAL`, `EVALSHA`, `XREAD`, `XRANGE`, `XPENDING`, `HSCAN`, `SSCAN`,
    `ZSCAN`, `command()`, `waitAof()`). There is no collecting handler: a
    handler that needs a whole value accumulates it itself, where the limit
    and the cost are visible. `examples/redis-client` has `SmallBulk`,
    `SmallList`, `SmallMap`, `SmallKeys` and `SmallMessages` which do so under
    an explicit limit and answer `SKIP` beyond it, and `StreamingExample`
    streams a file to a key and back.
  - `StringResultHandler`, `IntegerResultHandler` and `BooleanResultHandler`
    stay, since their replies cannot exceed a line. A reply of the wrong shape
    for one, or an identifier over `maxField`, now fails only that command with
    an error that says so; before, it closed the connection.
  - `MessageHandler`'s `handleMessage`, `handlePatternMessage` and
    `handleShardMessage` become `messageBegin(MessageHeader, length,
    ReplyStream)`, `messageContent(ByteBuffer)` and `messageEnd()`. The channel
    and pattern arrive whole in the `MessageHeader`; a message with a longer
    one is dropped and reported to the new `handleDropped` (which calls
    `handleError` by default, and which the cluster relay forwards without
    ending any subscription). `PushHandler.onPush(kind, List<Object>)` becomes
    the decoder's events.
  - `hello(...)` is no longer public API: the connection negotiates RESP3
    itself (`protocol(3)`), and the reply is read by the client.
  - The decoder is stricter: a verbatim string with no format tag and a
    negative length other than the RESP2 null (`$-1`, `*-1`) are refused.
  - Cluster redirects (MOVED, ASK, TRYAGAIN, CLUSTERDOWN) are the first event
    of a reply, so a handler has heard nothing when the command is sent
    again, and a streamed read is streamed from the new owner; a redirected
    streamed request opens a fresh source. Closes #612.
- **TLS endpoints encrypt application data written together as shared
  records.** Every `send()` was encrypted and framed on its own, so a pipeline
  of small writes paid for a record each (22 bytes of header and tag, 29 in TLS
  1.2, and an AEAD operation); a hundred 30-byte writes put 5,200 bytes on the
  wire for 3,000 bytes of data. Data is now held back until the selector loop
  is about to write, so what an application sends in one go shares records.
  Data is encrypted at once when a record's worth is waiting, and before
  `close_notify` and at handshake completion, so ordering and close behaviour
  are unchanged.
- **Redis client performance.** A command is classified once, by a
  `CommandInfo` descriptor, rather than on each use; a cluster command's slot
  is found without encoding its values; a master is picked without scanning
  the 16384-slot table; commands waiting for a node connection share one timer
  and leave their queue without a scan; the next command deadline is found
  without scanning the pending queue; and a number of allocations in the
  varargs wrappers, scan arguments and slot hashing are removed. Behaviour is
  unchanged. Closes #604, #611.

### Fixed

- SMTP server sessions:
  - Commands pipelined after `QUIT`, or after a reply that closes the
    connection, were still carried out.
  - The content of a refused `BDAT` chunk was read as commands. It is now
    discarded before the refusal is sent, and a `BDAT` with no usable size
    closes the connection.
  - Commands pipelined behind an `EHLO`, `MAIL` or `AUTH` that a handler
    answered later could overtake it; only `RCPT` was held.
  - A refused `OAUTHBEARER` token was not counted towards the lockout until
    the client acknowledged it, and further tokens could be tried in the same
    exchange without being counted.
  - `ClientConnected.disconnected()` was called twice after `QUIT`.
- **A large Redis reply no longer closes the connection** (#601). The decoder
  rejected an array over 1024 elements or a bulk string over 512 KiB, which
  failed every pipelined command, so an ordinary `LRANGE`, `HGETALL` or `GET`
  of a larger value took the connection down. With streaming there is no such
  limit.
- **Large buffers are no longer pooled.** `ByteBufferPool.release()` clamped
  any buffer above 64 KiB into the 64 KiB bucket, so a multi-megabyte buffer
  was kept, handed out again for a 64 KiB request, and stayed pinned in each
  thread's pool long after the load had gone. A buffer above the largest
  bucket is now left to the garbage collector. Closes #607.
- **The qlog exporter no longer grows with every connection ever logged.** It
  remembered the reference time of every file it had closed so that a late
  event could be appended on the original epoch; it now reads the epoch back
  from the file's header, so a reopened file is continued from that and the
  exporter keeps no memory of finished connections. A second exporter over the
  same directory, as after a restart, now appends rather than writing a second
  header. The changelog's pre-rename event name `recovery:metrics_updated` is
  corrected to `quic:recovery_metrics_updated`.
- **qlog: event schema URIs and field names follow quic-events-14 and
  h3-events-14.** The event schema URIs in the trace header carry the draft
  suffix the drafts require (`urn:ietf:params:qlog:events:quic-14`, `http3-14`
  and `http-14`) instead of the bare RFC forms, which a draft implementation
  must not use; the revision is one constant, `QlogAttributes.EVENTS_DRAFT`.
  Field names that had drifted from the drafts are renamed:
  - QUIC: `owner` is `initiator`; `connection_closed` reports
    `connection_error` (the RFC 9000 error name) or `application_error`
    (`unknown`) with the number in `error_code`, instead of `connection_code`
    and `application_code`; `stream_data_moved` and `datagram_data_moved`
    carry `raw.length` instead of `length`.
  - HTTP/3: `stream_type_set` has `initiator` and `stream_type` (was `owner`
    and `new`); `parameters_set` has `initiator`, `max_field_section_size`,
    `extended_connect` and `h3_datagram` as numbers, and `unknown_settings`
    (was `owner`, `max_header_list_size`, `enable_connect_protocol` and
    `h3_datagram` as booleans, `additional_settings`); datagram events carry
    `raw.length`; `priority_updated` has `stream_id` or `push_id`; unknown
    frames have `frame_type_bytes`, unknown capsules `capsule_type_value`
    and `raw.length`; DATA frames carry `raw.length`; SETTINGS frame entries
    use the `settings_` names, and unknown settings are `unknown` with
    `name_bytes`.
  - New `quic:datagram_dropped` for a DATAGRAM too large to send and for one
    received when nothing is listening.
  Anything reading these traces by the old names must change. Closes #600.

## [3.2.0] - 2026-11-13

### Added

- **Redis Cluster client.** `RedisClusterClient` connects to a Redis or Valkey
  Cluster from one or more seed nodes and gives a `RedisSession` that sends
  each command to the node serving its key's hash slot.
  - Slot map from `CLUSTER SLOTS`, kept current by following MOVED and ASK
    replies and by refreshing the topology when a node fails; commands naming
    keys in different slots are refused before reaching the server.
  - MULTI/EXEC and WATCH are pinned to one node; TRYAGAIN and CLUSTERDOWN are
    retried; a node that cannot be reached is retried with backoff.
  - Pub/Sub: ordinary subscriptions share a connection that is restored after a
    loss; sharded subscriptions (SSUBSCRIBE, SPUBLISH, Redis 7 and later) follow
    their slot between nodes. `RedisSession` gains `ssubscribe`, `sunsubscribe`
    and `spublish`, and `MessageHandler` gains default shard callbacks.
  - Replica reads are not supported. Closes #586.
- **Redis RESP3 on cluster connections, a push listener and cluster keyspace
  notifications.**
  - `RedisClusterClient.protocol(3)` and `RedisClient.protocol(3)` send
    `HELLO 3` (with the credentials, if any) on every connection before it is
    reported ready: every node connection, the Pub/Sub connections, and those
    opened after a redirect or a topology refresh. A rejected HELLO fails the
    connection.
  - `PushHandler` receives the RESP3 pushes that are not Pub/Sub deliveries,
    such as the `invalidate` push of client-side caching (`CLIENT TRACKING`),
    with the payload converted to plain Java values. Set it with
    `RedisSession.setPushHandler` (on a cluster session it applies to every
    node connection). It is called on the connection's selector loop.
  - `RedisClusterClient.subscribeKeyspace(pattern, handler)` subscribes to
    keyspace or keyevent notifications on every primary, adds primaries found
    by a topology refresh and drops those that leave. The servers must have
    `notify-keyspace-events` enabled; the client does not configure them.
  - Closes #590.
- **Redis command timeouts, a pending-command cap and connection health
  checks.**
  - `RedisClient` and `RedisClusterClient` take `commandTimeout(Duration)`.
    A command that has not been answered in time fails its handler with a
    `TIMEOUT` error, once, on the connection's loop; the reply that arrives
    later is discarded and the connection's replies stay paired with their
    commands. `command` takes a `Duration` to override it per call (also for
    `EVAL` and `EVALSHA`). Blocking pops and blocking stream reads are given their own
    wait on top of the timeout.
  - `maxPendingCommands(int)` caps the commands awaiting a reply (default
    65536, on each connection and on a cluster node's queue while it
    connects); a command beyond it fails at once with an `OVERLOAD` error
    instead of queueing.
  - `healthCheckInterval(Duration)`: when commands are waiting (or a
    subscription is open) and the server has been silent for the interval,
    the client sends `PING`; if that goes unanswered too, the connection is
    closed and what was waiting is failed. In a cluster the node is left
    alone for a while, a fresh topology is requested, and Pub/Sub
    connections are restored.
  - **Behaviour change:** the handlers of commands still waiting on a plain
    `RedisClient` connection that drops now get an error (they were
    previously never called).
  - **Fix:** subscription commands (`SUBSCRIBE`, `SSUBSCRIBE` and the rest)
    are no longer left in the queue of commands awaiting a reply once their
    confirmations have arrived, which could attribute an error to the wrong
    command and swallow the reply to an ordinary command over RESP3.
  - Closes #592.
- **DNS relay: encrypted upstreams, query IDs, cache size and metrics.**
  - A relay with DoT or DoQ upstreams keeps one connection to each upstream
    per worker loop, found without a lock, and sends a query on the loop it
    arrived on, instead of sending all relayed traffic through one connection
    on one loop.
  - **Fix:** a query sent to an encrypted upstream was given a random 16-bit
    ID chosen before it reached a connection, and a query whose ID was already
    in flight replaced the pending one, so the earlier query was lost (about
    4% of new queries at 2,500 in flight). Each connection now allocates IDs
    itself from those not in use on it, and holds a query back, with its
    timeout running, if all 65535 are in use. `DnsQueryIdGenerator.tryAllocate`
    returns -1 when no ID is free; `allocate` no longer loops on a full set.
  - `UpstreamRelayHandler.Builder.cacheMaxEntries(int)` sets the size of the
    relay's cache (default 10,000; 0 disables it). `DnsCache` now holds its
    bound exactly and, when full, evicts the one entry nearest its expiry per
    insert, using per-stripe locks, instead of a tenth of itself under a
    process-wide lock.
  - New relay metrics, labelled by upstream address and transport:
    `dns.server.upstream.inflight` and `dns.server.upstream.id_exhaustions`.
    The upstream query, duration and failure metrics gained the same labels
    in the same release.
  - Closes #593.
- **Redis Cluster: faster recovery from a failed primary.**
  - A command refused because its node's connection is backing off now asks
    for a fresh topology (through the existing limit of one refresh a second),
    so the client learns of a promoted replica without waiting for the next,
    possibly much later, reconnect attempt.
  - Commands waiting for a connection to a node move to the node that serves
    their slot as soon as a refresh shows the slot has moved, instead of
    failing when the old node is dropped or being sent to a node that no
    longer owns the slot.
  - Closes #594.
- **DNS: a limit on queries in flight per DoT or TCP connection.**
  `DoTListener.maxInFlightQueries(int)` and
  `DnsTcpListener.maxInFlightQueries(int)` (default 128; 0 for none) bound
  the queries being handled for one connection. A client that pipelines more
  has the connection left unread until a response has been sent, so nothing
  is refused or dropped, and the server's work for one client is bounded;
  the queries already read are started first when room appears, and the
  connection is not stopped and started for every query. The connection
  limits, per-address limit and idle, read and connection timeouts are
  documented on both listeners. New metrics:
  `dns.server.connection.inflight` (a histogram of the number in flight as
  each query starts) and `dns.server.connection.backpressure` (times a
  connection was stopped at its limit), labelled by transport.
  Closes #595.
- **DNS: per-connection attributes on `DnsQueryContext`, and a cached peer
  chain.** `DnsQueryContext.getConnectionAttribute(Key)` and
  `setConnectionAttribute(Key, value)` let a handler keep state for the
  connection a query arrived on, such as a client identity parsed from its
  certificate, so that it is worked out once rather than for every query.
  `DnsQueryContext.Key.of(name)` makes a typed key, compared by identity. The
  attributes are shared by all the queries on a DoT or DNS-over-TCP
  connection, start empty on a new connection, and are released when it
  closes (a context kept by a handler cannot bring them back). A UDP or DTLS
  datagram has no connection, so nothing is kept and `get` returns null; in
  DoQ each query has a stream of its own, so they last for the query. Use
  them only on the connection's selector loop.
  Closes #596.
- **QUIC and DoQ: the client's certificate chain on the server.** A QUIC
  server that requires client certificates now reports the chain the client
  presented from `SecurityInfo.getPeerCertificates()`, as a DoT server does,
  and the server name the
  client asked for from `getServerName()`. It is known when the handshake
  finishes, so it is on the connection and on every stream of it, and a DoQ
  `DnsQueryHandler` sees it in `DnsQueryContext.getSecurityInfo()` for every
  query. The client side of QUIC can now present a certificate: a factory's
  own credentials are what its client connections offer to a server that
  asks for one. As for TLS, a certificate for client authentication only is
  accepted and one for server authentication only is refused, and a client
  with none is refused. Closes #597.
- **Timers kept on a `SelectorLoop`.** `SelectorLoop.schedule(delayMs, task)`
  and `scheduleRepeating(initialDelayMs, periodMs, task)` run a task on that
  loop's own thread, for the loop-affine deadlines, retry delays and sweeps
  of an application's handlers and clients, without a hand-off from a timer
  thread and without a lock shared with other loops. The timers live in the
  loop's own queue and the nearest deadline bounds the loop's wait for I/O,
  so there is no added thread however many timers there are, and a loop with
  none blocks until something happens. A task never runs before its delay;
  cancelling on the loop (`TimerHandle.cancel()`, idempotent) means it will not
  run, even if it was due in the same turn of the loop; repeating timers run on
  a fixed grid and, if the loop falls behind, run once and rejoin it.
  Closes #598.
- **Redis Cluster: `WAIT` on the connection that carried the write.** `WAIT`
  counts the replicas that have acknowledged the writes made on the
  connection it is sent on, and a cluster session sent it, as a command with
  no key, to any node, so its answer proved nothing. `RedisSession.waitReplicas`
  and `waitAof` take a key naming the slot whose writes to wait for. On a
  cluster session the `WAIT` is bound to the last command sent for that slot:
  it goes on the same connection straight after it, pinned there, and is never
  moved, redirected or retried. It fails, rather than be answered by a
  connection that did not carry the write, if that connection has gone or the
  slot has moved since the write, if the write is answered `MOVED` or `ASK`
  while it waits (the node's late answer is discarded), and if the connection is
  lost before the answer. `CLUSTERDOWN` and `TRYAGAIN` reach the handler. The
  client deadline is the command timeout plus the `WAIT`'s own, and a `WAIT`
  counts against the cap on pending commands. A `WAIT` or `WAITAOF` inside
  `MULTI` now fails at once, since the server does not block on it there. On a
  single node the key is ignored. `RedisSession.commandForKey` sends any
  command to the primary of the slot of a given key (the keys of the command
  itself must agree with it), following `MOVED` and `ASK`.
  Closes #599.

- **NNTP news reader server (RFC 3977).** New `gumdrop-nntp` module:
  `NntpServer.compose()` with `NntpListener` (port 119, or 563 with implicit
  TLS) serves the mailboxes of a mailbox store as newsgroups, through the
  stock `DefaultNntpHandler` or an application `ReaderHandler`, in the staged
  handler style of the POP3 and IMAP servers.
  - Commands: CAPABILITIES, MODE READER, DATE, HELP, QUIT, GROUP, LISTGROUP,
    LAST, NEXT, ARTICLE, HEAD, BODY, STAT, LIST (ACTIVE, NEWSGROUPS,
    OVERVIEW.FMT), NEWGROUPS, OVER and HDR (and XOVER and XHDR). Wildmats are
    supported (`Wildmat`).
  - Commands are read by a streaming lexer and answered one at a time, so
    clients may pipeline; articles are streamed in chunks, dot-stuffed with
    CRLF line endings, in constant memory. OVER reads only the raw headers.
  - POST, STARTTLS (RFC 4642) and AUTHINFO USER/PASS (RFC 4643), with
    `NntpListener.authenticationRequired`. A posted article reaches a
    `PostSink` dot-unstuffed, in chunks, and is never held whole: the stock
    handler keeps only the header block (up to 64 KiB), then streams the rest to
    the asynchronous writer of each newsgroup it names, pausing the connection
    through `PostState.pauseInput()` and `resumeInput()` while the store falls
    behind. A store without asynchronous append (mbox) refuses the post.
  - AUTHINFO SASL (RFC 4643 section 2.4): the server offers PLAIN, LOGIN and
    EXTERNAL (secure connections only) and SCRAM-SHA-256 from the realm's
    mechanisms; the client
    drives SCRAM-SHA-256, PLAIN, EXTERNAL, OAUTHBEARER and XOAUTH2 with
    `NntpClient.saslMechanism`.
- **SCRAM-SHA-256 client mechanism (RFC 5802, RFC 7677).**
  `SaslUtils.createClient("SCRAM-SHA-256", user, password, host)` now returns
  a client mechanism (no channel binding), checked against the RFC 7677 test
  vector and the server-side helpers. It verifies the server's signature,
  checks that the server's nonce extends its own and refuses more than a
  million PBKDF2 iterations. Available to every client that drives SASL
  through `SaslUtils.createClient`.
  - Telemetry: a trace per connection (session span, authenticated span,
    events for STARTTLS, login, articles sent and posted) and metrics under
    `org.bluezoo.gumdrop.nntp` (`NntpServerMetrics`, from
    `NntpListener.getMetrics()`): connections, session duration, commands,
    authentications by mechanism, articles retrieved and posted, bytes sent and
    STARTTLS upgrades.
  - Usenet attachments: `NntpSession.articleWithAttachments` finds the
    uuencoded blocks that news readers put in article bodies and decodes
    them as the article arrives, in constant memory, handing the text around
    them and each file (mode, name, decoded content, complete or cut off) to
    a `UuScanner.Handler`. `UuScanner` and its `Handler` are now public API in
    `org.bluezoo.gumdrop.mime`; the NNTP module requires the MIME module.
    `NntpSession.postWithAttachments` posts files the same way, uuencoding
    each `NntpAttachment` into the body after the text; `UuEncoder` is public
    too. Uploads are streamed in constant memory: `NntpSession.post(NntpPoster,
    callback)` gives the poster an `NntpPostStream` to write the article to a
    chunk at a time, each only once the connection has taken the last, and an
    attachment (a `Path`, an `NntpAttachment.Source` of your own, or bytes) is read without
    blocking the event loop, encoded and written a chunk at a time.
  - Reader mode: no IHAVE or NEWNEWS.
  - NNTP client (`NntpClient`, `NntpSession`): greeting, CAPABILITIES,
    STARTTLS (never, if offered, or required), AUTHINFO USER/PASS, GROUP,
    STAT, ARTICLE, HEAD, BODY, LIST ACTIVE, OVER, POST and any other
    command. Commands are queued from any thread and sent one at a time;
    article text is delivered dot-unstuffed as it arrives, and LIST ACTIVE
    and OVER results as parsed entries, so nothing is held whole.
  - Documented in `web/nntp.html`.
- **uuencode in the MIME layer.** `MimeParser` decodes bodies sent with
  `Content-Transfer-Encoding: x-uuencode` (also `uuencode`, `x-uue`) as they
  arrive, in any chunking, in constant memory. New `UuDecoder`, `UuEncoder`
  and `UuScanner` (which finds `begin`/`end` blocks inline in text, as in
  Usenet articles) are push codecs that hold only the position in the
  current line between calls.
- **PROXY protocol (v1 and v2) on TCP listeners.** `TcpListener.proxyProtocol(true)`
  (config `proxy-protocol`) requires every connection to begin with a
  HAProxy PROXY header, as sent by an AWS Network Load Balancer or haproxy
  or nginx in TCP mode, so the real client and destination are no longer
  lost behind an L4 relay.
  - The header is consumed before TLS on an implicit TLS listener and before
    the protocol handler is connected, so SMTP's 220 greeting is not sent
    until it has been read. A missing or malformed header, or one not
    completed within `proxyHeaderTimeoutMs` (default 5 seconds, config
    `proxy-header-timeout`), closes the connection.
  - The header's source and destination become the endpoint's
    `getRemoteAddress()` and `getLocalAddress()`, so SMTP's
    `getClientAddress()` and `getServerAddress()` report them; XCLIENT, when
    authorised, still overrides. v1 `UNKNOWN` and v2 `LOCAL` (NLB health
    checks) keep the socket addresses.
  - v2 TLVs are parsed strictly and exposed by `Endpoint.getProxyTlvs()`
    (`ProxyTlvs`: ALPN, authority, unique ID, SSL, AWS VPC endpoint ID).
  - `Endpoint.getTransportPeerAddress()` is the real TCP peer. Access
    control, rate limits and `SmtpListener.isXclientAuthorized` keep judging
    it, not the address the header asserts, so restrict a PROXY listener to
    the relay's address ranges.

### Changed

- `DotUnstuffer` moved from `pop3.client` (package-private) to
  `org.bluezoo.gumdrop.util` (public) so the NNTP server shares it with the
  POP3 client.
- **jsonparser 2.0.0.** Gumdrop now builds against jsonparser 2.0.0 (was
  1.3), whose content handler and `receive()` contract changed.
  - OAuth token introspection and JWT validation read JSON strings as they
    stream in. Only the fields they use (`username`, `sub`, `scope`, and the
    JOSE and claims fields that are validated) are collected; every other
    string is skipped without being held, and a JWT `aud` claim is compared
    to the configured audience piece by piece.
  - The introspection response parser keeps the bytes of a token that
    straddles two body chunks and presents them again with the next chunk,
    as jsonparser 2 requires. Without this a key, literal or multi-byte
    character split across chunks was lost.
  - OTLP/JSON export writes NaN and infinite doubles (gauge values, histogram
    sums, bounds, minimum and maximum) as the strings `"NaN"`, `"Infinity"`
    and `"-Infinity"`, as the protobuf JSON mapping specifies. jsonparser 2's
    `JSONWriter` refuses to write them as numbers.

## [3.1.1] - 2026-10-20

### Fixed

- SMTP server sessions:
  - Commands pipelined after `QUIT`, or after a reply that closes the
    connection, were still carried out.
  - The content of a refused `BDAT` chunk was read as commands. It is now
    discarded before the refusal is sent, and a `BDAT` with no usable size
    closes the connection.
  - Commands pipelined behind an `EHLO`, `MAIL` or `AUTH` that a handler
    answered later could overtake it; only `RCPT` was held.
  - A refused `OAUTHBEARER` token was not counted towards the lockout until
    the client acknowledged it, and further tokens could be tried in the same
    exchange without being counted.
  - `ClientConnected.disconnected()` was called twice after `QUIT`.
- **QUIC and HTTP/3 interoperability fixes found by the interoperability
  runner against other implementations** (quic-go, quiche, msquic, ngtcp2,
  picoquic, nginx, lsquic, xquic, kwik, mvfst, aioquic and others):
  - A STOP_SENDING for a stream whose sending part had finished produced a
    RESET_STREAM with its final size read as 0, which nginx rejected with
    `FINAL_SIZE_ERROR`; a retired stream is no longer reset. A stream that
    is still open is reset once, however many STOP_SENDING frames arrive, as
    mvfst closed the connection when two with different codes were answered
    by two RESET_STREAMs with different codes (RFC 9000 section 3.5).
  - The `early_data` size in a TLS NewSessionTicket is an unsigned 32-bit
    value, and a QUIC server now sends `0xffffffff` (RFC 9001 section
    4.6.1). The client read it as negative, took it for "no 0-RTT" and sent
    none, and strict clients (xquic, quic-go) discard tickets that carry
    anything else. A client's first ClientHello now offers
    `psk_key_exchange_modes`, without which picotls and NSS servers (picoquic,
    neqo) issue no resumption ticket, and a `record_size_limit` of 2^14 + 1
    from the peer is accepted.
  - HTTP/3 held back all but one large non-incremental response body, and
    closed the stream without sending the held one, so a client that asked
    for a large and a small file together got the small one as headers alone.
    The QPACK encoder declared a Required Insert Count larger than the
    section needed, which lsquic rejects with `QPACK_DECOMPRESSION_FAILED`;
    it is now one more than the largest referenced absolute index, 0 for
    none.
  - All early data goes in the client's first flight, so 0-RTT requests no
    longer wait for acknowledgements and go at 1-RTT, and 0-RTT data is sent
    again as 0-RTT after a Retry (lsquic).
  - A server held back by the anti-amplification limit put the withheld
    CRYPTO data back, so the flight resumes in order instead of after a gap
    or never (kwik gave up with `CRYPTO_BUFFER_EXCEEDED`).
  - A server reports the client's version information before a
    HelloRetryRequest, so the retry goes out in v2 when it should
    (ngtcp2), and sends an acknowledgement-only Initial in the client's
    version before switching, as RFC 9368 section 2.3 requires (picoquic).
    A QUIC server also takes the preferred group among those the client
    sent a key share for (`HandshakeConfig.acceptOfferedKeyShare`) instead of
    a HelloRetryRequest, which saves a round trip.
  - Connection migration. An endpoint now supplies its peer with spare
    connection IDs when the handshake finishes and reads
    `active_connection_id_limit`; nothing issued any before, so a peer had no
    ID for a second path (RFC 9000 section 9.5), which stopped ngtcp2 and
    picoquic answering a client's PATH_CHALLENGE at the preferred address and
    stopped servers following a rebound client. A client moves to the
    preferred address with a non-probing packet, and a server's own challenge
    on a new path is the first thing it sends there. When the peer starts
    using the next of those IDs and the peer's limit is reached, the older
    ones are retired (`retire_prior_to`) and another is issued; nginx, which
    allows two and retires none itself, otherwise had no ID left for the
    second rebinding of a client's port and the transfer stalled.
  - A server keeps reading Handshake packets until its HANDSHAKE_DONE is
    acknowledged. A client that rebound before receiving it went on sending
    at the Handshake level from its new address, and the server, having
    discarded those keys, never saw an authenticated packet from the new
    path (aioquic).
  - Loss during the handshake. A Probe Timeout now sends two datagrams in
    every packet number space (RFC 9002 section 6.2.4); a server resends its
    unacknowledged Initial and Handshake data at once when a client probes
    with a PING or repeats its ClientHello, instead of waiting for its own,
    backed-off timer. A peer that gives up on a handshake after a few seconds
    (quic-go) was gone before the third probe.

## [3.1.0] - 2026-10-16

### Added

- **CUBIC congestion control for QUIC** (RFC 9438), now the default: the
  window drops to 0.7 on loss rather than half, grows along the cubic curve
  through the window the loss happened at and beyond, never more slowly than
  Reno would on the same path, and aims lower after a loss that comes before
  the previous maximum is regained. NewReno stays available through
  `QuicTransportFactory.setCongestionControl(CC_RENO)`. `CC_BBR`, which never
  selected anything, is gone, and an unknown value is now rejected rather
  than logged and ignored.
- **HyStart++ for QUIC slow start** (RFC 9406), with either controller. A
  round trip whose minimum RTT has risen by an eighth over the previous
  round's, seen in at least eight samples, turns slow start conservative at a
  quarter of the growth, and five such rounds end it without waiting for a
  loss; an RTT that falls back resumes normal slow start. Slow start no
  longer has to overrun a queue to find out where the path's capacity is.
- **QUIC socket buffers are requested explicitly.** Every UDP socket a
  `QuicTransportFactory` opens asks for `setSocketBufferSize` (4 MB) for both
  its send and receive buffers, within what the OS allows, and logs what it
  was granted at fine level. The OS default is under a megabyte on some
  platforms, which bounded the burst a receiver could absorb between reads.

- **QUIC send pacing** (RFC 9002 section 7.7). Bulk stream data no longer
  leaves in one burst of up to the whole congestion window: it is spread over
  the round trip at 1.25 windows per RTT (2 in slow start) with bursts capped
  at the initial window, and a timer wakes the connection when the next
  datagram is due. Nothing finer than a millisecond is needed, because credit
  accrues from the time the timer actually fires. ACKs, probes and connection
  close are not paced. The congestion window now also stops growing while the
  sender is limited by its application or the peer's flow control rather than
  by the window, and qlog `quic:recovery_metrics_updated` reports `pacing_rate`.
- **QUIC receive windows tuned to the round-trip time** (RFC 9000 section
  4.2). A stream or connection window starts at the configured initial limit
  and doubles each time the peer fills half of it within two round trips, up
  to `QuicTransportFactory.setStreamReceiveWindowCeiling` (16 MB) and
  `setConnectionReceiveWindowCeiling` (24 MB); raises further apart leave it
  alone. A bulk transfer is no longer held to a fixed window per round trip.

- **gRPC message compression**, on both the server and the client. Messages
  flagged as compressed are decoded as they stream in, with `gzip` and
  `deflate` by default and `br` (Brotli, an extension that is not in the gRPC
  specification and needs a peer that has it) only when asked for with
  `GrpcRequestHandler.encodings` or `GrpcClient.encodings`. A message may not
  expand beyond the maximum message size: that is `RESOURCE_EXHAUSTED`, and a
  corrupt one `INTERNAL`. A request in an encoding that is not offered is
  answered `UNIMPLEMENTED` with `grpc-accept-encoding`. The server compresses
  responses the client accepts (`compressResponses`, `compressionThreshold`),
  and `GrpcClient.compression` compresses requests; a message that would not
  shrink is sent as it is. `ContentEncoding.SizeLimitException` tells a limit
  failure from a corrupt body, `GrpcFraming` can write the compressed flag, and
  the Python interoperability tests exercise gzip and deflate in both
  directions.

- **gRPC streaming RPCs, call metadata and deadlines**, on both the server and
  the client, additions to the 3.0 interfaces. A `GrpcServer` that returns true
  from `isStreamingSupported()` is given calls to server-streaming,
  client-streaming and bidirectional RPCs; a `GrpcCallHandler` is told of the
  half-close (`endRequests()`) and of cancellation (`cancelled()`), and
  `GrpcCall` gains `close()`, `close(status, message)`, `isReady()`,
  `onReady(Runnable)`, `pauseRequests()` and `resumeRequests()`. On the client,
  `GrpcClient.call(httpClient, path, handler)` starts a call whose request is
  streamed with `GrpcClientCall.send` and `halfClose()`, and
  `GrpcResponseHandler.onComplete` reports the final status. `GrpcMetadata`
  carries request and response metadata, including `-bin` values, through
  `GrpcCall` and `GrpcCallOptions`, with the peer's address, TLS details and
  principal on `GrpcCall`. `grpc-timeout` is honoured on the server
  (`GrpcCall.getDeadline()`, `DEADLINE_EXCEEDED`) and set on the client with
  `GrpcCallOptions.timeout` or `deadline`, which is enforced locally too.
  `HttpRequest.scheduleTimer` lets a client caller run a timer on a request's
  connection. `web/grpc.html` describes it, and the Python interoperability
  tests cover every kind of RPC, metadata and deadlines in both directions.

- **`HttpRequestHandler.failedAfterEndMessage()`**: a handler that answers a
  finished request over time, as a streaming gRPC call does, can ask to be told
  by `failed` that the peer reset the stream while its response is unfinished.
  The default is false, and other handlers are unaffected.

- **FIPS mode.** `GumdropConfig.fipsProvider` (or `-Dgumdrop.fipsProvider`)
  names one installed JCA provider, and every cipher, MAC, digest, signature,
  key exchange, key derivation and random value used by TLS 1.2, TLS 1.3,
  DTLS and QUIC is then requested from it, through a `CryptoServices` object
  per runtime. `fipsSecureRandomAlgorithm` (or `-Dgumdrop.fipsSecureRandom`)
  optionally names the provider's random source. Boot resolves the provider
  once and refuses to come up with a list of any service it lacks. Handshakes
  are held to an approved profile: AES-GCM with SHA-256 or SHA-384, ECDHE on
  secp256r1 and secp384r1, and ECDSA or RSA signatures. ChaCha20-Poly1305,
  X25519, Ed25519, ML-DSA and the hybrid ML-KEM groups are outside it, Encrypted
  Client Hello is refused, and key logging records nothing. The mode is off by
  default and a runtime that does not enable it is unchanged. The claim is
  that the runtime uses FIPS-validated cryptography, not that Gumdrop is
  validated. `Gumdrop.embedded` gains an overload taking the configuration, and
  `web/tls.html` has a FIPS mode section.

- **Servlet `upgrade()` over HTTP/2 and HTTP/3.** `HttpServletRequest.upgrade()`
  now accepts the Extended CONNECT form of the WebSocket handshake (RFC 8441,
  RFC 9220) as well as the RFC 6455 handshake on HTTP/1.1. The request goes to
  the servlet that takes the HTTP/1.1 `GET` upgrade of the same URL, and is
  matched against that servlet's `GET` security constraints. An `HttpServlet`
  is shown `GET` once so that `doGet` runs, and `getMethod()` is `CONNECT`
  after that; the request carries no `Upgrade` header. WebSocket frames that
  arrive before a worker thread calls `upgrade()` are held and passed to the
  WebSocket parser rather than delivered as a request body.

### Fixed

- SMTP server sessions:
  - Commands pipelined after `QUIT`, or after a reply that closes the
    connection, were still carried out.
  - The content of a refused `BDAT` chunk was read as commands. It is now
    discarded before the refusal is sent, and a `BDAT` with no usable size
    closes the connection.
  - Commands pipelined behind an `EHLO`, `MAIL` or `AUTH` that a handler
    answered later could overtake it; only `RCPT` was held.
  - A refused `OAUTHBEARER` token was not counted towards the lockout until
    the client acknowledged it, and further tokens could be tried in the same
    exchange without being counted.
  - `ClientConnected.disconnected()` was called twice after `QUIT`.
- **A closed QUIC stream leaves no records behind.** Its advertised limit,
  bytes received and updates owed go when the stream is retired, and its
  send offset, the peer's limit and the highest offset sent go once nothing
  of it can be sent again; a late MAX_STREAM_DATA or STREAM_DATA_BLOCKED for a
  retired stream no longer recreates them. A connection that had carried many
  streams kept a handful of entries for every one of them.

- **A QUIC connection no longer retains every byte it has sent.** The record
  of the STREAM and CRYPTO data each packet carried, kept so that a lost
  packet's frames can be queued again, is now released when the packet is
  acknowledged; it used to go only on loss, so a long-lived connection grew
  without bound.

- **QUIC no longer asks picoquic for an immediate acknowledgement dozens of
  times a transfer.** The "silence" that makes an endpoint add IMMEDIATE_ACK
  is now the time the oldest unacknowledged ack-eliciting packet has waited,
  against a round trip plus the acknowledgement delay asked of the peer,
  rather than the time since the last ACK arrived; a peer that receives
  little acknowledges rarely, so that was always long ago.

- **A lost QUIC HANDSHAKE_DONE frame is sent again** until it is
  acknowledged (RFC 9000 section 13.3). It was queued once, so a client whose
  copy was lost never confirmed the handshake, kept its Handshake keys and
  timers, and had every Handshake retransmission dropped by a server that had
  already discarded those keys.

- **QUIC pacing releases datagrams singly at contended rates.** Credit used
  to accumulate up to the initial window while the sender waited on its
  congestion window, so each acknowledgement released a pair or more back to
  back; on a bottleneck shared with TCP that cost gumdrop eight times the
  loss of peers that send one at a time, and with it most of its share of
  the link. While data is in flight the pacer now holds at most one datagram
  plus one timer tick of credit; the initial-window burst remains available
  from idle.

- **QUIC Probe Timeout probes repeat the oldest unacknowledged data** in
  their packet number space (RFC 9002 section 6.2.4), with a PING only when
  there is nothing to repeat, and a 1-RTT probe may do so beyond the
  congestion window (section 7.5). A probe used to be a bare PING, so every
  loss cost a further round trip before the data was sent again.

- **A QUIC client now addresses the server by the Source Connection ID of
  the server's Initial packet**, as RFC 9000 section 7.2 requires, rather
  than the first long-header packet it happened to see. A Retry's connection
  ID is provisional, since the server may choose another for the connection
  proper, and so is an acknowledgement-only Initial, which a server holding
  half a ClientHello has been seen to send with the client's own first choice
  echoed back. Either left the client sending every later packet to an ID the
  server no longer routed: the `retry` interop case against ngtcp2 and
  picoquic, and transfers against msquic and ngtcp2 whenever the first of the
  two ClientHello datagrams was lost. The server's
  `initial_source_connection_id` is now also checked against that Initial
  (section 7.3).

- **A call that the gRPC client fails itself, on a message it cannot decode,
  now also completes** with its status through `onComplete`, as one that
  passes its deadline does.

- **A protobuf field split across two chunks of a gRPC message lost its tail**
  on the server and in the client, because the bytes the parser had not
  consumed were discarded instead of being carried to the next chunk.
- **A unary gRPC call with a second request message** is answered with
  `INTERNAL` (13) instead of being handed to the handler as a second message.

## [3.0.0] - 2026-10-10

Major version: Java 25 baseline, in-tree TLS, Jakarta Servlet 6.1, and a
handler-first public API reshape. The items below are the large user-visible
themes since 2.2.x.

### Added

- **`DnssecChainValidator.clock(Clock)`** sets the clock that signature validity
  periods are checked against (the system clock by default), so DNSSEC data
  recorded from the real DNS can be validated as of the time it was captured.
  `scripts/capture-dnssec-fixture.sh` records such data (a maintainer tool, never
  run by the build) and the unit tests replay real chains for cloudflare.com,
  www.ietf.org, iana.org and an unsigned zone through the shipped IANA root
  trust anchors, with no network, together with damaged copies of each.

- **IMAP server example**: `examples/imap-server/ImapExample.java` serves the mbox
  fixture and shows a `DefaultIMAPHandler` subclass adding policy (it logs SELECT
  and refuses to delete INBOX). It is built by `examples-compile`.

- **SMTP server example**: `examples/smtp-server/SmtpExample.java` accepts mail
  for one domain, runs SPF, DKIM and DMARC through `AuthPipeline`, holds the final
  reply for the DMARC verdict and spools accepted messages. It is built by
  `examples-compile`.

- **WebSocket maximum message size is configurable**:
  `WebSocketRequestHandler.Builder.maxMessageSize(long)` and
  `WebSocketClient.maxMessageSize(long)` set the largest assembled message
  (default 64 MB, 0 for unlimited); `WebSocketSession.setMaxMessageSize(long)`
  changes it for one session, and `MessageSizeLimit` wraps a handler to apply it
  on any upgrade path. `WebSocketClient.addExtension` now returns the client.

- **DTLS cookie exchange is configurable through `TlsConfig`**: `requireCookie`,
  `cookieSecret` and `maxFragmentSize` reach a UDP listener (they were only
  reachable by configuring a `UdpTransportFactory` by hand). A server that
  requires cookies and is given no secret now generates a random one instead of
  failing every handshake.
- **SOCKS**: `ConnectState.getSecurityInfo()` and `BindState.getSecurityInfo()`
  give a handler the TLS session of the client, including its certificate
  chain under mutual TLS. `SocksClientConfig` is fluent (`version`, `username`,
  `password`, `handshakeTimeoutMs`), and `SocksListener.configureGSSAPI`
  returns the listener.
- **`ConnectState.getSecurityInfo()`** (MQTT): a `ConnectHandler` can read the
  TLS session of the connecting client, including its certificate chain under
  mutual TLS, from the state it is given. It is `null` for a cleartext
  connection. `WebSocketSession` gains `isSecure()` and `getSecurityInfo()`,
  which a server session answers from the HTTP/1.1, HTTP/2 or HTTP/3
  connection it was upgraded on, so MQTT over WebSocket sees the same TLS
  details (the WebSocket client's sessions do not expose them yet).
- **`AmqpClientRecovery` and `Amqp1ClientRecovery` are renamed `AmqpClient`
  and `Amqp1Client`** (breaking): they are the AMQP 0-9-1 and AMQP 1.0 clients,
  and the old names described one of their features rather than what they are.
  Behaviour is unchanged.
- **Authentication lockout is enforced**: `Listener.maxAuthFailures` and
  `authLockoutTimeMs` configured a limiter that no protocol consulted. SMTP,
  IMAP, POP3, FTP, HTTP (1.1, 2 and 3, so WebDAV and the servlet container
  too), MQTT and SOCKS now refuse a locked-out client before asking the realm
  (`Listener.isAuthLockedOut`, `recordAuthFailure`, `recordAuthSuccess`) and
  clear its count on a successful login. HTTP answers `429`.
- **`MqttListener.defaultKeepAlive` is applied**: a client that asks for no
  keep-alive gets the listener's default (60 seconds), and an MQTT 5 client is
  told through the CONNACK Server Keep Alive property.
- **Component wiring is fluent throughout** (breaking): the remaining `setXxx`
  methods on listeners, servers and policy objects become methods named for
  the setting that return the object, in line with the composition pattern.
  `Listener`: `name`, `maxNetInSize`, `maxNetOutSize`, `idleTimeoutMs`,
  `readTimeoutMs`, `connectionTimeoutMs`, `maxDtlsPeers` (and `path` on
  `TcpListener`). The protocol listeners (`SmtpListener`, `ImapListener`,
  `Pop3Listener`, `FtpListener`, `MqttListener`, `SocksListener`,
  `Http2Listener`, `Http3Listener`, `DnsListener`, `DoTListener`,
  `DoQListener`, `MdnsListener`) return their own type, so calls chain after
  `port()`; each protocol setting is renamed the same way (`setRealm` to
  `realm`, `setEnableIDLE` to `enableIDLE`, `setPasvMinPort` to `pasvMinPort`,
  `setGSSAPIServer` to `gssapiServer`, and so on), and `configureGSSAPI`
  returns the listener. The servers (`ImapServer`, `Pop3Server`,
  `SmtpServer`, `HttpServer`, `FtpServer`, `MqttServer`, `SocksServer`,
  `DnsServer`, `MdnsServer`), `RoleBasedQuotaManager`,
  `RoleAwareFTPFileSystem`, `DkimSigner`, `ArcSealer` and
  `DnssecTrustAnchorUpdater` follow. Removed rather than renamed:
  `setPort` (use `port`), `Listener.wildcard` / `setWildcard` (use
  `bindWildcard`), `setListeners(List)` on every server (use `addListener`),
  and `RoleBasedQuotaManager.setRoleQuota` (use `addRoleQuota`).
- **Listener connection limits are fluent** (breaking): `setMaxConnections`,
  `setMaxConnectionsPerIP`, `setRateLimit`, `setMaxAuthFailures`,
  `setAuthLockoutTimeMs`, `setAllowedNetworks` and `setBlockedNetworks` on
  `Listener` become `maxConnections`, `maxConnectionsPerIP`, `rateLimit`,
  `maxAuthFailures`, `authLockoutTimeMs`, `allowedNetworks` and
  `blockedNetworks`, each returning the listener (the concrete listeners
  return their own type, so calls chain after `port()`).
- **The ASN.1 BER codec moves to `org.bluezoo.gumdrop.asn1`** (breaking): it
  is no longer a subpackage of `ldap`. Update imports of `BerDecoder`,
  `BerEncoder`, `Asn1Element`, `Asn1Type` and `Asn1Exception`.
- **`Realm` is fully asynchronous** (breaking): no `Realm` method blocks the
  calling thread. Every lookup (`passwordMatch`, `getDigestHA1`,
  `isUserInRole`, `userExists`, SCRAM, APOP and CRAM-MD5 secrets, token
  validation, certificate authentication, `authorizeAs`,
  `mapKerberosPrincipal`) takes a `RealmCallback<T>` that is completed
  exactly once on the loop the realm was bound to with
  `Realm.forSelectorLoop`, possibly before the call returns. `getPassword`
  is removed. Realms whose answers are in-memory implement the new
  `SynchronousRealm`, which supplies the callback adapters. `LdapRealm`
  and `OAuthRealm` are genuinely non-blocking (one connection or request
  per operation, with a timeout), and `BasicRealm` moves slow hashed
  password checks and first SCRAM derivations to the storage executor.
  `SMTP`, `IMAP`, `POP3`, `FTP`, `MQTT`, `SOCKS`, HTTP (HTTP/1.1, HTTP/2
  and HTTP/3), WebDAV and the servlet container all wait for realm answers
  without blocking: `HttpAuthenticationProvider.authenticate` and its
  hooks take callbacks, `FtpConnectionHandler.authenticate` and
  `AuthenticatingHandler.evaluateAuthentication` report through a
  `RealmCallback`, FTP resolves roles once at login into
  `FtpConnectionMetadata` (`RoleAwareFTPFileSystem` no longer takes a
  realm), and `QuotaManager.prepare` resolves quota roles at login.
  Previously `LdapRealm` always failed on the FTP, MQTT, SOCKS and HTTP
  Basic paths and stalled the loop in WebDAV.
- **TLS is configured on `TlsConfig` only** (breaking): clients and listeners
  no longer take TLS settings piecemeal. Every client (`HttpClient`,
  `SmtpClient`, `ImapClient`, `Pop3Client`, `FtpClient`, `RedisClient`,
  `MqttClient`, `LdapClient`, `WebSocketClient`, `ConnectIpClient`,
  `ConnectUdpClient`, `AmqpClient`, `Amqp1Client`) and
  `LdapRealm` has `secure(boolean)` and `tls(TlsConfig)` in place of
  `clientCredentials`, `trustManager`, `keystoreFile`, `keystorePass`,
  `keystoreFormat`, `certFile`, `keyFile`, `verifyPeer`, `trustJvm` and
  `earlyDataEnabled` (`HttpClient.importTls` becomes `tls`). Listeners take
  `secure(boolean)` and `tls(TlsConfig)`; the public `setKeystoreFile`,
  `setCertFile`, `setServerCredentials`, `setTrustManager`, `setCipherSuites`,
  `setNamedGroups`, `setTlsVersion`, `setDtlsVersion`, `setSniHostnames`,
  `setSniDefaultAlias`, `setNeedClientAuth` and ECH setters on `Listener` are
  no longer public. `TlsConfig` gains `cipherSuites`, `namedGroups`,
  `tlsVersion`, `dtlsVersion`, `sni`, `sniDefaultAlias`, `requireClientAuth`
  and `earlyData`; client-side cipher suites, groups and version now apply to
  TCP clients too. The remaining setter-only clients (`MqttClient`,
  `WebSocketClient`, `DnsResolver`, `ConnectIpClient`, `ConnectUdpClient`) are
  fluent, and the deprecated `SmtpClient.builder()` is removed.
- **`<container>` element in `server.xml`**: the stock servlet container can
  now set `hot-deploy`, `buffer-size`, `worker-core-pool-size`,
  `worker-maximum-pool-size` and `worker-keep-alive` (seconds) without code.
  `Container.isHotDeploy()` is added to read the hot deploy setting.
- **TLS options on `server.xml` listeners**: `tls-version`, `cipher-suites`,
  `named-groups` and mutual TLS with `client-auth="required"`, trusting a PEM
  CA bundle (`ca-file`) or a Java truststore (`truststore-file`,
  `truststore-pass`, `truststore-format`). Server identity can come from PEM
  files or a keystore, as before. A keystore listener can also serve several
  certificates by SNI with `sni-default-alias` and nested
  `<sni host="..." alias="..."/>` elements.

- **Structured log events and composable exporters** (#551): operational
  logging is now a stream of `LogRecord`s with a level (`INFO`, `WARN`,
  `ERROR`, plus `ACCESS` and `QLOG`), a stable key and named attributes,
  emitted through an `EventLogger` obtained from the runtime's
  `TelemetryConfig` (`events.warn(key).attr(name, value).thrown(e).emit()`).
  Where records go is the exporter tree set with
  `TelemetryConfig.setExporter`: `DefaultExporter` (publishes through
  `java.util.logging`, so `logging.properties` and the localised bundles
  apply as before and remains the default), `OtlpExporter` and
  `OtlpGrpcExporter` (logs, traces and metrics to a collector),
  `OtlpFileExporter` (JSONL), `AccessLogExporter` (CLF or ELFF) and
  `QlogExporter`, joined by `TeeExporter`. Each exporter takes the levels it
  is configured for. Delivery is asynchronous and never blocks a connection
  thread; shutdown flushes the tree, with a standard error fallback when
  `java.util.logging` has no handler left. Roughly a thousand operational
  log sites across the protocol packages emit events; fine-grained
  `FINE` and below tracing stays on `java.util.logging`. The HTTP access log
  is now the `http.server.request` event with OpenTelemetry HTTP attributes,
  and can be exported over OTLP as well as written to a file. See
  `telemetry.html`.
- **QUIC preferred address and client migration** (RFC 9000 section 9.6):
  `QuicTransportFactory.setPreferredAddress` makes a server advertise an
  address per family in its `preferred_address` transport parameter, listen
  on each preferred port alongside its main socket, and route the client's
  packets there by the connection ID (sequence number 1) the parameter
  carries. A client migrates to a server's preferred address once the
  handshake is confirmed, from a new local socket, after validating the
  path with PATH_CHALLENGE, and retires the connection ID it used before;
  `setMigrateToPreferredAddress(false)` opts out. Path validation and
  migration now identify a path by local socket as well as peer address,
  so a server answers a challenge on the socket it arrived at. The
  quic-interop-runner server uses this for the `connectionmigration` case.
- **QUIC key update** (RFC 9001 section 6): `QuicConnection.requestKeyUpdate`
  moves a connection to the next generation of 1-RTT keys, and a peer's
  update is followed on the first packet of the new key phase. Keys of the
  previous phase are kept for three PTOs so packets reordered across the
  update are still read, header protection keys are unchanged, and a
  further update waits until a packet under the current keys has been
  acknowledged. The quic-interop-runner client uses it for the
  `keyupdate` case.
- **NSS key log** (`org.bluezoo.gumdrop.tls.KeyLog`): TLS 1.3 (TCP, DTLS and
  QUIC) and TLS 1.2 connections can report their secrets in the format
  Wireshark reads (`CLIENT_HANDSHAKE_TRAFFIC_SECRET`, `CLIENT_TRAFFIC_SECRET_n`
  through key updates, `CLIENT_EARLY_TRAFFIC_SECRET`, `EXPORTER_SECRET`,
  `CLIENT_RANDOM`). Off by default: an application sets
  `HandshakeConfig.setKeyLog` per connection or `KeyLog.setDefault` for the
  process, typically with `KeyLog.fromEnvironment()` for `SSLKEYLOGFILE`.
  The quic-interop-runner endpoint does the latter, which lets the runner
  evaluate its resumption, amplification-limit, rebinding and other
  trace-based checks.
- **quic-interop-runner endpoint** (`test/quic-interop-runner`): a Docker
  image and `InteropServer`/`InteropClient` mains that put gumdrop's QUIC
  stack through the [quic-interop-runner](https://github.com/quic-interop/quic-interop-runner)
  as server and client (HTTP/0.9 over `hq-interop` and HTTP/3), covering
  handshake, transfer, multiconnect, retry, resumption, 0-RTT, ChaCha20,
  QUIC v2, IPv6 and HTTP/3. The `QUIC interop` GitHub Actions workflow runs
  the matrix against other implementations on demand and weekly.
- **AMQP 1.0 client** (`org.bluezoo.gumdrop.amqp1.client` and
  `org.bluezoo.gumdrop.amqp1.codec`, new `gumdrop-amqp1` module, issue #501):
  a non-blocking client for brokers that speak AMQP 1.0 natively, such as
  RabbitMQ 4 and ActiveMQ Artemis, separate from the AMQP 0-9-1 client. The
  wire codec (type system, frames, performatives, message sections) has no
  client coupling so a server can reuse it. The client provides the SASL
  security layer and implicit TLS, sessions, and sender and receiver links
  with link credit and session windows, streaming a message in both
  directions without buffering it whole, explicit dispositions with
  unsettled and pre-settled deliveries, and idle-timeout keepalives. Typed
  state interfaces make out-of-order calls fail to compile.
  `Amqp1Client` reconnects with exponential backoff and re-attaches
  the application's links. Verified against RabbitMQ 4.3 (plaintext and TLS);
  see the integration test README.
- **IMAP `STATUS=SIZE` (RFC 8438)**, **`COMPRESS=DEFLATE` (RFC 4978)**, and
  **`UTF8=ACCEPT` (RFC 6855)** on the IMAP server and client: capability
  advertisement, `COMPRESS DEFLATE`, `ENABLE UTF8=ACCEPT`, client `compress()`
  / `enable()` APIs, and matching wire encoding (Part of #431).
- **IMAP `SORT` / `UID SORT` and `THREAD` / `UID THREAD` (RFC 5256)** with
  **`I18NLEVEL=1`** and `i;unicode-casemap`: `THREAD=ORDEREDSUBJECT`,
  `THREAD=REFERENCES`, server handlers, client `sort()` / `thread()` APIs
  (Part of #431).
- **Mailbox search index format v2** (`.gidx`): indexes **References** and
  **In-Reply-To** with case-preserved canonical Message-IDs; **version 1
  indexes are rejected** and rebuilt on open (Part of #431).
- **RFC 8617 Authenticated Received Chain (ARC)** in `org.bluezoo.gumdrop.smtp.auth`:
  push-parser header grouping (`ArcHeaderParser`), asynchronous chain validation
  (`ArcValidator`), intermediary sealing (`ArcSealer`), and optional ARC-aware DMARC
  alignment (`ArcDmarcPolicy` on `AuthPipeline.Builder`). See [web/smtp.html](web/smtp.html#email-auth).
- **RFC 9849 Encrypted Client Hello (ECH)** in the TLS 1.3 `HandshakeEngine`
  (RFC 9180 HPKE, X25519 + AES-128-GCM): client offer, server decrypt, acceptance
  confirmations, HelloRetryRequest, `retry_configs` / `ech_required`, client GREASE,
  and GREASE entries on server `retry_configs` lists. Server deployment via
  `ech-config-list-file`, `ech-private-key-file`, and `ech-required` on secure
  listeners in `server.xml` (TCP and HTTP/3). Outbound clients pick DNS HTTPS
  `ech` and optional `TlsConfig.clientEchConfigListFile` on HTTP/3 and TCP
  (`HttpClient`, `WebSocketClient`, `ConnectUdpClient`, and generic TCP dials).
- **RFC 8879 TLS certificate compression** (Brotli via [micula](https://github.com/cpkb-bluezoo/micula)
  `org.bluezoo:micula:1.0.0`, zlib via JDK `Deflater`/`Inflater`) in the TLS 1.3
  `HandshakeEngine`; external dependency wired like gonzalez-core, jsonparser,
  and jprotobuf.
- **HTTP response content codings** (`Content-Encoding`: `br`, `gzip`, `deflate`)
  on the HTTP server when the client sends `Accept-Encoding`; Brotli preferred.
- **In-tree TLS 1.3 engine** (`org.bluezoo.gumdrop.tls`): pure-Java handshake,
  record layer, and key schedule for TCP/TLS, DTLS, and QUIC, replacing JVM
  JSSE (`SSLEngine`) and [Agent15](https://github.com/ptrd/agent15). Includes
  hybrid post-quantum key exchange (RFC 10024) via the JDK's ML-KEM, and
  post-quantum authentication with ML-DSA-44/65/87 certificates and
  `CertificateVerify` signatures (draft-ietf-tls-mldsa; TLS 1.3, DTLS 1.3 and
  QUIC only). Named groups are configured by their IANA registry names
  (`X25519MLKEM768`, `SecP256r1MLKEM768`, `SecP384r1MLKEM1024`, `x25519`,
  `secp256r1`, `secp384r1`), and `SecurityInfo.getNamedGroup()` reports the
  group a connection negotiated.
- **DTLS 1.3** on UDP listeners (`Dtls13Session`, unified record format,
  cookie-based HelloRetryRequest) alongside existing DTLS 1.2 support.
- **Jakarta Servlet 6.1 container** on HTTP/1.1, HTTP/2, and HTTP/3, including
  request IDs and `ServletConnection`, three-argument `sendRedirect`, expanded
  error-dispatch attributes, `jakarta.servlet.request.secure_protocol` on TLS
  and QUIC, `HttpSession.getAccessor()` for use outside an active request, and
  `ByteBuffer` read/write on servlet streams. See [web/servlet.html](web/servlet.html).
- **Handler-first HTTP server wiring**: compose `HttpServer` with
  `HttpStreamHandler` implementations such as `ServletRequestHandler`,
  `WebDAVRequestHandler`, and `WebSocketRequestHandler` instead of separate
  “application server” types (see **Removed**).
- **RFC 9218 extensible prioritisation**: `PRIORITY_UPDATE` and urgency-based
  scheduling on HTTP/2 and HTTP/3.
- **RFC 9221 QUIC DATAGRAM**: unreliable datagram send/receive with
  `max_datagram_frame_size` negotiation.
- **RFC 9297 HTTP Datagrams and Capsule Protocol** over HTTP/1.1, HTTP/2, and
  HTTP/3.
- **Tomcat-style container distribution zip** (`bin/`, `lib/`, `webapps/`,
  `conf/`) as the primary servlet-container install; modular library jars are
  also published to Maven Central.

### Changed

- **HTTP Digest authentication uses SHA-256** (breaking): the server offers
  `algorithm=SHA-256` only (RFC 7616) and rejects MD5, `-sess` variants, a
  missing `algorithm` (which the RFC defines as MD5) and a missing `qop`.
  `Realm.getDigestHA1` now returns `SHA-256(username:realm:password)`; a custom
  realm that stored MD5 hashes must store SHA-256 ones. Whether a realm can do
  Digest is now declared by the new `Realm.supportsDigestHA1()` (default
  `false`; `BasicRealm` returns `true`) instead of by the removed
  `SaslMechanism.DIGEST_MD5`. The `HttpClient` refuses to answer an MD5
  challenge (named, or implied by a missing `algorithm`), answers only
  `SHA-256` and `SHA-256-sess`, and picks the SHA-256 challenge when a server
  offers several. Browsers that only speak MD5 Digest can no longer use Digest;
  Basic over TLS, or a Bearer token, are the alternatives.

- **Other MD5 uses are now SHA-256**: WebDAV ETags, the integrity check that
  decides whether `manager.war` is the genuine manager webapp (the build now
  writes `META-INF/gumdrop-manager-war.sha256`), and `web.xml` change
  detection. Servlet session ids no longer hash their random bytes. Mbox
  unique ids, which are the POP3 UIDL and IMAP unique id, are now 64 hex
  characters: **existing mbox mailboxes get different UIDLs after the upgrade,
  so POP3 clients that leave mail on the server will fetch it again once**.

- **IMAP advertises `IMAP4rev1` as well as `IMAP4rev2`**: clients such as Python's
  `imaplib` that look only for `IMAP4rev1` refused to connect to a server that
  advertised `IMAP4rev2` alone.

- **gRPC API shaped for streaming**: `GrpcResponseSender` is now `GrpcCall`
  (with `getRpc()`), `GrpcServer.startUnaryCall` is `startCall`, and
  `GrpcClient.unaryCall` is `call`, returning a `GrpcClientCall` with
  `cancel()`, so streaming, metadata and deadlines can be added later without
  changing them. An RPC declared with `stream` is refused: `UNIMPLEMENTED` from
  the server, a `GrpcException` from the client. `startMessage` and
  `endMessage` on a `ProtoMessageHandler` now bracket only the whole message;
  a nested message is the content between `startField` and `endField`.
  `GrpcException` carries a status (`getStatus()`), and `GrpcStatus` holds the
  codes.

- **HTTP clients take a list of permitted versions**: `versions(HttpVersion...)`
  replaces `h2Enabled`, `h2cUpgradeEnabled` and `h3Enabled` on `HttpClient`,
  `WebSocketClient`, `ConnectIpClient` and `ConnectUdpClient`. `h3Enabled` really
  meant "force HTTP/3"; the new list says which versions may be used and the
  client tries the highest first. All four now fall back to TCP when
  a QUIC attempt chosen by DNS HTTPS record or `Alt-Svc` fails or does not
  establish within `quicHandshakeTimeoutMs` (default 3 seconds). Permitting only
  `HTTP_3` still connects over QUIC with no discovery and no fallback, but a
  handshake that does not complete within the deadline is now an error instead of
  a wait with no end.
  `ConnectIpClient` and `ConnectUdpClient` also gain `dnsResolver(DnsResolver)`,
  as `HttpClient` and `WebSocketClient` already had.

- **DNSSEC validation runs off the selector loop and bounds NSEC3 work**:
  `DnssecChainValidator` verifies signatures and DS digests on the crypto pool
  and resumes on the resolver's loop (a saturated pool gives `INDETERMINATE`).
  A denial proof using NSEC3 with more than `DnssecValidator.MAX_NSEC3_ITERATIONS`
  (50) iterations is `INSECURE` and is not hashed (RFC 9276 section 3.2).

- **DNS client transports are configured fluently**: `TcpDnsClientTransport`
  (`secure`, `pinnedSpkiFingerprints`, `defaultPort`, `tls`),
  `DoQClientTransport` (`pinnedCertFingerprint`, `caFile`, `tls`) and
  `DoHClientTransport` (`path`, `tls`) return the transport so that calls chain.
  `DnsServer.compose()` accepts a `DnsTcpListener`, and a `DnsTcpListener` is now
  wired to its server when the server starts.

- **`Container` is configured by composition**: the servlet `Container` setters
  are now named for the setting and return the container so that calls chain:
  `hotDeploy`, `clusterPort`, `clusterGroupAddress`, `clusterKey`,
  `replicationAllowedClasses`, `bufferSize`, `workerCorePoolSize`,
  `workerMaximumPoolSize`, `workerKeepAlive`, `contexts`, `realms` and
  `resources`; `addContext`, `addRealm` and `addResource` return the container
  too. The getters are unchanged. The same applies to the rest of the gumdrop
  composition wiring around it: `Context.distributable` and
  `Context.secureHost`, `BasicRealm.href`, and the `LdapRealm` settings
  (`host`, `port`, `secure`, `startTLS`, `keystoreFile`, `keystorePass`,
  `keystoreFormat`, `baseDN`, `bindDN`, `bindPassword`, `userFilter`,
  `roleAttribute`, `rolePrefix`, `timeout`, `saslMechanism`, `selectorLoop`,
  `certLookupMode`, `certUsernameAttribute`, `certSubjectFilter`). `LdapClient`
  loses its duplicate `setSecure`, `setClientCredentials`, `setTrustManager`,
  `setKeystoreFile`, `setKeystorePass` and `setKeystoreFormat`; use the fluent
  `secure`, `clientCredentials`, `trustManager`, `keystoreFile`,
  `keystorePass` and `keystoreFormat`. The same duplicate setters are removed
  from `HttpClient`, `SmtpClient`, `RedisClient`, `Pop3Client`, `ImapClient`,
  `FtpClient`, `MqttClient` (TLS settings) and `DnsResolver` (`timeoutMs`,
  `dnssecEnabled`), each of which already had the fluent form. The
  servlet-specification JNDI resource classes keep their JavaBean setters.
  `Context` loses its no-argument constructor and the `setContainer`,
  `setPath`, `setRoot` and `setCommonDir` methods: a context is created with
  its container, path and root.

- **One `TelemetryConfig` per runtime** (#551): telemetry is configured with
  `Gumdrop.telemetryConfig` and reached through the runtime by every
  listener, endpoint and component, instead of being attached to individual
  listeners. `Endpoint.getTelemetryConfig()` never returns null, there is no
  `isTelemetryEnabled()`, and the exporter is chosen by constructing it:
  the `exporter-type`, `protocol`, `file-*-path`, `access-log-*` and
  `traces-enabled` / `logs-enabled` settings, and
  `TelemetryConfig.Protocol`, are removed. Tracing is created only when an
  exporter in the tree takes traces. Telemetry no longer registers a JVM
  shutdown hook; shutting the runtime down flushes it.
- **Exporter settings live on the exporters** (#551): the endpoints, headers,
  timeout, batch, queue, flush and metrics interval and temporality settings
  moved from `TelemetryConfig` to the exporters that use them
  (`BatchingExporter` for the batching ones, shared by `OtlpExporter`,
  `OtlpGrpcExporter` and `OtlpFileExporter`; the OTLP exporters for
  endpoints, headers and timeout; `OtlpFileExporter` for the file buffer
  size). `TelemetryConfig` keeps the identity of the service, metrics, the
  JMX bridge and the exception detail policy. TLS for the OTLP exporters is a
  `TlsConfig` set with `tls`, replacing the truststore file, password and
  format settings; a truststore file is loaded into a trust manager first.
  Exporters are constructed without a configuration and started by
  `TelemetryConfig.init()` through the new `TelemetryExporter.init` method.
  Settings on `TelemetryConfig` and the exporters follow the composition
  style of listeners and clients: methods named for the setting that return
  the object (`otlp.endpoint(url).tls(tls)`), not `setX`.
- **QUIC compatible version negotiation follows the server's preference**:
  a server now switches a client onto the first version in its own
  `setVersions` order that the client offers, instead of the client's most
  preferred offer (RFC 9368 section 2.3 makes the client's order advisory).
  The default order `1,2` therefore keeps connections on v1 unless the
  server is configured to prefer v2, which is how the quic-interop-runner's
  v2 case and other implementations expect servers to behave.
- **JNDI mail sessions use Jakarta Mail** (`jakarta.mail.Session`, resource type
  `jakarta.mail.Session`) instead of `javax.mail`, matching Servlet 6.1 and the
  `jakarta.*` namespace used everywhere else. The container now ships the Jakarta
  Mail and Activation APIs with Eclipse Angus Mail and Angus Activation as the
  implementation (the Jakarta Mail API alone cannot create a `Session`).
  A web.xml `res-type` of `javax.mail.Session` no longer matches.
- **Minimum Java version raised to 25 (LTS)**: Gumdrop 3 requires Java 25 or
  later (bumped from 17 so the in-tree TLS engine can use JCA's native
  ML-KEM/ML-DSA support). The build uses `--release 25` exclusively.
- **TCP/TLS and DTLS** now use the in-tree engine instead of JSSE
  `SSLEngine`; **QUIC/HTTP/3 TLS** uses the same engine via
  `QuicTlsClientEngine`/`QuicTlsServerEngine`, not Agent15. Application code
  that integrated via `SSLEngine` must move to Gumdrop's TLS types and
  listener/credential configuration ([web/tls.html](web/tls.html)).
- **Public API layout and naming (breaking)**: camelCase acronyms throughout
  (`HttpServer`, `SmtpClient`, …; **WebDAV** and **WebSocket** spelled as
  tradenames). Protocol facades sit at each package root; server and client
  SPI live under `{protocol}.server` and `{protocol}.client` (for example
  `http.server.HttpRequestHandler`, `http.client.HttpClient`). Mail and
  network servers are `{Protocol}Server` in `{protocol}.server` with
  root re-exports. See [CONTRIBUTING.md](CONTRIBUTING.md); the old-to-new mapping is in
  [docs/MIGRATING-TO-3.md](docs/MIGRATING-TO-3.md).
- **Modularised build**: Gumdrop is split into smaller interlinked internal
  jars (core, servlet stack, and per-protocol modules) with JPMS descriptors;
  `dist/gumdrop.jar` remains the all-in-one library artifact. Several types
  moved to JPMS-clean subpackages (`auth.oauth`, `auth.ldap`, `mailbox.spi`,
  `http.doh`, `telemetry.otlp`).
- **Protocol Buffers wire codec** is no longer in Gumdrop: the generic
  push parser and writer live in the standalone
  [jprotobuf](https://github.com/cpkb-bluezoo/jprotobuf) library
  (`org.bluezoo:jprotobuf`, package `org.bluezoo.protobuf`), used by gRPC,
  servlet session replication, and OTLP export. OTLP-specific encoders
  (`TraceSerializer`, `MetricSerializer`, `LogSerializer`) remain in Gumdrop
  under `org.bluezoo.gumdrop.telemetry.otlp`.
- **QUIC Retry-based address validation is enabled by default** on listeners.
- **Gonzalez dependency is now `gonzalez-core` only** (same JPMS module name).
- **`gumdrop-container.jar`** (fat jar) is deprecated in favour of the zip
  layout.
- **`Header` no longer appears in public or protected wire-plumbing API.**
  Outside the HPACK and QPACK codecs, only the `HeaderFields` static helpers
  take or return `List<Header>`. `HttpConnectionLike` and
  `HttpClientConnectionOps` are now package-private abstract classes (the
  protocol handlers extend them), so `HttpProtocolHandler`'s response-header,
  trailer, push and priority plumbing and
  `HttpClientProtocolHandler.endRequestWithTrailers` are package-private.
  `Capsule.capsuleProtocolEnabled` now takes the field value as a `String`,
  `PriorityParams.fromHeaders` is replaced by `PriorityParams.parse` on the
  field value, `HttpVersion.stripHttp1FramingHeaders` moved to
  `HeaderFields`, `HeaderCollector.headers()` is read through
  `HeaderFields.collected(HeaderCollector)`, and `H3Writer.fieldSectionSize`
  is package-private.
- **HTTP/2 and HTTP/3 responses keep a `Content-Length` the handler sets.** It
  was stripped as an HTTP/1 framing field; it is now sent as the handler set
  it (RFC 9110 section 8.6, RFC 9113 section 8.1.1, RFC 9114 section 4.1.2),
  including on HEAD and 304 responses, where it is the size of the
  representation. Because it must equal the DATA bytes, the server checks it:
  a body that runs past the declared length, or a response that ends short of
  it, resets the stream (`RST_STREAM` `INTERNAL_ERROR` on HTTP/2,
  `H3_INTERNAL_ERROR` on HTTP/3) with a warning instead of finishing as a
  malformed message, and `bodyContent` throws `IllegalStateException` for the
  excess. The length is not checked for HEAD, 204 or 304. HTTP/1.1 and
  inbound requests are unchanged, as is the HTTP client, which still strips
  it from the requests it sends. `HeaderFields.stripHttp1FramingHeaders` takes
  a `keepContentLength` flag.

### Fixed

- SMTP server sessions:
  - Commands pipelined after `QUIT`, or after a reply that closes the
    connection, were still carried out.
  - The content of a refused `BDAT` chunk was read as commands. It is now
    discarded before the refusal is sent, and a `BDAT` with no usable size
    closes the connection.
  - Commands pipelined behind an `EHLO`, `MAIL` or `AUTH` that a handler
    answered later could overtake it; only `RCPT` was held.
  - A refused `OAUTHBEARER` token was not counted towards the lockout until
    the client acknowledged it, and further tokens could be tried in the same
    exchange without being counted.
  - `ClientConnected.disconnected()` was called twice after `QUIT`.
- **QUIC handshakes that needed a HelloRetryRequest stalled**: both engines sent
  only their first handshake message at the Initial level and everything after it
  at the Handshake level, so after a HelloRetryRequest the server's real
  ServerHello (and the client's second ClientHello) went out at the wrong level
  (RFC 9001 section 4.1.3). A client that had been told to retry never received a
  ServerHello at Initial level, never derived Handshake keys and hung, and a gumdrop
  server could not complete a handshake with ngtcp2, picoquic or msquic, whose
  first ClientHello does not offer the key share gumdrop wants. quic-go and quiche
  offer it, which is why they were unaffected. The level is now taken from the
  message type. gumdrop's own client and server tolerated the wrong level, so the
  in-process tests never saw it. Found by the quic-interop-runner (#550).

- **QUIC server sent its NewSessionTicket at the wrong encryption level**:
  the ticket went out in a Handshake CRYPTO frame, after the server's Finished,
  instead of in a 1-RTT frame (RFC 9001 section 4.1.3). A peer that checks, such
  as quic-go, closed the connection with PROTOCOL_VIOLATION ("received crypto
  data after change of encryption level"), so a transfer with gumdrop as server
  and a quic-go client could not complete; gumdrop's own client tolerated it,
  which is why the in-process tests never saw it. It also means the server now
  gets an RTT sample from the client's acknowledgement of the ticket and
  starts asking for fewer ACKs sooner. Found by the quic-interop-runner.

- **QUIC server Initial datagrams were not padded to 1200 bytes**: a server's
  datagram carrying an ack-eliciting Initial packet must be at least 1200 bytes
  (RFC 9000 section 14.1), but only the client padded. With classical key shares
  the server's first flight was well under that, and picoquic rejected it ("Server
  initial too short"). Found by the quic-interop-runner (#550).

- **QUIC retransmitted stream data used up flow-control credit again**: the
  send-side limits were charged for every byte put on the wire, so each
  retransmission cost credit a second time, although RFC 9000 section 4.1 counts
  only the largest offset sent on a stream. After enough loss a stream's limit was
  used up by retransmissions, the lost bytes could never be sent again and the
  transfer stalled until the peer gave up (seen against msquic with three
  concurrent downloads, where the simulator's small queue drops packets). Only
  bytes beyond the highest offset sent are now charged. Found by the
  quic-interop-runner (#550).

- **QUIC kept sending to a connection ID the peer had retired**: a
  NEW_CONNECTION_ID frame whose Retire Prior To is above the sequence number in
  use retires that connection ID, and the endpoint must stop addressing packets
  to it (RFC 9000 section 5.1.2). gumdrop sent the RETIRE_CONNECTION_ID frame but
  kept using the retired ID, so msquic, which issues its first spare ID this way,
  answered every later packet with a stateless reset. It never saw gumdrop's
  acknowledgements, backed off its probe timer and a download from msquic stalled
  after about 30 KB. The connection now switches to the newest ID that is left.
  quic-go, ngtcp2, quiche and picoquic do not retire an ID in use, so they were
  unaffected. Found by the quic-interop-runner (#550).

- **QUIC receivers sent a flow-control update with nearly every packet**: once
  half of a receive window was used, the limit was raised only half a window
  ahead of the data received, which left the next packet under the same
  threshold, so every received packet cost a MAX_DATA and a MAX_STREAM_DATA
  frame. That made almost every acknowledgement ack-eliciting, so the peer had
  to acknowledge gumdrop's acknowledgements, and gumdrop sent about one packet
  per data packet it received (against quic-go, ngtcp2, msquic and picoquic)
  instead of about one per two, which defeated the ACK reduction of the ACK
  scheduling work. The limits are now raised a full window ahead, so an update
  goes out once per half window. Found by the quic-interop-runner (#550).

- **Security advisories fixed since 2.2.0** (affected versions up to 2.2.0):
  - GHSA-4vx4-8xxq-gvwj: the protobuf varint parser mistook a field value of
    `-1` for "need more data" and stalled gRPC and telemetry parsing for good.
  - GHSA-j73j-4776-j4j8: a message with more than one `From` header could get a
    DMARC pass for the domain of the last one while a mail client showed
    another. A second `From` now voids the DMARC verdict.
  - GHSA-w9c7-pj22-vfw7: a DKIM signature whose `h=` did not cover `From`
    produced a DKIM pass that DMARC then relied on, allowing same-domain
    sender spoofing. Such a signature is now a `PERMERROR`.
  - GHSA-9p92-hc4p-35rp is resolved by removing DIGEST-MD5 (see **Removed**).
  - **DNSSEC chain validation accepted forged answers** (not yet advisory
    numbered; the same chain walk is in 2.2.0). The validator verified an
    answer's signature with whichever zone key signed it, then tied the zone to
    its parent by matching a *different* key, the KSK found in the same
    unauthenticated key list, against the DS record. It never checked that the
    DNSKEY RRset was signed by a key the DS or trust anchor vouches for, so an
    attacker could sign a forged answer with a key of their own and send it
    with the genuine KSK beside it to get `SECURE`. A signing key must now be
    authenticated: the DNSKEY RRset has to be signed by a key that a trust
    anchor or DS record names (or the signing key must itself be named). This
    applies at every level of the chain, including the DS RRset. DNSSEC
    validation is off unless enabled on the resolver, but the DNS relay server
    uses the same validator.
  - **A key set that does not match a configured trust anchor is `BOGUS`**
    (it used to look unsigned). With the root's keys not authenticated, the walk
    asked for a DS record above the root, got an empty answer and reported
    `INSECURE`, so a forged root key set downgraded silently. Any zone that has
    an anchor must now match it.
  - **DNSSEC now tries every RRSIG** on an RRset instead of only the first, so
    an algorithm or key rollover (several signatures, not all usable) no
    longer makes a valid zone `BOGUS`.
  - **A zone signed only with an unsupported algorithm is `INSECURE`, not
    `BOGUS`** (RFC 4035 section 5.2), but only once the parent's DS RRset has
    been authenticated, and not when the DS RRset names a supported algorithm,
    so an injected signature cannot downgrade a signed zone.

- **SMTP EHLO and HELO named the server by its socket address**: the first line
  read like `/[0:0:0:0:0:0:0:1]:2525 Hello client`, and the same string was used in
  CRAM-MD5 and DIGEST-MD5 challenges and in the default greeting. The server now
  announces the domain at the start of the 220 greeting the handler supplied
  (RFC 5321 section 4.2), or its address as an address literal (`[192.0.2.1]`,
  `[IPv6:::1]`) when the greeting names none.
- **SMTP per-recipient DSN parameters were unreachable**: NOTIFY and ORCPT were
  parsed and then discarded. `RecipientState.getRecipientDsnParameters()` now
  returns them to the handler in `rcptTo`.

- **SMTP DATA never ended the message on the pipeline**: `SmtpPipeline.endData()`
  was only called for messages sent with BDAT, so `AuthPipeline` never ran DKIM,
  ARC or DMARC for ordinary DATA mail and its DKIM and DMARC callbacks never
  fired. It is now called for both, just before `messageComplete`.
- **`AuthPipeline` failed when an SPF answer arrived after a reset**: a DNS answer
  that came back once the transaction had ended or the connection had closed
  threw a `NullPointerException` on the I/O thread. Late results are now
  discarded.

- **Cleartext HTTP/2 (h2c) upgrade answers on HTTP/2 stream 1**: a request with
  `Upgrade: h2c` was given to the application before the connection had
  switched, so a handler that replied from `endHeaders()` sent an HTTP/1.1
  response ahead of the `101`, and the `101` followed it. The request is now
  held (with its body) until HTTP/2 is established and then delivered as stream
  1. The connection was also still treated as HTTP/1.1 after the switch, so the
  upgrade request's response body went out as HTTP/1.1 chunked framing inside
  HTTP/2 DATA frames; it is now framed as HTTP/2.

- **gRPC server responses are valid for other gRPC clients**: a successful call
  now ends with the `grpc-status: 0` trailer that gRPC requires (clients other
  than Gumdrop's own treat a response without it as a failed call), and
  `grpc-message` is percent-encoded as the protocol specifies.

- **WebDAV responses are streamed instead of buffered**: PROPFIND, PROPPATCH,
  LOCK and collection DELETE multi-status responses were assembled whole in a
  `ByteArrayOutputStream` and sent with a `Content-Length`, and PROPFIND first
  gathered every resource, attribute, lock and dead property of the tree in
  memory. Responses now go out in chunks as they are written, PROPFIND walks
  the tree a batch at a time and waits for the transport between batches, and
  a failed connection stops the walk. A `Depth: infinity` PROPFIND also no
  longer lists each subdirectory twice.

- **`LdapRealm.startTLS(true)` now upgrades the realm's connections**: it was
  stored but never applied, so a realm configured for STARTTLS bound in the
  clear. Each connection is now upgraded before any bind; if the upgrade
  fails the operation fails closed without sending credentials. It has no
  effect with `secure(true)`.

- **PEM private keys in SEC1 form** (`-----BEGIN EC PRIVATE KEY-----`, as
  written by `openssl ecparam -genkey` and `openssl ec`) are now accepted
  by `PemCredentials.loadPrivateKey`, with the curve taken from the key's
  own parameters or the file's `EC PARAMETERS` block; previously only PKCS8
  `PRIVATE KEY` blocks loaded.
- **HTTP/2 request trailers no longer cause a GOAWAY.** A HEADERS frame on a
  stream that was already open was checked as if it opened a new stream, so a
  client that sent trailers had its connection closed with `PROTOCOL_ERROR`.

- **Module-path correctness of the modular jars.** A new check
  (`ant jpms-check`, `scripts/check-jpms.py`, run in CI and before every
  release) compares each module's descriptor, exports and Maven POM with what
  its classes really use; `--validate-modules` alone did not notice these:
  - `gumdrop-http` could not be used on the module path (`HttpClient` failed
    with `IllegalAccessError`: the module did not read `java.logging`); several
    modules lacked `requires java.logging`, `java.xml`, `java.security.sasl`
    or the Gonzalez library they use.
  - The server SPI packages `http.server`, `websocket.server`, `dns.server`,
    `mdns.server`, `webdav.server`, `servlet.server` and `client` were not
    exported, so `HttpRequestHandler`, `DnsServer` and the other primary
    server types were unreachable from other modules.
  - Classes that load a message bundle belonging to another module
    (telemetry export, the LDAP and OAuth realms, DKIM parsing) failed with
    `MissingResourceException`; the owning modules now open the bundle package
    to them.
  - Over-declared dependencies are gone: `redis`, `socks`, `ftp`, `amqp`,
    `mdns` and the other protocol modules require only `core` (previously also
    `http` and `mime`), so depending on one no longer drags in the others.
    The Maven POMs in `central/` carry exactly the same dependencies.
- **`gumdrop-http` no longer depends on the servlet API or JavaMail.**
  `HttpAuthenticationMethods` has its own `BASIC`/`DIGEST`/`FORM`/`CLIENT_CERT`
  constants (same values), and it no longer needs `gumdrop-mime`.
- **`Http1Parser` and `HttpMessageHandler` (new, not yet wired into the server or
  client).** A push parser for HTTP/1.x messages that reports a request or
  response as events in the shape of `MimeHandler`: start events (`method`,
  `target`, `version`, `status`, `reason`), typed field events (`contentType`,
  `contentDisposition`, `longHeader`) and `header(name, ByteBuffer)` for the
  rest, then `endHeaders`, body, `trailer`, `endMessage`, and `error`.
  Values and body data are read-only views of the received bytes, not copies,
  except for a field folded over several lines, which is rebuilt. It is strict
  about what enables request smuggling: CRLF only, token names with nothing
  before the colon, no control characters in values, and a contradictory
  `Content-Length`/`Transfer-Encoding` is an error. `HttpMethod` is an open
  enumeration (known constants, plus any other valid method token) and
  `HttpError` names the failures. The HTTP/1.x `Host` field is reported as
  `authority`, as `:authority` is in HTTP/2 and HTTP/3.
- **The server's HTTP/2 and HTTP/3 request paths now run on the message events (breaking
  for handler authors, in stages).** `HttpRequestHandler` extends
  `HttpMessageHandler`. A request over HTTP/2 or HTTP/3 reaches a handler as
  `version`, `method`, `scheme`, `target`, `authority`, the field events,
  `endHeaders`, `bodyContent` and `endMessage`, in that order. The server
  holds the header section until it has decided what to do with the request
  (authentication, size limits, upgrade, which handler to bind) and then replays
  it (`HttpMessageRecorder`). The older `headers`, `startRequestBody`,
  `requestBodyContent`, `endRequestBody` and `requestComplete` methods are still
  called, so existing handlers keep working while they move over; they will be
  removed. The `state` parameter of the handler methods is now named `response`.
  Consequences of the stricter rules now being applied in one place
  (`FieldSectionAdapter`): a plain `CONNECT` over HTTP/2 or HTTP/3 must have
  `:authority` and no `:scheme` or `:path` (RFC 9113 section 8.5); a pseudo-header in
  trailers is refused; and an HTTP/3 request missing a mandatory pseudo-header
  is reset with `H3_MESSAGE_ERROR` instead of being answered with a 400.
- **The server reads HTTP/1.x requests with `Http1Parser`.** A request over
  HTTP/1.0 or HTTP/1.1 now reaches a handler through the same message events
  as HTTP/2 and HTTP/3. The lexer-based request parser in
  `HttpProtocolHandler` is gone. Behaviour that changes with it: a request
  without `Content-Length` or `Transfer-Encoding` has no body, whatever its
  method, so an HTTP/1.0 `POST` that relied on "body until close" is handled
  as a `POST` of nothing (RFC 9112 section 6.3); a request line naming `HTTP/2.0` other than the connection preface is
  answered `505` rather than `400`; a quoted-string chunk extension is
  accepted (RFC 9112 section 7.1.1); chunk data is streamed, so a chunk is no
  longer limited to 10 MB and a body over the size limit is refused once its
  data arrives rather than when the chunk size is read; field values are
  passed as sent, with the whitespace inside a value kept; and a field line
  may be at most 8192 octets, folded lines included.
- **The bundled handlers take the message events (breaking for code that
  constructs them).** `NotFoundHttpRequestHandler`, the gRPC handlers,
  `ConnectUdpRequestHandler`, `ConnectIpRequestHandler`, the WebSocket upgrade
  handler, the servlet and WebDAV handlers and the examples now work from
  `endHeaders`, `bodyContent` and `endMessage` instead of the older
  `headers`, `startRequestBody`, `requestBodyContent`, `endRequestBody` and
  `requestComplete`. A handler takes its `HttpResponse` when it is created
  (from `openStream(response)`), so the constructors of `NotFoundHttpRequestHandler`
  (no longer a shared `INSTANCE`), `ConnectUdpRequestHandler`,
  `ConnectIpRequestHandler`, `ServletHandler` and the WebDAV file handler gain
  a `response` argument. The servlet container now sees a `Content-Type` in its
  normalised form, and an HTTP/1.1 `Host` as `host` for HTTP/2 and HTTP/3 as
  well. `gumdrop-grpc` and `gumdrop-webdav` now require `gumdrop-mime`.
- **The older request-handler callbacks are removed (breaking).**
  `HttpRequestHandler` no longer has `headers`, `startRequestBody`,
  `requestBodyContent`, `endRequestBody` or `requestComplete`. A request is
  the events of `HttpMessageHandler`: the start-of-request and field events,
  `endHeaders`, `bodyContent` (zero or more times), trailer fields as `header`
  events, and `endMessage`, which is what `requestComplete` was. A response
  uses the same events with `status` and `reason` in place of `method` and
  `target`. `failed(response, cause)` is now `failed(Exception cause)` on
  `HttpMessageHandler`, for an exchange that ends without `endMessage`
  (reset stream, closed connection, QUIC close); `error` stays for a malformed
  message. The `web/` pages show the new shape.
- **The HTTP client delivers responses as message events (breaking).**
  `HttpResponseHandler` extends `HttpMessageHandler`: a response arrives as
  `version`, `status`, `reason`, the field events, `endHeaders`, `bodyContent`,
  trailer fields as `header` events, and `endMessage`, over HTTP/1.x, HTTP/2 and
  HTTP/3 alike, the same events a server handler gets for a request but for how
  the message starts. The `ok`, `error`, `header(String, String)`,
  `startResponseBody`, `responseBodyContent`, `endResponseBody` and `close`
  callbacks, and the `HttpResponse` class, are removed: a handler looks at the
  status code (an error response is an ordinary `status`), `close` is
  `endMessage`, and `failed(Exception)` is unchanged. `error(HttpError, String)`
  reports a malformed response. Interim `1xx` responses are not delivered. Field
  names reach `header` in lower case and values as octets, with `Content-Type`,
  `Content-Disposition` and `Content-Length` as their own typed events.
  `GrpcClient`, `WebSocketClient`, `OAuthRealm`, the DoH transport, the OTLP
  exporters and the CONNECT-UDP and CONNECT-IP clients are migrated. The
  HTTP/1.x client now reads responses with `Http1Parser`, and HTTP/2 and HTTP/3
  field sections go through `FieldSectionAdapter`, so responses are held to the
  same rules as requests: a malformed status line, a field line with no colon,
  an obs-fold with nothing to continue, a non-numeric `Content-Length` (or a
  list of them), `Content-Length` together with `Transfer-Encoding`, a response
  without `:status`, and a connection-specific field in an HTTP/2 or HTTP/3
  response all fail the response instead of being tolerated; an unsolicited
  `101` fails it too. A response with neither length nor chunking runs until
  the connection closes (RFC 9112 section 6.3) rather than failing.
- **The HTTP client's request API mirrors the events a server receives
  (breaking).** The response handler is given when the request is made:
  `client.get(path, handler)`, `post`, `put`, `delete`, `head`, `options`,
  `patch`, and `client.request(HttpMethod, path, handler)`. A request is then
  built with the same calls and types as the incoming events: `header`,
  `longHeader`, `dateHeader(String, Instant)`, `contentType(ContentType)` and
  `contentDisposition(ContentDisposition)`, then `bodyContent(ByteBuffer)` any
  number of times and `endMessage()`. `send`, `startRequestBody`,
  `requestBodyContent` and `endRequestBody` are removed. Nothing is written
  until it is needed: the header section goes out with the first piece of body,
  or with `endMessage()` if there is none; `endHeaders()` sends it at once for a
  request whose body flows for the life of the exchange (an Extended CONNECT
  tunnel). The first piece of body is held back until it is known whether it is
  also the last, so a one-piece body is sent with its end flag in the same
  frame (HTTP/2, HTTP/3) or as a `Content-Length` body instead of a chunked
  one (HTTP/1.x); later pieces are sent as they are given. `bodyContent` still
  returns the number of bytes taken, for backpressure.
  A field given after the body has begun is a trailer: it is sent after the
  last chunk on HTTP/1.x (so the body is chunked, even if it is a single
  piece), and as a final HEADERS frame on HTTP/2 and HTTP/3, queued behind any
  body still waiting for flow control.
- **`HttpResponseState` is now `HttpResponse` (breaking).** The server-side
  type a handler answers a request with is renamed to match the `response`
  parameter of `HttpStreamHandler.openStream(response)`; the client's own
  `HttpResponse` class is gone, so the name is free. It is still in
  `org.bluezoo.gumdrop.http.server`.
- **Date fields are `dateHeader` events.** `HttpMessageHandler` has a
  `dateHeader(String name, Instant value)` event, the counterpart of
  `HttpRequest.dateHeader`. `Date`, `Expires`, `Last-Modified`,
  `If-Modified-Since`, `If-Unmodified-Since`, `If-Range` and the date form of
  `Retry-After` arrive as one when the value is a valid HTTP-date (always GMT,
  hence an `Instant`), and as an ordinary `header` event when it is not; the
  seconds form of `Retry-After` is a `longHeader`. A handler that collects
  fields must now handle `dateHeader` too.
- **Trailer fields are `header` events.** `HttpMessageHandler` has no `trailer`
  event: `bodyContent` is called any number of times, and the body ends at the
  first field event after it (a trailer) or at `endMessage`. A handler tells a
  trailer from a header by whether `endHeaders` has been seen.
  Trailer fields are typed like header fields where that makes sense
  (`Date`, `Expires`, `Last-Modified` and `Retry-After` arrive as
  `dateHeader` or `longHeader`). Fields that must be known before the content
  (framing, routing, request modifiers, authentication; RFC 9110 section
  6.5.1) are dropped, and a pseudo-header in an HTTP/2 or HTTP/3 trailer
  section is still malformed.
- **The server `HttpResponse` writes the same events.** `headers(Headers)`,
  `startResponseBody`, `endResponseBody`, `responseBodyContent`, `complete`,
  `sendInformational` and `pushPromise(Headers)` are gone. A response is
  `status(int)`, any number of `header`, `longHeader`, `dateHeader`,
  `contentType` and `contentDisposition` calls, an optional `endHeaders()`,
  `bodyContent(ByteBuffer)`, and `endMessage()`. The header section goes out
  with the first body chunk, or with the end of the message for a response
  with no body, so a status-only response is one header section that ends the
  stream; `endHeaders()` sends it at once, for streaming. With no status the
  response is a 200. A 1xx `status` followed by `endHeaders()` sends an
  interim response. A field added after the body began is a trailer field:
  an HTTP/2 or HTTP/3 final HEADERS frame, or the fields after the last chunk
  in chunked HTTP/1.1 (HTTP/3 trailers were previously dropped). Server push is
  `startPushPromise(HttpMethod, target)`, `header` calls for the promised
  request, `endPushPromise()`; the server supplies `:scheme` and
  `:authority`. `header(String, ByteBuffer)` is the primary field method on
  `HttpResponse` and `HttpRequest`, as on `HttpMessageHandler`;
  `header(String, String)` is a convenience that calls it.
- **Client push mirrors server push.** `PushPromise` is gone. A server's push
  promise reaches `HttpResponseHandler.pushPromise()`, which returns a
  `PushPromiseHandler` (or null to refuse): it receives the promised request as
  the events of a request, then `pushedResponse()` returns the handler for the
  pushed response, or null to refuse it. A malformed promised request is reset
  with PROTOCOL_ERROR before any handler is asked.
- **`org.bluezoo.gumdrop.http.Headers` is removed.** Nothing in the public HTTP
  API mentions it. Internal field lists are `List<Header>`, with lookups in the
  new `HeaderFields` utility; the servlet module keeps its own header store.
- **`FieldSectionAdapter`.**
  Receives the fields the HPACK and QPACK decoders push and turns an HTTP/2 or
  HTTP/3 field section into the same `HttpMessageHandler` events (the
  pseudo-headers become `method`, `target`, `scheme`, `authority`, `protocol`
  and `status`), applying RFC 9113 section 8 and RFC 9114 section 4: lower-case
  names, pseudo-headers first and once, no connection-specific fields, the
  pseudo-headers a request or response needs. A section that breaks the rules
  is one `error` event, sent after the decoder has read all of it. A given
  message now yields the same events over HTTP/1.x, HTTP/2 and HTTP/3, which a
  test checks. `FieldDispatcher` is the shared typed-field logic.
- **Header fields reach the receiver as octets, and are checked there (breaking).**
  The HPACK and QPACK decoders now deliver each field to a
  `HeaderFieldHandler` as the octets that were on the wire, replacing
  `hpack.HeaderHandler` and the list QPACK returned. They no longer judge what a
  field contains: the whole block is decoded and acknowledged, and the receiver
  then refuses an invalid field with a stream error (`RST_STREAM` /
  `H3_MESSAGE_ERROR`, RFC 9113 section 8.1.1, RFC 9114 section 4.1.2) instead of
  the decoder failing the connection with `COMPRESSION_ERROR`. HTTP/1.x, HTTP/2
  and HTTP/3 now agree on octets above 0x7F (one character per octet), where
  HTTP/2 and HTTP/3 used to reject them. This is the first step of replacing
  `Headers` in the handler SPI with typed field events.
- **Fixed: the HPACK decoder's dynamic table was unbounded** until the peer sent
  a table-size update (RFC 7541 section 4.2 starts it at the negotiated
  `SETTINGS_HEADER_TABLE_SIZE`), so a peer could grow a connection's memory
  without limit.
- **Fixed: an invalid value in the last header line of an HTTP/1.x request**
  escaped as an unhandled exception instead of a 400.
- **Request header values are no longer RFC 2047-decoded (breaking).** The HTTP/1.x
  server used to turn a field value such as `=?UTF-8?Q?caf=C3=A9?=` into the
  decoded text before handing it to the application. HTTP does not define that
  (RFC 9110 section 5.5 mentions RFC 2047 only as history and says to treat
  octets above 0x7F as opaque), so values now reach the application exactly as
  received. Each octet maps to the character of the same value (ISO-8859-1), so
  nothing is lost; an application that expects a particular encoding decodes
  the value itself. Use the RFC 8187 form for non-ASCII parameters.
- **Response header values must be US-ASCII (breaking).** A handler that sets a
  response header whose value has a non-ASCII character now gets an
  `IllegalArgumentException` from `HttpResponse.headers(...)` or
  `sendInformational(...)` (HTTP/1.1, HTTP/2 and HTTP/3), naming the header.
  Previously HTTP/1.x quietly re-encoded such values as RFC 2047 words, which
  HTTP does not define (RFC 9110 section 5.5 leaves non-ASCII octets opaque) and
  which a peer may not decode. Encode the value yourself before setting it, for
  example with the RFC 8187 form for parameters.
- **`gumdrop-telemetry` no longer depends on `gumdrop-grpc`**: the OTLP/gRPC
  exporter frames its own messages (five bytes of framing), checked against the
  gRPC module's implementation by a test.
- **`jakarta.servlet.jsp` moved from `gumdrop-core` to `gumdrop-servlet`**, so
  core no longer needs the servlet API.
- **Client connections now fall back across resolved addresses** (RFC 8305):
  `ClientEndpoint` previously used only the first address a host name
  resolved to, so an unreachable IPv6 address failed the connection even when
  IPv4 worked. Address families now alternate and a failed attempt moves on to
  the next address; the handler sees an error only when all have failed.
- **HTTP/3 conformance**: SETTINGS must be first and sent once; enforce
  `SETTINGS_MAX_FIELD_SECTION_SIZE`; reject bad GOAWAY and unpermitted push
  frames; treat premature control/QPACK stream closure as
  `H3_CLOSED_CRITICAL_STREAM`; HTTP/3 and QPACK application error codes
  aligned with the spec.
- **QUIC**: honour peer `MAX_STREAMS` when opening streams; defer client-rebind
  PING until the handshake has settled.
- **HTTP client**: defer closing a shared HTTP/1.1 or HTTP/2 origin connection
  until its streams have drained.

### Removed

- **`gumdrop-protocols.jar`** aggregate (superseded by per-protocol jars and
  `gumdrop.jar`).
- **Separate HTTP application server types** `ServletServer`, `WebdavServer`,
  and `WebSocketServer` (and related listener-only entry points): use
  `HttpServer` with `ServletRequestHandler`, `WebDAVRequestHandler`, or
  `WebSocketRequestHandler` instead.
- **`HttpRequestHandlerFactory`**: register a handler or router on
  `HttpServer` directly.
- **`org.bluezoo.gumdrop.telemetry.protobuf`**: generic codec removed in
  favour of `org.bluezoo.protobuf` in jprotobuf (see **Changed**).
- **`gumdroprc` XML configuration and `ComponentRegistry`** (breaking):
  `org.bluezoo.gumdrop.config` (`ConfigurationParser`, `ComponentRegistry`,
  reflective setter injection), the `GumdropConfigurator` SPI, and
  `Gumdrop.getInstance(File)` are gone, along with `Gumdrop.main()` itself.
  Applications compose servers in Java - see
  [web/configuration.html](web/configuration.html). The one exception is the stock
  servlet container distribution: its launcher
  (`Bootstrap`/`ContainerMain`) reads a new, minimal `server.xml` (contexts,
  realms, listeners only - not a `gumdroprc` replacement) - see
  [CONTAINER-DEPLOYMENT.md](docs/CONTAINER-DEPLOYMENT.md).
- **`health` package** (`HealthServer` and the k8s liveness/readiness HTTP
  endpoint it exposed): polling a service over HTTP for readiness is the
  wrong pattern for cloud operations, and no replacement is planned.
- **MD5- and SHA-1-based authentication** (breaking, intentional): these
  mechanisms allow offline dictionary attacks on a captured exchange, make the
  server hold the password or a password-equivalent, and have no channel
  binding, so they are removed rather than deprecated. Clients and devices that
  can speak nothing else will stop working; use SCRAM-SHA-256, or PLAIN or
  OAUTHBEARER over TLS.
  - SASL **CRAM-MD5** and **DIGEST-MD5** are gone from the SMTP, IMAP and POP3
    servers and from `SaslUtils.createClient` (which now returns `null` for
    them). `SaslMechanism.CRAM_MD5` and `DIGEST_MD5` and the `SaslUtils` MD5
    helpers are removed. `LdapRealm.saslMechanism` rejects both names with an
    `IllegalArgumentException` when configured. This resolves
    GHSA-9p92-hc4p-35rp (the DIGEST-MD5 client never required the server's
    `rspauth`) by removing the vulnerable client.
  - POP3 **APOP** is gone, on the server (`Pop3Listener.enableAPOP`,
    `Pop3Server.enableAPOP`, `ConnectedState.acceptConnectionWithApop`) and
    the client (`ClientAuthorizationState.apop`, `ApopReplyHandler`).
    `RemoteGreeting.handleGreeting` loses its `apopTimestamp` parameter.
  - `Realm.getCramMD5Response` and `Realm.getApopResponse` (and the
    `SynchronousRealm` forms) are removed.
  - **TSIG** accepts only `hmac-sha256`: `hmac-md5` and `hmac-sha1` keys are
    rejected when a `TsigKey` is created, and `TsigKey.HMAC_MD5` and
    `HMAC_SHA1` are removed.
  - **DKIM** `rsa-sha1` signatures fail verification without a key lookup
    (RFC 8301) and `DkimSigner.algorithm` refuses to sign with it.
  - **`BasicRealm`** no longer accepts the SHA-1 password hash formats `{SHA}`
    and `{SSHA}`. A user stored with one cannot authenticate until the password
    is re-stored as `{PBKDF2}` (recommended), `{SHA256}` or `{SSHA256}`.
    `Realm.ScramCredentials.derive` accepts only `SHA-256`.
  - **DNSSEC** no longer accepts SHA-1 DS digests (type 1). A DS RRset that
    offers no supported digest type is now treated as unsigned (`INSECURE`)
    once the DS RRset itself has been authenticated, as RFC 4035 section 5.2
    describes; it used to be `BOGUS`. Delegations that carry only a SHA-1 DS
    still resolve but lose DNSSEC protection. RSASHA1 key algorithms were
    already unsupported.
  - Not removed, because a protocol requires them and they do not authenticate
    anyone: SHA-1 in the WebSocket handshake accept key (RFC 6455), the NSEC3
    hash in DNSSEC, and Redis `EVALSHA` script ids.

## [2.2.0] - 2026-08-20

### Added

- **Pure-Java QUIC/HTTP/3 transport** replacing the quiche/BoringSSL JNI
  stack: QUIC v1 packet protection, loss detection/congestion control
  (NewReno), TLS 1.3 via [Agent15](https://github.com/ptrd/agent15),
  full QPACK dynamic-table support, HTTP/3 client and server, DoQ client,
  0-RTT, Retry packets, passive connection migration, WebSocket-over-HTTP/3
  (RFC 9220), and automatic h3/h2/h1.x transport negotiation.
- **Multicast DNS (RFC 6762) and DNS-SD (RFC 6763)**: new
  `org.bluezoo.gumdrop.mdns` package. `MdnsServer`/`MdnsListener`
  implement the full RFC 6762 peer lifecycle for a `.local` hostname -
  probing with conflict detection and automatic rename, announcing,
  answering queries (with known-answer suppression and QU-bit unicast
  replies), and a goodbye packet on shutdown - plus an `MdnsCache` for
  querying other hosts' records, with RFC 6762 §5.2 active refresh and
  §10.2 cache-flush semantics. `DnssdAdvertiser` auto-advertises
  gumdrop's own configured services (HTTP, IMAP, POP3, FTP, SMTP, DNS)
  as browsable DNS-SD records. `DnsQuestion`/`DnsResourceRecord` in the
  `dns` package gained the QU and cache-flush wire-format bits mDNS
  needs, plus a multi-string TXT record factory for DNS-SD attribute
  pairs, and gained HTTPS/SVCB (RFC 9460) record factory methods.
- **RFC 10029 batched DNS queries** (`DnsResolver.queryBatch()`/
  `BatchQueryCallback`): requests extra RRTYPEs for the same name via
  an MQTYPE-Query EDNS0 option, merging what a supporting server
  returns into one round trip instead of several - used internally to
  fetch A/AAAA and HTTPS records together for HTTP/3 connection setup.
  Falls back automatically per-server via a capability cache for
  servers that don't support the option. `DnsServer` gained matching
  server-side support.
- **ResolvConf** pure-Java parser for system DNS nameserver discovery
  (replacing native `getSystemNameservers()` on POSIX; Windows still
  falls back to public resolvers).

### Changed

- **100% Java**: all JNI sources (`GumdropNative`, `quiche_jni.c`,
  `h3_jni.c`, `ssl_ctx_jni.c`, `dns_jni.c`) and the native build
  removed; QUIC/HTTP/3 no longer requires compiling quiche.
- DNS stub resolver startup now warms `/etc/resolv.conf` off the
  selector loop alongside `/etc/hosts`.

### Fixed

- SMTP server sessions:
  - Commands pipelined after `QUIT`, or after a reply that closes the
    connection, were still carried out.
  - The content of a refused `BDAT` chunk was read as commands. It is now
    discarded before the refusal is sent, and a `BDAT` with no usable size
    closes the connection.
  - Commands pipelined behind an `EHLO`, `MAIL` or `AUTH` that a handler
    answered later could overtake it; only `RCPT` was held.
  - A refused `OAUTHBEARER` token was not counted towards the lockout until
    the client acknowledged it, and further tokens could be tried in the same
    exchange without being counted.
  - `ClientConnected.disconnected()` was called twice after `QUIT`.
- **QUIC path validation only tracked one migration candidate at a
  time**: a second candidate address sending valid traffic while the
  first was still being validated silently evicted it, dropping its
  eventual `PATH_RESPONSE`. Concurrent candidates (capped at 3, per
  RFC 9000 §9.3's amplification concern) are now tracked independently.
- **QUIC connection migration could flip-flop back to an address just
  migrated away from**: a still-live old-path client naturally
  responding to a `PATH_CHALLENGE` looked like a new migration
  candidate. A short, bounded cooldown on recently-migrated-from
  addresses fixes it without a permanent blacklist.
- **QUIC `PATH_CHALLENGE` was never retransmitted** (RFC 9000 §8.2.4):
  sent exactly once outside the normal tracked-send machinery, so a
  single dropped datagram left path validation stuck forever. Now
  retries on an independent timer (roughly every PTO) and abandons
  after `max(3×PTO, 6×kInitialRtt)`, per the RFC's specified failure
  mode.
- **DoQ query responses were silently dropped and always timed out**:
  `DnsResolver`'s response correlation matched against the resolver's
  original query ID, but RFC 9250 mandates ID 0 on the wire for DoQ.
  Fixed within `DoQClientTransport`, transparent to callers.

### Removed

- Native quiche/BoringSSL dependency and `QUICHE_DIR` build requirement.

## [2.1.1] - 2026-08-13

### Changed

- **Eliminated the entire `-Xlint:all` compiler warning backlog** (306
  warnings across ~70 files): raw-type collection usages parameterised,
  deprecated `Class.newInstance()` calls replaced with
  `getDeclaredConstructor().newInstance()`, missing `serialVersionUID` added
  to serialisable exception classes, unnecessary `this`-escape risk removed
  by marking non-subclassed classes `final`, auxiliary classes split into
  their own source files, and narrowly-scoped `@SuppressWarnings` added
  (with an explanatory comment) only where a real fix wasn't appropriate
  (e.g. mandated overrides of deprecated servlet-API interface methods).
  No behavioural changes; the full unit test suite and release build were
  verified clean before and after.

### Added

- **Third-party protocol interoperability test suite** (manual, not run in
  CI): integration tests exercising gumdrop's client protocol handlers
  against independent third-party server implementations rather than only
  gumdrop's own server, covering SMTP (Postfix), FTP (vsftpd), SOCKS5
  (Dante), LDAP (OpenLDAP), Redis (Redis), MQTT (Eclipse Mosquitto), gRPC
  (Python `grpcio`), and DNS over UDP/TCP/DoT/DoH/DoQ (AdGuard Home).
- `DoHClientTransport.setTrustManager` and
  `DoQClientTransport.setPinnedCertFingerprint`/`setCaFile`: allow the DNS
  client's DoH and DoQ transports to trust a private or self-signed CA
  instead of the platform default trust store, needed to verify these
  transports against a real server in integration testing.

### Fixed

- SMTP server sessions:
  - Commands pipelined after `QUIT`, or after a reply that closes the
    connection, were still carried out.
  - The content of a refused `BDAT` chunk was read as commands. It is now
    discarded before the refusal is sent, and a `BDAT` with no usable size
    closes the connection.
  - Commands pipelined behind an `EHLO`, `MAIL` or `AUTH` that a handler
    answered later could overtake it; only `RCPT` was held.
  - A refused `OAUTHBEARER` token was not counted towards the lockout until
    the client acknowledged it, and further tokens could be tried in the same
    exchange without being counted.
  - `ClientConnected.disconnected()` was called twice after `QUIT`.
- **Gumdrop lifecycle race causing double-disconnect on client shutdown**
  (issue #203): `Gumdrop.checkAutoShutdown()` could be re-entered from a
  worker `SelectorLoop`'s own thread while it was mid-shutdown, corrupting
  shutdown state. Reentrant calls are now dispatched to an async thread,
  and `Gumdrop.start()` awaits any pending async shutdown before
  proceeding.
- **`SelectorLoop` write-ready callback replay bug**: the one-shot
  `onWriteReady` callback was cleared after invocation rather than before,
  which could cause a stale callback to be replayed or a re-registering
  callback to be lost.
- **SOCKS5 client partial-read handshake failures**: `SocksClientHandler`
  did not handle a handshake reply split across multiple `receive()` calls,
  causing stalls or errors against servers (such as Dante) that write the
  method-selection, authentication, and CONNECT replies as separate TCP
  segments.
- **gRPC client swallowed real error status on "Trailers-Only" responses**:
  `GrpcClient` did not capture `grpc-status`/`grpc-message` from a
  Trailers-Only response (a failure before any message is written), so an
  RPC that failed immediately was not reported to the caller.

## [2.1.0] - 2026-08-09

### Added

- **AMQP 0-9-1 client** (`org.bluezoo.gumdrop.amqp.client`, issue #154, #155):
  non-blocking client for publishing and consuming messages against brokers
  such as RabbitMQ, with exchange/queue declaration and binding, publish and
  consume, publisher confirms, classic transactions
  (`tx.select`/`commit`/`rollback`), and automatic connection recovery with
  configurable exponential backoff that transparently replays exchanges,
  queues, bindings, and consumers after a reconnect.
- **AMQPLAIN, EXTERNAL, and GSSAPI SASL mechanisms for the AMQP client**
  (issue #188, #189): the client previously only supported SASL PLAIN. It now
  also supports RabbitMQ's `AMQPLAIN` mechanism, `EXTERNAL` (TLS client
  certificate), and `GSSAPI`/Kerberos (worker-thread offloaded for KDC
  contact), reusing gumdrop's shared `SaslUtils` infrastructure where
  possible. `AmqpClientProtocolHandler` now also drives
  `connection.secure`/`secure-ok` round trips so multi-step mechanisms work,
  not just single-shot ones.
- **FTP client** (`org.bluezoo.gumdrop.ftp.client`, #113): async FTP client
  mirroring the existing POP3/SMTP/IMAP client packages, including PASV/EPSV
  data-connection handling and AUTH TLS/PROT P support.
- **Background mailbox search-index indexer** (issue #163, #179, #180):
  `MailboxIndexer`/`MailboxWatcher` build and maintain per-mailbox search
  indexes on a priority-queued background worker instead of blocking on
  first access, for both mbox and Maildir stores.
- **Streaming protocol parser infrastructure** (#103): introduced
  `ByteStreamLexer` and token-based error recovery as a replacement for the
  older line-buffering `LineParser` model, enabling true zero-copy, no
  full-line-buffering parsing for line-oriented protocols.
- **DMARC aggregate and forensic report generation updated to RFC
  9990/9991** (#112).
- **`module-info.java`** JPMS module descriptor added for the gumdrop core
  module (part of #187).
- Maven Central publishing workflow and `SECURITY.md` vulnerability
  disclosure policy added.
- Dependabot configuration added for automated dependency update PRs.
- **DTLS support for UDP listeners** (issue #190): `UdpEndpoint` now
  maintains one DTLS session per peer address, so a single bound socket
  serves many concurrent DTLS clients (DNS-over-DTLS, RFC 8094, in
  particular). Includes RFC 6347 §4.2.4 handshake flight retransmission
  with exponential backoff, and `securityEstablished(SecurityInfo)` now
  actually fires for DTLS, backed by the same `JsseSecurityInfo` used for
  TCP/TLS.

### Changed

- **Worker loop selection is now least-loaded, not pure round-robin**
  (issue #139, #186): new connections are assigned to the `SelectorLoop`
  with the fewest active connections rather than cycling blindly, improving
  load distribution under uneven per-connection cost.
- **Removed per-context monitors from servlet hot paths** (issue #140, #185):
  eliminates unnecessary lock contention on frequently-hit servlet request
  paths.
- **Servlet request/response bodies are now streamed instead of fully
  buffered** (issue #120, #148), and **HTTP/2 stream writes now apply
  backpressure instead of buffering unboundedly pending data** (issue #123,
  #150).
- **HPACK Huffman decoding is now table-driven** (issue #138, #172),
  replacing a slower bit-by-bit implementation.
- **DNS response cache eviction is no longer quadratic** (issue #129, #158).
- **HTTP header lookups and repeated-parameter growth are no longer O(n) /
  O(k²)** (issues #141/#142, #182).
- **MQTT `TopicTree` retained messages are now indexed and pruned on
  unsubscribe** (issues #143/#144, #183), instead of scanning all
  subscriptions.
- **`ContextClassLoader` no longer races on concurrent first-time class
  loads** (issue #164, #181).
- **FTP LIST/NLST/MLSD listings are now streamed** rather than buffered in
  full (issues #131/#132, #160), and **mbox/Maildir mailbox access no longer
  performs unnecessary linear passes or holds locks longer than needed**
  (issues #124, #133, #134/#135, #153, #161, #162).
- **IMAP command processing no longer blocks on an unbounded storage latch
  wait** (issue #130, #159); blocking file I/O across mailbox storage was
  migrated onto a dedicated `StorageExecutor` so it no longer risks
  occupying `SelectorLoop` worker threads.
- **MQTT packet ID allocation is now bounded** to avoid livelock under
  sustained load (issue #125, #151).
- **FTP passive-mode (PASV) listener is now closed once a data connection is
  accepted**, and its port range is now configurable (issue #145, #184).
- **AMQP client documentation** and general documentation pass across
  changed areas.
- Large **coding-standards compliance pass** (#187): removed lambdas,
  method references, and Streams API usage from main source in favour of the
  project's traditional procedural style; added missing file headers,
  `@author` tags, and brace-delimited conditional blocks; converted
  hardcoded log/response strings across the codebase to the L10N resource
  bundle mechanism with English, French, Spanish, and German translations.
- Routine dependency version bumps (Maven compiler, javadoc, antrun,
  source, and jar plugins) via Dependabot (#166–#171).
- **EL expression parsing is now cached** (issue #191): `ELEvaluator` used
  to re-scan an expression string for operator positions on every single
  evaluation, with no caching at any level - costly inside JSP iteration
  tags, which re-evaluate the same expression once per row of every
  request. Parsing is now cached in a bounded, shared structure keyed by
  the expression string; the actual bean/property lookups and operator
  application still run fresh on every evaluation, so caching cannot
  return stale data.
- **HTTP Digest nonce/cnonce tracking is now bounded, and no longer
  serialises unrelated requests through one lock** (issue #192): both
  maps previously grew without bound under sustained Digest-authenticated
  traffic; nonces now expire after five minutes (matching common server
  defaults) with opportunistic eviction. The client-nonce replay check
  moved off a single shared `synchronized` block onto a
  `ConcurrentHashMap`, so it no longer contends across every connection
  an auth provider instance serves.
- **`UdpEndpoint`'s receive buffer is now a pooled direct buffer**
  (issue #193), matching `TcpEndpoint`'s read/write path, instead of a
  plain heap allocation that forced the JVM's internal direct-buffer
  bounce-copy on every datagram.
- **`Container.getContextByPath` is now an indexed lookup** (issue #194)
  instead of an unindexed linear scan with `String.startsWith` over every
  deployed context on every request.
- **LDAP `BerDecoder` no longer allocates a decoder and pooled buffer per
  nesting level** (issue #195): constructed (nested) BER values are now
  parsed in place via plain recursive descent over the already-received
  bytes, rather than spinning up a whole new `BerDecoder` per level of
  nesting - relevant to deeply nested LDAP search filters.

### Fixed

- SMTP server sessions:
  - Commands pipelined after `QUIT`, or after a reply that closes the
    connection, were still carried out.
  - The content of a refused `BDAT` chunk was read as commands. It is now
    discarded before the refusal is sent, and a `BDAT` with no usable size
    closes the connection.
  - Commands pipelined behind an `EHLO`, `MAIL` or `AUTH` that a handler
    answered later could overtake it; only `RCPT` was held.
  - A refused `OAUTHBEARER` token was not counted towards the lockout until
    the client acknowledged it, and further tokens could be tried in the same
    exchange without being counted.
  - `ClientConnected.disconnected()` was called twice after `QUIT`.
- **`Http3Listener` NullPointerException** on certain startup configurations
  (#108).
- **HTTP/2 `Content-Length` validation ordering** corrected so a mismatched
  length is rejected before the affected body is processed (#67).
- **Session-expiry throttle check was inverted**, causing sessions to expire
  either far too eagerly or not at all depending on configuration (#146).
- **FTP AUTH TLS / PROT P downgrade** no longer possible after a client
  negotiates protection level P and then attempts to send data in the
  clear.
- **Malformed or conflicting `Content-Length` headers are now rejected**
  instead of silently picking one, closing an HTTP request-smuggling vector
  (#116; see also the SEC-034 entry under Security).
- **HTTP authentication enforcement gaps across HTTP/1.1, HTTP/2, and
  HTTP/3** closed - auth constraints evaluated on one protocol version were
  not consistently reaching requests served over another (#117).
- **`JspServlet` exception messages no longer leak internal detail** to
  clients on compilation/runtime errors (#174, #177).
- **Zip Slip vulnerability in `Context.getResourcePaths()`** fixed -
  crafted WAR entries could previously write outside the deployment
  directory during resource enumeration (#173, #176).
- **Debug header leaking the raw, unnormalized request path** removed
  (CodeQL alert, issues #39/#40, #180).
- **`DefaultServlet` no longer echoes the client-supplied `Host` header into
  a redirect `Location`** (CodeQL alert, issue #175, #178).

### Security

- **Servlet role authorisation bypass (High)**: In
  `ContextRequestDispatcher.authorize()`, an authenticated user who lacked a
  required role was re-authenticated (which succeeds for any valid
  credentials) instead of being denied, so `<auth-constraint>` role checks
  were never enforced. Any authenticated user could reach role-protected
  resources, including the `manager` admin application. Authorisation now:
  - denies with `403 Forbidden` when the user is authenticated but not in a
    permitted role (it no longer re-invokes authentication);
  - honors an empty `<auth-constraint/>` as deny-all (the deployment
    descriptor parser now marks it with `EmptyRoleSemantic.DENY`);
  - treats the special role names `*` and `**` as "any authenticated user"
    per Servlet 3.1.

- **Servlet resource path traversal outside webapp root**:
  `Context` resource-path resolution allowed `../`-style traversal outside
  the webapp root, permitting access to files outside the deployed
  application. Fixed with strict path confinement and regression tests.

- **IMAP/POP3 SCRAM-SHA-256 proof verification broken**:
  Server-side SCRAM proof verification in `SaslUtils`, `ImapProtocolHandler`,
  and `Pop3ProtocolHandler` did not properly verify the client proof,
  potentially allowing authentication bypass.

- **`WEB-INF`/`META-INF` bypass in `DefaultServlet` path checks**:
  path checks could be bypassed (e.g. via encoding/case tricks)
  to serve files from `WEB-INF`/`META-INF`, which must always be protected
  from direct access.

- **IMAP/POP3/SMTP DIGEST-MD5 response verification broken**:
  the same class of flaw as the SCRAM issue above, affecting DIGEST-MD5
  response verification in `SaslUtils`, `ImapProtocolHandler`,
  `Pop3ProtocolHandler`, and `SmtpProtocolHandler`.

- **Strict allowlist for replicated session deserialisation**: 
  `SessionSerializer` now validates deserialised cluster-session
  class names against a strict allowlist in `Container`/`ServletServer`
  instead of deserialising arbitrary classes, closing an insecure
  deserialisation vector in cluster session replication.

- **Conflicting `Content-Length` headers not rejected on HTTP/1**: 
  `HttpProtocolHandler`, `Stream`, and
  `HttpVersion` now reject requests carrying multiple/conflicting
  `Content-Length` headers instead of picking one.

- **`Transfer-Encoding` header with multiple codings not rejected**: 
  `HttpUtils` now rejects a
  `Transfer-Encoding` header listing multiple codings.

- **SOCKS NO-AUTH/SOCKS4 accepted despite configured realm**: 
  `SocksProtocolHandler` now rejects unauthenticated
  NO-AUTH and SOCKS4 negotiation when a realm requiring authentication is
  configured.

- **SMTP auth state derived from XCLIENT LOGIN assertion**: 
  `SmtpProtocolHandler` no longer trusts an
  XCLIENT-asserted `LOGIN` value as proof of authenticated state.

- **JWT validation failure fell back to an insecure path**: 
  `OAuthRealm` now fails closed when JWT validation fails,
  instead of falling back to a less-secure authentication path.

- **Dangerous reflective method calls reachable from the EL evaluator**: 
  `ELEvaluator` now blocks a denylist of dangerous
  reflective method invocations reachable from EL expressions.

- **FTP home-directory confinement bypassable via `..` segments**: 
  `RoleAwareFTPFileSystem` now collapses `..`
  segments before applying the home-directory confinement check (see also
  the pre-existing `BasicFTPFileSystem` symlink-containment fix below).

- **SCRAM salt is now random**: `BasicRealm.getScramCredentials()`
  previously derived the salt deterministically from the username
  (`new SecureRandom(username.getBytes(...))`). It now uses a fresh,
  unpredictable random salt for each call.

- **PBKDF2 password hashing added**: `BasicRealm` now supports a
  salted, iterated `{PBKDF2}` (`PBKDF2WithHmacSHA256`) password format via
  `BasicRealm.createPbkdf2Hash()`, and this is the recommended storage
  format. The legacy `{SHA}`, `{SSHA}`, `{SHA256}` and `{SSHA256}` formats
  are still accepted for backward compatibility but are documented as weak.

- **SCRAM iteration count raised**: `BasicRealm` raises
  the SCRAM iteration count to 210,000 (the current OWASP-recommended
  minimum) and caches derived credentials to offset the added cost.

- **Digest authentication nonce hardened**: HTTP Digest nonce
  generation in `HttpAuthenticationProvider` no longer uses
  `Math.random()`; it now mixes the current time with `SecureRandom` bytes
  so nonces are unpredictable.

- **HTTP Digest replay guard and request binding weak**:
  `HttpAuthenticationProvider`'s Digest authentication lacked adequate
  replay protection and binding to the specific request; fixed with
  nonce/request-binding checks.

- **IMAP/SMTP OAUTHBEARER authentication not bound to token subject**: 
  `ImapProtocolHandler` and
  `SmtpProtocolHandler` accepted an OAUTHBEARER token without binding the
  authenticated identity to the token's subject claim.

- **JWT validation missing required `exp` claim check; array `aud` claims
  unsupported**: `OAuthRealm` now requires an `exp` claim
  and correctly validates array-valued `aud` claims.

- **No session ID rotation on authentication**: `
  Request` now rotates the session ID on successful
  authentication.

- **WebSocket frames with oversized declared payloads not rejected before
  allocation**: `WebSocketFrame`/`WebSocketConnection`
  now reject an oversized declared frame length before allocating a buffer
  for it, and raise a new `WebSocketMessageTooBigException`.

- **No configurable maximum HTTP request body size**:
  `Http2Listener`, `HttpProtocolHandler`, and `Stream` now support an
  enforceable maximum body size.

- **gRPC bodies buffered fully in memory instead of streamed**: 
  the gRPC server and client now stream frames through
  push parsers (`GrpcFrameParser`) instead of buffering entire message
  bodies.

- **DNS listener ACLs and RFC 7873 cookies not enforced**:
  `DnsListener`/`DnsServer` now enforce access-control lists and DNS
  cookie validation to mitigate spoofing/amplification abuse.

- **Active-mode FTP data address not verified against the control client**: 
  `FtpDataConnectionCoordinator`,
  `FtpListener`, and `FtpProtocolHandler` now verify that an active-mode
  data connection actually originates from the control connection's peer
  address.

- **HTTP/2 concurrency slot released before the response actually
  completed**: `HttpProtocolHandler`/`Stream` now hold
  the HTTP/2 concurrency slot until the response completes, closing a
  concurrency-limit-bypass window.

- **Client-sent `PUSH_PROMISE` accepted instead of rejected**: 
  `HttpProtocolHandler` now rejects a
  client-sent `PUSH_PROMISE` frame with `PROTOCOL_ERROR` and `GOAWAY`
  instead of accepting it - servers are never a valid recipient of this
  frame per RFC 9113 §6.6.

- **Indexed HPACK header fields not counted against
  `MAX_HEADER_LIST_SIZE`**: `hpack.Decoder` now
  counts indexed, not just literal, header fields against the configured
  limit.

- **HPACK integer decoding unbounded**:
  `hpack.Decoder` now bounds integer decoding to prevent
  overflow-driven memory/logic issues.

- **IMAP command literal size not enforced on every literal-accepting
  command**: `ImapProtocolHandler` now enforces
  `maxLiteralSize` consistently.

- **Resolved SOCKS destination addresses not validated against the
  destination filter**: `SocksProtocolHandler`/
  `SocksUdpRelay` now validate every DNS-resolved address, not just the
  literal target, against the configured destination policy.

- **SOCKS BIND lacked destination-policy and bind-interface restriction**: 
  `SocksBindRelay`/`SocksProtocolHandler` extend
  destination-policy enforcement to the BIND command and restrict which
  interfaces BIND may listen on.

- **DNS response validation gaps: QR bit, source address, question section**: 
  `DnsServer` now validates the QR
  bit, response source address, and echoed question section on incoming
  DNS responses.

- **Cluster session replay/timestamp validation skipped for some claim
  shapes**: `session.Cluster` now applies
  replay/timestamp validation unconditionally.

- **Timing-unsafe MAC/digest comparisons**: 
  `HttpAuthenticationProvider`, `ImapProtocolHandler`,
  `Pop3ProtocolHandler`, and `DkimValidator` now use constant-time
  comparison for credential/digest checks.

- **No HTTP/1.1 header-count limit**:
  `HttpProtocolHandler` now enforces a maximum header count per request.

- **No maximum line length enforced in `LineParser`**: 
  `LineParser` (and the FTP/HTTP/IMAP/POP3/SMTP handlers built on
  it) now enforce a maximum line length, preventing unbounded-line memory
  exhaustion.

- **Non-PRI input accepted after an h2c 101 Switching Protocols upgrade**: 
  `HttpProtocolHandler` now
  rejects non-conforming input following an h2c upgrade.

- **FTP unique-name generation not re-validated against path policy**: 
  `BasicFTPFileSystem.generateUniqueName()`
  now sanitizes the suggested name and re-validates the resulting path.

- **Multipart filename directory components not stripped**: 
  `MimePart` now strips directory components
  from client-supplied multipart filenames and canonicalizes the result.

- **Unbounded SOCKS5 GSSAPI token length**:
  `SocksProtocolHandler`/`SocksConstants` now cap GSSAPI token length at
  16 KiB.

- **`rsa-sha1` DKIM signatures accepted**: 
  `DkimValidator` no longer accepts `rsa-sha1` signatures.

- **TLS peer-verification disable flag not applied to TCP/TLS**: 
  `HttpClient.setVerifyPeer(false)` previously only affected
  QUIC connections; it now applies to TCP/TLS connections too.

- **No SSRF protection option on `HttpClient`**: 
  `HttpClient` gains an opt-in SSRF protection mode that
  blocks requests/redirects to internal address ranges.

- **WebDAV XML parsing hardened against XXE/DoS**:
  `WebdavRequestParser` and `DeadPropertyParser` now explicitly install a
  deny-external-entities resolver (`XMLParseUtils.DENY_EXTERNAL_ENTITIES`)
  rather than relying on the parser default, and WebDAV request bodies are
  capped in size (rejecting oversized bodies with `413`) to bound XML
  parser work and mitigate entity-expansion ("billion laughs") attacks.
  Further hardened (SEC-028) by additionally capping dead-property sidecar
  file size and rejecting `DOCTYPE` declarations in
  `DeadPropertyParser`/`DeadPropertyStore`.

- **FTP symlink containment**:
  `BasicFTPFileSystem.resolveSecurePath()` now performs a `toRealPath()`
  containment check (as the WebDAV file handler does) so symbolic links
  inside the FTP root cannot be used to escape the root directory.

- **Maildir symlink containment**: `MaildirMailboxStore`
  adds the same `toRealPath()` containment check to Maildir path
  resolution as the existing FTP/WebDAV fix above.

- **Host header syntax not validated; malformed port crashed the request**: 
  `HttpProtocolHandler`, `HttpUtils`, and `Request`
  now validate `Host` header syntax and guard `getServerPort()` against a
  crash on malformed input.

- **DMARC `pct=` sampling used a non-cryptographic RNG**:
  `DmarcValidator` now uses `SecureRandom` for percentage-based sampling
  decisions.

- **Invalid HTTP response headers handled gracefully**:
  `Response.addHeader()` now catches invalid header names/values (e.g. those
  containing CR/LF) and drops the header with a warning instead of
  propagating an exception, preventing HTTP response splitting from becoming
  a server error. The `Header` constructor already rejects CR/LF via
  `HttpUtils.isValidHeaderValue`; a regression test was added.

- **Clarified `sendRedirect` open-redirect documentation**:
  `Response.sendRedirect()` javadoc now accurately states that the method does
  not restrict the redirect target and that same-origin/allowlist validation
  is the application's responsibility.

- **Clarified HTTP client `-k` flag**: The command-line `HttpClient`
  `-k` (skip TLS certificate verification) flag is documented as insecure and
  debugging-only; certificate verification remains enabled by default.

- **Open-by-default trust model on SOCKS/MQTT/SMTP relay undocumented**: 
  clarified that SOCKS, MQTT, and
  SMTP relay are open-by-default and must be explicitly restricted by the
  operator; no code behaviour change.

- **Hardcoded DMARC TLD set replaced with a real Public Suffix List**: 
  `DmarcValidator` replaces a hardcoded TLD set with a
  proper `PublicSuffixList` implementation for organisational-domain
  determination.

## [2.0] - 2026-03-22

### Added

- **HTTP/3 server and client over QUIC**: Full HTTP/3 support via the quiche
  native library (BoringSSL + quiche JNI bindings). Servers advertise HTTP/3
  availability through `Alt-Svc` headers; clients can connect directly over
  QUIC or discover HTTP/3 transparently via Alt-Svc upgrade.
  - `HttpClient` supports `--http3` for direct QUIC connections with optional
    client certificates and SNI for alternate-host Alt-Svc targets
  - `HttpClient` CLI (`main()`) for debugging HTTP connections across all
    protocol versions (HTTP/1.1, HTTP/2, HTTP/3), similar to curl

- **MQTT broker and client**: MQTT 3.1.1 and MQTT 5.0 over TCP and WebSocket,
  including `MqttListener` / `DefaultMQTTServer` (broker), subscription and
  retained-message handling, and the `MqttClient` API.

- **SOCKS proxy**: SOCKS protocol server and client implementation.

### Fixed

- SMTP server sessions:
  - Commands pipelined after `QUIT`, or after a reply that closes the
    connection, were still carried out.
  - The content of a refused `BDAT` chunk was read as commands. It is now
    discarded before the refusal is sent, and a `BDAT` with no usable size
    closes the connection.
  - Commands pipelined behind an `EHLO`, `MAIL` or `AUTH` that a handler
    answered later could overtake it; only `RCPT` was held.
  - A refused `OAUTHBEARER` token was not counted towards the lockout until
    the client acknowledged it, and further tokens could be tried in the same
    exchange without being counted.
  - `ClientConnected.disconnected()` was called twice after `QUIT`.
- `HttpClientProtocolHandler` now fires `onConnected` and
  `onSecurityEstablished` callbacks on the `HttpClientHandler`
- TLS client handshake is now initiated after TCP connect completes
- HEAD responses no longer hang waiting for a body that will never arrive

### Changed

- **Pluggable DI via `GumdropConfigurator` SPI**: Configuration parsing and
  dependency injection have been extracted into a new `org.bluezoo.gumdrop.config`
  package and are now behind a `GumdropConfigurator` service provider interface.
  The default implementation is discovered via `java.util.ServiceLoader`. External
  DI frameworks (Guice, Spring, CDI) can be plugged in by providing an alternative
  `META-INF/services/org.bluezoo.gumdrop.GumdropConfigurator` on the classpath.
  Gumdrop instances can also be configured entirely programmatically without any
  DI framework.

- **Removed `<container>` element from gumdroprc** (breaking): The standalone
  `<container>` configuration element has been removed. Container properties
  (`hot-deploy`, `realms`, `resources`, cluster settings) are now set directly
  on the `<service>` element for `ServletServer`. The `<context>` element is
  now a direct child of `<service>`, following the same pattern as `<listener>`.
  `ServletServer` creates its `Container` internally.

  Before:
  ```xml
  <container id="mainContainer">
      <property name="hot-deploy" value="true"/>
      <context path="" root="../web"/>
  </container>
  <service id="http" class="org.bluezoo.gumdrop.servlet.ServletServer">
      <property name="container" ref="#mainContainer"/>
      <listener class="org.bluezoo.gumdrop.http.HttpListener">
          <property name="port" value="8080"/>
      </listener>
  </service>
  ```

  After:
  ```xml
  <service id="http" class="org.bluezoo.gumdrop.servlet.ServletServer">
      <property name="hot-deploy" value="true"/>
      <context path="" root="../web"/>
      <listener class="org.bluezoo.gumdrop.http.HttpListener">
          <property name="port" value="8080"/>
      </listener>
  </service>
  ```

- **Config/DI classes moved to `org.bluezoo.gumdrop.config`** (breaking):
  `ComponentRegistry`, `ConfigurationParser`, `ParseResult`,
  `ComponentDefinition`, `PropertyDefinition`, `ComponentReference`,
  `ListValue`, and `MapValue` have been moved from `org.bluezoo.gumdrop`
  to `org.bluezoo.gumdrop.config`. Code that imports these classes directly
  will need to update its import statements.

- **Minimum Java version raised to 17 (LTS)**: Gumdrop v2 requires Java 17 or
  later. This enables native UNIX domain socket support (JEP 380) without
  JNI or third-party libraries. The build now uses `--release 17` exclusively;
  the legacy `source`/`target` fallback properties have been removed.

- **UNIX domain socket support**: Any TCP-based listener can now bind to a UNIX
  domain socket by specifying a `path` attribute instead of `port`. Once
  accepted, connections use the same `SocketChannel`/`TcpEndpoint`/`ProtocolHandler`
  infrastructure as TCP. Stale socket files are cleaned up on bind and shutdown.

- **Renamed `<listen>` to `<listener>` in gumdroprc**: The configuration element
  for declaring listeners within a `<service>` has been renamed from `<listen>` to
  `<listener>` for consistency with the `Listener` class name.

- **Externalized parsing libraries**: The
  [Gonzalez](https://github.com/cpkb-bluezoo/gonzalez) XML parser and
  [jsonparser](https://github.com/cpkb-bluezoo/jsonparser) JSON parser are now
  external dependencies instead of bundled source. They are downloaded
  automatically by `ant resolve-deps` (called as part of the default build).
  The JPMS module-info now uses `requires transitive` for both modules.

## [1.1] - 2026-01-10

### Added

- **WebDAV (RFC 2518) support for file server**: The `WebdavServer` (formerly
  `FileHTTPServer`) supports distributed authoring via WebDAV when enabled with
  the `webdavEnabled` property.
  Full implementation includes:
  - PROPFIND - query resource properties with Depth 0, 1, or infinity
  - PROPPATCH - set/remove dead properties
  - MKCOL - create collections (directories)
  - COPY - copy resources with Depth and Overwrite support
  - MOVE - move resources with lock token validation
  - LOCK - exclusive and shared write locks with configurable timeout
  - UNLOCK - release locks by token
  
  Live properties (creationdate, displayname, getcontentlength, getcontenttype,
  getetag, getlastmodified, lockdiscovery, resourcetype, supportedlock) are
  computed from the filesystem. Lock management is thread-safe and in-memory.
  XML request parsing uses the Gonzalez streaming parser; XML response generation
  uses Gonzalez's XMLWriter for efficient NIO-based output.

- **JPMS module support**: Gumdrop is now a proper Java module (`org.bluezoo.gumdrop`)
  with `module-info.java`. The jar is compiled with `-release 8` for Java 8 runtime
  compatibility while including `module-info.class` for Java 9+ module system support.

- **Integrated XML and JSON parsing**: The Gonzalez XML parser (`org.bluezoo.gonzalez`)
  and JSON parser (`org.bluezoo.json`) are now part of the gumdrop API and available
  to users of the library. (These were later externalized as separate dependencies;
  see the [Unreleased] section above.)

- **`XMLParseUtils` utility class**: New utility class (`org.bluezoo.gumdrop.util.XMLParseUtils`)
  provides convenient methods for parsing XML using Gonzalez with NIO. Supports:
  - `parseFile()` - parses local files using NIO FileChannel
  - `parseURL()` - parses XML from URLs
  - `parseStream()` - parses from InputStream via ReadableByteChannel
  - `parseStreamWithDigest()` - parses while computing an MD5 digest
  
  Parser instances are cached per-thread and reused via `reset()` to minimize
  allocation overhead for repeated parsing operations. All methods support
  `publicId` parameter for catalog-based entity resolution in documents with
  external DTD references.

### Changed

- **Release artifact naming**: The release artifacts have been renamed for clarity:
  - `gumdrop-1.1.jar` - Core library for building on top of the Gumdrop framework
  - `gumdrop-container-1.1.jar` - Self-contained servlet container (executable fat jar)
  - `gumdrop-manager-1.1.war` - Manager web application
  
  The previous `server.jar` is now `gumdrop.jar`. The previous `gumdrop.jar` (fat jar)
  is now `gumdrop-container.jar`. This naming better reflects the intended use:
  - Use `gumdrop.jar` as a library dependency when extending Gumdrop's servers
  - Use `gumdrop-container.jar` for immediate deployment as a servlet container

- **All XML parsing now uses Gonzalez**: Replaced blocking SAX parser with the Gonzalez
  streaming XML parser throughout the codebase for consistent non-blocking behaviour:
  - `ConfigurationParser` - gumdroprc configuration files
  - `DeploymentDescriptorParser` - web.xml and web-fragment.xml
  - `TldParser` - Tag Library Descriptor files
  - `XMLJSPParser` - XML-format JSP pages (JSPX)
  - `BasicRealm` - realm configuration XML

- Build system updated to use two-phase compilation:
  - Main sources compiled with `-release 8` for Java 8 compatibility
  - `module-info.java` compiled with `-release 9` for JPMS support

- **Java 8 API compliance enforced**: Fixed several Java 9+ APIs that had crept into
  the codebase. The `-release 8` flag now properly validates API usage at compile time:
  - Replaced `ObjectInputFilter` with `resolveClass()` override in `SessionSerializer`
  - Replaced `Set.of()` with `Collections.emptySet()` and static initialiser blocks
  - Replaced `ProcessHandle.current().pid()` with `ManagementFactory.getRuntimeMXBean()`
  - Replaced `URLDecoder.decode(String, Charset)` with `URLDecoder.decode(String, String)`
  - Replaced `SSLEngineResult.HandshakeStatus.NEED_UNWRAP_AGAIN` with default case handling

### Removed

- External `gonzalez-1.0.jar` and `jsonparser-1.2.jar` dependencies from `lib/`
  (sources now integrated directly into gumdrop)

## [1.0] - 2025-12-01

### Added

- Initial stable release of Gumdrop multipurpose Java server
- Event-driven, non-blocking architecture based on Java NIO
- Protocol implementations:
  - HTTP/1.1 and HTTP/2 with server push support
  - WebSocket (RFC 6455)
  - SMTP with STARTTLS and authentication
  - POP3 with APOP and SASL authentication
  - IMAP4rev1 with IDLE support
  - FTP with passive mode and TLS
  - DNS server and resolver
- Servlet 4.0 container with JSP 2.3 support
- DTLS support for secure UDP protocols
- Redis client with pub/sub support
- LDAP client for authentication
- OpenTelemetry integration for observability
- Cluster session replication
- Rate limiting and quota management
- Custom classloader for dependency isolation

