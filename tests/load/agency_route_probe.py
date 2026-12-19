#!/usr/bin/env python3
"""Check AgencyService ingress contracts offline and time a synthetic loopback proxy."""

from __future__ import annotations

import argparse
from contextlib import contextmanager, closing
from http.client import HTTPConnection, HTTPSConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import math
from pathlib import Path
import re
import shutil
import ssl
import subprocess
import tempfile
import threading
import time

import yaml


PUBLIC = "tenant11.oriso.test"
DIRECT = "agencyservice.route-check:8080"
LOOPBACK = "127.0.0.1"
PATH = "/agencies/41,42"
PREFIX = "nginx.ingress.kubernetes.io/"
GATE = "traefik-account-inactivity-gate"
GATE_URL = "http://userservice.route-check.svc.cluster.local:8080/users/account-inactivity/access"
HEADERS = {
    "Authorization": "Bearer synthetic",
    "Cookie": "CSRF-TOKEN=synthetic",
    "X-CSRF-TOKEN": "synthetic",
    "tenantId": "11",
    "agencyId": "41",
}


def render(chart: Path, single: bool, gate: bool) -> dict:
    """Render a copy of selected templates using only committed test fixtures."""
    files = [
        "agencyservice/agencyservice-service.yaml",
        "nginx/agencyservice-rewrite-ingress.yaml",
        "nginx/agencyservice-internal-ingress.yaml",
        "nginx/account-inactivity-auth-headers.yaml",
        "traefik/_traefik.tpl", "traefik/routes.yaml", "traefik/middlewares.yaml",
    ]
    files.extend(f.name for f in (chart / "templates").glob("*.tpl"))
    for name in ("agencyservice", "userservice"):
        files.extend(f"{name}/{name}-{suffix}.yaml" for suffix in ("configmap-env", "deployment"))
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        (root / "Chart.yaml").write_text("apiVersion: v2\nname: agency-route\nversion: 0.0.0\n")
        for file in files:
            dest = root / "templates" / file
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(chart / "templates" / file, dest)
        result = subprocess.run([
            "helm", "template", "agency-route", root, "--namespace", "route-check",
            "-f", chart / "values.yaml.default",
            "-f", chart / "tests/fixtures/values-render-domain.yaml",
            "-f", chart / "tests/fixtures/values-public-entry-render.yaml",
            "--set-string", f"global.domainName={PUBLIC}",
            "--set", "traefik.enabled=true",
            "--set", f"global.multitenancyWithSingleDomainEnabled={str(single).lower()}",
            "--set", f"global.accountInactivity.accessGateEnabled={str(gate).lower()}",
        ], text=True, stdout=subprocess.PIPE, check=True, timeout=60)
    return {(d["kind"], d["metadata"]["name"]): d for d in yaml.safe_load_all(result.stdout) if d}


def check_routes(docs, single, gate):
    for service in ("userservice", "agencyservice"):
        name = f"{service}-configmap-env"
        data = docs["ConfigMap", name]["data"]
        env = docs["Deployment", service]["spec"]["template"]["spec"]["containers"][0]["env"]
        expected = {
            "MULTITENANCY_ENABLED": "true",
            "FEATURE_MULTITENANCY_WITH_SINGLE_DOMAIN_ENABLED": str(single).lower(),
            "CSRF_COOKIE_PROPERTY": "CSRF-TOKEN", "CSRF_HEADER_PROPERTY": "X-CSRF-TOKEN",
        }
        if service == "userservice":
            expected["AGENCY_SERVICE_API_URL"] = f"https://{PUBLIC}/service"
            expected["AGENCY_ADMIN_SERVICE_API_URL"] = f"http://{DIRECT}"
        for key, value in expected.items():
            assert data[key] == value, (service, key)
            assert [v["valueFrom"]["configMapKeyRef"] for v in env if v["name"] == key] == [
                {"key": key, "name": name}
            ], (service, key)
    port, = docs["Service", "agencyservice"]["spec"]["ports"]
    assert (port["port"], port["targetPort"]) == (8080, 8084)
    if gate:
        auth = docs["Middleware", GATE]["spec"]["forwardAuth"]
        assert auth["address"] == GATE_URL
        fields = {"Authorization", "Cookie", "X-Tenant-Id", "tenantId"}
        assert set(auth["authRequestHeaders"]) == fields
        assert set(docs["ConfigMap", "account-inactivity-auth-headers"]["data"]) == fields
    assert docs["Middleware", "traefik-strip-service"]["spec"]["replacePathRegex"] == {
        "regex": "^/service/(.*)", "replacement": "/$1"
    }
    for kind, samples in {
        "rewrite": (PATH, "/agencyadmin/agencies"),
        "internal": ("/internal/agencies/41/contact-details", "/internal/agencies/41/matrix-service-account",
                     "/internal/deletion-audit-outbox/acknowledgements"),
    }.items():
        name = f"agencyservice-{kind}-ingress"
        ingress = docs["Ingress", name]
        annotations = ingress["metadata"]["annotations"]
        assert annotations.get(PREFIX + "auth-url") == (GATE_URL if gate else None)
        if gate:
            assert annotations[PREFIX + "auth-proxy-set-headers"] == "route-check/account-inactivity-auth-headers"
        rule, = ingress["spec"]["rules"]
        assert rule["host"] == PUBLIC
        route, = rule["http"]["paths"]
        assert route["backend"]["service"] == {"name": "agencyservice", "port": {"number": 8080}}
        for sample in samples:
            match = re.fullmatch(route["path"], "/service" + sample)
            assert match and re.sub(r"\$(\d)", lambda m: match[int(m[1])],
                                    annotations[PREFIX + "rewrite-target"]) == sample
        routes = docs["IngressRoute", name + "-traefik"]["spec"]["routes"]
        assert routes
        for proxy in routes:
            assert f"Host(`{PUBLIC}`) && PathRegexp(`^{route['path']}`)" in proxy["match"]
            assert proxy["services"] == [{"name": "agencyservice", "port": 8080}]
            filters = [item["name"] for item in proxy["middlewares"]]
            assert "traefik-strip-service" in filters and (GATE in filters) == gate


