import subprocess
import unittest
from pathlib import Path

import yaml


ROOT = Path(__file__).resolve().parents[1]
APPS = ROOT / "clusters/apps"
HOST = "dashboard.calcifer.tech"
ISSUER = "https://auth.calcifer.tech"
CALLBACK = f"https://{HOST}/api/auth/callback/homepage-oidc"


def render(path):
    rendered = subprocess.run(
        ["kubectl", "kustomize", str(path)], capture_output=True, text=True, timeout=20
    )
    if rendered.returncode:
        raise AssertionError(f"Could not render {path.relative_to(ROOT)}")
    try:
        return [obj for obj in yaml.safe_load_all(rendered.stdout) if obj]
    except yaml.YAMLError:
        raise AssertionError(f"Invalid rendered YAML from {path.relative_to(ROOT)}") from None


def resource(resources, kind, name):
    (match,) = (
        obj for obj in resources if obj["kind"] == kind and obj["metadata"]["name"] == name
    )
    return match


def identity_catalog(resources):
    (config,) = (
        obj for obj in resources if obj["kind"] == "ConfigMap"
        and obj["metadata"]["name"].startswith("authorization-server-clients-")
    )
    return yaml.safe_load(config["data"]["clients.yaml"])["identity"]


class HomepageHostnameTest(unittest.TestCase):
    def test_dashboard_hosts_tls_and_login_agree_in_both_overlays(self):
        for cluster in ("cloud", "home"):
            with self.subTest(cluster=cluster):
                dashboard = render(APPS / f"homepage/overlays/{cluster}-web")
                route = resource(dashboard, "IngressRoute", "homepage")["spec"]
                cert = resource(dashboard, "Certificate", "homepage")["spec"]
                (rule,) = route["routes"]
                self.assertEqual(rule["match"], f"Host(`{HOST}`)")
                self.assertEqual(rule["services"], [{"name": "homepage", "port": 3000}])
                self.assertEqual(route["entryPoints"], ["websecure"])
                self.assertEqual(route["tls"]["secretName"], cert["secretName"])
                self.assertEqual(cert["dnsNames"], [HOST])

                deployment = resource(dashboard, "Deployment", "homepage")
                (container,) = deployment["spec"]["template"]["spec"]["containers"]
                config = {env["name"]: env.get("value") for env in container["env"]}
                self.assertEqual(config["HOMEPAGE_ALLOWED_HOSTS"].split(","),
                                 ["$(MY_POD_IP):3000", HOST, f"{HOST}:443"])
                self.assertEqual(config["HOMEPAGE_EXTERNAL_URL"], f"https://{HOST}")
                self.assertEqual(config["HOMEPAGE_AUTH_ENABLED"], "true")
                self.assertEqual(config["HOMEPAGE_OIDC_ISSUER"], ISSUER)

                issuer = render(APPS / f"authorization-server/overlays/{cluster}")
                clients = identity_catalog(issuer)["clients"]
                self.assertEqual(config["HOMEPAGE_OIDC_CLIENT_ID"], clients["homepage"]["id"])
                self.assertEqual(clients["homepage"]["redirect-uris"], [CALLBACK])
                self.assertTrue(clients["homepage"]["require-proof-key"])

    def test_cloud_retires_only_the_hibi_browser_client(self):
        cloud = identity_catalog(render(APPS / "authorization-server/overlays/cloud"))
        home = identity_catalog(render(APPS / "authorization-server/overlays/home"))
        self.assertIn("hibi-android", home["clients"])
        del home["clients"]["hibi-android"]
        self.assertTrue(cloud == home, "Issuer catalogs must differ only by the retired Cloud Hibi client")


if __name__ == "__main__":
    unittest.main()
