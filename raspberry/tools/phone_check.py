#!/usr/bin/env python3
"""Checks that the phone running reloj-android serves its camera over RTSP.

Standard library only. Exit code 0 when RTSP answers DESCRIBE with the given credentials.

  phone_check.py --host 192.168.1.50 --user reloj --password secret
  phone_check.py --host 192.168.1.50 --user reloj --password secret --print-resolution
"""
import argparse
import base64
import hashlib
import json
import re
import socket
import sys
import urllib.request

REALM_RE = re.compile(r'(\w+)="([^"]*)"')


def md5(text: str) -> str:
    return hashlib.md5(text.encode()).hexdigest()


def rtsp_request(sock, method, uri, cseq, extra=""):
    sock.sendall(f"{method} {uri} RTSP/1.0\r\nCSeq: {cseq}\r\n{extra}\r\n".encode())
    data = b""
    while b"\r\n\r\n" not in data:
        chunk = sock.recv(4096)
        if not chunk:
            break
        data += chunk
    head, _, rest = data.partition(b"\r\n\r\n")
    lines = head.decode(errors="replace").split("\r\n")
    headers = {}
    for line in lines[1:]:
        key, _, value = line.partition(":")
        headers[key.strip().lower()] = value.strip()
    length = int(headers.get("content-length", "0"))
    while len(rest) < length:
        chunk = sock.recv(4096)
        if not chunk:
            break
        rest += chunk
    return lines[0], headers, rest.decode(errors="replace")


def check_rtsp(host, port, user, password, timeout):
    uri = f"rtsp://{host}:{port}/live"
    with socket.create_connection((host, port), timeout=timeout) as sock:
        status, headers, _ = rtsp_request(sock, "DESCRIBE", uri, 1)
        if status.split(" ")[1] != "401":
            return status, ""
        params = dict(REALM_RE.findall(headers.get("www-authenticate", "")))
        realm = params.get("realm", "")
        nonce = params.get("nonce", "")
        ha1 = md5(user + ":" + realm + ":" + password)
        ha2 = md5("DESCRIBE:" + uri)
        response = md5(ha1 + ":" + nonce + ":" + ha2)
        auth = ('Authorization: Digest username="%s", realm="%s", nonce="%s", uri="%s", response="%s"\r\n'
                % (user, realm, nonce, uri, response))
        status, _, body = rtsp_request(sock, "DESCRIBE", uri, 2, auth)
        return status, body


def camera_status(host, http_port, timeout):
    with urllib.request.urlopen(f"http://{host}:{http_port}/api/camera/status", timeout=timeout) as r:
        return json.load(r)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", required=True)
    ap.add_argument("--user", default="reloj")
    ap.add_argument("--password", default="")
    ap.add_argument("--rtsp-port", type=int, default=8554)
    ap.add_argument("--http-port", type=int, default=8080)
    ap.add_argument("--timeout", type=float, default=5.0)
    ap.add_argument("--print-resolution", action="store_true", help="print WIDTHxHEIGHT of the running camera and exit")
    args = ap.parse_args()

    try:
        status = camera_status(args.host, args.http_port, args.timeout)
    except Exception as e:  # noqa: BLE001
        print(f"Cannot reach the phone panel on http://{args.host}:{args.http_port}: {e}", file=sys.stderr)
        return 2
    if not status.get("running"):
        print("The camera is not running: enable it in the panel and keep the clock app in the foreground.", file=sys.stderr)
        return 3
    if args.print_resolution:
        print(f"{status['width']}x{status['height']}")
        return 0
    print(f"Camera running at {status['width']}x{status['height']}, battery {status.get('batteryTempC', 0):.1f} C")

    try:
        reply, body = check_rtsp(args.host, args.rtsp_port, args.user, args.password, args.timeout)
    except Exception as e:  # noqa: BLE001
        print(f"RTSP port {args.rtsp_port} is not answering: {e}", file=sys.stderr)
        return 4
    print(f"DESCRIBE -> {reply}")
    if " 200 " not in f" {reply} ":
        print("RTSP rejected the request: check the user/password and that RTSP is enabled in the panel.", file=sys.stderr)
        return 5
    codec = next((l for l in body.splitlines() if l.startswith("a=rtpmap")), "")
    print(f"OK {codec}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
