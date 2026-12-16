import json
import os

import pytest

from msd.connection import (ConnectionCodeError, decode_code, deep_link, encode_code, intent_link)

VEC = json.load(open(os.path.join(os.path.dirname(__file__), "vectors", "connection_codes.json")))


def test_roundtrip():
    code = encode_code("https://a.trycloudflare.com", "tok" * 10, "sid123")
    assert code.startswith("MSD1.")
    assert "=" not in code
    d = decode_code(code)
    assert d == {"v": 1, "url": "https://a.trycloudflare.com", "token": "tok" * 10, "id": "sid123"}


def test_deep_and_intent_link_roundtrip():
    code = encode_code("https://x.example", "secret-token-value", "id1")
    assert deep_link(code) == "motionsalt-downscaler://connect?code=" + code
    assert decode_code(deep_link(code))["token"] == "secret-token-value"
    assert decode_code(intent_link(code))["id"] == "id1"


@pytest.mark.parametrize("case", VEC["valid"], ids=[c["name"] for c in VEC["valid"]])
def test_valid_vectors(case):
    d = decode_code(case["input"])
    assert (d["url"], d["token"], d["id"]) == (case["url"], case["token"], case["id"])


@pytest.mark.parametrize("case", VEC["invalid"], ids=[c["name"] for c in VEC["invalid"]])
def test_invalid_vectors(case):
    with pytest.raises(ConnectionCodeError):
        decode_code(case["input"])


@pytest.mark.parametrize("case", VEC["valid"], ids=[c["name"] for c in VEC["valid"]])
def test_rendezvous_field_matches_vector(case):
    assert decode_code(case["input"]).get("rv") == case.get("rv")
