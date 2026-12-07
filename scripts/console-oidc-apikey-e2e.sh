#!/usr/bin/env bash
# Wave 8C (ADR-0391) Real CNCF Dex OIDC/OAuth2 PKCE (S256) + HttpOnly Cookie CSRF + Fine-Grained API Key E2E Verifier
set -euo pipefail

BASE_URL="${E2E_BASE_URL:-http://127.0.0.1:8081}"
ACTUATOR_URL="${E2E_ACTUATOR_URL:-http://127.0.0.1:8080}"
DEX_URL="${E2E_DEX_URL:-http://127.0.0.1:5556/dex}"

export BASE_URL ACTUATOR_URL DEX_URL

python3 - <<'PY'
import html
import http.cookiejar
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request

BASE = os.environ["BASE_URL"].rstrip("/")
ACTUATOR = os.environ["ACTUATOR_URL"].rstrip("/")
DEX = os.environ["DEX_URL"].rstrip("/")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def make_opener():
    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(
        urllib.request.HTTPCookieProcessor(jar),
        NoRedirect(),
    )
    return opener, jar


def http_call(opener, method, url, data=None, headers=None):
    hdrs = dict(headers or {})
    body = None
    if data is not None:
        if isinstance(data, (dict, list)):
            body = json.dumps(data).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        elif isinstance(data, str):
            body = data.encode("utf-8")
        else:
            body = data
    req = urllib.request.Request(url, data=body, headers=hdrs, method=method)
    try:
        resp = opener.open(req, timeout=15)
        return resp.status, resp.headers, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as e:
        return e.code, e.headers, e.read().decode("utf-8", errors="replace")


def cookie_val(jar, name):
    for c in jar:
        if c.name == name:
            return c.value
    return None


def drive_dex_pkce_login(email, password, redirect="/dashboard"):
    """Drives a real browser-equivalent OIDC Authorization Code + PKCE S256 login against CNCF Dex."""
    opener, jar = make_opener()
    auth_start = f"{BASE}/api/v1/auth/oidc/authorize?redirect={urllib.parse.quote(redirect, safe='')}"
    status, hdrs, body = http_call(opener, "GET", auth_start)
    assert status == 302, f"Expected 302 from /oidc/authorize, got {status}: {body}"
    tx_cookies = [v for v in (hdrs.get_all("Set-Cookie") or []) if "tk_oidc_tx=" in v]
    assert tx_cookies and "HttpOnly" in tx_cookies[0], f"Missing HttpOnly tk_oidc_tx cookie: {tx_cookies}"

    next_url = urllib.parse.urljoin(auth_start, hdrs.get("Location", ""))
    assert "code_challenge_method=S256" in next_url, f"Missing PKCE S256 in authorize redirect: {next_url}"
    assert "state=" in next_url and "nonce=" in next_url, f"Missing state/nonce in {next_url}"

    # Follow redirects into Dex login page
    for _ in range(5):
        status, hdrs, body = http_call(opener, "GET", next_url)
        if status in (301, 302, 303, 307, 308):
            next_url = urllib.parse.urljoin(next_url, hdrs.get("Location", ""))
            continue
        break
    assert status == 200, f"Expected 200 Dex login form at {next_url}, got {status}: {body[:300]}"

    # Parse Dex login form action dynamically
    m = re.search(r'<form[^>]*action="([^"]*)"', body, re.IGNORECASE)
    form_action = html.unescape(m.group(1)) if (m and m.group(1)) else next_url
    post_url = urllib.parse.urljoin(next_url, form_action)
    form_payload = urllib.parse.urlencode({"login": email, "password": password}).encode("utf-8")
    status, hdrs, body = http_call(
        opener,
        "POST",
        post_url,
        data=form_payload,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
    )

    # Follow Dex redirects back to Console /api/v1/auth/oidc/callback (do NOT follow final /# redirect)
    callback_resp = None
    for _ in range(6):
        assert status in (301, 302, 303, 307, 308), f"Expected redirect during Dex login for {email}, got {status}: {body[:300]}"
        loc = hdrs.get("Location", "")
        full_loc = urllib.parse.urljoin(post_url, loc)
        if "/api/v1/auth/oidc/callback" in full_loc:
            cb_status, cb_hdrs, cb_body = http_call(opener, "GET", full_loc)
            callback_resp = (cb_status, cb_hdrs, cb_body)
            break
        post_url = full_loc
        status, hdrs, body = http_call(opener, "GET", full_loc)

    assert callback_resp is not None, f"Never reached /api/v1/auth/oidc/callback for {email}"
    return opener, jar, callback_resp


