#!/usr/bin/env python3
"""Measures the servers behind the README's throughput charts.

Run "ant jar" and test/benchmark/setup.sh first. Each window starts a server
afresh, warms it up, measures it and stops it. Windows are taken in rounds, one
per server, and each round starts with a different server. Writes one CSV row
per window to results/charts.csv and the machine's description to
results/charts-environment.txt. Linux, standard library only.

Environment: SERVERS and PROTOCOLS (space-separated, to run a subset),
WINDOWS (3), WARMUP (5), DURATION (12), CONCURRENCY (200),
H2_CONNECTIONS (10, for HTTP/2 and HTTP/3), PORT (18443).
"""
import csv
import glob
import os
import platform
import signal
import socket
import ssl
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
os.chdir(HERE)

WINDOWS = int(os.environ.get("WINDOWS", "3"))
WARMUP = int(os.environ.get("WARMUP", "5"))
DURATION = int(os.environ.get("DURATION", "12"))
CONCURRENCY = int(os.environ.get("CONCURRENCY", "200"))
# servers limit the streams of one connection, commonly to 100 or so
H2_CONNECTIONS = int(os.environ.get("H2_CONNECTIONS", "10"))
PORT = int(os.environ.get("PORT", "18443"))

HTTP3_SERVERS = ["gumdrop", "netty", "jetty", "laravel"]
TLS = ["--keystore=certs/benchmark.p12", "--keystore-pass=benchpass"]


def classpath(*entries):
    jars = []
    for entry in entries:
        jars.extend(sorted(glob.glob(entry)) if "*" in entry else [entry])
    return ":".join(jars)


def java_server(main, cp):
    return ["java", "-cp", cp, main, "--mode=tls", "--port=%d" % PORT] + TLS


