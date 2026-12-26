#!/usr/bin/env python3
#
#  Copyright (C) 2026 enimatek
#
#  This file is part of ImapNotesX.
#
#  ImapNotesX is free software: you can redistribute it and/or modify it under the
#  terms of the GNU General Public License as published by the Free Software
#  Foundation, either version 3 of the License, or (at your option) any later
#  version.
#
#  ImapNotesX is distributed in the hope that it will be useful, but WITHOUT ANY
#  WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
#  PARTICULAR PURPOSE.  See the GNU General Public License for more details.
#
#  You should have received a copy of the GNU General Public License along with
#  ImapNotesX.  If not, see <https://www.gnu.org/licenses/>.
#
"""STARTTLS front-end for scripts/mock_imap_server.py — DEV ONLY, plaintext backend.

The mock IMAP server is plaintext-only, so the STARTTLS cases of the F-Droid test
review of 2026-12-26 (positive upgrade, and a *failed* handshake with an untrusted
certificate) cannot be reproduced against it directly.  This proxy speaks STARTTLS
on the mock's behalf, the same way the tester's GreenMail front-end did:

  * it adds STARTTLS to the server's CAPABILITY line,
  * it answers the STARTTLS command with "OK Begin TLS negotiation now",
  * it wraps the client socket with a self-signed certificate and relays the
    decrypted bytes to the plaintext mock.

The app then sees a server that really offers STARTTLS with a certificate no
trust anchor knows:

  * security STARTTLS                       -> TLS handshake must FAIL (cert error)
  * security STARTTLS (accept all certs)    -> handshake succeeds, login + sync work

Usage (two shells, then adb reverse both ports for the phone):

  python3 scripts/mock_imap_server.py --port 1143 --state /tmp/mock_state.json &
  python3 scripts/mock_starttls_proxy.py --listen 1144 --backend-port 1143 &
  adb reverse tcp:1143 tcp:1143 && adb reverse tcp:1144 tcp:1144

The self-signed key/cert are generated with openssl next to the state file when
missing (CN=127.0.0.1, SAN IP:127.0.0.1 + DNS:localhost, valid 30 days).
"""

import argparse
import os
import re
import socket
import ssl
import subprocess
import sys
import threading

CERT = "/tmp/starttls_cert.pem"
KEY = "/tmp/starttls_key.pem"

# A tagged STARTTLS command: "A1 STARTTLS" (tag = RFC 3501 astring, kept simple).
STARTTLS_CMD = re.compile(rb"^[A-Za-z0-9_.-]+ +STARTTLS *\r?\n$")
# The line before a literal is "{N}" or literal+ "{N+0}" - N raw bytes follow.
LITERAL = re.compile(rb"\{(\d+)(?:\+\d*)?\}$")


def ensure_cert():
    if os.path.exists(CERT) and os.path.exists(KEY):
        return
    subprocess.run(
        ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "30",
         "-keyout", KEY, "-out", CERT,
         "-subj", "/CN=127.0.0.1",
         "-addext", "subjectAltName=IP:127.0.0.1,DNS:localhost"],
        check=True, capture_output=True)
    print("generated self-signed %s / %s" % (CERT, KEY))


def pump(src, dst, label):
    try:
        while True:
            data = src.recv(65536) if hasattr(src, "recv") else src.read1(65536)
            if not data:
                print("%s: EOF" % label, flush=True)
                break
            dst.sendall(data)
    except Exception as e:  # noqa: BLE001 - a relay thread must never die silently
        print("%s: %r" % (label, e), flush=True)
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except OSError:
            pass


def read_client_line(client):
    """Read one complete client command from a binary file: a line, plus any {N}
    literal parts, and return the bytes (so the caller can decide on the *final*
    line).  All reads before the TLS upgrade go through this one buffered file;
    JavaMail never pipelines anything behind STARTTLS, so the buffer is empty
    the moment the upgrade happens."""
    buf = b""
    while True:
        line = client.readline()
        if not line:
            return buf + line
        buf += line
        m = LITERAL.search(line.rstrip(b"\r\n"))
        if not m:
            return buf
        rest = int(m.group(1))
        while rest > 0:
            chunk = client.read(rest)
            if not chunk:
                return buf
            buf += chunk
            rest -= len(chunk)
        buf += client.readline()  # the CRLF after the literal


def handle(client, backend_host, backend_port):
    backend = None
    try:
        backend = socket.create_connection((backend_host, backend_port))
    except OSError as e:
        print("cannot reach the mock at %s:%d: %s" % (backend_host, backend_port, e))
        client.close()
        return
    # The forwarder must be able to notice the TLS upgrade instead of waiting in
    # readline() forever - otherwise it would keep competing with the raw relay.
    backend.settimeout(0.25)

    print("client %s connected" % (client.getpeername(),), flush=True)
    stop = threading.Event()
    client_in = client.makefile("rb")
    backend_in = backend.makefile("rb")

    def forward():
        # backend -> client; rewrite the CAPABILITY line to advertise STARTTLS.
        try:
            while not stop.is_set():
                try:
                    line = backend_in.readline()
                except socket.timeout:
                    continue
                if not line:
                    break
                if line.upper().startswith(b"* CAPABILITY") and b"STARTTLS" not in line.upper():
                    line = line.rstrip(b"\r\n") + b" STARTTLS\r\n"
                client.sendall(line)
        except OSError:
            pass
        finally:
            stop.set()

    t = threading.Thread(target=forward, daemon=True)
    t.start()

    try:
        while not stop.is_set():
            command = read_client_line(client_in)
            if not command:
                break
            if STARTTLS_CMD.match(command):
                tag = command.split(b" ", 1)[0]
                client.sendall(tag + b" OK Begin TLS negotiation now.\r\n")
                print("STARTTLS: upgrading client socket to TLS", flush=True)
                context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                context.load_cert_chain(CERT, KEY)
                tls = context.wrap_socket(client, server_side=True)
                print("STARTTLS: handshake OK", flush=True)
                # Take the backend over from the CAPABILITY-rewriting forwarder:
                # it must be out of the read path before raw relaying starts.
                stop.set()
                t.join(2)
                backend.settimeout(None)
                # Relay on the raw backend socket, not on backend_in: a makefile
                # keeps the socket timeout that was set when it was created, so its
                # read1 would still expire every 250 ms.  The forwarder consumed
                # exactly one response line per command, so its buffer is empty here.
                threading.Thread(target=pump, args=(backend, tls, "mock>tls"), daemon=True).start()
                pump(tls, backend, "tls>mock")
                break
            backend.sendall(command)
    except ssl.SSLError as e:
        # The interesting negative case: a client that does not trust the certificate.
        print("STARTTLS: handshake FAILED: %s" % e, flush=True)
    except OSError:
        pass
    finally:
        stop.set()
        for s in (client_in, backend_in, client, backend):
            try:
                s.close()
            except OSError:
                pass
        print("client closed", flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--listen", type=int, default=1144)
    ap.add_argument("--backend", default="127.0.0.1")
    ap.add_argument("--backend-port", type=int, default=1143)
    args = ap.parse_args()
    ensure_cert()

    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", args.listen))
    srv.listen(8)
    print("STARTTLS proxy on :%d -> plaintext mock %s:%d (cert %s)"
          % (args.listen, args.backend, args.backend_port, CERT), flush=True)
    while True:
        client, _ = srv.accept()
        threading.Thread(target=handle, args=(client, args.backend, args.backend_port),
                         daemon=True).start()


if __name__ == "__main__":
    sys.exit(main())
