import subprocess
import unittest
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urljoin

import yaml


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "clusters/calcifer-cloud/apps/web"
PAGES = {
    "https://calcifer.tech/": "studio.html",
    "https://hibi.calcifer.tech/": "hibi.html",
    "https://hibi.calcifer.tech/support": "support.html",
    "https://hibi.calcifer.tech/privacy": "privacy.html",
}


class Page(HTMLParser):
    def __init__(self):
        super().__init__()
        self.elements = []

    def handle_starttag(self, tag, attributes):
        self.elements.append((tag, dict(attributes)))

    def attributes(self, tag):
        return [attrs for name, attrs in self.elements if name == tag]


class PublicSitesTest(unittest.TestCase):
    def test_public_pages_offer_keyboard_links_and_only_public_destinations(self):
        for url, name in PAGES.items():
            with self.subTest(page=name):
                page = Page()
                page.feed((WEB / "public-sites" / name).read_text(encoding="utf-8"))
                self.assertEqual(page.attributes("html"), [{"lang": "en"}])
                self.assertEqual(len(page.attributes("main")), 1)
                self.assertEqual(len(page.attributes("h1")), 1)
                self.assertIn({"name": "viewport", "content": "width=device-width, initial-scale=1"},
                              page.attributes("meta"))
                self.assertEqual(page.attributes("link"), [
                    {"rel": "canonical", "href": url}, {"rel": "stylesheet", "href": "/site.css"}
                ])
                self.assertFalse(any(page.attributes(tag) for tag in ("script", "iframe", "form")))
                targets = set()
                for attrs in page.attributes("a"):
                    self.assertNotIn("tabindex", attrs)
                    href = attrs["href"]
                    if href.startswith("mailto:"):
                        self.assertRegex(href, r"^mailto:[^@\s]+@[^@\s]+\.[^@\s]+$")
                        targets.add("email")
                    else:
                        target = urljoin(url, href)
                        self.assertIn(target, PAGES)  # no private services or store listing
                        targets.add(target)
                if name in {"support.html", "privacy.html"}:
                    self.assertIn("email", targets)
                if name == "hibi.html":
                    self.assertIn("https://hibi.calcifer.tech/privacy", targets)
                    self.assertIn("https://hibi.calcifer.tech/support", targets)
                if name == "studio.html":
                    self.assertIn("https://hibi.calcifer.tech/", targets)
        self.assertIn("a:focus-visible", (WEB / "public-sites/site.css").read_text())

    def test_cloud_route_uses_read_only_content_and_does_not_capture_hibi_api(self):
        result = subprocess.run(["kubectl", "kustomize", str(WEB)],
                                capture_output=True, text=True, timeout=20)
        self.assertEqual(result.returncode, 0, "Could not render the Cloud web overlay")
        resources = [obj for obj in yaml.safe_load_all(result.stdout) if obj]

        def site_resource(kind):
            (match,) = (obj for obj in resources if obj["kind"] == kind
                        and obj["metadata"]["name"] == "public-sites")
            self.assertEqual(match["metadata"]["namespace"], "web")
            return match["spec"]

        route = site_resource("IngressRoute")
        apex, hibi = route["routes"]
        self.assertEqual(apex["match"], "Host(`calcifer.tech`)")
        self.assertEqual(hibi["match"], "Host(`hibi.calcifer.tech`) && "
                         "(Path(`/`) || Path(`/privacy`) || Path(`/support`) || Path(`/site.css`))")
        self.assertEqual(apex["services"], hibi["services"])
        cert = site_resource("Certificate")
        self.assertEqual(cert["dnsNames"], ["calcifer.tech", "hibi.calcifer.tech"])
        self.assertEqual(route["tls"]["secretName"], cert["secretName"])
        pod = site_resource("Deployment")["template"]["spec"]
        (container,) = pod["containers"]
        self.assertTrue(container["volumeMounts"][0]["readOnly"])
        config_name = pod["volumes"][0]["configMap"]["name"]
        (config,) = (obj for obj in resources if obj["kind"] == "ConfigMap"
                     and obj["metadata"]["name"] == config_name)
        self.assertTrue(config["immutable"])
        self.assertEqual(set(config["data"]), {*PAGES.values(), "site.css", "haproxy.cfg"})
        self.assertEqual(site_resource("NetworkPolicy")["egress"], [])


if __name__ == "__main__":
    unittest.main()
