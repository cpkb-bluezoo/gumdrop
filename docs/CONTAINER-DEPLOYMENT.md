# Cloud container deployment (Docker / Podman / Kubernetes)

This guide is about running Gumdrop in **OCI-style cloud containers**: image
layout, process lifecycle, resource limits, and scaling constraints in
orchestrators. It is **not** a tutorial for the stock **servlet container**
install tree (local smoke tests with `ant assemble-container`, `./start`, and
`server.xml` are covered in [BUILDING.md](../BUILDING.md)).

## What you are deploying

Gumdrop is an **async I/O framework**: you compose protocol servers in Java
(`Gumdrop.boot()`, listeners, handlers). That is the primary model for
application developers.

On top of the same core, the project also ships **optional pre-built stacks**
(analogous to bundled servers such as a WebDAV site or a simple FTP file
server):

| Stack | How it is started | Configuration |
|-------|-------------------|---------------|
| **Your custom service** | Your `main()` | Java composition; env vars in code ([web/configuration.html](../web/configuration.html)) |
| **Stock servlet container** | `Bootstrap` → `ContainerMain` | Minimal `conf/server.xml` (webapps, realms, HTTP listeners) |
| Other bundled servers | Their own `main` or composition docs | Varies by protocol |

Cloud deployment looks **different depending on which of these you ship**:

1. **Custom Gumdrop application** — build a jar (or module set) with your
   `main`, put it in **your** container image, set `ENTRYPOINT` to your
   process. No `server.xml`, no `GUMDROP_HOME` layout required unless you
   choose to use them.

2. **Stock servlet container distribution** — use the Ant/Docker build that
   produces the Tomcat-style tree (`bin/`, `lib/`, `webapps/`, `conf/`) and
   the default `bin/gumdrop.sh` entrypoint. This is one pre-built product,
   not a requirement for every Gumdrop user.

The sections below apply to **both** paths where noted; servlet-only details
are marked explicitly.

---

## Quick start: servlet container image

Requires **Java 25+** at build time ([BUILDING.md](../BUILDING.md)).

```bash
docker build -t gumdrop:latest .
docker run --rm -p 8080:8080 gumdrop:latest
```

This runs the **pre-built servlet container** (ROOT webapp + `manager.war` per
`conf/server.xml`). For local checkout smoke tests without Docker, use
`ant assemble-container` and `./start` instead.

