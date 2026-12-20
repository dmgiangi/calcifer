"""Exercise an exact built or downloaded public website image, without a content mount."""

import argparse
import http.client
import re
import subprocess
import time
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urljoin


ROOT = Path(__file__).resolve().parents[1]
SITES = {
    "calcifer-studio": ("app/homepage", "calcifer.tech", {"/": "studio.html"}),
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


class PublicPage(HTMLParser):
    def __init__(self, body):
        super().__init__()
        self.elements = []
        self.feed(body.decode())

    def handle_starttag(self, tag, attributes):
        self.elements.append((tag, dict(attributes)))

    def attrs(self, tag):
        return [attrs for name, attrs in self.elements if name == tag]


def check_static_hibi(path, host, body, portal):
    url = f"https://{host}{path}"
    page = PublicPage(body)
    assert page.attrs("html") == [{"lang": "en"}]
    assert len(page.attrs("main")) == len(page.attrs("h1")) == 1
    assert {"name": "viewport", "content": "width=device-width, initial-scale=1"} in page.attrs("meta")
    assert page.attrs("link") == [
        {"rel": "canonical", "href": url}, {"rel": "stylesheet", "href": "/site.css"},
    ]
    assert not any(page.attrs(tag) for tag in ("script", "iframe", "form"))
    links = page.attrs("a")
    assert not any("tabindex" in a for a in links)
    destinations = {urljoin(url, a["href"]) for a in links}
    expected = {f"https://{host}{suffix}" for suffix in ("/", "/support", "/privacy")}
    login = "https://api.hibi.calcifer.tech/api/v1/account-deletion/web/login"
    assert (login in destinations) == portal
    if portal:
        expected.add(login)
        if path == "/privacy":
            expected.add(f"https://{host}/delete-account")
    assert expected <= destinations
    other = destinations - expected - {"https://calcifer.tech/"}
    assert all(re.fullmatch(r"mailto:[^@\s]+@[^@\s]+\.[^@\s]+", entry) for entry in other)
    assert bool(other) == (path in {"/support", "/privacy"})


def check(name, image, mode=None, assets=()):
    root, host, pages = SITES[name]
    env = ["--env", f"HIBI_ACCOUNT_DELETION_PORTAL={mode}"] if mode else []
    cid = docker("run", "--detach", "--pull=never", "--read-only", "--cap-drop=ALL",
                 "--security-opt=no-new-privileges", "--publish", "127.0.0.1::8080", *env, image)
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
            assert status == 200, (name, path, status)
            if name == "hibi-website" and source.endswith(".html"):
                check_static_hibi(path, host, body, portal=mode == "enabled")
                if path == "/privacy":
                    assert (b"<h2>Account deletion</h2>" in body) == (mode == "enabled")
            else:
                assert body == (ROOT / root / source).read_bytes(), (name, path)
            assert kind.startswith("text/css" if source.endswith(".css") else "text/html"), (name, path)
            lower = {key.lower(): value for key, value in headers.items()}
            assert "default-src 'none'" in lower["content-security-policy"]
            assert "set-cookie" not in lower
            status, _, _, head_body = probe(port, host, path, "HEAD")
            assert status == 200 and not head_body, (name, path, status)
            assert probe(port, host, path, "POST")[0] == 404, (name, path)
        if name == "hibi-website" and not mode:
            for path in ("/delete-account", *assets):
                assert probe(port, host, path)[0] == 404
        elif name == "hibi-website":
            status, kind, headers, body = probe(port, host, "/delete-account")
            headers = {key.lower(): value for key, value in headers.items()}
            assert status == 200 and kind.startswith("text/html")
            assert headers["cache-control"] == "no-store" and "set-cookie" not in headers
            assert "connect-src https://api.hibi.calcifer.tech" in headers["content-security-policy"]
            assert "script-src 'self'" in headers["content-security-policy"]
            assert b'https://hibi.calcifer.tech/delete-account' in body
            assets = tuple(path.decode() for path in re.findall(rb'"(/assets/delete-account-[\w-]+\.(?:js|css))"', body))
            assert sorted(path.rsplit(".", 1)[1] for path in assets) == ["css", "js"]
            for path in assets:
                status, kind, _, payload = probe(port, host, path)
                assert status == 200 and payload and kind.startswith(
                    "text/css" if path.endswith(".css") else "text/javascript"
                )
                assert probe(port, host, path, "POST")[0] == 404
                assert probe(port, "calcifer.tech", path)[0] == 404
            assert probe(port, host, "/delete-account", "POST")[0] == 404
            assert probe(port, host, "/assets/unknown.js")[0] == 404
        for path in ("/healthz", "/oauth2/callback", "/api/v1/spaces", "/.well-known/assetlinks.json"):
            assert probe(port, host, path)[0] == 404, (name, path)
        for other_host in {"calcifer.tech", "hibi.calcifer.tech", "dashboard.calcifer.tech"} - {host}:
            assert probe(port, other_host, "/")[0] == 404, (name, other_host)
        print(f"{name} ({mode or 'default'}): content, HTTP and host isolation checks passed.")
        return assets
    finally:
        docker("rm", "-f", cid)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("site", choices=SITES)
    parser.add_argument("image")
    args = parser.parse_args()
    assets = ()
    if args.site == "hibi-website":
        assets = check(args.site, args.image, mode="preview")
        check(args.site, args.image, mode="enabled")
    check(args.site, args.image, assets=assets)
