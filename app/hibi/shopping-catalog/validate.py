#!/usr/bin/env python3
"""Validate a Hibi shopping catalog without application tooling or network access."""

import argparse
import json
import math
import re
import stat
import sys
from dataclasses import dataclass
from decimal import Decimal
from pathlib import Path
from xml.parsers import expat


ID = re.compile(r"[a-z][a-z0-9]*(?:-[a-z0-9]+)*")
AMOUNT = re.compile(r"[0-9]{1,6}(?:\.[0-9]{1,3})?")
SVG_NS = "http://www.w3.org/2000/svg"
XML_SPACE = " \t\r\n"
SVG_NUMBER = r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?"
NUMBER = re.compile(SVG_NUMBER)
VIEWBOX_SEPARATOR = r"(?:[ \t\r\n]*,[ \t\r\n]*|[ \t\r\n]+)"
VIEWBOX = re.compile(VIEWBOX_SEPARATOR.join([f"({SVG_NUMBER})"] * 4))
STROKE_WIDTH = re.compile(f"({SVG_NUMBER})(?:%|em|ex|px|in|cm|mm|pt|pc)?")
PATH_ARITY = {"M": 2, "L": 2, "H": 1, "V": 1, "C": 6, "S": 4, "Q": 4, "T": 2, "A": 7, "Z": 0}
PATH_COMMANDS = set(PATH_ARITY) | {command.lower() for command in PATH_ARITY}


class InvalidBundle(ValueError):
    pass


@dataclass(frozen=True)
class JsonNumber:
    spelling: str


@dataclass(frozen=True)
class JsonObject:
    pairs: list


def require(condition, location, message):
    if not condition:
        raise InvalidBundle(f"{location}: {message}")


def read_payload(path):
    # Don't follow symlinks or read special files as catalog assets.
    require(stat.S_ISREG(path.lstat().st_mode), path, "expected a regular file")
    return path.read_bytes()


def read_json(path):
    try:
        # Preserve number spellings and object pairs until their field location is known.
        # Non-JSON constants (NaN, Infinity) have no valid spelling in any v1 field.
        return json.loads(
            read_payload(path).decode("utf-8"),
            parse_int=JsonNumber,
            parse_float=JsonNumber,
            parse_constant=JsonNumber,
            object_pairs_hook=JsonObject,
        )
    except UnicodeDecodeError as exc:
        raise InvalidBundle(f"{path}: invalid UTF-8 at byte {exc.start}") from exc
    except json.JSONDecodeError as exc:
        raise InvalidBundle(f"{path}:{exc.lineno}:{exc.colno}: {exc.msg}") from exc
    except RecursionError as exc:
        raise InvalidBundle(f"{path}: JSON nesting is too deep") from exc


def check_keys(data, location, required, optional):
    for key in sorted(required - data.keys()):
        raise InvalidBundle(f"{location}: missing required field {key!r}")
    for key in sorted(data.keys() - required - optional):
        raise InvalidBundle(f"{location}: unknown field {key!r}")


def json_object(value, location, required=None, optional=frozenset()):
    require(isinstance(value, JsonObject), location, "expected an object")
    result = {}
    for key, item in value.pairs:
        require(key not in result, location, f"duplicate key {key!r}")
        result[key] = item
    if required is not None:
        check_keys(result, location, required, optional)
    return result


def check_id(value, location):
    require(isinstance(value, str) and ID.fullmatch(value), location, "expected a lowercase ASCII kebab-case ID")


def check_text(value, location):
    require(isinstance(value, str) and value.strip(), location, "expected a nonblank string")
    require(not re.search(r"[\ud800-\udfff]", value), location, "invalid Unicode scalar value")


def check_presets(presets, location):
    require(isinstance(presets, list), location, "expected an array")
    for index, value in enumerate(presets):
        field = f"{location}[{index}]"
        preset = json_object(value, field, {"amount", "unit"})
        amount = preset["amount"]
        require(
            isinstance(amount, JsonNumber) and AMOUNT.fullmatch(amount.spelling)
            and Decimal("0") < Decimal(amount.spelling) <= Decimal("999999.999"),
            f"{field}.amount",
            "expected a positive number up to 999999.999, with at most three decimals and no exponent",
        )
        require(preset["unit"] in ("piece", "gram"), f"{field}.unit", "expected 'piece' or 'gram'")


