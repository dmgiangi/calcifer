import subprocess
import unittest
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urljoin

import yaml


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "clusters/calcifer-cloud/apps/web"
PAGES = {
    "https://calcifer.tech/": ROOT / "app/calcifer-studio/studio.html",
    "https://hibi.calcifer.tech/": ROOT / "app/hibi/website/hibi.html",
    "https://hibi.calcifer.tech/support": ROOT / "app/hibi/website/support.html",
    "https://hibi.calcifer.tech/privacy": ROOT / "app/hibi/website/privacy.html",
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
        for url, source in PAGES.items():
            name = source.name
            with self.subTest(page=name):
                page = Page()
                page.feed(source.read_text(encoding="utf-8"))
                self.assertIn("a:focus-visible", source.with_name("site.css").read_text())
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

    def test_cloud_routes_use_independent_immutable_images_and_do_not_capture_hibi_api(self):
        result = subprocess.run(["kubectl", "kustomize", str(WEB)],
                                capture_output=True, text=True, timeout=20)
        self.assertEqual(result.returncode, 0, "Could not render the Cloud web overlay")
        resources = [obj for obj in yaml.safe_load_all(result.stdout) if obj]

        def site_resource(kind, name="public-sites"):
            (match,) = (obj for obj in resources if obj["kind"] == kind
                        and obj["metadata"]["name"] == name)
            self.assertEqual(match["metadata"]["namespace"], "web")
            return match["spec"]

        route = site_resource("IngressRoute")
        apex, hibi = route["routes"]
        self.assertEqual(apex["match"], "Host(`calcifer.tech`)")
        self.assertEqual(hibi["match"], "Host(`hibi.calcifer.tech`) && "
                         "(Path(`/`) || Path(`/privacy`) || Path(`/support`) || Path(`/site.css`))")
        self.assertEqual(apex["services"], [{"name": "calcifer-studio-website", "port": 8080}])
        self.assertEqual(hibi["services"], [{"name": "hibi-website", "port": 8080}])
        cert = site_resource("Certificate")
        self.assertEqual(cert["dnsNames"], ["calcifer.tech", "hibi.calcifer.tech"])
        self.assertEqual(route["tls"]["secretName"], cert["secretName"])
        for name, image in (("calcifer-studio-website", "calcifer-studio"), ("hibi-website", "hibi-website")):
            with self.subTest(service=name):
                deployment = site_resource("Deployment", name)
                selector = {"app.kubernetes.io/name": image}
                self.assertEqual(deployment["template"]["metadata"]["labels"], selector)
                self.assertEqual(site_resource("Service", name)["selector"], selector)
                pod = deployment["template"]["spec"]
                (container,) = pod["containers"]
                self.assertRegex(container["image"], rf"^ghcr\.io/dmgiangi/{image}@sha256:[0-9a-f]{{64}}$")
                self.assertNotIn("volumes", pod)
                self.assertTrue(container["securityContext"]["readOnlyRootFilesystem"])
        self.assertFalse(any(obj["kind"] == "ConfigMap"
                             and obj["metadata"]["name"].startswith("public-sites-content") for obj in resources))
        network = site_resource("NetworkPolicy", "website-containers")
        self.assertEqual(network["egress"], [])
        self.assertEqual(network["ingress"][0]["from"][0]["podSelector"]["matchLabels"],
                         {"app.kubernetes.io/name": "traefik"})


if __name__ == "__main__":
    unittest.main()