class Fixture(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True

    def log_message(self, *_):
        pass

    def do_GET(self):
        if self.path != PATH or any(self.headers.get(k) != v for k, v in HEADERS.items()):
            self.send_error(400)
            return
        self.reply(self.headers["Host"], b'[{"id":41,"tenantId":11},{"id":42,"tenantId":11}]')

    def reply(self, host, body):
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("X-Observed-Host", host)
        self.end_headers()
        self.wfile.write(body)


class Proxy(Fixture):
    """One HTTP upstream per TLS connection. No account policy or JWT emulation."""

    def handle(self):
        with closing(HTTPConnection(LOOPBACK, self.server.upstream, timeout=10)) as self.backend:
            super().handle()

    def do_GET(self):
        if self.path != "/service" + PATH or self.headers.get("Host") != PUBLIC:
            self.send_error(400)
            return
        self.backend.request("GET", self.path.removeprefix("/service"), headers=dict(self.headers))
        with self.backend.getresponse() as response:
            if response.status != 200:
                self.send_error(502)
                return
            self.reply(response.getheader("X-Observed-Host"), response.read())


@contextmanager
def serve(handler, upstream=None, tls=None):
    with ThreadingHTTPServer((LOOPBACK, 0), handler) as server:
        server.upstream = upstream
        if tls:
            server.socket = tls.wrap_socket(server.socket, server_side=True)
        thread = threading.Thread(target=server.serve_forever, args=(0.05,), daemon=True)
        thread.start()
        try:
            yield server.server_port
        finally:
            server.shutdown()
            thread.join()


def measure(samples):
    with tempfile.TemporaryDirectory() as tmp:
        key, cert = Path(tmp) / "key", Path(tmp) / "cert"
        subprocess.run([
            "openssl", "req", "-x509", "-nodes", "-days", "1", "-newkey", "ec",
            "-pkeyopt", "ec_paramgen_curve:prime256v1", "-subj", "/CN=route-probe",
            "-addext", f"subjectAltName=IP:{LOOPBACK}", "-keyout", key, "-out", cert,
        ], check=True, capture_output=True, timeout=15)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(cert, key)
        trust = ssl.create_default_context(cafile=cert)
    with serve(Fixture) as api, serve(Proxy, api, tls) as proxy:
        with closing(HTTPConnection(LOOPBACK, api, timeout=10)) as direct, closing(
            HTTPSConnection(LOOPBACK, proxy, context=trust, timeout=10)
        ) as gateway:
            endpoints = [(direct, DIRECT, PATH), (gateway, PUBLIC, "/service" + PATH)]
            for mode in ("fresh", "reused"):
                times = {DIRECT: [], PUBLIC: []}
                for index in range(-5, samples):
                    bodies = []
                    for client, host, path in endpoints:
                        if mode == "fresh":
                            client.close()
                        previous = client.sock
                        start = time.perf_counter_ns()
                        client.request("GET", path, headers={"Host": host, **HEADERS})
                        with client.getresponse() as response:
                            bodies.append(response.read())
                            elapsed = time.perf_counter_ns() - start
                            assert response.status == 200 and response.getheader("X-Observed-Host") == host
                        assert client.sock and (previous is None or client.sock is previous)
                        if index >= 0:
                            times[host].append(elapsed / 1e6)
                    assert bodies[0] == bodies[1] and bodies[0]
                    endpoints.reverse()
                for host, values in times.items():
                    values.sort()
                    label = "direct HTTP" if host == DIRECT else "TLS + proxy"
                    quantiles = [values[math.ceil(samples * q / 100) - 1] for q in (50, 95, 99)]
                    print(f"{mode} {label} n={samples} ms p50/p95/p99",
                          "/".join(f"{value:.3f}" for value in quantiles))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("chart", type=Path, help="Local ORISO-Helm source directory")
    parser.add_argument("--samples", type=int, default=0, help="Optional requests per path and connection mode")
    args = parser.parse_args()
    if not __debug__:
        parser.error("Use Python without -O so contract assertions run")
    if args.samples < 0:
        parser.error("--samples must be nonnegative")
    for single in (True, False):
        for gate in (False, True):
            check_routes(render(args.chart.resolve(), single, gate), single, gate)
            print(f"PASS single_domain={single} inactivity_gate={gate} nginx + traefik")
    if args.samples:
        measure(args.samples)


if __name__ == "__main__":
    main()
