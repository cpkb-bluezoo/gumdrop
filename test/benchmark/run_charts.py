#!/usr/bin/env python3
"""Measures the servers behind the README's throughput charts.

Run "ant jar" and test/benchmark/setup.sh first. Each window starts a server
afresh, warms it up, measures it and stops it. Windows are taken in rounds, one
per server, and each round starts with a different server. Writes one CSV row
per window to results/charts.csv and the machine's description to
results/charts-environment.txt. Linux, standard library only.

Environment: SERVERS and PROTOCOLS (space-separated, to run a subset),
WINDOWS (3), WARMUP (5), DURATION (12), CONCURRENCY (200),
H2_CONNECTIONS (10), PORT (18443).
"""
import csv
import glob
import os
import platform
import socket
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

TLS = ["--keystore=certs/benchmark.p12", "--keystore-pass=benchpass"]


def classpath(*entries):
    jars = []
    for entry in entries:
        jars.extend(sorted(glob.glob(entry)) if "*" in entry else [entry])
    return ":".join(jars)


def java_server(main, cp):
    return ["java", "-cp", cp, main, "--mode=tls", "--port=%d" % PORT] + TLS


def servers():
    processors = os.cpu_count()
    return {
        "gumdrop": {
            "label": "Gumdrop",
            "workers": "%d selector loops" % (2 * processors),
            "command": java_server("GumdropBenchServer",
                                   classpath("../../dist/gumdrop.jar", "../../lib/*.jar", "out/gumdrop")),
            "protocols": ["http1", "http2"],
        },
        "netty": {
            "label": "Netty 4.1",
            "workers": "%d event loops" % (2 * processors),
            "command": java_server("NettyBenchServer",
                                   classpath("lib/netty/*.jar", "../../lib/jsonparser-*.jar", "out/netty")),
            "protocols": ["http1", "http2"],
        },
    }


def client_command(protocol):
    command = ["java", "-cp", "out/loadclient"]
    if protocol == "http1":
        command += ["RawLoadClient"]
        connections = CONCURRENCY
    else:
        command += ["H2LoadClient", "--connections=%d" % H2_CONNECTIONS]
        connections = H2_CONNECTIONS
    command += ["--url=https://localhost:%d/" % PORT, "--concurrency=%d" % CONCURRENCY,
                "--duration=%d" % DURATION, "--warmup=%d" % WARMUP, "--label=" + protocol]
    return command, connections


def port_open():
    with socket.socket() as s:
        s.settimeout(1)
        return s.connect_ex(("localhost", PORT)) == 0


def cpu_seconds(pid):
    """CPU time the process has used so far, or None where /proc is missing."""
    try:
        with open("/proc/%d/stat" % pid) as f:
            fields = f.read().rsplit(")", 1)[1].split()
        return (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")
    except OSError:
        return None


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
        process = subprocess.Popen(server["command"], stdout=out, stderr=subprocess.STDOUT)
    try:
        deadline = time.monotonic() + 30
        while not port_open():
            if process.poll() is not None or time.monotonic() > deadline:
                print("%s did not start, see %s" % (name, log), file=sys.stderr)
                return None
            time.sleep(0.2)
        command, connections = client_command(protocol)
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
        return {"protocol": protocol, "server": name, "label": server["label"], "window": window,
                "concurrency": CONCURRENCY, "connections": connections, "workers": server["workers"],
                "requests": f[3], "errors": f[4], "duration_s": f[5], "rps": f[6], "p50_ms": f[8],
                "p99_ms": f[10], "server_cpu_us_per_req": cpu}
    finally:
        process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
        time.sleep(0.5)


def output_of(command):
    try:
        result = subprocess.run(command, capture_output=True, text=True)
    except OSError:
        return "unknown"
    return (result.stdout or result.stderr).strip()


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
    ]) + "\n"


def main():
    known = servers()
    names = os.environ.get("SERVERS", " ".join(known)).split()
    protocols = os.environ.get("PROTOCOLS", "http1 http2").split()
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
            serving = [n for n in names if protocol in known[n]["protocols"]]
            for window in range(1, WINDOWS + 1):
                first = (window - 1) % len(serving) if serving else 0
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