def check_products(path):
    data = json_object(read_json(path), path, {"schemaVersion", "products"})
    require(data["schemaVersion"] == JsonNumber("1"), f"{path}:schemaVersion", "expected schema version 1")
    require(isinstance(data["products"], list), f"{path}:products", "expected an array")
    ids = set()
    references = {}
    for index, value in enumerate(data["products"]):
        record = f"{path}:products[{index}]"
        product = json_object(value, record, {"id"}, {"iconId", "quickQuantities"})
        product_id = product["id"]
        check_id(product_id, f"{record}.id")
        require(product_id not in ids, f"{record}.id", f"duplicate product ID {product_id!r}")
        ids.add(product_id)
        record = f"{path}:products[{product_id!r}]"
        if "iconId" in product:
            check_id(product["iconId"], f"{record}.iconId")
            references[product_id] = product["iconId"]
        check_presets(product.get("quickQuantities", []), f"{record}.quickQuantities")
    return ids, references


def check_locale(path, ids):
    data = json_object(read_json(path), path)
    for product_id, value in data.items():
        record = f"{path}:{product_id!r}"
        require(product_id in ids, record, "orphaned locale entry")
        entry = json_object(value, record, {"name"}, {"aliases"})
        check_text(entry["name"], f"{record}.name")
        aliases = entry.get("aliases", [])
        require(isinstance(aliases, list), f"{record}.aliases", "expected an array")
        for index, alias in enumerate(aliases):
            check_text(alias, f"{record}.aliases[{index}]")
    missing = sorted(ids - data.keys())
    require(not missing, path, f"missing locale entries: {', '.join(missing)}")


def skip_space(text, offset):
    while offset < len(text) and text[offset] in XML_SPACE:
        offset += 1
    return offset


def check_path_data(text, location):
    """Check SVG path commands and finite arguments without rendering the path."""
    offset = skip_space(text, 0)
    require(text[offset:offset + 1] in ("M", "m"), location, "path data must start with M or m")
    command = None
    while offset < len(text):
        explicit = text[offset] in PATH_COMMANDS
        if explicit:
            command = text[offset].upper()
            offset = skip_space(text, offset + 1)
        if command == "Z" and explicit:
            continue
        require(command != "Z", location, "expected a command after closepath")
        # An omitted command repeats the previous argument group. The arguments
        # for lineto after moveto have the same arity as the initial move.
        for argument in range(PATH_ARITY[command]):
            offset = skip_space(text, offset)
            if (not explicit or argument) and text[offset:offset + 1] == ",":
                offset = skip_space(text, offset + 1)
            if command == "A" and argument in (3, 4):
                require(text[offset:offset + 1] in ("0", "1"), location, "arc flags must be 0 or 1")
                offset += 1
            else:
                number = NUMBER.match(text, offset)
                require(number and math.isfinite(float(number[0])), location, "invalid path argument")
                offset = number.end()
        offset = skip_space(text, offset)


def check_svg_root(attributes, location):
    check_keys(
        attributes, location, {"viewBox", "fill", "stroke"},
        {"stroke-width", "stroke-linecap", "stroke-linejoin"},
    )
    require(attributes["fill"] == "none", f"{location}.fill", "expected 'none'")
    require(attributes["stroke"] == "currentColor", f"{location}.stroke", "expected 'currentColor'")
    viewbox = VIEWBOX.fullmatch(attributes["viewBox"].strip(XML_SPACE))
    coords = tuple(map(float, viewbox.groups())) if viewbox else ()
    require(
        coords and all(map(math.isfinite, coords)) and coords[2] > 0 and coords[3] > 0,
        f"{location}.viewBox", "expected four finite numbers with positive width and height",
    )
    if "stroke-width" in attributes:
        match = STROKE_WIDTH.fullmatch(attributes["stroke-width"].strip(XML_SPACE))
        width = float(match[1]) if match else -1
        require(math.isfinite(width) and width >= 0, f"{location}.stroke-width", "expected a nonnegative SVG length")
    if "stroke-linecap" in attributes:
        require(attributes["stroke-linecap"] in ("butt", "round", "square"),
                f"{location}.stroke-linecap", "invalid SVG linecap")
    if "stroke-linejoin" in attributes:
        require(attributes["stroke-linejoin"] in ("miter", "round", "bevel", "miter-clip", "arcs"),
                f"{location}.stroke-linejoin", "invalid SVG linejoin")


