#!/usr/bin/env python3
"""Validate Hibi's canonical Android catalog pair, optionally against published Git source."""

import argparse
from dataclasses import dataclass
import json
from pathlib import Path
import re
import subprocess

LOCALES = ("en", "it")
LIMIT = 65_536
MAX_REVISION = 2**63 - 1
DIRECTORY = Path(__file__).resolve().parent
GIT_DIRECTORY = "app/hibi/localization"
# Verified last backend publication before catalogs (see backend/OPERATIONS.md).
PRE_CATALOG_SOURCE = "ba4eb0ff98af98e4cbd8bd7555a1e40905951ad8"
KEY = re.compile(r"[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)+")
ARGUMENT = re.compile(r"[A-Za-z][A-Za-z0-9_]*")


class InvalidCatalog(ValueError):
    pass


class Pattern:
    def __init__(self, text):
        self.text = text
        self.index = 0
        self.arguments = {}

    def contract(self):
        self.message(in_plural=False)
        return self.arguments

    def message(self, in_plural):
        while (ch := self.peek()) is not None:
            if ch == "{":
                self.index += 1
                self.argument(in_plural)
                continue
            if ch == "}":
                if in_plural:
                    return
                raise InvalidCatalog("unmatched closing brace")
            if ch == "'":
                following = self.text[self.index + 1 : self.index + 2]
                if following and following in ("'{}#" if in_plural else "'{}"):
                    raise InvalidCatalog("ICU apostrophe quoting is not supported")
            self.index += 1
        if in_plural:
            raise InvalidCatalog("unclosed plural branch")

    def argument(self, in_plural):
        name = self.identifier()
        if self.consume("}"):
            kind = "plain"
        else:
            if in_plural or not self.consume(",") or self.identifier() != "plural" or not self.consume(","):
                raise InvalidCatalog("expected a plain argument or a single-level cardinal plural")
            kind = "plural"
            selectors = set()
            while not self.consume("}"):
                selector = self.identifier()
                if selector not in {"one", "other"} or selector in selectors:
                    raise InvalidCatalog("plural selectors must be unique 'one' and 'other'")
                selectors.add(selector)
                if not self.consume("{"):
                    raise InvalidCatalog("plural branch requires a message in braces")
                start = self.index
                self.message(in_plural=True)
                if not self.text[start : self.index].strip():
                    raise InvalidCatalog("plural branch must not be empty")
                # message() returns positioned at the end of this branch.
                self.index += 1
            if selectors != {"one", "other"}:
                raise InvalidCatalog("plural requires both 'one' and 'other'")
        if self.arguments.setdefault(name, kind) != kind:
            raise InvalidCatalog(f"argument {name!r} is used as both plain and plural")

    def peek(self):
        return self.text[self.index] if self.index < len(self.text) else None

    def space(self):
        while (ch := self.peek()) is not None and ch in " \t\r\n":
            self.index += 1

    def consume(self, token):
        self.space()
        if self.peek() != token:
            return False
        self.index += 1
        return True

    def identifier(self):
        self.space()
        match = ARGUMENT.match(self.text, self.index)
        if match is None:
            raise InvalidCatalog("expected a named ICU identifier")
        self.index = match.end()
        return match[0]


def unique_fields(pairs):
    fields = {}
    for key, value in pairs:
        if key in fields:
            raise InvalidCatalog(f"duplicate JSON field {key!r}")
        fields[key] = value
    return fields


@dataclass(frozen=True)
class Catalog:
    raw: bytes
    revision: int
    contracts: dict


def read_catalog(raw, locale):
    if not 0 < len(raw) <= LIMIT:
        raise InvalidCatalog(f"{locale}: catalog must be 1 to {LIMIT} bytes")
    try:
        document = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_fields)
    except (ValueError, RecursionError) as error:
        raise InvalidCatalog(f"{locale}: invalid UTF-8 JSON: {error}") from error
    if not isinstance(document, dict) or document.keys() != {"locale", "schemaVersion", "revision", "messages"}:
        raise InvalidCatalog(f"{locale}: expected exactly locale, schemaVersion, revision and messages")
    if document["locale"] != locale:
        raise InvalidCatalog(f"{locale}: locale does not match the file")
    if type(document["schemaVersion"]) is not int or document["schemaVersion"] != 1:
        raise InvalidCatalog(f"{locale}: unsupported schemaVersion")
    revision = document["revision"]
    if type(revision) is not int or not 1 <= revision <= MAX_REVISION:
        raise InvalidCatalog(f"{locale}: revision must be a positive signed 64-bit integer")
    messages = document["messages"]
    if not isinstance(messages, dict) or not messages:
        raise InvalidCatalog(f"{locale}: messages must be a nonempty object")
    contracts = {}
    for key, text in messages.items():
        if not KEY.fullmatch(key):
            raise InvalidCatalog(f"{locale}: invalid message key {key!r}")
        if not isinstance(text, str) or not text.strip():
            raise InvalidCatalog(f"{locale}:{key}: expected nonblank text")
        if any(0xD800 <= ord(ch) <= 0xDFFF or ch == "\x00" for ch in text):
            raise InvalidCatalog(f"{locale}:{key}: text must contain valid Unicode without NUL")
        try:
            contracts[key] = Pattern(text).contract()
        except InvalidCatalog as error:
            raise InvalidCatalog(f"{locale}:{key}: {error}") from error
    return Catalog(raw, revision, contracts)