To run **your own composed `main`** in a container, replace the image
`ENTRYPOINT` with your application and follow [Custom services in cloud
containers](#custom-gumdrop-services-in-cloud-containers) below.

---

## Custom Gumdrop services in cloud containers

Typical pattern for a protocol or HTTP service you wrote with Gumdrop 3:

1. **Compose in Java** — see [web/configuration.html](../web/configuration.html)
   and `examples/*`. One `main` calls `Gumdrop.boot()`, registers your
   `Server`(s), then `Gumdrop.serve(...)` or `awaitShutdown()`.
2. **Pack** — ship `gumdrop.jar` (and any extra module jars your app needs) plus
   your application classes in a runtime image (JRE 25+).
3. **Configure at runtime** — read `System.getenv(...)` in `main` for ports,
   TLS material paths, secrets, and feature flags. The framework has no global
   config file for composed apps.
4. **Entrypoint** — run your `main` directly, e.g.
   `java -cp app.jar:gumdrop.jar com.example.MyServer`. Use `-XX:MaxRAMPercentage`
   and `exec` so the JVM is PID 1 and receives `SIGTERM` (see [JVM sizing and
   launchers](#jvm-sizing-and-launchers)).
5. **Graceful stop** — call `GumdropConfig.drainTimeoutMs(...)` or set
   `-Dgumdrop.drainTimeoutMs` / `GUMDROP_DRAIN_TIMEOUT_MS`; block the main
   thread on `awaitShutdown()`. Set the orchestrator termination grace period
   above the drain timeout ([Graceful shutdown / draining](#graceful-shutdown--draining)).

Bind listeners with `.bindWildcard()` (or explicit dual-stack wildcard) in pods
rather than enumerating interface addresses ([Wildcard bind](#wildcard-bind)).

Build your own liveness/readiness signalling if the platform requires it
([Health & readiness](#health--readiness)).

---

## Servlet container in cloud containers

If you deploy the **stock servlet container** (zip or Docker image), not a
custom `main`:

- **Entrypoint:** `bin/gumdrop.sh` → `Bootstrap` → `ContainerMain`.
- **Config:** `conf/server.xml` ([`ServerXmlLoader`](../src/org/bluezoo/gumdrop/servlet/container/ServerXmlLoader.java)
  javadoc). Example sources: [`etc/server.xml`](../etc/server.xml),
  [`etc/server-tls.xml`](../etc/server-tls.xml). Override with `GUMDROP_CONFIG`
  or a CLI path to `server.xml`.
- **Layout:** `GUMDROP_HOME` with `lib/` jars (preferred) or legacy fat jar.

```xml
<?xml version='1.0' standalone='yes'?>
<server>
  <realm name="myRealm,Gumdrop Manager" class="org.bluezoo.gumdrop.auth.BasicRealm"
         href="realm-servlet.xml"/>
  <context path="" root="../webapps/ROOT"/>
  <context path="/manager" root="../webapps/manager.war"/>
  <listener port="8080"/>
  <listener port="8443" secure="true" cert-file="tls/cert.pem" key-file="tls/key.pem"
            bind-wildcard="true"/>
</server>
```

The TLS identity is two PEM files, the simplest form (`cert-file` is the
certificate and any intermediates, `key-file` an unencrypted PKCS#8 private
key). A Java keystore works too: `keystore-file`, `keystore-pass` and
optionally `keystore-format` (`PKCS12` by default, or `JKS`) in place of the
PEM attributes, not alongside them. Relative paths resolve against the
directory containing `server.xml`. In a cloud image, mount the files as
secrets (for example a Kubernetes `kubernetes.io/tls` secret provides
`tls.crt` and `tls.key`; point `cert-file` and `key-file` at them).

A `secure="true"` listener gets HTTP/2+TLS and **HTTP/3 (QUIC) on the same
port** automatically (pure Java; no native QUIC library). Optional RFC 9849 ECH
uses `ech-config-list-file`, `ech-private-key-file`, and `ech-required` on that
listener (see [web/tls.html](../web/tls.html)). The private key file may hold
several keys (one 64-digit hex line each) so old and new `ECHConfig`s can be
served together while a rotation propagates. DTLS 1.3 UDP listeners take the same three
settings.

Servlet-only options: `GUMDROP_HOT_DEPLOY`, session clustering, webapp paths —
see [Hot deploy](#hot-deploy) and [Horizontal-scale constraints](#horizontal-scale-constraints).

Local TLS smoke (`ant tls-certs`, `./start-tls`) stays in [BUILDING.md](../BUILDING.md);
production TLS in cloud images is your certificate secret wiring into `server.xml`.

---

## Health & readiness

Gumdrop does not ship a generic liveness/readiness HTTP endpoint for composed
services. Polling HTTP to ask “is the process up?” is usually the wrong
pattern; publish readiness in a way that fits your app (queue, sidecar, exec
probe against your own admin port, etc.).

The stock **Dockerfile** exposes only the servlet HTTP port (8080 by default) and
does **not** define a `HEALTHCHECK`. Add probes in your orchestrator manifest
or derivative image when you implement a real readiness signal.

---

## Graceful shutdown / draining

[`ContainerMain`](../src/org/bluezoo/gumdrop/servlet/container/ContainerMain.java)
and composed apps should block on `Gumdrop.awaitShutdown()` after startup.
`SIGTERM` and Ctrl+C trigger `Gumdrop.shutdown()` (stop accept → drain → close
by the owning loops). Launch scripts use `exec` so the JVM receives signals directly.

Phases:

1. **Stop accepting** - `isReady()` turns false at once. The accept loop closes
   every TCP listener's listening socket on its own thread, and shutdown does
   not move on until the sockets are really released. QUIC listeners stop
   admitting new connections. Each `Server.beginShutdown()` runs so anything
   that must be said on the network on the way out (an mDNS goodbye) is queued
   on the owning loop.
2. **Drain** - wait up to the drain timeout for in-flight connections.
3. **Close** - every selector loop closes everything it owns, each on its own
   thread, while the application is still live, so `disconnected()` callbacks
   see a working application. Connections flush queued output and send TLS/DTLS
   `close_notify`; QUIC connections send `CONNECTION_CLOSE`. A loop exits when
   it owns nothing open, or when its hard deadline passes (the drain timeout,
   clamped to between 1 and 5 seconds), so a peer that never reads cannot hang
   shutdown. Tasks still queued on a loop run before it exits.
4. **Tear down** - only now are servers stopped (`Server.stop()`: servlet
   `Container.destroy()`, caches, pools; no network I/O), then timers and
   worker pools.

No connection is ever closed by the thread that calls `shutdown()`; that thread
only coordinates and waits, and every wait is bounded. `shutdown()` is
idempotent: concurrent callers wait for the one shutdown in progress.

`Gumdrop.shutdownNow()` is the abort form: no drain and no protocol goodbyes.
Each loop still closes what it owns on its own thread, but at once, discarding
queued output and sending nothing to peers (`beginShutdown()` is not called). Called during an orderly shutdown
(for example on a second Ctrl+C) it escalates that shutdown and ends the drain
immediately.

Once a loop has terminated, `SelectorLoop.tryInvokeLater` returns `false` and
`invokeLater` logs a warning; a channel registered with it is closed. Nothing
offered to a terminated loop is silently lost.

Tune drain (milliseconds):

- System property: `-Dgumdrop.drainTimeoutMs=<ms>`
- Environment (container launchers): `GUMDROP_DRAIN_TIMEOUT_MS`
- Code: `GumdropConfig.drainTimeoutMs(...)`

Default **25000 ms**. Set `terminationGracePeriodSeconds` (or equivalent) above
that. For fast local servlet smoke, `GUMDROP_DRAIN_TIMEOUT_MS=0` is fine
([BUILDING.md](../BUILDING.md)).

---

## Per-instance resource safety

Listener limits apply to **any** Gumdrop server (custom or servlet-backed HTTP):

| Property                  | Setter / config name       | Default    | Purpose                                                        |
|---------------------------|----------------------------|------------|----------------------------------------------------------------|
| Global connection cap     | `max-connections`          | `0` (off)  | Hard cap on concurrent connections; rejects at accept.         |
| Per-IP concurrency cap    | `max-connections-per-ip`   | `0` (off)  | Limits concurrent connections from a single source IP.         |
| Handshake timeout         | `connection-timeout`       | `60s`      | Bounds TLS/DTLS handshake completion.                          |
| First-byte / read timeout | `read-timeout`             | `30s`      | Bounds time to first byte on plaintext connections.            |
| Idle timeout              | `idle-timeout`             | `5m`       | Idle connection timeout (IMAP, etc.). HTTP differs, see below. |
| PROXY protocol            | `proxy-protocol`           | off        | Require a PROXY v1/v2 header (see below).                      |
| PROXY header timeout      | `proxy-header-timeout`     | `5s`       | Bounds the wait for the PROXY header, counted from accept.     |
| Inbound buffer cap        | `max-net-in-size`          | `1 MiB`    | Maximum buffered unprocessed inbound bytes.                    |
| Outbound buffer cap       | `max-net-out-size`         | `4 MiB`    | Caps outbound buffering; closes on slow readers.               |

HTTP listeners use `idle-timeout-ms` (default 60000, counted only while the
server is waiting on the client), `request-header-timeout-ms` (default
30000, the time allowed to send a request's header section) and
`response-stall-timeout-ms` (default 60000, the time unsent response data may
make no progress). HTTP/3 listeners apply the last two to each request
stream.

Timeout strings accept forms like `60s`, `5m`.

### PROXY protocol behind an L4 load balancer

An AWS Network Load Balancer (or haproxy or nginx in TCP mode) hides the real
client and the address it connected to. Set `proxy-protocol` on the listener
and enable proxy protocol v2 on the load balancer's target group. The header
is read before TLS and before the protocol handler is connected; a
connection without a valid header is closed. Only the first header is read.

A client that can reach a PROXY listener directly can assert any address, so
restrict the listener to the load balancer's address ranges. Access control,
rate limits and SMTP XCLIENT authorisation always judge the real TCP peer
(the load balancer), never the address in the header.

Related: WebSocket reassembly cap (64 MiB), rate-limiter TTL eviction, accept
backoff on `EMFILE`.

---

## Wildcard bind

In pods, bind one wildcard listener instead of every NIC address:

```java
new Http2Listener().port(8080).bindWildcard();
```

In `server.xml`, use `bind-wildcard="true"` on listeners where supported.

---

## JVM sizing and launchers

**Servlet container / git checkout:** [`start`](../start), [`start.bat`](../start.bat),
[`bin/gumdrop.sh`](../bin/gumdrop.sh) — `-XX:MaxRAMPercentage`, console logging,
`exec` for signals. See [BUILDING.md](../BUILDING.md) for assemble and smoke.

**Custom images:** apply the same JVM flags in your `ENTRYPOINT`; read
`MAX_RAM_PERCENTAGE`, `JAVA_OPTS`, etc. in your launcher or Dockerfile.

| Variable             | Default                        | Purpose                                   |
|----------------------|--------------------------------|-------------------------------------------|
| `JAVA`               | `java`                         | Java binary.                              |
| `GUMDROP_HOME`       | (inferred)                     | Servlet install root (`lib/` layout).     |
| `GUMDROP_JAR`        | `./dist/gumdrop-container.jar` | Legacy fat jar fallback.                  |
| `LOGGING_PROPERTIES` | `logging.properties`           | JUL config file.                          |
| `MAX_RAM_PERCENTAGE` | `75.0`                         | Heap as % of container memory limit.      |
| `JAVA_OPTS`          | (empty)                        | Extra JVM flags.                          |

---

## Hot deploy (servlet container only)

Servlet hot deploy uses filesystem `WatchService` (inotify), which is a poor fit
on immutable overlay roots. **Off by default.** Enable with
`container.hotDeploy(true)` or `GUMDROP_HOT_DEPLOY=true` when you deliberately
mount mutable webapp directories.

---

## Filesystem expectations

- **Legacy fat jar:** writable `/tmp` for nested-jar extraction.
- **Lib layout:** plain jars under `GUMDROP_HOME/lib/`; servlet/JSP work dirs
  still need writable space.
- **`readOnlyRootFilesystem`:** mount writable `emptyDir` for `/tmp` and servlet
  work directories.
- **Stateful protocols** (mail, quota): shared/persistent volumes as needed.

---

## Horizontal-scale constraints

Applies to **any** Gumdrop process; servlet session notes matter only when you
run the servlet container with distributable apps.

- **Servlet sessions:** in-process; use sticky routing or accept lost sessions
  across replicas.
- **Multicast session replication:** not viable on typical Kubernetes pod
  networks; assume inactive.
- **MQTT broker:** single instance; no clustering.
- **Rate limits / quotas / Digest nonces:** per-instance; sticky routing helps.
- **Mail storage:** shared volume if multiple replicas must see the same mailboxes.
- **DNS cache and similar:** per-instance; cold after restart.

**Stateless HTTP (custom or servlet):** N replicas + LB; sticky sessions if you
use HTTP sessions; drain below pod grace period.

**Stateful mail/MQTT:** prefer one replica or external shared storage.

---

## Reference: environment variables

| Variable                    | Used by                         | Purpose |
|-----------------------------|----------------------------------|---------|
| `GUMDROP_CONFIG`            | Servlet container (`ContainerMain`) | Path to `server.xml`. |
| `GUMDROP_HOME`              | Servlet container bootstrap      | Install root. |
| `GUMDROP_HOT_DEPLOY`        | Servlet container                | Hot deploy toggle. |
| `GUMDROP_DRAIN_TIMEOUT_MS`  | `GumdropConfig` / launchers      | Graceful drain window. |
| `MAX_RAM_PERCENTAGE`, `JAVA`, `JAVA_OPTS`, `LOGGING_PROPERTIES`, `GUMDROP_JAR` | Launchers | JVM and logging. |

Composed applications: read whatever env vars **you** define in your `main`; the
framework does not interpret app-specific settings beyond the drain timeout
above.

FIPS mode is configured with system properties rather than environment
variables, passed through `JAVA_OPTS`: `-Dgumdrop.fipsProvider=<name>` names
the installed JCA provider every TLS, DTLS and QUIC cryptographic service must
come from, and `-Dgumdrop.fipsSecureRandom=<algorithm>` optionally names its
random source. The provider must be installed in the image's `java.security`
or on the class path and registered before the runtime boots; boot fails,
naming what is missing, if it is absent or incomplete. See
[FIPS mode](https://cpkb-bluezoo.github.io/gumdrop/web/tls.html#fips) for the
approved profile and the scope of the claim.
