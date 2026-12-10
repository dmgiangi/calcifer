#!/usr/bin/env python3
"""Validate the bounded OpenAPI profile used by the Shopping tests (stdlib only)."""

import argparse
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
JSON = "application/json"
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

    return json.loads(text, object_pairs_hook=unique_object, parse_constant=invalid_constant)


class Contract:
    def __init__(self, document):
        self.document = document
        require(document["openapi"] == "3.1.0" and document["info"]["title"] and document["info"]["version"],
                "expected an OpenAPI 3.1 document with title and version")
        self.keys(document, {"openapi", "info", "security", "paths", "components"}, "document")
        components = document["components"]
        self.keys(components, {"securitySchemes", "schemas", "parameters", "responses"}, "components")
        schemes = components["securitySchemes"]
        require(document["security"] == [{"bearerAuth": []}] and schemes["bearerAuth"]["type"] == "http"
                and schemes["bearerAuth"]["scheme"] == "bearer", "expected global HTTP bearer authentication")
        for schema in components["schemas"].values():
            self.check_schema(schema)
        for parameter in components["parameters"].values():
            self.check_parameter(parameter)
        for response in components["responses"].values():
            self.check_response(response)

        self.operations = {}
        require(document["paths"], "no paths declared")
        for path, path_item in document["paths"].items():
            self.keys(path_item, {"parameters", "get", "post", "delete"}, path)
            require(path.startswith("/") and not re.search(r"[{}?#\s]", SLOT.sub("", path)), f"invalid path {path}")
            parameters = [self.check_parameter(p) for p in path_item["parameters"]]
            names = [p["name"] for p in parameters]
            require(sorted(names) == sorted(SLOT.findall(path)) and len(set(names)) == len(names),
                    f"{path}: path parameters do not match template")
            for method, operation in path_item.items():
                if method == "parameters":
                    continue
                location = f"{method.upper()} {path}"
                self.keys(operation, {"operationId", "summary", "description", "requestBody", "responses"}, location)
                op_id = operation["operationId"]
                require(isinstance(op_id, str) and op_id and op_id not in self.operations, f"{location}: duplicate or invalid operationId")
                self.operations[op_id] = (path, parameters, operation)
                if "requestBody" in operation:
                    body = operation["requestBody"]
                    self.keys(body, {"required", "content", "description"}, location)
                    require(body["required"] is True and self.content_schema(body), f"{location}: expected required JSON request")
                responses = operation["responses"]
                require(any(status.startswith("2") for status in responses), f"{location}: no success response")
                for status, response in responses.items():
                    require(re.fullmatch(r"[1-5][0-9]{2}", status), f"{location}: invalid status")
                    schema = self.check_response(response)
                    require((status == "204") == (schema is None), f"{location} {status}: only 204 is bodyless")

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
        require(types and len(set(types)) == len(types) and set(types) <= TYPES.keys(), "unsupported schema type")
        keys = {"type", "description", "const"}
        if "object" in types:
            keys |= {"properties", "required", "additionalProperties"}
            properties = schema["properties"]
            required = schema.get("required", [])
            require(isinstance(required, list) and len(set(required)) == len(required) and set(required) <= properties.keys(),
                    "required fields must name declared properties")
            require(type(schema.get("additionalProperties", True)) is bool, "expected boolean additionalProperties")
            for child in properties.values():
                self.check_schema(child)
        if "array" in types:
            keys.add("items")
            self.check_schema(schema["items"])
        if "string" in types:
            keys |= {"minLength", "maxLength", "format"}
            for key in {"minLength", "maxLength"} & schema.keys():
                require(type(schema[key]) is int and schema[key] >= 0, f"invalid {key}")
            require(schema.get("minLength", 0) <= schema.get("maxLength", sys.maxsize), "inconsistent length bounds")
            require(schema.get("format", "uuid") == "uuid", "unsupported string format")
        self.keys(schema, keys, "schema")
        if "const" in schema:
            self.value(schema, schema["const"], "const")

    def value(self, node, value, location):
        schema = self.resolve(node, "schemas")
        types = schema["type"] if isinstance(schema["type"], list) else [schema["type"]]
        require(type(value) in [TYPES[t] for t in types], f"{location}: expected {' or '.join(types)}")
        if "const" in schema:
            require(value == schema["const"], f"{location}: wrong constant value")
        if isinstance(value, dict):
            missing = set(schema.get("required", [])) - value.keys()
            require(not missing, f"{location}: missing required fields {sorted(missing)}")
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

    def check_parameter(self, node):
        parameter = self.resolve(node, "parameters")
        self.keys(parameter, {"name", "in", "required", "schema", "description"}, "parameter")
        require(parameter["in"] == "path" and parameter["required"] is True, "expected required path parameter")
        self.check_schema(parameter["schema"])
        require(self.resolve(parameter["schema"], "schemas")["type"] == "string", "expected string path parameter")
        return parameter

    def content_schema(self, message):
        if "content" not in message:
            return None
        content = message["content"]
        require(content.keys() == {JSON} and content[JSON].keys() == {"schema"}, "expected one JSON content schema")
        schema = content[JSON]["schema"]
        self.check_schema(schema)
        return schema

    def check_response(self, node):
        response = self.resolve(node, "responses")
        self.keys(response, {"description", "headers", "content"}, "response")
        require(isinstance(response["description"], str) and response["description"], "missing response description")
        for header in response.get("headers", {}).values():
            self.keys(header, {"required", "schema"}, "header")
            require(header["required"] is True, "expected a required header")
            self.check_schema(header["schema"])
        return self.content_schema(response)

    def response(self, example):
        operation = self.operations[example["operationId"]][2]
        return self.resolve(operation["responses"][str(example["status"])], "responses")

    def check_examples(self, examples):
        covered = set()
        for name, example in examples.items():
            self.keys(example, {"operationId", "pathParameters", "request", "status", "response", "responseHeaders"}, name)
            path, parameters, operation = self.operations[example["operationId"]]
            values = example["pathParameters"]
            require(values.keys() == {p["name"] for p in parameters}, f"{name}: wrong parameters for {path}")
            for param in parameters:
                self.value(param["schema"], values[param["name"]], f"{name}.{param['name']}")
            require(("request" in example) == ("requestBody" in operation), f"{name}: wrong request body presence")
            if "request" in example:
                self.value(self.content_schema(operation["requestBody"]), example["request"], f"{name}.request")
            status = example["status"]
            require(type(status) is int and str(status) in operation["responses"], f"{name}: undocumented status")
            if 200 <= status < 300:
                covered.add(example["operationId"])
            self.check_body_and_headers(name, self.response(example), example, "response", "responseHeaders")
        require(covered == self.operations.keys(), "every operation needs a success example")

    def check_body_and_headers(self, name, response, message, body_key, headers_key):
        schema = self.content_schema(response)
        require((body_key in message) == (schema is not None), f"{name}: wrong response body presence")
        if schema is not None:
            self.value(schema, message[body_key], f"{name}.response")
        actual = {key.lower(): value for key, value in message.get(headers_key, {}).items()}
        for key, header in response.get("headers", {}).items():
            require(key.lower() in actual, f"{name}: missing response header {key}")
            self.value(header["schema"], actual[key.lower()], f"{name}.responseHeaders.{key}")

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
        self.check_body_and_headers(name, response, message, "body", "headers")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--actual", metavar="EXAMPLE", help="validate one captured router response from stdin")
    args = parser.parse_args()
    try:
        contract = Contract(read_json((ROOT / "openapi.yaml").read_text(encoding="utf-8")))
        examples = read_json((ROOT / "shopping-examples.json").read_text(encoding="utf-8"))
        contract.check_examples(examples)
        if args.actual:
            contract.check_actual(args.actual, examples[args.actual], read_json(sys.stdin.read()))
        else:
            print(f"Validated {len(contract.operations)} operations and {len(examples)} examples")
    except (KeyError, TypeError, ValueError, AttributeError, OSError, RecursionError) as error:
        parser.exit(1, f"Shopping contract validation failed: {error}\n")


if __name__ == "__main__":
    main()
