import subprocess
import unittest
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urljoin

import yaml


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "clusters/calcifer-cloud/apps/web"
PAGES = {
    "https://calcifer.tech/": ROOT / "app/homepage/studio.html",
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
                self.assertIn({"name": "viewport", "content": "width=device-width, initial-scale=1"},
                              page.attributes("meta"))
                if name != "studio.html":
                    self.assertEqual(page.attributes("link"), [{"rel": "canonical", "href": url}])
                    self.assertIn("<!-- public-page -->", source.read_text(encoding="utf-8"))
                    continue
                self.assertEqual(len(page.attributes("main")), 1)
                self.assertEqual(len(page.attributes("h1")), 1)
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
                         "(Path(`/`) || Path(`/privacy`) || Path(`/support`) || Path(`/site.css`) "
                         "|| ((Method(`GET`) || Method(`HEAD`)) && (Path(`/delete-account`) "
                         "|| PathRegexp(`^/assets/delete-account-[A-Za-z0-9_-]+[.](css|js)$`))))")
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

    def test_account_deletion_preview_extends_only_the_public_hibi_hosts(self):
        backend = WEB.parent / "hibi-shared-spaces-candidate" / "backend"
        preview = backend.parent / "account-deletion-preview"

        def resources(path):
            result = subprocess.run(["kubectl", "kustomize", str(path)], check=True,
                                    capture_output=True, text=True, timeout=20)
            return {(obj["kind"], obj["metadata"].get("namespace"), obj["metadata"]["name"]): obj
                    for obj in yaml.safe_load_all(result.stdout) if obj}

        live = resources(WEB) | resources(backend)
        candidate = resources(preview)
        database_only = resources(backend.parent / "account-deletion-database-only-preview")
        site = ("IngressRoute", "web", "public-sites")
        api = ("IngressRoute", "hibi", "hibi-api")
        backend_deploy = ("Deployment", "hibi", "hibi-backend-google")
        proxy = ("Deployment", "hibi", "hibi-google-keys-proxy")
        web = ("Deployment", "web", "hibi-website")
        journal = ("NetworkPolicy", "hibi", "hibi-backend-deletion-journal-egress")

        def proxy_config(resources):
            (key,) = (key for key in resources if key[:2] == ("ConfigMap", "hibi")
                      and key[2].startswith("hibi-google-keys-proxy-config-"))
            volume = resources[proxy]["spec"]["template"]["spec"]["volumes"][0]
            self.assertEqual(volume["configMap"]["name"], key[2])
            return key, yaml.safe_load(resources[key]["data"]["envoy.yaml"])

        live_config, live_envoy = proxy_config(live)
        candidate_config, candidate_envoy = proxy_config(candidate)
        self.assertEqual(live.keys() - {live_config}, candidate.keys() - {candidate_config, journal})
        differences = {key for key in live if key not in {live_config, web} and live[key] != candidate[key]}
        self.assertEqual(differences, {backend_deploy, proxy} if live_config != candidate_config else {backend_deploy})
        self.assertEqual(live_envoy, candidate_envoy)
        clusters = live_envoy["static_resources"]["clusters"]
        self.assertEqual([cluster["name"] for cluster in clusters], ["google_keys", "google_oauth_token"])
        address = clusters[1]["load_assignment"]["endpoints"][0]["lb_endpoints"][0]["endpoint"]["address"]
        self.assertEqual(address["socket_address"], {"address": "oauth2.googleapis.com", "port_value": 443})
        filters = candidate_envoy["static_resources"]["listeners"][0]["filter_chains"][0]["filters"]
        manager = filters[0]["typed_config"]
        self.assertNotIn("access_log", manager)
        hosts = manager["route_config"]["virtual_hosts"]
        self.assertEqual([h["domains"] for h in hosts], [["www.googleapis.com:443"], ["oauth2.googleapis.com:443"]])
        self.assertEqual(hosts[1]["routes"][0]["match"], {
            "connect_matcher": {}, "headers": [{"name": ":authority", "string_match": {"exact": "oauth2.googleapis.com:443"}}],
        })
        self.assertEqual(hosts[1]["routes"][0]["route"]["cluster"], "google_oauth_token")
        self.assertEqual(candidate[journal]["spec"]["egress"], [{
            "to": [{"namespaceSelector": {"matchLabels": {"kubernetes.io/metadata.name": "hibi-recovery"}},
                    "podSelector": {"matchLabels": {"app.kubernetes.io/name": "hibi-deletion-journal"}}}],
            "ports": [{"protocol": "TCP", "port": 5432}],
        }])
        for key, expected in ((backend_deploy, {"name": "HIBI_DELETION_JOURNAL_MODE", "value": "required"}),
                              (web, {"name": "HIBI_ACCOUNT_DELETION_PORTAL", "value": "preview"})):
            live_container = live[key]["spec"]["template"]["spec"]["containers"][0]
            candidate_container = candidate[key]["spec"]["template"]["spec"]["containers"][0]
            self.assertIn(expected, candidate_container["env"])
            self.assertEqual(live_container["image"], candidate_container["image"])
        self.assertEqual(database_only.keys(), candidate.keys() - {journal})
        self.assertEqual({key for key in database_only if database_only[key] != candidate[key]},
                         {backend_deploy})
        for overlay in (live, database_only):
            pod = overlay[backend_deploy]["spec"]["template"]["spec"]
            container, = pod["containers"]
            self.assertEqual([env for env in container["env"] if env["name"].startswith("HIBI_DELETION_JOURNAL_")],
                             [{"name": "HIBI_DELETION_JOURNAL_MODE", "value": "database-only"}])
            self.assertNotIn("deletion-journal-ca", {volume["name"] for volume in pod["volumes"]})
            self.assertNotIn("deletion-journal-ca", {mount["name"] for mount in container["volumeMounts"]})
            self.assertEqual(next(volume["secret"] for volume in pod["volumes"] if volume["name"] == "deletion-web"),
                             {"secretName": "hibi-deletion-web", "items": [{"key": "client-secret", "path": "client-secret"}]})
        for key in (site, api):
            self.assertEqual(live[key]["spec"]["tls"], candidate[key]["spec"]["tls"])
        web_routes = candidate[site]["spec"]["routes"]
        self.assertEqual(web_routes[0], live[site]["spec"]["routes"][0])
        self.assertIn("Path(`/delete-account`)", web_routes[1]["match"])
        self.assertIn("PathRegexp(`^/assets/delete-account-", web_routes[1]["match"])
        self.assertNotIn("PathPrefix(`/assets/`)", web_routes[1]["match"])
        api_routes = candidate[api]["spec"]["routes"]
        self.assertEqual(api_routes[:2], live[api]["spec"]["routes"][:2])
        self.assertIn("!PathPrefix(`/api/v1/account-deletion/`)", api_routes[2]["match"])
        self.assertTrue(all("Host(`api.hibi.calcifer.tech`)" in r["match"] for r in api_routes))
        self.assertIn("Method(`GET`)", api_routes[3]["match"])
        for path in ("login", "callback", "session"):
            self.assertIn(f"Path(`/api/v1/account-deletion/web/{path}`)", api_routes[3]["match"])
        self.assertIn("Path(`/api/v1/account`) && (Method(`DELETE`) || Method(`OPTIONS`))", api_routes[4]["match"])
        for route in api_routes[3:]:
            self.assertEqual(route["observability"], {"accessLogs": False, "tracing": False})


if __name__ == "__main__":
    unittest.main()
