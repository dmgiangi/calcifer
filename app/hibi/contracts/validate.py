#!/usr/bin/env python3
"""Validate the bounded OpenAPI profile used by the Shopping tests (stdlib only)."""

import argparse
import hashlib
import json
import re
import sys
from decimal import Decimal
from pathlib import Path
from urllib.parse import parse_qsl

ROOT = Path(__file__).resolve().parent
JSON = "application/json"
SVG = "image/svg+xml"
SLOT = re.compile(r"\{([a-zA-Z_][a-zA-Z_0-9]*)\}")
UUID = re.compile(r"[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}", re.IGNORECASE)
TYPES = {"object": dict, "array": list, "string": str, "null": type(None)}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def unique_object(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "duplicate JSON key")
    return result


def read_json(text):
    def invalid_constant(_):
        raise ValueError("invalid JSON constant")

    return json.loads(text, object_pairs_hook=unique_object, parse_constant=invalid_constant, parse_float=Decimal)


class Contract:
    def __init__(self, document):
        self.document = document
        require(document["openapi"] == "3.1.0" and document["info"]["title"] and document["info"]["version"],
                "expected an OpenAPI 3.1 document with title and version")
        self.keys(document, {"openapi", "info", "security", "paths", "components", "x-catalog-examples"}, "document")
        components = document["components"]
        self.keys(components, {"securitySchemes", "schemas", "parameters", "headers", "responses"}, "components")
        schemes = components["securitySchemes"]
        require(document["security"] == [{"bearerAuth": []}] and schemes["bearerAuth"]["type"] == "http"
                and schemes["bearerAuth"]["scheme"] == "bearer", "expected global HTTP bearer authentication")
        for schema in components["schemas"].values():
            self.check_schema(schema)
        for parameter in components["parameters"].values():
            self.check_parameter(parameter, {"path"})
        for header in components.get("headers", {}).values():
            self.check_header(header)
        for response in components["responses"].values():
            self.check_response(response)

        self.operations = {}
        require(document["paths"], "no paths declared")
        for path, path_item in document["paths"].items():
            self.keys(path_item, {"parameters", "get", "post", "put", "delete"}, path)
            require(path.startswith("/") and not re.search(r"[{}?#\s]", SLOT.sub("", path)), f"invalid path {path}")
            parameters = [self.check_parameter(p, {"path"}) for p in path_item["parameters"]]
            names = [p["name"] for p in parameters]
            require(sorted(names) == sorted(SLOT.findall(path)) and len(set(names)) == len(names),
                    f"{path}: path parameters do not match template")
            for method, operation in path_item.items():
                if method == "parameters":
                    continue
                location = f"{method.upper()} {path}"
                self.keys(operation, {"operationId", "summary", "description", "requestBody", "responses", "security", "parameters"}, location)
                if "security" in operation:
                    require(method == "get" and operation["security"] == [], f"{location}: only public GET overrides are supported")
                extra = [self.check_parameter(p, {"query", "header"}) for p in operation.get("parameters", [])]
                param_keys = [(p["in"], p["name"].lower() if p["in"] == "header" else p["name"]) for p in extra]
                require(len(param_keys) == len(set(param_keys)), f"{location}: duplicate parameters")
                op_id = operation["operationId"]
                require(isinstance(op_id, str) and op_id and op_id not in self.operations, f"{location}: duplicate or invalid operationId")
                self.operations[op_id] = (path, parameters + extra, operation)
                if "requestBody" in operation:
                    body = operation["requestBody"]
                    self.keys(body, {"required", "content", "description"}, location)
                    require(body["required"] is True and self.check_content(body, {JSON}) == {JSON}, f"{location}: expected required JSON request")
                responses = operation["responses"]
                require(any(status.startswith("2") for status in responses), f"{location}: no success response")
                for status, response in responses.items():
                    require(re.fullmatch(r"[1-5][0-9]{2}", status), f"{location}: invalid status")
                    media = self.check_response(response)
                    require((status in {"204", "304"}) == (not media), f"{location} {status}: only 204 and 304 are bodyless")

    @staticmethod
    def keys(value, allowed, location):
        require(isinstance(value, dict) and value.keys() <= allowed, f"{location}: unsupported structure or keyword")

    def resolve(self, node, category):
        if "$ref" not in node:
            return node
        prefix = f"#/components/{category}/"
        ref = node["$ref"]
        require(node.keys() == {"$ref"} and ref.startswith(prefix) and "/" not in ref[len(prefix):],
                f"only direct local {category} references without siblings are supported")
        target = self.document["components"][category][ref[len(prefix):]]
        require("$ref" not in target, "references to another reference are not supported")
        return target

    def check_schema(self, node):
        schema = self.resolve(node, "schemas")
        types = schema["type"] if isinstance(schema["type"], list) else [schema["type"]]
        require(types and len(set(types)) == len(types) and set(types) <= TYPES.keys() | {"integer"}, "unsupported schema type")
        keys = {"type", "description", "const", "enum"}
        if "object" in types:
            keys |= {"properties", "required", "additionalProperties"}
            properties = schema["properties"]
            required = schema.get("required", [])
            require(isinstance(required, list) and len(set(required)) == len(required) and set(required) <= properties.keys(),
                    "required fields must name declared properties")
            require(type(schema.get("additionalProperties", True)) is bool, "expected boolean additionalProperties")
            for child in properties.values():
                self.check_schema(child)
            if {"if", "then", "else"} & schema.keys():
                keys |= {"if", "then", "else"}
                # This profile supports one required discriminator and one conditionally present field.
                condition = schema["if"]
                self.keys(condition, {"properties"}, "if")
                require(len(condition["properties"]) == 1, "expected one discriminator")
                field, test = next(iter(condition["properties"].items()))
                self.keys(test, {"const"}, "discriminator")
                require(field in required, "discriminator must be required")
                self.value(properties[field], test["const"], "discriminator")
                self.keys(schema["then"], {"required"}, "then")
                present = schema["then"]["required"]
                require(isinstance(present, list) and len(present) == 1 and present[0] in properties
                        and present[0] not in required and schema["else"] == {"not": {"required": present}},
                        "expected the same optional field to be required or forbidden")
        if "array" in types:
            keys.add("items")
            self.check_schema(schema["items"])
        if "string" in types:
            keys |= {"minLength", "maxLength", "format", "pattern"}
            for key in {"minLength", "maxLength"} & schema.keys():
                require(type(schema[key]) is int and schema[key] >= 0, f"invalid {key}")
            require(schema.get("minLength", 0) <= schema.get("maxLength", sys.maxsize), "inconsistent length bounds")
            require(schema.get("format", "uuid") == "uuid", "unsupported string format")
            if "pattern" in schema:
                re.compile(schema["pattern"])
        if "integer" in types:
            keys |= {"minimum", "maximum"}
            for key in {"minimum", "maximum"} & schema.keys():
                require(type(schema[key]) is int, f"invalid {key}")
            if {"minimum", "maximum"} <= schema.keys():
                require(schema["minimum"] <= schema["maximum"], "inconsistent integer bounds")
        self.keys(schema, keys, "schema")
        if "enum" in schema:
            require(isinstance(schema["enum"], list) and schema["enum"], "expected nonempty enum")
            for index, choice in enumerate(schema["enum"]):
                require(choice not in schema["enum"][:index], "duplicate enum value")
                self.value(schema, choice, "enum")
        if "const" in schema:
            self.value(schema, schema["const"], "const")

    def value(self, node, value, location):
        schema = self.resolve(node, "schemas")
        types = schema["type"] if isinstance(schema["type"], list) else [schema["type"]]
        integer = type(value) is int or (type(value) is Decimal and value == value.to_integral_value())
        require(type(value) in [TYPES[t] for t in types if t in TYPES] or ("integer" in types and integer),
                f"{location}: expected {' or '.join(types)}")
        if "const" in schema:
            require(value == schema["const"], f"{location}: wrong constant value")
        if "enum" in schema:
            require(value in schema["enum"], f"{location}: value not in enum")
        if isinstance(value, dict):
            missing = set(schema.get("required", [])) - value.keys()
            require(not missing, f"{location}: missing required fields {sorted(missing)}")
            if "if" in schema:
                field, test = next(iter(schema["if"]["properties"].items()))
                has_field = schema["then"]["required"][0] in value
                require(has_field == (value[field] == test["const"]), f"{location}: wrong field presence for {field}")
            for key, child in value.items():
                if key in schema["properties"]:
                    self.value(schema["properties"][key], child, f"{location}.{key}")
                else:
                    require(schema.get("additionalProperties", True), f"{location}: unexpected field {key}")
        elif isinstance(value, list):
            for index, child in enumerate(value):
                self.value(schema["items"], child, f"{location}[{index}]")
        elif isinstance(value, str):
            require(schema.get("minLength", 0) <= len(value) <= schema.get("maxLength", sys.maxsize),
                    f"{location}: wrong string length")
            if schema.get("format") == "uuid":
                require(UUID.fullmatch(value), f"{location}: invalid UUID")
            if "pattern" in schema:
                require(re.search(schema["pattern"], value), f"{location}: does not match pattern")
        elif integer:
            require(schema.get("minimum", value) <= value <= schema.get("maximum", value),
                    f"{location}: integer outside allowed range")

    def check_parameter(self, node, allowed_locations):
        parameter = self.resolve(node, "parameters")
        self.keys(parameter, {"name", "in", "required", "schema", "description"}, "parameter")
        require(parameter["in"] in allowed_locations and type(parameter["required"]) is bool
                and (parameter["in"] != "path" or parameter["required"]), "invalid parameter location or required flag")
        self.check_schema(parameter["schema"])
        require(self.resolve(parameter["schema"], "schemas")["type"] == "string", "expected string parameter")
        return parameter

    def check_content(self, message, allowed):
        if "content" not in message:
            return set()
        content = message["content"]
        require(content and content.keys() <= allowed, "unsupported content media type")
        for media in content.values():
            require(media.keys() == {"schema"}, "expected a content schema")
            self.check_schema(media["schema"])
        return set(content)

    def check_header(self, node):
        header = self.resolve(node, "headers")
        self.keys(header, {"description", "required", "schema"}, "header")
        require(header["required"] is True, "expected a required header")
        self.check_schema(header["schema"])

    def check_response(self, node):
        response = self.resolve(node, "responses")
        self.keys(response, {"description", "headers", "content"}, "response")
        require(isinstance(response["description"], str) and response["description"], "missing response description")
        for header in response.get("headers", {}).values():
            self.check_header(header)
        return self.check_content(response, {JSON, SVG})

    def response(self, example):
        operation = self.operations[example["operationId"]][2]
        return self.resolve(operation["responses"][str(example["status"])], "responses")

    def check_examples(self, examples, *, catalog=False):
        covered = set()
        expected = {op for op, (_, _, spec) in self.operations.items() if (spec.get("security") == []) == catalog}
        for name, example in examples.items():
            keys = {"operationId", "pathParameters", "request", "status", "response", "responseHeaders"}
            if catalog:
                keys |= {"queryString", "requestHeaders", "responseText", "responseMediaType"}
            self.keys(example, keys, name)
            op_id = example["operationId"]
            require(op_id in expected or (catalog and op_id == "createItem"), f"{name}: wrong fixture set")
            path, parameters, operation = self.operations[op_id]
            status = example["status"]
            require(type(status) is int and str(status) in operation["responses"], f"{name}: undocumented status")
            values = example["pathParameters"]
            path_params = [p for p in parameters if p["in"] == "path"]
            require(values.keys() == {p["name"] for p in path_params}, f"{name}: wrong parameters for {path}")
            for param in path_params:
                self.value(param["schema"], values[param["name"]], f"{name}.{param['name']}")
            self.check_request_parameters(name, parameters, example)
            require(("request" in example) == ("requestBody" in operation), f"{name}: wrong request body presence")
            if "request" in example:
                self.value(operation["requestBody"]["content"][JSON]["schema"], example["request"], f"{name}.request")
            if op_id in expected and 200 <= status < 300:
                covered.add(op_id)
            response = self.response(example)
            media = example.get("responseMediaType", JSON if "content" in response else None)
            message = example
            if "responseText" in example:
                require("response" not in example and type(example["responseText"]) is str, f"{name}: expected one raw body")
                text = example["responseText"]
                message = dict(example, response=read_json(text) if media == JSON else text)
            self.check_body_and_headers(name, response, message, "response", "responseHeaders", media)
        require(covered == expected, "every operation needs a success example in its fixture set")

    def check_request_parameters(self, name, parameters, example):
        query = parse_qsl(example.get("queryString", ""), keep_blank_values=True, errors="strict")
        headers = self.headers(example.get("requestHeaders", {}), name)
        allowed_headers = {p["name"].lower() for p in parameters if p["in"] == "header"}
        require(headers.keys() <= allowed_headers, f"{name}: undeclared request header")
        invalid_query = False
        for param in parameters:
            key = param["name"]
            if param["in"] == "query":
                values = [value for candidate, value in query if candidate == key]
                try:
                    require(len(values) <= 1 and (values or not param["required"]), f"{name}: missing or repeated {key}")
                    if values:
                        self.value(param["schema"], values[0], f"{name}.{key}")
                except ValueError:
                    invalid_query = True
            elif param["in"] == "header":
                require(key.lower() in headers or not param["required"], f"{name}: missing request header {key}")
                if key.lower() in headers:
                    self.value(param["schema"], headers[key.lower()], f"{name}.requestHeaders.{key}")
        # Only the manifest's selector error is intentionally outside its parameter schema.
        require(invalid_query == (example["operationId"] == "getCatalogManifest" and example["status"] == 400),
                f"{name}: query validity does not match the expected status")

    @staticmethod
    def headers(headers, location):
        normalized = {key.lower(): value for key, value in headers.items()}
        require(len(normalized) == len(headers), f"{location}: repeated header")
        return normalized

    def check_body_and_headers(self, name, response, message, body_key, headers_key, media):
        content = response.get("content", {})
        require((body_key in message) == bool(content), f"{name}: wrong response body presence")
        if content:
            require(media in content, f"{name}: unexpected response media type")
            self.value(content[media]["schema"], message[body_key], f"{name}.response")
        else:
            require(media is None, f"{name}: bodyless response has a content type")
        actual = self.headers(message.get(headers_key, {}), name)
        for key, node in response.get("headers", {}).items():
            header = self.resolve(node, "headers")
            require(key.lower() in actual, f"{name}: missing response header {key}")
            self.value(header["schema"], actual[key.lower()], f"{name}.responseHeaders.{key}")

    def check_catalog_examples(self, examples):
        self.check_examples(examples, catalog=True)
        for name, sources, verified in (
            ("itemWithCatalogPreset", ("catalog", "preset"), True),
            ("itemWithManualPresetText", ("manual", "manual"), False),
            ("itemWithInconsistentCatalogSelection", ("catalog", "none"), False),
        ):
            example = examples.get(name, {})
            context = (example.get("request") or {}).get("catalogContext", {})
            require(example.get("operationId") == "createItem" and example.get("status") == 201
                    and (context.get("productSource"), context.get("quantitySource")) == sources,
                    f"{name}: missing catalog write example or unexpected sources")
            item = example["response"]
            require(("catalogProductId" in item) == verified
                    and (not verified or item["catalogProductId"] == context["productId"]),
                    f"{name}: response must identify only the verified selection")
        assets = {}
        manifests = {}
        referenced_digests = set()
        for name, example in examples.items():
            operation, status = example["operationId"], example["status"]
            if operation == "getCatalogFile" and status == 200:
                digest = example["pathParameters"]["sha256"]
                require(hashlib.sha256(example["responseText"].encode("utf-8")).hexdigest() == digest,
                        f"{name}: asset bytes do not match the requested digest")
                assets[digest] = example["responseMediaType"]
            if operation == "getCatalogManifest" and status == 200:
                manifests[example["queryString"]] = example
        for name, example in examples.items():
            if example["operationId"] != "getCatalogManifest":
                continue
            if example["status"] == 200:
                manifest = example["response"]
                require(parse_qsl(example["queryString"]).count(("schemaVersion", str(manifest["schemaVersion"]))) == 1,
                        f"{name}: manifest format does not match the selector")
                files = {entry["path"]: entry["sha256"] for entry in manifest["files"]}
                require(len(files) == len(manifest["files"]) and {"products.json", "locales/it.json", "locales/en.json"} <= files.keys(),
                        f"{name}: missing or repeated manifest paths")
                for path, digest in files.items():
                    require(assets.get(digest) == (SVG if path.endswith(".svg") else JSON),
                            f"{name}: no matching asset example for {path}")
                    referenced_digests.add(digest)
            if example["status"] == 304:
                headers = self.headers(example["responseHeaders"], name)
                original = manifests[example["queryString"]]
                require(headers == self.headers(original["responseHeaders"], name)
                        and self.headers(example["requestHeaders"], name).get("if-none-match") == headers["etag"],
                        f"{name}: revalidation example does not match its 200 representation")
        require(assets.keys() == referenced_digests, "successful asset example is absent from fixture manifests")

    def check_actual(self, name, example, actual):
        response = self.response(example)
        require(actual["status"] == example["status"], f"{name}: router status {actual['status']} != {example['status']}")
        if "content" in response:
            require(actual["contentType"] == JSON, f"{name}: unexpected router content type")
        else:
            require(actual["contentType"] is None, f"{name}: bodyless response has a content type")
        message = {"headers": actual["headers"]}
        if actual["body"] != "":
            message["body"] = read_json(actual["body"])
        self.check_body_and_headers(name, response, message, "body", "headers", actual["contentType"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--actual", metavar="EXAMPLE", help="validate one captured router response from stdin")
    args = parser.parse_args()
    try:
        document = read_json((ROOT / "openapi.yaml").read_text(encoding="utf-8"))
        contract = Contract(document)
        examples = read_json((ROOT / "shopping-examples.json").read_text(encoding="utf-8"))
        contract.check_examples(examples)
        if args.actual:
            contract.check_actual(args.actual, examples[args.actual], read_json(sys.stdin.read()))
        else:
            catalog = document.get("x-catalog-examples", {})
            contract.check_catalog_examples(catalog)
            print(f"Validated {len(contract.operations)} operations, {len(examples)} legacy examples and {len(catalog)} catalog examples")
    except (KeyError, TypeError, ValueError, ArithmeticError, AttributeError, OSError, RecursionError, re.error) as error:
        parser.exit(1, f"Shopping contract validation failed: {error}\n")


if __name__ == "__main__":
    main()
