import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from validate import InvalidBundle, validate_bundle


MODULE = Path(__file__).resolve().parent
SVG = (
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" '
    'fill="none" stroke="currentColor"><path d="M4 18h16V10a8 5 0 0 0-16 0Z"/></svg>'
)


class CatalogValidationTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.bundle = Path(temp.name)
        self.write("products.json", '{"schemaVersion":1,"products":[{"id":"bread"}]}')
        self.write("locales/it.json", '{"bread":{"name":"Pane"}}')
        self.write("locales/en.json", '{"bread":{"name":"Bread"}}')

    def write(self, path, text):
        target = self.bundle / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding="utf-8")

    def run_cli(self, *args):
        return subprocess.run(
            [sys.executable, str(MODULE / "validate.py"), *map(str, args)],
            cwd=self.bundle, capture_output=True, text=True, check=False,
        )

    def assert_invalid(self, path, field):
        with self.assertRaises(InvalidBundle) as failure:
            validate_bundle(self.bundle)
        error = str(failure.exception)
        self.assertIn(path, error)
        self.assertIn(field, error)

    def write_product(self, fields):
        self.write("products.json", f'{{"schemaVersion":1,"products":[{{"id":"bread"{fields}}}]}}')

    def test_default_cli_and_reference_products(self):
        result = self.run_cli()
        self.assertEqual(result.returncode, 0, result.stderr)
        products = json.loads((MODULE / "products.json").read_text(encoding="utf-8"))["products"]
        by_id = {product["id"]: product for product in products}
        references = [by_id["bread"], by_id["wholegrain-bread"]]
        self.assertEqual([product["iconId"] for product in references], ["bread-loaf", "bread-loaf"])
        self.assertEqual(
            [[(q["amount"], q["unit"]) for q in p["quickQuantities"]] for p in references],
            [[(1, "piece"), (2, "piece"), (500, "gram")], [(0.5, "piece")]],
        )
        for locale, names in (("it", ("Pane", "Pane integrale")), ("en", ("Bread", "Wholegrain bread"))):
            data = json.loads((MODULE / f"locales/{locale}.json").read_text(encoding="utf-8"))
            self.assertEqual(tuple(data[p["id"]]["name"] for p in references), names)

    def test_alternate_iconless_bundle_accepts_omitted_optional_fields(self):
        self.assertEqual(
            {p.relative_to(self.bundle).as_posix() for p in self.bundle.rglob("*") if p.is_file()},
            {"products.json", "locales/it.json", "locales/en.json"},
        )
        self.assertFalse((self.bundle / "icons").exists())
        result = self.run_cli(self.bundle)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_allows_empty_lists_and_ignores_non_payload_files(self):
        self.write_product(',"quickQuantities":[]')
        self.write("locales/en.json", '{"bread":{"name":"Bread","aliases":[]}}')
        self.write("locales/fr.json", "not part of v1")
        self.write("README.md", "not part of v1")
        self.write("icons/notes.txt", "not an icon")
        validate_bundle(self.bundle)

    def test_inconsistent_bundle_cli_reports_file_and_record(self):
        self.write_product(',"iconId":"missing"')
        result = self.run_cli(self.bundle)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("products.json:products['bread'].iconId", result.stderr)
        self.assertIn("icons/missing.svg", result.stderr)
        self.assertNotIn("Traceback", result.stderr)

    def test_version_is_integer_one(self):
        for version in ("2", "0", "true", '"1"', "1.0", "1e0", "null"):
            with self.subTest(version=version):
                self.write("products.json", f'{{"schemaVersion":{version},"products":[]}}')
                self.assert_invalid("products.json", "schemaVersion")

    def test_rejects_duplicate_product_ids_and_json_keys(self):
        cases = (
            ("products.json", '{"schemaVersion":1,"products":[{"id":"bread"},{"id":"bread"}]}',
             "products[1].id: duplicate product ID"),
            ("products.json", '{"schemaVersion":1,"products":[],"products":[]}', "duplicate key 'products'"),
            ("products.json", '{"schemaVersion":1,"products":[{"id":"bread","id":"bread"}]}',
             "products[0]: duplicate key 'id'"),
            ("locales/it.json", r'{"bread":{"name":"Pane"},"\u0062read":{"name":"Pane"}}', "duplicate key 'bread'"),
            ("locales/en.json", '{"bread":{"name":"Bread","name":"Loaf"}}', "'bread': duplicate key 'name'"),
        )
        for path, data, field in cases:
            with self.subTest(path=path, field=field):
                original = (self.bundle / path).read_text(encoding="utf-8")
                self.write(path, data)
                self.assert_invalid(path, field)
                self.write(path, original)

    def test_rejects_malformed_json_and_non_utf8(self):
        self.write("products.json", '{"schemaVersion":1,"products":[],}')
        self.assert_invalid("products.json:1:", "Expecting property name")
        (self.bundle / "products.json").write_bytes(b"\xff")
        self.assert_invalid("products.json", "invalid UTF-8 at byte 0")

    def test_rejects_unknown_fields_nulls_and_non_ascii_ids(self):
        for fields, field in (
            (',"iconId":null', ".iconId"), (',"quickQuantities":null', ".quickQuantities"),
            (',"name":"Pane"', "unknown field 'name'"), (',"iconId":"../bread"', ".iconId"),
            (',"iconId":"bread-Loaf"', ".iconId"), (',"iconId":"pané"', ".iconId"),
            (',"quickQuantities":[{"amount":1,"unit":"piece","label":"1 piece"}]', "unknown field 'label'"),
        ):
            with self.subTest(fields=fields):
                self.write_product(fields)
                self.assert_invalid("products.json", field)
        self.write("products.json", '{"schemaVersion":1,"products":[{"id":"a--b"}]}')
        self.assert_invalid("products.json", "products[0].id")

    def test_locales_require_exact_coverage_and_nonblank_text(self):
        for data, field in (
            ('{}', "missing locale entries: bread"),
            ('{"bread":{"name":"Bread"},"other":{"name":"Other"}}', "'other': orphaned locale entry"),
            ('{"bread":{}}', "'bread': missing required field 'name'"),
            (r'{"bread":{"name":"\u00a0\t"}}', "'bread'.name"),
            ('{"bread":{"name":null}}', "'bread'.name"),
            ('{"bread":{"name":"Bread","aliases":null}}', "'bread'.aliases"),
            ('{"bread":{"name":"Bread","aliases":[" "]}}', "'bread'.aliases[0]"),
            (r'{"bread":{"name":"\ud800"}}', "invalid Unicode scalar value"),
            ('{"bread":{"name":"Bread","iconId":"bread"}}', "unknown field 'iconId'"),
        ):
            with self.subTest(data=data):
                self.write("locales/en.json", data)
                self.assert_invalid("locales/en.json", field)

    def test_exact_decimal_bounds_and_supported_units(self):
        self.write_product(',"quickQuantities":[{"amount":999999.999,"unit":"gram"},'
                           '{"amount":0.001,"unit":"gram"},{"amount":0.500,"unit":"piece"}]')
        validate_bundle(self.bundle)
        for amount in ("0", "0.000", "-1", "5e-1", "1E0", "0.5000", "999999.9990000001", "1000000",
                       '"0.5"', "true", "null", "NaN", "Infinity", "-Infinity"):
            with self.subTest(amount=amount):
                self.write_product(f',"quickQuantities":[{{"amount":{amount},"unit":"gram"}}]')
                self.assert_invalid("products.json", "products['bread'].quickQuantities[0].amount")
        self.write_product(',"quickQuantities":[{"amount":1,"unit":"kg"}]')
        self.assert_invalid("products.json", "products['bread'].quickQuantities[0].unit")

    def test_svg_accepts_text_title_finite_viewbox_and_compact_path(self):
        self.write_product(',"iconId":"bread-loaf"')
        self.write("icons/bread-loaf.svg", SVG.replace('0 0 24 24', '-1,-2 2.4e1,24').replace(
            "><path", '><title>Outline &amp; line</title><path').replace('0 0 0-16', '0 00-16'))
        validate_bundle(self.bundle)

    def test_svg_rejects_out_of_dialect_markup_and_geometry(self):
        cases = (
            (SVG.replace(' xmlns="http://www.w3.org/2000/svg"', ""), "SVG namespace"),
            (SVG.replace("0 0 24 24", "0 0 0 24"), "viewBox"),
            (SVG.replace("0 0 24 24", "0 0 1e999 24"), "viewBox"),
            (SVG.replace("0 0 24 24", "0,,0 24 24"), "viewBox"),
            (SVG.replace('fill="none"', 'fill="red"'), ".fill"),
            (SVG.replace('stroke="currentColor"', 'stroke="black"'), ".stroke"),
            (SVG.replace('<path ', '<path fill="none" '), "unknown field 'fill'"),
            (SVG.replace('<path ', '<path href="https://example.invalid/icon.svg" '), "unknown field 'href'"),
            (SVG.replace('<path ', '<path style="stroke:red" '), "unknown field 'style'"),
            (SVG.replace('><path ', ' stroke-width="url(#paint)"><path '), ".stroke-width"),
            (SVG.replace('><path ', ' data-product="bread"><path '), "unknown field 'data-product'"),
            (SVG.replace('</svg>', '<metadata>bread</metadata></svg>'), "only direct path and title"),
            (SVG.replace('</svg>', '<script/></svg>'), "only direct path and title"),
            (SVG.replace('</svg>', '<title><path d="M0 0"/></title></svg>'), "only direct path and title"),
            (SVG.replace('</svg>', '<title>One</title><title>Two</title></svg>'), "at most one"),
            (SVG.replace('M4 18h16V10a8 5 0 0 0-16 0Z', ''), "path data must start"),
            (SVG.replace('M4 18h16V10a8 5 0 0 0-16 0Z', 'M4 18 L0'), "invalid path argument"),
            (SVG.replace('5 0 0 0-16', '5 0 2 0-16'), "arc flags"),
            (SVG.replace('<path d="M4 18h16V10a8 5 0 0 0-16 0Z"/>', ''), "at least one SVG path"),
            ('<!DOCTYPE svg>' + SVG, "DTDs"),
            ('<?xml-stylesheet href="https://example.invalid/example.css"?>' + SVG, "processing instructions"),
            ('<?xml version="1.0" encoding="Shift_JIS"?>' + SVG, "invalid SVG XML"),
            ('<!-- product metadata -->' + SVG, "comments"),
            (SVG + '<svg/>', "invalid SVG XML"),
        )
        # Even unreferenced SVGs are publishable when valid and must be checked.
        for data, field in cases:
            with self.subTest(field=field, data=data):
                self.write("icons/bread-loaf.svg", data)
                self.assert_invalid("icons/bread-loaf.svg", field)

    def test_rejects_invalid_icon_filenames_and_symlink_assets(self):
        self.write("icons/Bread.svg", SVG)
        self.assert_invalid("icons/Bread.svg", "kebab-case")
        (self.bundle / "icons/Bread.svg").unlink()
        self.write("drawing.svg", SVG)
        (self.bundle / "icons/bread.svg").symlink_to(self.bundle / "drawing.svg")
        self.assert_invalid("icons/bread.svg", "expected a regular file")


if __name__ == "__main__":
    unittest.main()
