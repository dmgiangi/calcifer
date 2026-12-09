import json
import unittest
from unittest.mock import patch

from validate import (
    LIMIT,
    PRE_CATALOG_SOURCE,
    InvalidCatalog,
    check_publication,
    read_catalog,
    read_pair,
    read_published,
)


def document(locale, revision=1, text=None, **extra):
    if text is None:
        text = (
            "{name}: {count, plural, one {# item} other {# items}}"
            if locale == "en"
            else "{count, plural, other {# elementi di {name}} one {# elemento di {name}}}"
        )
    return json.dumps(
        {"locale": locale, "schemaVersion": 1, "revision": revision,
         "messages": {"test.summary": text}, **extra},
        ensure_ascii=False,
    ).encode()


def pair(revision=1, **changes):
    return read_pair({locale: document(locale, revision, changes.get(locale)) for locale in ("en", "it")})


class CatalogContractTests(unittest.TestCase):
    def test_pair_accepts_reordered_arguments_and_plural_arms(self):
        result = pair()
        self.assertEqual(result["en"].contracts, {"test.summary": {"name": "plain", "count": "plural"}})
        self.assertEqual(result["it"].contracts, result["en"].contracts)
        self.assertEqual(read_catalog(document("it", text="C'è già l'articolo."), "it").contracts,
                         {"test.summary": {}})

    def test_rejects_mismatched_keys_revisions_and_argument_contracts(self):
        en = document("en")
        for it, error in [
            (document("it", revision=2), "revisions must agree"),
            (document("it", messages={"other.key": "Altro"}), "message keys must agree"),
            (document("it", text="{name}: {count}"), "argument names and types"),
            (document("it", text="{who}: {count, plural, one {#} other {#}}"), "argument names and types"),
        ]:
            with self.subTest(error=error), self.assertRaisesRegex(InvalidCatalog, error):
                read_pair({"en": en, "it": it})

    def test_rejects_bad_templates(self):
        for text in [
            "{{name}}",
            "hello {name",
            "hello }",
            "{0}",
            "{count,number}",
            "{count, plural, one {# item}}",
            "{count, plural, one {# item} one {again} other {# items}}",
            "{count, plural, =0 {None} one {# item} other {# items}}",
            "{count, plural, few {# items} one {# item} other {# items}}",
            "{count, plural, one {} other {# items}}",
            "{count, plural, offset:1 one {# item} other {# items}}",
            "{count, plural, one {{x, plural, one {x} other {y}}} other {# items}}",
            "{count, plural, one {{count}} other {# items}}",
            "'{name}'",
        ]:
            with self.subTest(text=text), self.assertRaises(InvalidCatalog):
                read_catalog(document("en", text=text), "en")

    def test_envelope_and_size_limits(self):
        good = document("en")
        bounded = good.ljust(LIMIT, b" ")
        self.assertEqual(read_catalog(bounded, "en").raw, bounded)
        for bad in [
            bounded + b" ",
            b"\xff" + good,
            good.replace(b'"locale":', b'"locale": "en", "locale":', 1),
            good.replace(b'"test.summary":', b'"test.summary": "duplicate", "test.summary":', 1),
            document("it"),
            document("en", schemaVersion=True),
            document("en", schemaVersion=2),
            document("en", revision=True),
            document("en", revision=2**63),
            document("en", revision=0),
            document("en", messages={}),
            document("en", messages={"test.invalid-key": "Hello"}),
            document("en", text=" "),
            document("en", unexpected="field"),
            good.replace(b'"test.summary":', b'"test.bad": "\\ud800", "test.summary":', 1),
        ]:
            with self.subTest(document=bad[:80]), self.assertRaises(InvalidCatalog):
                read_catalog(bad, "en")


class PublicationTests(unittest.TestCase):
    def test_exact_rebuild_and_higher_revision_wording_rollback(self):
        original = pair()
        changed = "{name} ha {count, plural, one {# articolo} other {# articoli}}"
        edited = pair(2, it=changed)
        check_publication(pair(), original)
        check_publication(edited, original)
        check_publication(pair(3), edited)
        with self.assertRaisesRegex(InvalidCatalog, "changed at published revision"):
            check_publication(pair(it=changed), original)
        with self.assertRaisesRegex(InvalidCatalog, "changed at published revision"):
            whitespace = read_pair({"en": document("en") + b"\n", "it": document("it")})
            check_publication(whitespace, original)
        with self.assertRaisesRegex(InvalidCatalog, "older than"):
            check_publication(original, edited)

    def test_absent_catalogs_allowed_only_for_reviewed_bootstrap(self):
        def pre_catalog_git(*args):
            return b"commit\n" if args[0] == "cat-file" else b""

        with patch("validate.git", side_effect=pre_catalog_git) as git:
            check_publication(pair(), read_published(PRE_CATALOG_SOURCE, bootstrap=True))
            git.assert_any_call("merge-base", "--is-ancestor", PRE_CATALOG_SOURCE, "HEAD")
            with self.assertRaisesRegex(InvalidCatalog, "first publication must use revision 1"):
                check_publication(pair(2), read_published(PRE_CATALOG_SOURCE, bootstrap=True))
            with self.assertRaisesRegex(InvalidCatalog, "does not contain both catalogs"):
                read_published(PRE_CATALOG_SOURCE)
            with self.assertRaisesRegex(InvalidCatalog, "reviewed pre-catalog source"):
                read_published("a" * 40, bootstrap=True)
        with self.assertRaisesRegex(InvalidCatalog, "full lowercase Git commit ID"):
            read_published("master")


if __name__ == "__main__":
    unittest.main()
