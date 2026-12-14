"""Exercise an exact built or downloaded public website image, without a content mount."""

import argparse
import http.client
import subprocess
import time
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SITES = {
    "calcifer-studio": ("app/calcifer-studio", "calcifer.tech", {"/": "studio.html"}),
    "hibi-website": ("app/hibi/website", "hibi.calcifer.tech", {
        "/": "hibi.html", "/support": "support.html", "/privacy": "privacy.html",
    }),
}


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, timeout=20).strip()


def probe(port, host, path, method="GET"):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        conn.request(method, path, headers={"Host": host})
        response = conn.getresponse()
        return response.status, response.getheader("Content-Type"), dict(response.getheaders()), response.read()
    finally:
        conn.close()


def check(name, image):
    root, host, pages = SITES[name]
    cid = docker("run", "--detach", "--pull=never", "--read-only", "--cap-drop=ALL",
                 "--security-opt=no-new-privileges", "--publish", "127.0.0.1::8080", image)
    try:
        assert docker("inspect", "--format", "{{.Config.User}}", cid) == "99:99"
        port = int(docker("port", cid, "8080/tcp").rsplit(":", 1)[-1])
        for _ in range(40):
            try:
                if probe(port, host, "/")[0] == 200:
                    break
            except (OSError, http.client.HTTPException):
                pass
            time.sleep(.25)
        else:
            raise AssertionError(f"{name} did not become ready")
        for path, source in {**pages, "/site.css": "site.css"}.items():
            status, kind, headers, body = probe(port, host, path)
            assert status == 200 and body == (ROOT / root / source).read_bytes(), (name, path, status)
            assert kind.startswith("text/css" if source.endswith(".css") else "text/html"), (name, path)
            lower = {key.lower(): value for key, value in headers.items()}
            assert "default-src 'none'" in lower["content-security-policy"]
            assert "set-cookie" not in lower
            status, _, _, head_body = probe(port, host, path, "HEAD")
            assert status == 200 and not head_body, (name, path, status)
            assert probe(port, host, path, "POST")[0] == 404, (name, path)
        for path in ("/healthz", "/oauth2/callback", "/api/v1/spaces", "/.well-known/assetlinks.json"):
            assert probe(port, host, path)[0] == 404, (name, path)
        for other_host in {"calcifer.tech", "hibi.calcifer.tech", "dashboard.calcifer.tech"} - {host}:
            assert probe(port, other_host, "/")[0] == 404, (name, other_host)
        print(f"{name}: exact content, HTTP and host isolation checks passed.")
    finally:
        docker("rm", "-f", cid)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("site", choices=SITES)
    parser.add_argument("image")
    args = parser.parse_args()
    check(args.site, args.image)
