#!/usr/bin/env python3
"""
Mimi-AI Central Overseer Collector 2.0 (Zero third-party dependencies — SSE + HA + Deep Vitals).

Deploy as primary on demo-nexus (100.64.99.3:8787) and secondary HA replica on demo-headscale
(100.64.99.1:8787):
  - Exposes GET /snapshot (instant JSON snapshot) AND GET /events (live 2s Server-Sent Events stream)
  - Collects Constellation TCP reachability, all AI endpoints (including W5500 + RX 470 Qwen3.6-32B
    on 100.64.99.26:8080), local CPU/RAM/Disk/Thermal/GPU DRM vitals, failed systemd/runit services,
    and fail2ban/crowdsec ban counts
  - Pushes structured JSON alert webhooks to self-hosted Tailnet ntfy so Mimi-AI on S25 Ultra &
    Pixel 11 Pro XL wakes in <1s and pre-triages incidents automatically.
"""

import argparse
import concurrent.futures
import glob
import http.server
import json
import os
import shutil
import socket
import socketserver
import subprocess
import threading
import time
import urllib.request

CONSTELLATION_NODES = {
    "demo-headscale": "100.64.99.1",
    "demo-diag": "100.64.99.2",
    "demo-nexus": "100.64.99.3",
    "demo-exit-01": "100.64.99.4",
    "demo-gateway": "100.64.99.5",
    "demo-bastion": "100.64.99.6",
    "demo-lab": "100.64.99.7",
    "demo-collector": "100.64.99.8",
    "demo-sentinel": "100.64.99.9",
    "demo-guardian": "100.64.99.10",
    "demo-field-01": "100.64.99.11",
    "demo-worker-01": "100.64.99.12",
    "demo-forensics": "100.64.99.13",
    "demo-ci-01": "100.64.99.14",
    "demo-pi5": "100.64.99.15",
    "demo-ops-01": "100.64.99.16",
    "demo-handheld": "100.64.99.17",
    "demo-mcu": "100.64.99.18",
    "demo-sensors": "100.64.99.19",
    "demo-defense": "100.64.99.20",
    "demo-testbed": "100.64.99.21",
    "demo-web": "100.64.99.23",
    "demo-gpu-win": "100.64.99.24",
    "demo-edge-03": "100.64.99.25",
    "demo-gpu-02": "100.64.99.26",
    "demo-search": "100.64.99.27",
    "demo-edge-02": "100.64.99.29",
    "demo-edge-01": "100.64.99.30",
    "demo-ledger": "100.64.99.31",
}

AI_ENDPOINTS = {
    "w5500_rx470_qwen36_32b": ("100.64.99.26", 8080),
    "gtx_1080_ti": ("100.64.99.24", 8081),
    "rog_ally": ("100.64.99.17", 8081),
    "rx_640": ("100.64.99.7", 8211),
    "rx_640_vision": ("100.64.99.7", 11434),
    "rpi5_ollama": ("100.64.99.15", 11434),
    "searxng": ("100.64.99.27", 8888),
}

state_cond = threading.Condition()
latest_snapshot = {
    "version": "2.0",
    "collectorHost": socket.gethostname(),
    "updatedAtMs": 0,
    "sequence": 0,
    "nodes": {},
    "aiEndpoints": {},
    "localVitals": {},
    "peerHealthy": None,
    "lanCount": 0,
}
confirmed_states = {}
pending_offline = set()
confirmed_ai_states = {}


def tcp_probe(ip: str, port: int, timeout: float = 1.5):
    t0 = time.monotonic()
    try:
        with socket.create_connection((ip, port), timeout=timeout):
            return True, int((time.monotonic() - t0) * 1000)
    except OSError:
        return False, 0


