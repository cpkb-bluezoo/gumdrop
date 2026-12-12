# To do in the next major version

Work that changes the API, so has to wait for a major release.

## Change flags on a set of messages at once

`Mailbox.setFlags` and `replaceFlags` change one message. An `mbox` mailbox
reads and rewrites its whole `.uidlist` on each call, so a `STORE` across a
mailbox takes time in proportion to the square of its size. Measured on
2026-12-12, marking every message `\Seen`:

| Messages | Time   |
|----------|--------|
| 250      | 0.10 s |
| 500      | 0.28 s |
| 1,000    | 0.97 s |
| 2,000    | 3.7 s  |

Proposal: replace both methods with one that takes the message numbers, the
flags and whether to add, remove or replace them (`StoreAction`). IMAP
`STORE`, and the `\Seen` set by `FETCH`, would then each make one call.

## Keywords

Keywords (user-defined flags) do not work with any mailbox. `Mailbox` deals
only in the `Flag` enum, and IMAP `STORE` silently drops anything else.
Maildir has code to store them (`MaildirKeywords`) which nothing feeds, and
`mbox` has nowhere to keep them. Support needs the API, IMAP and both formats.

Until then IMAP leaves `\*` out of `PERMANENTFLAGS`; put it back with this.

## TLS inside TLS through a SOCKS proxy

With TLS to the proxy, a client cannot start TLS to the destination:
`startTLS` fails, so `STARTTLS` and the like are unusable, and the tunnel
reports itself not secure. Supporting it means `TcpEndpoint` running a second
TLS session through the first. It need not change the API, but is a large
change to a class that every protocol uses.

## Remove deprecated methods

Before the release, including the blocking append methods of `Mailbox`, and
`getBodyText` and `getHeadersText`.
