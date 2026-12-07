"""Refresh the public-only Hibi trust snapshot; never print endpoint bodies or keys."""

import base64
import json
import os
import re
import sys
import tempfile
from pathlib import Path
from urllib.error import URLError
from urllib.request import HTTPRedirectHandler, build_opener

ISSUER = "https://auth.calcifer.tech"
JWKS = ISSUER + "/oauth2/jwks"
PUBLIC_FIELDS = {"kty", "alg", "use", "kid", "n", "e"}
LIMIT = 65_536


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def unique_object(pairs):
    out = dict(pairs)
    if len(out) != len(pairs):
        raise ValueError("duplicate JSON fields")
    return out


def fetch_json(url):
    with build_opener(NoRedirect()).open(url, timeout=10) as response:
        raw = response.read(LIMIT + 1)
    if len(raw) > LIMIT:
        raise ValueError("oversize JSON")
    return json.loads(raw, object_pairs_hook=unique_object)


def signing_keys(jwks):
    if not isinstance(jwks, dict) or set(jwks) != {"keys"} or not isinstance(jwks["keys"], list) or not jwks["keys"]:
        raise ValueError("unexpected JWKS structure")
    kids = set()
    for key in jwks["keys"]:
        if not isinstance(key, dict) or set(key) != PUBLIC_FIELDS or not all(isinstance(v, str) for v in key.values()):
            raise ValueError("unexpected JWK fields")
        if (key["kty"], key["alg"], key["use"], key["e"]) != ("RSA", "RS256", "sig", "AQAB"):
            raise ValueError("unexpected JWK algorithm, use or exponent")
        kid, n = key["kid"], key["n"]
        if not re.fullmatch(r"[A-Za-z0-9._-]{1,128}", kid) or kid in kids or not re.fullmatch(r"[A-Za-z0-9_-]{342,683}", n):
            raise ValueError("unexpected JWK identifier or modulus")
        kids.add(kid)
        raw = base64.urlsafe_b64decode(n + "=" * (-len(n) % 4))
        modulus = int.from_bytes(raw, "big")
        if (raw[0] == 0 or not 2048 <= modulus.bit_length() <= 4096 or modulus % 2 != 1
                or base64.urlsafe_b64encode(raw).decode().rstrip("=") != n):
            raise ValueError("invalid RSA modulus")
    return {"keys": sorted(jwks["keys"], key=lambda key: key["kid"])}


def main():
    discovery = fetch_json(ISSUER + "/.well-known/openid-configuration")
    if not isinstance(discovery, dict) or discovery.get("issuer") != ISSUER or discovery.get("jwks_uri") != JWKS:
        raise ValueError("issuer metadata mismatch")
    snapshot = signing_keys(fetch_json(JWKS))
    target = Path(__file__).resolve().with_name("jwks.json")
    with tempfile.TemporaryDirectory(dir=target.parent) as scratch:
        candidate = Path(scratch) / target.name
        candidate.write_text(json.dumps(snapshot, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        os.replace(candidate, target)
    print(f"Verified canonical HTTPS JWKS and saved {len(snapshot['keys'])} public RSA signing key(s).")


if __name__ == "__main__":
    try:
        main()
    except (OSError, URLError, ValueError):
        sys.exit("Hibi JWKS refresh failed (HTTPS, issuer metadata, or public key validation); not updated.")