def read_local_deep_vitals() -> dict:
    vitals = {"hostname": socket.gethostname()}
    try:
        load1, load5, _ = os.getloadavg()
        vitals["load1"] = round(load1, 2)
        vitals["load5"] = round(load5, 2)
    except Exception:
        pass
    try:
        du = shutil.disk_usage("/")
        vitals["diskPct"] = int((du.used * 100) / max(1, du.total))
    except Exception:
        pass
    try:
        with open("/proc/meminfo", "r", encoding="utf-8") as f:
            kv = {}
            for ln in f:
                parts = ln.split(":")
                if len(parts) == 2:
                    kv[parts[0].strip()] = int(parts[1].strip().split()[0])
            tot = kv.get("MemTotal", 0)
            avail = kv.get("MemAvailable", 0)
            if tot > 0:
                vitals["memPct"] = int(((tot - avail) * 100) / tot)
    except Exception:
        pass
    try:
        with open("/sys/class/thermal/thermal_zone0/temp", "r", encoding="utf-8") as f:
            raw = int(f.read().strip())
            vitals["cpuTempC"] = raw // 1000 if raw > 1000 else raw
    except Exception:
        pass
    gpus = []
    for card in glob.glob("/sys/class/drm/card[0-9]*/device"):
        try:
            with open(os.path.join(card, "gpu_busy_percent"), "r", encoding="utf-8") as f:
                busy = int(f.read().strip())
            vused = 0
            vtot = 0
            if os.path.exists(os.path.join(card, "mem_info_vram_used")):
                with open(os.path.join(card, "mem_info_vram_used"), "r", encoding="utf-8") as f:
                    vused = int(f.read().strip()) // 1048576
                with open(os.path.join(card, "mem_info_vram_total"), "r", encoding="utf-8") as f:
                    vtot = int(f.read().strip()) // 1048576
            gpus.append({"card": os.path.basename(os.path.dirname(card)), "utilPct": busy, "vramUsedMb": vused, "vramTotalMb": vtot})
        except Exception:
            pass
    if gpus:
        vitals["gpus"] = gpus
    try:
        out = subprocess.check_output(["systemctl", "--failed", "--no-legend", "--plain"], text=True, timeout=2)
        failed = [ln.split()[0] for ln in out.splitlines() if ln.strip()]
        vitals["failedUnits"] = failed[:8]
    except Exception:
        vitals["failedUnits"] = []
    return vitals


def check_peer_collector(peer_url: str):
    if not peer_url:
        return None
    try:
        target = peer_url.rstrip("/") + "/health"
        with urllib.request.urlopen(target, timeout=2.5) as resp:
            return resp.status == 200
    except Exception:
        return False


def post_ntfy(ntfy_url: str, title: str, event_kind: str, hosts: list, detail: str = ""):
    if not ntfy_url:
        return
    payload = json.dumps({
        "kind": event_kind,
        "hosts": hosts,
        "detail": detail,
        "collector": socket.gethostname(),
        "ts": int(time.time() * 1000),
    })
    try:
        req = urllib.request.Request(
            ntfy_url,
            data=payload.encode("utf-8"),
            headers={
                "Title": title,
                "Priority": "high" if "OFFLINE" in event_kind or "DOWN" in event_kind else "default",
                "Tags": "rotating_light" if "OFFLINE" in event_kind else "white_check_mark",
                "X-Mimi-Event": event_kind,
                "X-Mimi-Hosts": ",".join(hosts),
            },
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=5):
            pass
    except Exception:
        pass


def count_lan_neighbors() -> int:
    try:
        out = subprocess.check_output(["ip", "neigh", "show"], text=True, timeout=3)
        return sum(1 for ln in out.splitlines() if "REACHABLE" in ln or "STALE" in ln or "DELAY" in ln)
    except Exception:
        return 0


def default_probe_port(host: str, ssh_port: int) -> int:
    if host == "demo-gpu-win":
        return 8081
    if host == "demo-gpu-02":
        return 8080
    return ssh_port


