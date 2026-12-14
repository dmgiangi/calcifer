import subprocess
import unittest
from pathlib import Path

import yaml


ROOT = Path(__file__).resolve().parents[1]
APPS = ROOT / "clusters/apps"
HOST = "dashboard.calcifer.tech"
APEX = "calcifer.tech"
ISSUER = "https://auth.calcifer.tech"
CALLBACK_PATH = "/api/auth/callback/homepage-oidc"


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


class HomepageHostnameTest(unittest.TestCase):
    def test_dashboard_hosts_tls_and_login_agree_in_both_overlays(self):
        transition_phases = set()
        for cluster in ("cloud", "home"):
            with self.subTest(cluster=cluster):
                dashboard = render(APPS / f"homepage/overlays/{cluster}-web")
                route = resource(dashboard, "IngressRoute", "homepage")["spec"]
                cert = resource(dashboard, "Certificate", "homepage")["spec"]
                (rule,) = route["routes"]
                canonical = f"Host(`{HOST}`)"
                transition = f"{canonical} || Host(`{APEX}`)"
                self.assertIn(rule["match"], (canonical, transition))
                is_transition = rule["match"] == transition
                transition_phases.add(is_transition)
                hosts = [APEX, HOST] if is_transition else [HOST]
                self.assertEqual(rule["services"], [{"name": "homepage", "port": 3000}])
                self.assertEqual(route["entryPoints"], ["websecure"])
                self.assertEqual(route["tls"]["secretName"], cert["secretName"])
                self.assertEqual(cert["dnsNames"], hosts)

                deployment = resource(dashboard, "Deployment", "homepage")
                (container,) = deployment["spec"]["template"]["spec"]["containers"]
                config = {env["name"]: env.get("value") for env in container["env"]}
                allowed_hosts = [f"{host}{port}" for host in hosts for port in ("", ":443")]
                self.assertEqual(config["HOMEPAGE_ALLOWED_HOSTS"].split(","),
                                 ["$(MY_POD_IP):3000", *allowed_hosts])
                self.assertEqual(config["HOMEPAGE_EXTERNAL_URL"], f"https://{HOST}")
                self.assertEqual(config["HOMEPAGE_AUTH_ENABLED"], "true")
                self.assertEqual(config["HOMEPAGE_OIDC_ISSUER"], ISSUER)

                issuer = render(APPS / f"authorization-server/overlays/{cluster}")
                (client_config,) = (
                    obj for obj in issuer if obj["kind"] == "ConfigMap"
                    and obj["metadata"]["name"].startswith("authorization-server-clients-")
                )
                clients = yaml.safe_load(client_config["data"]["clients.yaml"])["identity"]["clients"]
                self.assertEqual(config["HOMEPAGE_OIDC_CLIENT_ID"], clients["homepage"]["id"])
                self.assertEqual(clients["homepage"]["redirect-uris"],
                                 [f"https://{host}{CALLBACK_PATH}" for host in hosts])
                self.assertTrue(clients["homepage"]["require-proof-key"])
        self.assertEqual(len(transition_phases), 1, "Cloud and Home should have matching dashboard routes")


if __name__ == "__main__":
    unittest.main()