def servers():
    """Each server: its bar label, worker count and command, by protocol where those differ."""
    processors = os.cpu_count()
    # Gumdrop's default for HTTP/3, which Netty is given too
    h3_loops = min(16, processors)
    cert = os.path.abspath("certs/benchmark-cert.pem")
    key = os.path.abspath("certs/benchmark-key.pem")
    spring = ["java", "-cp", classpath("out/spring/classes", "out/spring/deps/*.jar"), "bench.SpringBenchServer",
              "--server.port=%d" % PORT, "--server.ssl.certificate=file:" + cert,
              "--server.ssl.certificate-private-key=file:" + key, "--server.http2.enabled=true",
              # the charts are of connections already up: no limit on their requests
              "--server.tomcat.max-keep-alive-requests=-1", "--logging.level.root=warn"]
    node = ["node", "servers/node/server.js"]
    pem = ["--cert=" + cert, "--key=" + key]
    netty_h3 = ["java", "-cp", classpath("lib/netty/*.jar", "lib/netty-h3/*.jar", "../../lib/jsonparser-*.jar",
                                         "out/netty", "out/netty-h3"),
                "NettyH3BenchServer", "--port=%d" % PORT, "--threads=%d" % h3_loops] + pem
    jetty = classpath("out/jetty/classes", "out/jetty/deps/*.jar")
    gumdrop = classpath("../../dist/gumdrop.jar", "../../lib/*.jar", "out/gumdrop")
    uvicorn = [os.path.abspath("out/venv/bin/uvicorn"), "app:app", "--app-dir", os.path.abspath("servers/fastapi"),
               "--port", str(PORT), "--workers", str(processors), "--no-access-log", "--log-level", "warning",
               "--ssl-certfile", cert, "--ssl-keyfile", key]
    return {
        "gumdrop": {
            "label": "Gumdrop",
            # HTTP/3 has a UDP socket for each loop, sharing the port, and by
            # default fewer loops
            "workers": {"http1": "%d selector loops" % (2 * processors),
                        "http2": "%d selector loops" % (2 * processors),
                        "http3": "%d selector loops" % h3_loops},
            "command": {"http1": java_server("GumdropBenchServer", gumdrop),
                        "http2": java_server("GumdropBenchServer", gumdrop),
                        "http3": ["java", "-cp", gumdrop, "GumdropBenchServer", "--mode=h3",
                                  "--port=%d" % PORT] + pem},
        },
        "netty": {
            "label": {"http1": "Netty 4.1", "http2": "Netty 4.1", "http3": "Netty 4.1 (quiche)"},
            # HTTP/3 has a UDP socket for each loop, sharing the port
            "workers": {"http1": "%d event loops" % (2 * processors), "http2": "%d event loops" % (2 * processors),
                        "http3": "%d event loops" % h3_loops},
            "command": {"http1": java_server("NettyBenchServer",
                                             classpath("lib/netty/*.jar", "../../lib/jsonparser-*.jar", "out/netty")),
                        "http2": java_server("NettyBenchServer",
                                             classpath("lib/netty/*.jar", "../../lib/jsonparser-*.jar", "out/netty")),
                        "http3": netty_h3},
        },
        "jetty": {
            "label": {"http1": "Jetty 12", "http2": "Jetty 12", "http3": "Jetty 12 (quiche)"},
            "workers": "up to 200 pool threads",
            "command": {
                "http1": ["java", "-Dorg.slf4j.simpleLogger.defaultLogLevel=warn", "-cp", jetty, "JettyBenchServer", str(PORT), "certs/benchmark.p12", "benchpass"],
                "http2": ["java", "-Dorg.slf4j.simpleLogger.defaultLogLevel=warn", "-cp", jetty, "JettyBenchServer", str(PORT), "certs/benchmark.p12", "benchpass"],
                "http3": ["java", "--enable-native-access=ALL-UNNAMED",
                          "-Dorg.slf4j.simpleLogger.defaultLogLevel=warn", "-cp", jetty, "JettyH3BenchServer",
                          str(PORT), "certs/benchmark.p12", "benchpass"]},
        },
        "node": {
            "label": {"http1": "Node.js node:http", "http2": "Node.js node:http2"},
            "workers": "%d processes" % processors,
            "command": {p: node + [p, str(PORT), cert, key] for p in ("http1", "http2")},
        },
        "spring": {
            "label": "Spring Boot (Tomcat)",
            "workers": "up to 200 request threads",
            "command": spring,
        },
        "fastapi": {
            "label": {"http1": "FastAPI (uvicorn)", "http2": "FastAPI (uvicorn zttp, experimental)"},
            "workers": "%d processes" % processors,
            "command": {"http1": uvicorn, "http2": uvicorn + ["--http", "zttp", "--http2"]},
            # zttp ends a connection with ENHANCE_YOUR_CALM after 4096 requests,
            # leaving some unanswered: replace it before then
            "max_requests": 4000,
        },
        "laravel": {
            "label": {"http1": "Laravel (FrankenPHP)", "http2": "Laravel (FrankenPHP)",
                      "http3": "Laravel (FrankenPHP, Caddy)"},
            "workers": "%d PHP workers" % (2 * processors),
            "command": [os.path.abspath("lib/php/frankenphp"), "run", "--config",
                        os.path.abspath("servers/laravel/Caddyfile"), "--adapter", "caddyfile"],
            "cwd": "out/laravel",
            "env": {"BENCH_PORT": str(PORT), "BENCH_CERT": cert, "BENCH_KEY": key,
                    "APP_BASE_PATH": os.path.abspath("out/laravel"),
                    "APP_PUBLIC_PATH": os.path.abspath("out/laravel/public"), "LARAVEL_OCTANE": "1",
                    "MAX_REQUESTS": "1000000000"},
        },
    }


def per_protocol(value, protocol):
    return value[protocol] if isinstance(value, dict) else value


def client_command(protocol, server):
    """The load client for a protocol, and the connections it spreads the requests over."""
    command = ["java", "-cp", "out/loadclient"]
    if protocol == "http3":
        command = ["out/h3load/release/h3load", "--connections=%d" % H2_CONNECTIONS]
        connections = H2_CONNECTIONS
    elif protocol == "http1":
        command += ["RawLoadClient"]
        connections = CONCURRENCY
    else:
        command += ["H2LoadClient", "--connections=%d" % H2_CONNECTIONS]
        connections = H2_CONNECTIONS
        if "max_requests" in server:
            command.append("--max-requests=%d" % server["max_requests"])
    command += ["--url=https://localhost:%d/" % PORT, "--concurrency=%d" % CONCURRENCY,
                "--duration=%d" % DURATION, "--warmup=%d" % WARMUP, "--label=" + protocol]
    return command, connections