print("[1/7] Verifying Dex discovery/JWKS and Console public OIDC config...")
plain_opener, _ = make_opener()
st, _, body = http_call(plain_opener, "GET", f"{DEX}/.well-known/openid-configuration")
assert st == 200, f"Dex discovery failed: {st} {body}"
disc = json.loads(body)
assert disc["issuer"] == DEX, f"Unexpected Dex issuer: {disc['issuer']}"
st, _, body = http_call(plain_opener, "GET", f"{DEX}/keys")
assert st == 200 and json.loads(body).get("keys"), f"Dex JWKS empty: {st} {body}"

st, _, body = http_call(plain_opener, "GET", f"{BASE}/api/v1/auth/oidc/config")
assert st == 200, f"/oidc/config failed: {st} {body}"
cfg = json.loads(body)["data"]
assert cfg["enabled"] is True and cfg["providerName"] == "Corp Dex" and cfg["localLoginEnabled"] is True, f"Unexpected config: {cfg}"
print("      OK:", cfg)

print("[2/7] Testing unmapped Dex user (outsider@corp.local) -> Fail-Closed DENY...")
_, outsider_jar, (cb_st, cb_hdrs, _) = drive_dex_pkce_login("outsider@corp.local", "password")
assert cb_st == 302, f"Expected 302 on unmapped user, got {cb_st}"
cb_loc = cb_hdrs.get("Location", "")
assert cb_loc == "/#/login?oidc_error=unmapped_role", f"Expected unmapped_role redirect, got {cb_loc}"
assert cookie_val(outsider_jar, "tk_console_session") is None, "Unmapped user must not receive session cookie"
print("      OK: outsider denied ->", cb_loc)

print("[3/7] Testing Dex VIEWER (viewer@corp.local) -> HttpOnly Cookie, zero URL tokens, RBAC & logout revocation...")
viewer_opener, viewer_jar, (cb_st, cb_hdrs, _) = drive_dex_pkce_login("viewer@corp.local", "password", "/instances")
assert cb_st == 302
cb_loc = cb_hdrs.get("Location", "")
assert cb_loc == "/#/instances", f"Expected /#/instances redirect, got {cb_loc}"
assert "token=" not in cb_loc and "eyJ" not in cb_loc, f"Token leaked into redirect URL: {cb_loc}"
set_cookies = cb_hdrs.get_all("Set-Cookie") or []
sess_hdr = next((h for h in set_cookies if h.startswith("tk_console_session=")), "")
assert "HttpOnly" in sess_hdr and "SameSite=Lax" in sess_hdr, f"Bad session cookie attrs: {sess_hdr}"
viewer_sess = cookie_val(viewer_jar, "tk_console_session")
viewer_xsrf = cookie_val(viewer_jar, "XSRF-TOKEN")
assert viewer_sess and viewer_xsrf

st, _, body = http_call(viewer_opener, "GET", f"{BASE}/api/v1/auth/me")
assert st == 200, f"Viewer /me failed: {st} {body}"
me = json.loads(body)["data"]
assert me["role"] == "VIEWER" and me["authSource"] == "OIDC" and me["username"] == "dex-viewer", f"Unexpected viewer /me: {me}"

st, _, _ = http_call(viewer_opener, "GET", f"{BASE}/api/v1/users")
assert st == 403, f"Expected 403 for VIEWER on /users, got {st}"

