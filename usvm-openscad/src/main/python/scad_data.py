"""Translate a captured JSON asset to ordinary expressions in portable machine IR."""
import json
import math


def json_expression(data):
    def lower(value, depth=0):
        if depth > 100:
            raise ValueError("JSON data exceeds nesting limit")
        if isinstance(value, dict):
            # OpenSCAD's nlohmann::json object is ordered by UTF-8 key.
            fields = []
            for key in sorted(value):
                key.encode("utf-8")
                fields.extend((["lit", key], lower(value[key], depth + 1)))
            return ["op", "object", *fields]
        if isinstance(value, list):
            return ["vec", *(lower(child, depth + 1) for child in value)]
        if isinstance(value, str):
            value.encode("utf-8")
        if isinstance(value, float) and not math.isfinite(value):
            raise ValueError("Non-finite JSON number")
        return ["lit", value]

    return lower(json.loads(data.decode("utf-8-sig"), parse_int=lambda token: 0.0 if token == "-0" else float(token)))