def port_open():
    with socket.socket() as s:
        s.settimeout(1)
        return s.connect_ex(("localhost", PORT)) == 0


def ready():
    """Whether a TLS handshake completes: a port may be open before anything serves it."""
    context = ssl.create_default_context()
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    try:
        with socket.create_connection(("localhost", PORT), timeout=2) as s:
            with context.wrap_socket(s, server_hostname="localhost"):
                return True
    except OSError:
        return False


def udp_bound():
    """Whether something has bound the UDP port."""
    for name in ("/proc/net/udp", "/proc/net/udp6"):
        with open(name) as f:
            next(f)
            if any(int(line.split()[1].rsplit(":", 1)[1], 16) == PORT for line in f):
                return True
    return False


def wait_for_quic(process):
    deadline = time.monotonic() + 60
    while not udp_bound() and process.poll() is None and time.monotonic() < deadline:
        time.sleep(0.2)
    time.sleep(1)


def cpu_seconds(group):
    """CPU time used so far by the processes of a group, or None where /proc is missing."""
    total = None
    for entry in glob.glob("/proc/[0-9]*/stat"):
        try:
            with open(entry) as f:
                fields = f.read().rsplit(")", 1)[1].split()
        except OSError:
            continue
        if int(fields[2]) == group:
            total = (total or 0) + (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")
    return total


def stop(process):
    """Stops the server and whatever processes it started."""
    for signum in (signal.SIGTERM, signal.SIGKILL):
        try:
            os.killpg(process.pid, signum)
        except ProcessLookupError:
            break
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            process.poll()
            if cpu_seconds(process.pid) is None:
                break
            time.sleep(0.1)
    process.wait()


def sample_cpu(pid, result):
    """CPU cores used over the measurement window, a second in from each end."""
    time.sleep(WARMUP + 1)
    before = cpu_seconds(pid)
    start = time.monotonic()
    time.sleep(max(DURATION - 2, 1))
    after = cpu_seconds(pid)
    if before is not None and after is not None:
        result.append((after - before) / (time.monotonic() - start))


def measure(name, server, protocol, window):
    if port_open():
        sys.exit("port %d is already in use" % PORT)
    log = "results/server-%s-%s-%d.log" % (protocol, name, window)
    with open(log, "w") as out:
        process = subprocess.Popen(per_protocol(server["command"], protocol), stdout=out, stderr=subprocess.STDOUT,
                                   cwd=server.get("cwd"), env=dict(os.environ, **server.get("env", {})),
                                   start_new_session=True)
    try:
        deadline = time.monotonic() + 60
        while protocol != "http3" and not ready():
            if process.poll() is not None or time.monotonic() > deadline:
                print("%s did not start, see %s" % (name, log), file=sys.stderr)
                return None
            time.sleep(0.2)
        if protocol == "http3":
            wait_for_quic(process)
        command, connections = client_command(protocol, server)
        cores = []
        sampler = threading.Thread(target=sample_cpu, args=(process.pid, cores))
        sampler.start()
        client = subprocess.run(command, capture_output=True, text=True, timeout=WARMUP + DURATION + 60)
        sampler.join()
        with open("results/client-%s-%s-%d.log" % (protocol, name, window), "w") as out:
            out.write(client.stdout + client.stderr)
        lines = [line for line in client.stdout.splitlines() if line.startswith("CSV,")]
        if not lines:
            print("no result from the load client for %s %s" % (name, protocol), file=sys.stderr)
            return None
        # CSV,label,concurrency,requests,errors,seconds,rps,mbps,p50,p90,p99,p999
        f = lines[-1].split(",")
        rps = float(f[6])
        cpu = "%.2f" % (cores[0] * 1e6 / rps) if cores and rps > 0 else ""
        return {"protocol": protocol, "server": name, "label": per_protocol(server["label"], protocol), "window": window,
                "concurrency": CONCURRENCY, "connections": connections, "workers": per_protocol(server["workers"], protocol),
                "requests": f[3], "errors": f[4], "duration_s": f[5], "rps": f[6], "p50_ms": f[8],
                "p99_ms": f[10], "server_cpu_us_per_req": cpu}
    finally:
        stop(process)
        time.sleep(0.5)


def output_of(command):
    try:
        result = subprocess.run(command, capture_output=True, text=True)
    except OSError:
        return "unknown"
    return (result.stdout or result.stderr).strip()


def jar_version(pattern):
    found = sorted(glob.glob(pattern))
    return os.path.basename(found[0])[:-len(".jar")].rsplit("-", 1)[1] if found else "unknown"


def environment():
    cpu = "unknown"
    memory = "unknown"
    try:
        with open("/proc/cpuinfo") as f:
            cpu = next((l.split(":", 1)[1].strip() for l in f if l.startswith("model name")), cpu)
        with open("/proc/meminfo") as f:
            memory = next((l.split(":", 1)[1].strip() for l in f if l.startswith("MemTotal")), memory)
    except OSError:
        pass
    netty = sorted(os.path.basename(p) for p in glob.glob("lib/netty/netty-common-*.jar"))
    return "\n".join([
        "date: " + time.strftime("%Y-%m-%d %H:%M UTC", time.gmtime()),
        "commit: " + output_of(["git", "rev-parse", "HEAD"]),
        "runner: " + os.environ.get("ImageOS", "local") + " " + os.environ.get("ImageVersion", ""),
        "os: " + platform.platform(),
        "cpu: %s (%d logical processors)" % (cpu, os.cpu_count()),
        "memory: " + memory,
        "java: " + output_of(["java", "-version"]).replace("\n", "; "),
        "netty: " + (netty[0][len("netty-common-"):-len(".jar")] if netty else "unknown"),
        "jetty: " + jar_version("out/jetty/deps/jetty-server-*.jar"),
        "spring boot: " + jar_version("out/spring/deps/spring-boot-[0-9]*.jar"),
        "tomcat: " + jar_version("out/spring/deps/tomcat-embed-core-*.jar"),
        "node: " + output_of(["node", "--version"]),
        "python: " + platform.python_version(),
        "python packages: " + output_of(["out/venv/bin/pip", "freeze"]).replace("\n", " "),
        "frankenphp: " + output_of(["lib/php/frankenphp", "version"]),
        "laravel: " + output_of(["lib/php/frankenphp", "php-cli", "out/laravel/artisan", "--version"]),
    ]) + "\n"


def main():
    known = servers()
    names = os.environ.get("SERVERS", " ".join(known)).split()
    protocols = os.environ.get("PROTOCOLS", "http1 http2 http3").split()
    os.makedirs("results", exist_ok=True)
    with open("results/charts-environment.txt", "w") as f:
        f.write(environment())
    columns = ["protocol", "server", "label", "window", "concurrency", "connections", "workers",
               "requests", "errors", "duration_s", "rps", "p50_ms", "p99_ms", "server_cpu_us_per_req"]
    missing = 0
    with open("results/charts.csv", "w", newline="") as f:
        writer = csv.DictWriter(f, columns)
        writer.writeheader()
        for protocol in protocols:
            # only some speak HTTP/3
            serving = [n for n in names if protocol != "http3" or n in HTTP3_SERVERS]
            if not serving:
                continue
            for window in range(1, WINDOWS + 1):
                first = (window - 1) % len(serving)
                for name in serving[first:] + serving[:first]:
                    row = measure(name, known[name], protocol, window)
                    if row is None:
                        missing += 1
                        continue
                    writer.writerow(row)
                    f.flush()
                    print("%s %s window %d: %s req/s, %s errors"
                          % (protocol, name, window, row["rps"], row["errors"]), flush=True)
    if missing:
        sys.exit("%d windows produced no result" % missing)


if __name__ == "__main__":
    main()