def read_pair(documents):
    en, it = (read_catalog(documents[locale], locale) for locale in LOCALES)
    if en.revision != it.revision:
        raise InvalidCatalog("en and it revisions must agree")
    if en.contracts.keys() != it.contracts.keys():
        raise InvalidCatalog("en and it message keys must agree")
    for key, contract in en.contracts.items():
        if contract != it.contracts[key]:
            raise InvalidCatalog(f"{key}: en and it argument names and types must agree")
    return {"en": en, "it": it}


def check_publication(current, previous):
    revision = current["en"].revision
    if previous is None:
        if revision != 1:
            raise InvalidCatalog("first publication must use revision 1")
        return
    published_revision = previous["en"].revision
    if revision < published_revision:
        raise InvalidCatalog(f"revision {revision} is older than published revision {published_revision}")
    if revision == published_revision and any(current[locale].raw != previous[locale].raw for locale in LOCALES):
        raise InvalidCatalog(f"catalog bytes changed at published revision {revision}; bump both revisions")


def git(*args):
    try:
        return subprocess.run(["git", *args], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout
    except subprocess.CalledProcessError as error:
        raise InvalidCatalog(f"Git {args[0]} could not verify published catalog source") from error


def read_published(source, *, bootstrap=False):
    if not re.fullmatch(r"[0-9a-f]{40}", source):
        raise InvalidCatalog("published source must be a full lowercase Git commit ID")
    if git("cat-file", "-t", source) != b"commit\n":
        raise InvalidCatalog("published source is not a commit")
    git("merge-base", "--is-ancestor", source, "HEAD")
    documents = {}
    for locale in LOCALES:
        path = f"{GIT_DIRECTORY}/{locale}.json"
        entry = git("ls-tree", "--full-tree", source, "--", path)
        if not entry:
            continue
        if not entry.startswith(b"100644 blob "):
            raise InvalidCatalog(f"published {locale} catalog must be a regular file")
        ref = f"{source}:{path}"
        if int(git("cat-file", "-s", ref)) > LIMIT:
            raise InvalidCatalog(f"published {locale} catalog exceeds {LIMIT} bytes")
        documents[locale] = git("cat-file", "blob", ref)
    if bootstrap:
        if source != PRE_CATALOG_SOURCE or documents:
            raise InvalidCatalog("reviewed pre-catalog source was expected for first publication")
        return None
    if documents.keys() != set(LOCALES):
        raise InvalidCatalog("published source does not contain both catalogs")
    return read_pair(documents)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    comparison = parser.add_mutually_exclusive_group()
    comparison.add_argument("--published-source", help="compare with the full source Git commit recorded by the release workflow")
    comparison.add_argument("--first-publication", action="store_true", help="compare with the reviewed pre-catalog release; not valid after revision 1 is published")
    args = parser.parse_args()
    try:
        documents = {}
        for locale in LOCALES:
            with (DIRECTORY / f"{locale}.json").open("rb") as document:
                documents[locale] = document.read(LIMIT + 1)
        current = read_pair(documents)
        revision = current["en"].revision
        baseline = ""
        if args.first_publication:
            check_publication(current, read_published(PRE_CATALOG_SOURCE, bootstrap=True))
            baseline = f"; first publication after reviewed pre-catalog source {PRE_CATALOG_SOURCE}"
        elif args.published_source is not None:
            previous = read_published(args.published_source)
            check_publication(current, previous)
            baseline = f"; published revision {previous['en'].revision}"
    except (InvalidCatalog, OSError) as error:
        parser.exit(1, f"Catalog validation failed: {error}\n")
    print(f"Validated en and it catalog revision {revision}{baseline}.")


if __name__ == "__main__":
    main()