# Logout with Cookie + XSRF revokes token_version so replaying old session cookie gets 401
st, _, body = http_call(viewer_opener, "POST", f"{BASE}/api/v1/auth/logout", headers={"X-XSRF-TOKEN": viewer_xsrf})
assert st == 200, f"Viewer logout failed: {st} {body}"
st, _, _ = http_call(plain_opener, "GET", f"{BASE}/api/v1/auth/me", headers={"Cookie": f"tk_console_session={viewer_sess}"})
assert st == 401, f"Revoked viewer cookie unexpectedly accepted: {st}"
print("      OK: dex-viewer verified & revoked cleanly")

print("[4/7] Testing Dex ADMIN (admin@corp.local) + Strict Cookie CSRF boundary...")
admin_opener, admin_jar, (cb_st, cb_hdrs, _) = drive_dex_pkce_login("admin@corp.local", "password", "/dashboard")
assert cb_st == 302 and cb_hdrs.get("Location") == "/#/dashboard"
admin_xsrf = cookie_val(admin_jar, "XSRF-TOKEN")
assert cookie_val(admin_jar, "tk_console_session") and admin_xsrf

st, _, body = http_call(admin_opener, "GET", f"{BASE}/api/v1/auth/me")
assert st == 200
admin_me = json.loads(body)["data"]
assert admin_me["role"] == "ADMIN" and admin_me["authSource"] == "OIDC" and admin_me["username"] == "dex-admin", f"Unexpected admin /me: {admin_me}"

# Safe GET via Cookie without X-XSRF-TOKEN succeeds
st, _, body = http_call(admin_opener, "GET", f"{BASE}/api/v1/instances")
assert st == 200, f"Cookie GET /instances failed: {st} {body}"
instances = json.loads(body)["data"]
assert instances, "Expected at least one bootstrap tiering-kv instance"
instance_id = instances[0]["id"]

# Mutating POST via Cookie WITHOUT X-XSRF-TOKEN -> 403 (code=40302)
st, _, body = http_call(admin_opener, "POST", f"{BASE}/api/v1/api-keys", data={"name": "no-csrf", "scopes": ["metrics:read"]})
assert st == 403 and json.loads(body)["code"] == 40302, f"Expected CSRF 40302 without header, got {st} {body}"

# Mutating POST via Cookie WITH WRONG X-XSRF-TOKEN -> 403 (code=40302)
st, _, body = http_call(
    admin_opener,
    "POST",
    f"{BASE}/api/v1/api-keys",
    data={"name": "bad-csrf", "scopes": ["metrics:read"]},
    headers={"X-XSRF-TOKEN": "forged-token"},
)
assert st == 403 and json.loads(body)["code"] == 40302, f"Expected CSRF 40302 with wrong header, got {st} {body}"

# Mutating POST via Cookie WITH MATCHING X-XSRF-TOKEN -> 200
st, _, body = http_call(
    admin_opener,
    "POST",
    f"{BASE}/api/v1/api-keys",
    data={"name": "prom-scraper-e2e", "scopes": ["metrics:read"], "expiresInDays": 30},
    headers={"X-XSRF-TOKEN": admin_xsrf},
)
assert st == 200, f"Create metrics:read key failed: {st} {body}"
metrics_key_data = json.loads(body)["data"]
metrics_key_id = metrics_key_data["key"]["id"]
metrics_key_plain = metrics_key_data["plaintextKey"]
assert metrics_key_plain.startswith("tkv_"), f"Unexpected API key format: {metrics_key_plain}"
print(f"      OK: dex-admin verified, Cookie CSRF 40302 enforced, created metrics:read key #{metrics_key_id}")

print("[5/7] Testing fine-grained API Key Default-Deny, Prometheus metrics:read scrape, and instant revoke...")
# metrics:read allowed on /dashboard/overview and /actuator/prometheus (both X-API-Key and Bearer tkv_)
st, _, _ = http_call(plain_opener, "GET", f"{BASE}/api/v1/dashboard/overview", headers={"X-API-Key": metrics_key_plain})
assert st == 200, f"metrics:read key failed on /dashboard/overview: {st}"