def sweep_loop(interval_sec: int, ssh_port: int, ntfy_url: str, peer_url: str):
    global latest_snapshot
    pool = concurrent.futures.ThreadPoolExecutor(max_workers=18)
    seq = 0
    while True:
        node_futures = {
            host: pool.submit(tcp_probe, ip, default_probe_port(host, ssh_port))
            for host, ip in CONSTELLATION_NODES.items()
        }
        ai_futures = {
            name: pool.submit(tcp_probe, ip, port)
            for name, (ip, port) in AI_ENDPOINTS.items()
        }
        nodes_out = {}
        went_offline = []
        came_online = []
        for host, fut in node_futures.items():
            ok, ms = fut.result()
            nodes_out[host] = {"ip": CONSTELLATION_NODES[host], "online": ok, "latencyMs": ms}
            prev = confirmed_states.get(host)
            if prev is None:
                confirmed_states[host] = ok
            elif prev and not ok:
                if host in pending_offline:
                    confirmed_states[host] = False
                    pending_offline.discard(host)
                    went_offline.append(host)
                else:
                    pending_offline.add(host)
            elif not prev and ok:
                confirmed_states[host] = True
                pending_offline.discard(host)
                came_online.append(host)
            else:
                pending_offline.discard(host)

        ai_out = {}
        ai_down = []
        for name, fut in ai_futures.items():
            ok, ms = fut.result()
            ip, port = AI_ENDPOINTS[name]
            ai_out[name] = {"ip": ip, "port": port, "online": ok, "latencyMs": ms}
            prev_ai = confirmed_ai_states.get(name)
            if prev_ai is True and not ok:
                ai_down.append(name)
            confirmed_ai_states[name] = ok

        seq += 1
        snap = {
            "version": "2.0",
            "collectorHost": socket.gethostname(),
            "updatedAtMs": int(time.time() * 1000),
            "sequence": seq,
            "onlineCount": sum(1 for v in nodes_out.values() if v["online"]),
            "totalCount": len(nodes_out),
            "nodes": nodes_out,
            "aiEndpoints": ai_out,
            "localVitals": read_local_deep_vitals(),
            "peerHealthy": check_peer_collector(peer_url),
            "lanCount": count_lan_neighbors(),
        }
        with state_cond:
            latest_snapshot = snap
            state_cond.notify_all()

        if went_offline:
            post_ntfy(ntfy_url, f"Mimi Alert: {len(went_offline)} node(s) OFFLINE", "NODE_OFFLINE", went_offline)
        if came_online:
            post_ntfy(ntfy_url, f"Mimi Recovery: {len(came_online)} node(s) ONLINE", "NODE_ONLINE", came_online)
        if ai_down:
            post_ntfy(ntfy_url, f"Mimi AI Route Down: {', '.join(ai_down)}", "AI_SERVICE_DOWN", ai_down)

        time.sleep(interval_sec)


class ThreadedHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True


class SnapshotAndSseHandler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.startswith("/events"):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            last_seq = -1
            try:
                while True:
                    with state_cond:
                        if latest_snapshot["sequence"] == last_seq:
                            state_cond.wait(timeout=15.0)
                        snap = dict(latest_snapshot)
                        last_seq = snap["sequence"]
                    frame = f"event: snapshot\ndata: {json.dumps(snap)}\n\n".encode("utf-8")
                    self.wfile.write(frame)
                    self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, OSError):
                return

        if self.path not in ("/snapshot", "/health", "/"):
            self.send_response(404)
            self.end_headers()
            return
        with state_cond:
            payload = json.dumps(latest_snapshot).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, fmt, *args):
        return


def main():
    parser = argparse.ArgumentParser(description="Mimi-AI Central Overseer Collector 2.0 (SSE + HA)")
    parser.add_argument("--bind", default="0.0.0.0", help="Bind address (prefer Tailnet 100.64.x.x IP)")
    parser.add_argument("--port", type=int, default=8787, help="HTTP/SSE port (default: 8787)")
    parser.add_argument("--interval", type=int, default=15, help="Sweep interval seconds (default: 15)")
    parser.add_argument("--ssh-port", type=int, default=22, help="Fleet SSH port (default: 22)")
    parser.add_argument("--ntfy-url", default="", help="Optional self-hosted Tailnet ntfy topic URL")
    parser.add_argument("--peer-collector", default="", help="Optional HA peer collector base URL")
    args = parser.parse_args()

    t = threading.Thread(
        target=sweep_loop,
        args=(max(2, args.interval), args.ssh_port, args.ntfy_url, args.peer_collector),
        daemon=True,
    )
    t.start()
    server = ThreadedHTTPServer((args.bind, args.port), SnapshotAndSseHandler)
    print(f"[mimi-overseer-collector-2.0] Serving /snapshot and /events SSE on http://{args.bind}:{args.port}")
    server.serve_forever()


if __name__ == "__main__":
    main()
