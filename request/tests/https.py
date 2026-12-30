"""在隔离环境中运行 python3 tests/https.py /path/to/site-request，自动生成短期测试证书。"""
import http.client
import http.server
import threading
import json
import os
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import time


def port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def command(*args, ok=True, **body):
    result = subprocess.run([binary, *args], input=json.dumps(body), text=True,
                            capture_output=True, timeout=10)
    assert (result.returncode == 0) == ok, (args, result.stderr)
    if result.stdout:
        return json.loads(result.stdout)


def status():
    return command("ssl", action="status")["ready"]


def request(host, path="/", secure=False, sni=None):
    sock = socket.create_connection(("127.0.0.1", tls if secure else http_port), 3)
    if secure:
        context = ssl.create_default_context(cafile=str(root / "cert.pem"))
        sock = context.wrap_socket(sock, server_hostname=sni or host)
    with sock:
        sock.sendall(f"GET {path} HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n".encode())
        response = http.client.HTTPResponse(sock)
        response.begin()
        return response.status, response.getheader("Location"), response.read()


def issue(name):
    # 每次签发都更换密钥。用当前证书作为唯一信任根，握手可验证热更新实际生效。
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-days", "1", "-subj", "/CN=" + name, "-addext", "subjectAltName=DNS:" + name,
                    "-keyout", root / "key.pem", "-out", root / "cert.pem"],
                   check=True, stderr=subprocess.DEVNULL)
    return dict(action="install", domain=name, id=42 if name == site else 0,
                key=(root / "key.pem").read_text(), chain=(root / "cert.pem").read_text(),
                expires=int(time.time()) + 86400)


def start():
    service = subprocess.Popen([binary, "serve"])
    for _ in range(100):
        try:
            with socket.create_connection(("127.0.0.1", http_port), .2):
                return service
        except OSError:
            time.sleep(.03)
    service.kill()
    raise AssertionError("网站服务启动失败")


def stop(service):
    service.terminate()
    service.wait(timeout=10)


class Admin(http.server.BaseHTTPRequestHandler):
    """通过响应确认后台实际收到了代理请求、原 Host 和外部协议。"""
    def do_GET(self):
        self.send_response(200)
        self.end_headers()
        self.wfile.write((self.headers["X-Forwarded-Proto"] + "://" + self.headers["Host"]).encode())


def test():
    admin = http.server.HTTPServer(("127.0.0.1", 0), Admin)
    threading.Thread(target=admin.serve_forever, daemon=True).start()
    backend = admin.server_port
    (root / "config").write_text(f"server.admin.domain=127.0.0.1:{backend}\n")
    (root / "logs").mkdir()
    (root / "site/42").mkdir(parents=True)
    (root / "site/42/index.html").write_text("home")
    os.environ.update(WANGMARKET_CONFIG=str(root / "config"), WANGMARKET_SEO_SOCKET=str(root / "sock"),
                      WANGMARKET_SEO_LISTEN=f"127.0.0.1:{http_port}", WANGMARKET_SEO_TLS_LISTEN=f"127.0.0.1:{tls}",
                      WANGMARKET_SEO_WEB_ROOT=str(root / "site"), WANGMARKET_SEO_LOGS=str(root / "logs"),
                      WANGMARKET_SEO_STATE=str(root / "sites.json"))
    system = dict(admin="admin.test", attachments="cdn.test")
    record = dict(id=42, domains=[site], frozen=False, expires_at=0)
    service = start()
    try:
        command("site", "sync", **record)
        assert not status()
        # 占用 TLS 端口，模拟老服务器已有其它服务的情况。
        with socket.socket() as busy:
            busy.bind(("127.0.0.1", tls))
            busy.listen()
            command("site", "system", https=True, **system)
            assert not status()
            assert request(site)[2] == b"home"
        assert status()
        assert request(site)[0] == 200
        command("ssl", **issue("admin.test"))
        assert request("admin.test")[2] == b"http://admin.test"
        assert request("admin.test", secure=True)[2] == b"https://admin.test"
        command("ssl", **issue("cdn.test"))
        assert request("admin.test")[0] == 301
        assert request("cdn.test", "/site/42/index.html")[0] == 301
        first = issue(site)
        command("ssl", **first)
        assert request(site, "/a?q=b")[:2] == (301, "https://web.test/a?q=b")
        assert request(site, secure=True)[2] == b"home"
        assert request("cdn.test", secure=True, sni=site)[0] == 421
        challenge = dict(action="challenge", domain=site, id=42, token="token", value="token.test")
        path = "/.well-known/acme-challenge/token"
        command("ssl", ok=False, **dict(challenge, id=43))
        command("ssl", **challenge)
        assert request(site, path)[2] == b"token.test"
        assert request("cdn.test", path)[0] == 404
        command("ssl", **dict(challenge, value=""))
        assert request(site, path)[0] == 404
        command("ssl", ok=False, **dict(first, key="invalid"))
        assert request(site, secure=True)[2] == b"home"
        command("ssl", **issue(site))
        assert request(site, secure=True)[2] == b"home"
        assert (root / "ssl" / site).stat().st_mode & 0o777 == 0o600
        stop(service)
        service = start()
        assert status()
        assert request(site, secure=True)[2] == b"home"
        command("site", "sync", **dict(record, domains=[]))
        assert request(site)[0] == 404
        command("ssl", action="remove", id=42, domain=site)
        command("site", "sync", **record)
        assert request(site)[0] == 200
        command("site", "system", **system)
        assert not status()
        assert request("admin.test")[2] == b"http://admin.test"
    finally:
        stop(service)
        admin.shutdown()
        admin.server_close()


if __name__ == "__main__":
    binary = sys.argv[1]
    site = "web.test"
    tls, http_port = port(), port()
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        test()
    print("HTTPS OK")