st, _, prom_body = http_call(plain_opener, "GET", f"{ACTUATOR}/actuator/prometheus", headers={"Authorization": f"Bearer {metrics_key_plain}"})
assert st == 200 and "tieringkv_console_" in prom_body, f"metrics:read key failed on /actuator/prometheus: {st}"

# metrics:read MUST be denied (40301) on keyspace, probe, users, api-keys
for method, path in [
    ("GET", f"{BASE}/api/v1/keys/scan?instanceId={instance_id}"),
    ("POST", f"{BASE}/api/v1/instances/{instance_id}/probe"),
    ("GET", f"{BASE}/api/v1/users"),
    ("GET", f"{BASE}/api/v1/api-keys"),
]:
    st, _, body = http_call(plain_opener, method, path, headers={"X-API-Key": metrics_key_plain})
    assert st == 403 and json.loads(body)["code"] == 40301, f"Expected 40301 for metrics:read on {method} {path}, got {st} {body}"

# Create instance:probe key -> allowed on POST /instances/{id}/probe WITHOUT XSRF; denied on /backups
st, _, body = http_call(
    admin_opener,
    "POST",
    f"{BASE}/api/v1/api-keys",
    data={"name": "probe-e2e", "scopes": ["instance:probe"], "expiresInDays": 7},
    headers={"X-XSRF-TOKEN": admin_xsrf},
)
assert st == 200
probe_key_plain = json.loads(body)["data"]["plaintextKey"]

st, _, body = http_call(plain_opener, "POST", f"{BASE}/api/v1/instances/{instance_id}/probe", headers={"X-API-Key": probe_key_plain})
assert st == 200, f"instance:probe key failed on live instance probe: {st} {body}"

st, _, body = http_call(plain_opener, "GET", f"{BASE}/api/v1/backups", headers={"X-API-Key": probe_key_plain})
assert st == 403 and json.loads(body)["code"] == 40301, f"Expected 40301 for instance:probe on /backups, got {st} {body}"

# Revoke metrics:read key -> immediately 401
st, _, body = http_call(admin_opener, "DELETE", f"{BASE}/api/v1/api-keys/{metrics_key_id}", headers={"X-XSRF-TOKEN": admin_xsrf})
assert st == 200, f"Revoke key failed: {st} {body}"
st, _, _ = http_call(plain_opener, "GET", f"{BASE}/api/v1/dashboard/overview", headers={"X-API-Key": metrics_key_plain})
assert st == 401, f"Revoked API key unexpectedly succeeded: {st}"
print("      OK: Default-Deny scope isolation, Prometheus scrape, live probe & immediate revocation verified")

print("[6/7] Verifying OIDC account cannot use local password login, while local admin remains backwards-compatible...")
st, _, _ = http_call(plain_opener, "POST", f"{BASE}/api/v1/auth/login", data={"username": "dex-admin", "password": "password"})
assert st == 401, f"OIDC user must not log in with local password: {st}"

st, _, body = http_call(plain_opener, "POST", f"{BASE}/api/v1/auth/login", data={"username": "admin", "password": "admin123"})
assert st == 200, f"Local admin backwards-compatible login failed: {st} {body}"
local_jwt = json.loads(body)["data"]["token"]
assert local_jwt

print("[7/7] Verifying op_log audit trail covers OIDC_LOGIN, OIDC_LOGIN_DENIED, API_KEY_CREATE, API_KEY_DENIED, API_KEY_REVOKE...")
st, _, body = http_call(plain_opener, "GET", f"{BASE}/api/v1/audit?size=100", headers={"Authorization": f"Bearer {local_jwt}"})
assert st == 200, f"Audit query failed: {st} {body}"
actions = {item["action"] for item in json.loads(body)["data"]["items"]}
required = {"OIDC_LOGIN", "OIDC_LOGIN_DENIED", "API_KEY_CREATE", "API_KEY_DENIED", "API_KEY_REVOKE"}
missing = required - actions
assert not missing, f"Missing expected audit actions: {missing}; observed={sorted(actions)}"
print(f"      OK: all required audit actions present: {sorted(required)}")
print("ALL WAVE 8C DEX OIDC + COOKIE CSRF + API KEY E2E CHECKS PASSED!")
PY
