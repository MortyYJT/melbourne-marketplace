#!/usr/bin/env python3
"""Exercise real user authentication through an already-running gateway."""
import argparse
import json
import secrets
import urllib.error
import urllib.request
import uuid

parser = argparse.ArgumentParser()
parser.add_argument("--base-url", default="http://localhost:8080")
args = parser.parse_args()
base = args.base_url.rstrip("/")
correlation = "e2e-" + str(uuid.uuid4())


def request(method, path, expected, body=None, token=None):
    headers = {"X-Correlation-Id": correlation}
    if body is not None:
        headers["Content-Type"] = "application/json"
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(base + path,
                                 data=json.dumps(body).encode() if body is not None else None,
                                 headers=headers, method=method)
    try:
        response = urllib.request.urlopen(req, timeout=10)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        data = response.read()
        assert response.status == expected, f"{method} {path}: expected {expected}, got {response.status}"
        assert response.headers.get("X-Correlation-Id") == correlation
        result = json.loads(data) if data else None
        if expected >= 400:
            assert response.headers.get_content_type() == "application/problem+json"
            assert result["correlationId"] == correlation
        print(f"PASS: {method} {path} -> {expected}")
        return result


email = "e2e-" + str(uuid.uuid4()) + "@example.test"
password = secrets.token_urlsafe(18)
user = request("POST", "/api/v1/auth/register", 201,
               {"email": email, "password": password, "displayName": "E2E User"})
pair = request("POST", "/api/v1/auth/login", 200, {"email": email, "password": password})
profile = request("GET", "/api/v1/users/me", 200, token=pair["accessToken"])
assert profile["id"] == user["id"] and profile["email"] == email
request("POST", "/api/v1/auth/logout", 204,
        {"refreshToken": pair["refreshToken"]}, pair["accessToken"])
failure = request("GET", "/api/v1/users/me", 401, token=pair["accessToken"])
assert failure["code"] == "UNAUTHENTICATED"
print("E2E PASS: register -> login -> me -> logout -> me rejected; credentials were not printed.")
