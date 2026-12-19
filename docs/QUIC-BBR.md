# QUIC BBR congestion control

Gumdrop offers BBRv3 as an opt-in alternative to CUBIC, following
[draft-ietf-ccwg-bbr-07](https://datatracker.ietf.org/doc/draft-ietf-ccwg-bbr/07/).
Choose it with `congestionControl("bbr")` on `Http3Listener` or `DoQListener`,
or `setCongestionControl(QuicTransportFactory.CC_BBR)` on the transport factory.
CUBIC remains the default.

Not implemented from the draft: undoing the response to spurious loss (gumdrop
does not detect spurious loss), and asking the peer for a different
acknowledgement rate per phase. Where the draft's pseudocode leaves out a gain
that its table gives, the table is followed.

## Comparison with CUBIC

These figures come from a simulation, not from a network: one drop-tail link of
10 Mbit/s with a 40 ms round trip, 1200-byte datagrams, every packet
acknowledged as it arrives, no reordering and no acknowledgement loss. They show
how the two algorithms differ, not what a real path will carry. Regenerate them
by running `BbrComparison` from the unit test classes.

A buffer of 1 BDP holds one bandwidth-delay product, here 50,000 bytes.

### One flow, 60 seconds

| Path | CUBIC Mbit/s | CUBIC queue ms | BBR Mbit/s | BBR queue ms |
|------|-------------:|---------------:|-----------:|-------------:|
| Buffer of 1 BDP | 10.0 | 30 | 9.8 | 4 |
| Buffer of 0.25 BDP | 9.8 | 4 | 9.8 | 1 |
| Buffer of 8 BDP | 10.0 | 273 | 9.8 | 4 |
| 1 BDP, 0.1% random loss | 8.6 | 8 | 9.5 | 4 |
| 1 BDP, 1% random loss | 3.0 | 0 | 8.7 | 3 |
| 1 BDP, 3% random loss | 1.6 | 0 | 4.3 | 0 |
| 1 BDP, 10% random loss | 0.7 | 0 | 1.1 | 0 |

BBR uses a little less of a clean link, and keeps the queue short however deep
the buffer is. It carries far more than CUBIC under light random loss. Above its
2% loss threshold it too backs off.

### Two flows, the second starting 2 seconds later, measured over 120 seconds

Jain's index is 1 when the flows get equal shares and 0.5 when one gets all.

| Flows | Buffer | First Mbit/s | Second Mbit/s | Jain | Queue ms |
|-------|-------:|-------------:|--------------:|-----:|---------:|
| CUBIC, CUBIC | 0.25 BDP | 5.6 | 4.3 | 0.98 | 5 |
| BBR, BBR | 0.25 BDP | 5.2 | 4.7 | 1.00 | 6 |
| BBR, CUBIC | 0.25 BDP | 4.2 | 5.7 | 0.98 | 4 |
| CUBIC, CUBIC | 1 BDP | 5.0 | 5.0 | 1.00 | 31 |
| BBR, BBR | 1 BDP | 5.0 | 4.9 | 1.00 | 21 |
| BBR, CUBIC | 1 BDP | 4.3 | 5.7 | 0.98 | 29 |
| CUBIC, CUBIC | 2 BDP | 5.5 | 4.5 | 0.99 | 68 |
| BBR, BBR | 2 BDP | 5.0 | 4.9 | 1.00 | 46 |
| BBR, CUBIC | 2 BDP | 4.4 | 5.6 | 0.99 | 65 |
| CUBIC, CUBIC | 8 BDP | 7.4 | 2.6 | 0.81 | 289 |
| BBR, BBR | 8 BDP | 4.9 | 5.0 | 1.00 | 45 |
| BBR, CUBIC | 8 BDP | 5.9 | 4.1 | 0.97 | 266 |

BBR and CUBIC share a bottleneck without either starving the other. A CUBIC flow
sharing the link fills the buffer, and BBR's short queue goes with it.
