#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-PolyForm-Noncommercial-1.0.0
"""fake_github.py: a local stand-in for GitHub release downloads, for the Lumen Installer host tests.

    python3 fake_github.py ROOT PORTFILE

Serves ROOT/<tag>/<name> for any GET /<owner>/<repo>/releases/download/<tag>/<name>, the way GitHub does:
a 302 redirect to a "CDN" path (/cdn/<tag>/<name>), which answers with an ETag and honours Range / If-Range (206 with
Content-Range, 416 past the end). Faults are read from ROOT/_faults.json on every request, so a test can change
them between steps:
    {"truncate": {"<name>": {"after": BYTES, "times": N}},   close the connection after BYTES of the body, N times
     "ignore_range": ["<name>"],                              answer 200 with the whole file even to a Range request
     "status": {"<name>": CODE},                              answer CODE (e.g. 404, 503)
     "throttle": {"<name>": BYTES_PER_S},                     send each answer at most this fast (providers in Russia
                                                              shape GitHub per connection)
     "hold_end": {"<name>": BYTES},                           every answer keeps back its last BYTES while this fault
                                                              is set (read again every 20 ms): a download that cannot
                                                              finish, so a pause in it never comes after the last byte
     "no_redirect": true}                                     serve directly, no 302
Every request is appended to ROOT/_requests.log as "METHOD PATH RANGE". ROOT/_max_active holds the most file bodies
(longer than one byte) sent at once since a test deleted it. The chosen port is written to PORTFILE.
"""
import hashlib
import http.server
import json
import os
import re
import socketserver
import sys
import threading
import time

ROOT = sys.argv[1]
PORTFILE = sys.argv[2]
COUNTS = {}
ACTIVE = [0]
LOCK = threading.Lock()


def faults():
    try:
        with open(os.path.join(ROOT, "_faults.json")) as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        pass

    def log_req(self):
        with open(os.path.join(ROOT, "_requests.log"), "a") as f:
            f.write("%s %s %s\n" % (self.command, self.path, self.headers.get("Range", "-")))

    def plain(self, code, body=b""):
        self.send_response(code)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def do_GET(self):
        self.log_req()
        fl = faults()
        m = re.match(r"^/[^/]+/[^/]+/releases/download/([^/]+)/([^/?]+)$", self.path)
        if m:
            tag, name = m.group(1), m.group(2)
            if name in fl.get("status", {}):
                return self.plain(int(fl["status"][name]))
            if not os.path.isfile(os.path.join(ROOT, tag, name)):
                return self.plain(404, b"Not Found")
            if fl.get("no_redirect"):
                return self.serve(tag, name, fl)
            self.send_response(302)
            self.send_header("Location", "/cdn/%s/%s" % (tag, name))
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        m = re.match(r"^/cdn/([^/]+)/([^/?]+)$", self.path)
        if m:
            return self.serve(m.group(1), m.group(2), fl)
        self.plain(404, b"Not Found")

    def held(self, name, length, sent, n):
        """bytes of the next piece this answer may send now: up to the hold_end line of the fault, or wait there
        while the fault is set (the client's pause or a stop of the test ends it)"""
        while True:
            hold = int(faults().get("hold_end", {}).get(name, 0))
            if not hold or sent + n <= length - hold:
                return n
            if sent < length - hold:
                return length - hold - sent
            time.sleep(0.02)

    def serve(self, tag, name, fl):
        path = os.path.join(ROOT, tag, name)
        if not os.path.isfile(path):
            return self.plain(404, b"Not Found")
        st = os.stat(path)
        etag = '"%s"' % hashlib.sha1(("%s:%d:%d" % (path, st.st_size, st.st_mtime_ns)).encode()).hexdigest()
        total = st.st_size
        start, end, partial = 0, total - 1, False
        rng = self.headers.get("Range")
        if rng and name not in fl.get("ignore_range", []):
            ir = self.headers.get("If-Range")
            if ir is None or ir == etag:
                mm = re.match(r"bytes=(\d+)-(\d*)$", rng)
                if mm:
                    start = int(mm.group(1))
                    end = int(mm.group(2)) if mm.group(2) else total - 1
                    if start >= total:
                        self.send_response(416)
                        self.send_header("Content-Range", "bytes */%d" % total)
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        return
                    end = min(end, total - 1)
                    partial = True
        length = end + 1 - start
        self.send_response(206 if partial else 200)
        self.send_header("ETag", etag)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if partial:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, end, total))
        self.end_headers()
        limit = length
        tr = fl.get("truncate", {}).get(name)
        if tr and length > 1:
            key = "truncate:" + name
            if COUNTS.get(key, 0) < int(tr.get("times", 1)):
                COUNTS[key] = COUNTS.get(key, 0) + 1
                limit = min(int(tr["after"]), length - 1)
                self.close_connection = True
        rate = int(fl.get("throttle", {}).get(name, 0))
        body = length > 1
        if body:
            with LOCK:
                ACTIVE[0] += 1
                mp = os.path.join(ROOT, "_max_active")
                try:
                    most = int(open(mp).read())
                except (OSError, ValueError):
                    most = 0
                if ACTIVE[0] > most:
                    with open(mp, "w") as m:
                        m.write(str(ACTIVE[0]))
        try:
            with open(path, "rb") as f:
                f.seek(start)
                left, sent, t0 = limit, 0, time.monotonic()
                while left > 0:
                    n = min(64 << 10 if rate else 1 << 20, left)
                    if body:
                        n = self.held(name, length, sent, n)
                    b = f.read(n)
                    if not b:
                        break
                    self.wfile.write(b)
                    left -= len(b)
                    sent += len(b)
                    if rate:
                        wait = t0 + sent / rate - time.monotonic()
                        if wait > 0:
                            time.sleep(wait)
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            # the client hung up early (e.g. the one-byte size probe answered with the whole file)
            self.close_connection = True
        finally:
            if body:
                with LOCK:
                    ACTIVE[0] -= 1


class S(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


srv = S(("127.0.0.1", 0), H)
with open(PORTFILE + ".tmp", "w") as f:
    f.write(str(srv.server_address[1]))
os.replace(PORTFILE + ".tmp", PORTFILE)
srv.serve_forever()