def check_svg(path):
    # Expat exposes declarations and processing instructions so they cannot be
    # silently dropped by a tree parser. Abort on the DOCTYPE before its subset.
    parser = expat.ParserCreate(namespace_separator=" ")
    stack = []
    paths = 0
    title_seen = False

    def start(tag, attributes):
        nonlocal paths, title_seen
        namespace, _, name = tag.rpartition(" ")
        location = f"{path}:{name} (line {parser.CurrentLineNumber})"
        require(namespace == SVG_NS, location, "expected the SVG namespace")
        if not stack:
            require(name == "svg", location, "expected an svg root")
            check_svg_root(attributes, location)
        else:
            require(len(stack) == 1 and name in ("path", "title"), location, "only direct path and title children are allowed")
            if name == "path":
                check_keys(attributes, location, {"d"}, set())
                check_path_data(attributes["d"], f"{location}.d")
                paths += 1
            else:
                require(not title_seen and not attributes, location, "expected at most one text-only title without attributes")
                title_seen = True
        stack.append(name)

    def text(data):
        if stack and stack[-1] != "title":
            require(not data.strip(XML_SPACE), f"{path}:{stack[-1]}", "unexpected text outside title")

    def reject(kind):
        def handler(*_args):
            raise InvalidBundle(f"{path}:{parser.CurrentLineNumber}: {kind} are not allowed")
        return handler

    def namespace(_prefix, uri):
        require(uri == SVG_NS, f"{path}:{parser.CurrentLineNumber}", "unsupported namespace declaration")

    parser.StartElementHandler = start
    parser.EndElementHandler = lambda _tag: stack.pop()
    parser.CharacterDataHandler = text
    parser.StartDoctypeDeclHandler = reject("DTDs")
    parser.ProcessingInstructionHandler = reject("processing instructions")
    parser.CommentHandler = reject("comments")
    parser.StartNamespaceDeclHandler = namespace
    try:
        parser.Parse(read_payload(path), True)
    except InvalidBundle:
        raise
    except (expat.ExpatError, LookupError, ValueError) as exc:
        raise InvalidBundle(f"{path}: invalid SVG XML: {exc}") from exc
    require(paths, path, "expected at least one SVG path")


def check_icons(directory):
    try:
        mode = directory.lstat().st_mode
    except FileNotFoundError:
        return set()
    require(stat.S_ISDIR(mode), directory, "expected a directory")
    ids = set()
    for path in sorted(directory.iterdir()):
        if path.name.endswith(".svg"):
            icon_id = path.name[:-4]
            check_id(icon_id, path)
            check_svg(path)
            ids.add(icon_id)
    return ids


def validate_bundle(bundle):
    products = bundle / "products.json"
    ids, references = check_products(products)
    locales = bundle / "locales"
    require(stat.S_ISDIR(locales.lstat().st_mode), locales, "expected a directory")
    for locale in ("it", "en"):
        check_locale(locales / f"{locale}.json", ids)
    icons = check_icons(bundle / "icons")
    for product_id, icon_id in references.items():
        require(icon_id in icons, f"{products}:products[{product_id!r}].iconId", f"missing icons/{icon_id}.svg")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle_directory", nargs="?", type=Path, default=Path(__file__).resolve().parent)
    bundle = parser.parse_args().bundle_directory
    try:
        validate_bundle(bundle)
    except (InvalidBundle, OSError) as exc:
        print(exc, file=sys.stderr)
        return 1
    print(f"Valid Hibi shopping catalog: {bundle}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
