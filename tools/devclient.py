#!/usr/bin/env python3
"""Dev client for end-to-end testing: logs in the way a real app would and sends DPoP-signed requests to the gateway.

  tools/devclient.py seed                                  add the test users and accounts (safe to repeat)
  tools/devclient.py request GET '/v1/balance?currency=USD'   log in, send one request, print the answer
  tools/devclient.py request POST /v1/transfers --body '{"receiverId": "2222...", "amount": "10.50", "currency": "USD"}'
  tools/devclient.py check                                 run the automated part of docs/gateway-live-tests.md
  tools/devclient.py check --outages                       the same, and pause Debezium and restart each Redis container

Local use only: it holds test passwords and signs in as the seeded demo client. Needs Python 3.11+ and the
'cryptography' package. It deliberately shares no code with the services, so it also proves that they accept a client
that was not built on their own library.
"""
import argparse
import base64
import hashlib
import html.parser
import http.cookiejar
import http.server
import json
import os
import secrets
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal
from pathlib import Path

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature

GATEWAY = os.environ.get("DEVCLIENT_GATEWAY", "http://localhost:8080")
AUTH = os.environ.get("DEVCLIENT_AUTH", "http://localhost:8082")
AUTH_GRPC = os.environ.get("DEVCLIENT_AUTH_GRPC", "localhost:9090")
LEDGER_GRPC = os.environ.get("DEVCLIENT_LEDGER_GRPC", "localhost:9091")
JWKS_PORT = int(os.environ.get("DEVCLIENT_JWKS_PORT", "8090"))
POSTGRES_CONTAINER = os.environ.get("DEVCLIENT_POSTGRES_CONTAINER", "payment_postgres")
LEDGER_REDIS_CONTAINER = os.environ.get("DEVCLIENT_LEDGER_REDIS_CONTAINER", "payment_redis")
DEBEZIUM_CONTAINER = os.environ.get("DEVCLIENT_DEBEZIUM_CONTAINER", "payment_debezium")
GATEWAY_REDIS_CONTAINER = os.environ.get("DEVCLIENT_GATEWAY_REDIS_CONTAINER", "gateway_redit")

CLIENT_ID = "demo-client"
REDIRECT_URI = "http://127.0.0.1:8082/login/oauth2/code/demo-client"
ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"

# username -> (user id, password). demo-user comes from authorization-service's own migration.
USERS = {
    "demo-user": ("11111111-1111-1111-1111-111111111111", "demo-password"),
    "dev-bob": ("22222222-2222-2222-2222-222222222222", "dev-password"),
    "dev-carol": ("33333333-3333-3333-3333-333333333333", "dev-password"),
    "dev-dave": ("44444444-4444-4444-4444-444444444444", "dev-password"),  # has no accounts
}
DISPLAY_NAMES = {"dev-bob": "Bob Demo", "dev-carol": "Carol Demo", "dev-dave": "Dave Demo"}  # on the approval page
BANK_DECLINES = "13.13"  # see MockBankController
WORLD = "00000000-0000-0000-0000-000000000000"
PENDING = "00000000-0000-0000-0000-000000000001"

# user id, name, type, currency, opening balance, status
ACCOUNTS = [
    (USERS["demo-user"][0], "Alice_Account", "ASSET", "USD", "1000.0000", "ACTIVE"),
    (USERS["demo-user"][0], "Alice_EUR", "ASSET", "EUR", "250.5000", "ACTIVE"),
    (USERS["dev-bob"][0], "Bob_Account", "ASSET", "USD", "600.0000", "ACTIVE"),
    # Not USD: a ledger that has already moved USD caches WORLD_LIQUIDITY's balance in Redis, which seeding can't adjust
    (USERS["dev-carol"][0], "Carol_Frozen", "ASSET", "EUR", "75.2500", "FROZEN"),
    (USERS["dev-carol"][0], "Carol_Closed", "ASSET", "USD", "0.0000", "CLOSED"),
    (PENDING, "PENDING_WITHDRAWAL", "LIABILITY", "USD", "0.0000", "ACTIVE"),
    (PENDING, "PENDING_WITHDRAWAL", "LIABILITY", "EUR", "0.0000", "ACTIVE"),
    (WORLD, "WORLD_LIQUIDITY", "EQUITY", "USD", "0.0000", "ACTIVE"),
    (WORLD, "WORLD_LIQUIDITY", "EQUITY", "EUR", "0.0000", "ACTIVE"),
]


# --- JOSE -----------------------------------------------------------------------------------------------------------

def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def b64_int(value, size):
    return b64(value.to_bytes(size, "big"))


def sha256_b64(text):
    return b64(hashlib.sha256(text.encode("ascii")).digest())


def sign_jwt(header, claims, signer):
    signing_input = f"{b64(json.dumps(header).encode())}.{b64(json.dumps(claims).encode())}"
    return f"{signing_input}.{b64(signer(signing_input.encode()))}"


class DpopKey:
    """The app's own key pair. The access token is bound to it, and every request is signed with it."""

    def __init__(self):
        self.private = ec.generate_private_key(ec.SECP256R1())
        numbers = self.private.public_key().public_numbers()
        self.jwk = {"kty": "EC", "crv": "P-256", "x": b64_int(numbers.x, 32), "y": b64_int(numbers.y, 32)}

    def _sign(self, data):
        r, s = decode_dss_signature(self.private.sign(data, ec.ECDSA(hashes.SHA256())))
        return r.to_bytes(32, "big") + s.to_bytes(32, "big")

    def proof(self, method, url, access_token=None, age=0):
        claims = {"jti": str(uuid.uuid4()), "iat": int(time.time()) - age, "htm": method, "htu": url.split("?")[0]}
        if access_token:
            claims["ath"] = sha256_b64(access_token)
        return sign_jwt({"typ": "dpop+jwt", "alg": "ES256", "jwk": self.jwk}, claims, self._sign)

    def sign_payment(self, url, body, key, age=0):
        """RFC 9421: headers that prove this key asked for exactly this payment."""
        digest = f"sha-256=:{base64.b64encode(hashlib.sha256(body.encode()).digest()).decode()}:"
        params = ('("@method" "@target-uri" "content-digest" "idempotency-key")'
                  f';created={int(time.time()) - age};tag="payment-request"')
        signed = "\n".join(('"@method": POST', f'"@target-uri": {url}', f'"content-digest": {digest}',
                            f'"idempotency-key": {key}', f'"@signature-params": {params}'))
        signature = base64.b64encode(self._sign(signed.encode())).decode()
        return {"Content-Digest": digest, "Signature-Input": f"sig1={params}", "Signature": f"sig1=:{signature}:"}


# --- HTTP -----------------------------------------------------------------------------------------------------------

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


class Response:
    def __init__(self, status, headers, body):
        self.status, self.headers, self.body = status, headers, body

    def json(self):
        # Amounts are strings on the wire; Decimal keeps any stray number exact
        return json.loads(self.body, parse_float=Decimal)


def send(method, url, headers=None, form=None, opener=None, data=None):
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
    request = urllib.request.Request(url, data=data, headers=headers or {}, method=method)
    opener = opener or urllib.request.build_opener(NoRedirect)
    try:
        with opener.open(request, timeout=10) as r:
            return Response(r.status, r.headers, r.read().decode())
    except urllib.error.HTTPError as e:
        return Response(e.code, e.headers, e.read().decode())


def expect(response, status, step):
    if response.status != status:
        raise SystemExit(f"{step} failed: HTTP {response.status} {response.headers.get('Location', '')} {response.body}")
    return response


# --- Login ----------------------------------------------------------------------------------------------------------

class HiddenFields(html.parser.HTMLParser):
    def __init__(self, page):
        super().__init__()
        self.fields = {}
        self.feed(page)

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "input" and attrs.get("type") == "hidden":
            self.fields[attrs["name"]] = attrs.get("value", "")


def approval_of(path, body, key):
    """RFC 9396: names the payment by its idempotency key, so that the approval can't be used for another one."""
    payment = {"type": {"/v1/transfers": "transfer", "/v1/withdrawals": "withdrawal"}[path], "idempotencyKey": key}
    return {"authorization_details": json.dumps([payment | json.loads(body)])}


class ApprovalPage:
    """What the user does on authorization-service's page: read it, enter the password, press a button."""

    def __init__(self, passwords=(None,), decision="approve"):
        self.passwords, self.decision, self.shown = passwords, decision, []  # None stands for the right password

    def answer(self, redirect, opener):
        for password in self.passwords:
            url = urllib.parse.urljoin(AUTH, redirect.headers["Location"] or "")
            if "/payment-approval" not in url:
                raise SystemExit(f"Expected the approval page, not HTTP {redirect.status} {url.split('?')[0]}")
            page = expect(send("GET", url, {"Accept": "text/html"}, opener=opener), 200, "Approval page").body
            self.shown.append(page)
            redirect = send("POST", f"{AUTH}/oauth2/authorize", {"Accept": "text/html"}, opener=opener, form={
                **HiddenFields(page).fields, "decision": self.decision, "password": password or self.right_password})
        return redirect


class Client:
    """The registered OAuth client: publishes its public key and proves its identity with private_key_jwt."""

    def __init__(self):
        self.key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        self.kid = str(uuid.uuid4())
        numbers = self.key.public_key().public_numbers()
        jwks = json.dumps({"keys": [{"kty": "RSA", "use": "sig", "alg": "PS256", "kid": self.kid,
                                     "n": b64_int(numbers.n, 256), "e": b64_int(numbers.e, 3)}]}).encode()

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(jwks)))
                self.end_headers()
                self.wfile.write(jwks)

            def log_message(self, *args):
                pass

        try:
            server = http.server.ThreadingHTTPServer(("localhost", JWKS_PORT), Handler)
        except OSError as e:
            raise SystemExit(f"Cannot serve the client's keys on port {JWKS_PORT}: {e}")
        threading.Thread(target=server.serve_forever, daemon=True).start()

        metadata = expect(send("GET", f"{AUTH}/.well-known/oauth-authorization-server"), 200, "Reading metadata").json()
        self.issuer = metadata["issuer"]

    def _authenticated(self, form, endpoint):
        now = int(time.time())
        claims = {"iss": CLIENT_ID, "sub": CLIENT_ID, "aud": self.issuer + endpoint, "iat": now, "exp": now + 60,
                  "jti": str(uuid.uuid4())}
        assertion = sign_jwt({"alg": "PS256", "kid": self.kid}, claims, lambda data: self.key.sign(
            data, padding.PSS(padding.MGF1(hashes.SHA256()), hashes.SHA256.digest_size), hashes.SHA256()))
        return {**form, "client_id": CLIENT_ID, "client_assertion_type": ASSERTION_TYPE, "client_assertion": assertion}

    def login(self, username):
        """PAR -> login form -> authorization code -> DPoP-bound access token."""
        return self._authorize(username, {}, lambda redirect, opener: redirect)

    def approve(self, username, path, body, key):
        """The same, but the user approves one payment on the way. The token is good for that payment."""
        return self.answer_page(username, path, body, key, ApprovalPage())

    def answer_page(self, username, path, body, key, page):
        """Returns None if the user cancelled."""
        page.right_password = USERS[username][1]
        return self._authorize(username, approval_of(path, body, key), page.answer)

    def _authorize(self, username, extra, continue_from):
        key, verifier, state = DpopKey(), secrets.token_urlsafe(48), secrets.token_urlsafe(16)
        opener = urllib.request.build_opener(
            NoRedirect, urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

        pushed = expect(send("POST", f"{AUTH}/oauth2/par", form=self._authenticated({
            "response_type": "code", "redirect_uri": REDIRECT_URI, "scope": "profile", "state": state,
            "code_challenge": sha256_b64(verifier), "code_challenge_method": "S256", **extra}, "/oauth2/par")),
            201, "PAR").json()

        authorize = f"{AUTH}/oauth2/authorize?" + urllib.parse.urlencode(
            {"client_id": CLIENT_ID, "request_uri": pushed["request_uri"]})
        page = {"Accept": "text/html"}
        expect(send("GET", authorize, page, opener=opener), 302, "Authorize")
        form = HiddenFields(expect(send("GET", f"{AUTH}/login", page, opener=opener), 200, "Login page").body).fields
        logged_in = expect(send("POST", f"{AUTH}/login", page, opener=opener, form={
            **form, "username": username, "password": USERS[username][1]}), 302, "Login")
        if "error" in logged_in.headers["Location"]:
            raise SystemExit(f"Login refused for {username}. Did you run 'seed'?")

        resumed = urllib.parse.urljoin(AUTH, logged_in.headers["Location"])
        redirect = expect(continue_from(send("GET", resumed, page, opener=opener), opener), 303, "Authorization code")
        answer = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(redirect.headers["Location"]).query))
        if answer.get("error") == "access_denied":
            return None
        if "code" not in answer or answer.get("state") != state or answer.get("iss") != self.issuer:
            raise SystemExit(f"Unexpected authorization response: {sorted(answer)} {answer.get('error', '')}")

        token = expect(send("POST", f"{AUTH}/oauth2/token",
                            {"DPoP": key.proof("POST", f"{self.issuer}/oauth2/token")},
                            self._authenticated({"grant_type": "authorization_code", "code": answer["code"],
                                                 "redirect_uri": REDIRECT_URI, "code_verifier": verifier},
                                                "/oauth2/token")), 200, "Token").json()
        return Session(token["access_token"], key)

    def revoke(self, session):
        expect(send("POST", f"{AUTH}/oauth2/revoke", form=self._authenticated(
            {"token": session.token, "token_type_hint": "access_token"}, "/oauth2/revoke")), 200, "Revoke")


class Session:
    def __init__(self, token, key):
        self.token, self.key = token, key

    def request(self, method, path, proof=None, scheme="DPoP", body=None, key=None, signature=None):
        """A request with an idempotency key is a payment, and is signed unless the caller brings signature headers."""
        url = GATEWAY + path
        headers = {"Authorization": f"{scheme} {self.token}", "DPoP": proof or self.key.proof(method, url, self.token)}
        if body is not None:
            headers["Content-Type"] = "application/json"
        if key is not None:
            headers["Idempotency-Key"] = key
            headers |= self.key.sign_payment(url, body or "", key) if signature is None else signature
        return send(method, url, headers, data=body.encode() if body is not None else None)

    def pay(self, path, amount, receiver=None, key=None):
        return self.request("POST", path, body=payment_body(amount, receiver), key=key or str(uuid.uuid4()))


def payment_body(amount, receiver=None):
    return json.dumps({"amount": amount, "currency": "USD"} | ({"receiverId": receiver} if receiver else {}))


# --- Internal gRPC, to test what the services refuse when the gateway is bypassed -------------------------------------

def varint(n):
    out = bytearray()
    while n > 127:
        out.append(n & 127 | 128)
        n >>= 7
    return bytes(out + bytes([n]))


def proto_string(field, value):
    data = value.encode()
    return bytes([field << 3 | 2]) + varint(len(data)) + data


def read_field(message, wanted):
    """Returns a length-delimited field of a protobuf message, or None."""
    pos = 0

    def number():
        nonlocal pos
        value = shift = 0
        while True:
            byte = message[pos]
            pos += 1
            value |= (byte & 127) << shift
            shift += 7
            if byte < 128:
                return value

    while pos < len(message):
        tag = number()
        size_or_value = number()
        if tag & 7 == 2:
            if tag >> 3 == wanted:
                return message[pos:pos + size_or_value]
            pos += size_or_value
    return None


def grpc_call(address, method, message=b"", token=None):
    """Returns (grpc-status, response message). curl speaks HTTP/2, which the standard library doesn't."""
    config = f'header = "authorization: Bearer {token}"\n' if token else ""
    body = b"\0" + len(message).to_bytes(4, "big") + message
    read_end, write_end = os.pipe()
    os.write(write_end, config.encode())  # not on the command line, where any local process could read the token
    os.close(write_end)
    try:
        done = subprocess.run(
            ["curl", "-sS", "--http2-prior-knowledge", "--max-time", "5", "-D", "/dev/stderr", "-K",
             f"/dev/fd/{read_end}", "-H", "content-type: application/grpc", "-H", "te: trailers", "--data-binary", "@-",
             f"http://{address}/{method}"], input=body, capture_output=True, pass_fds=[read_end])
    finally:
        os.close(read_end)
    status = [line.split(":", 1)[1].strip() for line in done.stderr.decode().splitlines()
              if line.lower().startswith("grpc-status:")]
    if not status:
        raise RuntimeError(f"No gRPC answer from {address}: {done.stderr.decode().strip()}")
    return int(status[-1]), done.stdout[5:]


def internal_token(session, audience):
    request = (proto_string(1, session.token) + proto_string(3, audience)
               + proto_string(2, session.key.proof("GET", GATEWAY + "/v1/balance", session.token)))
    status, answer = grpc_call(AUTH_GRPC, "org.example.gateway.auth.AuthService/ExchangeToken", request)
    resolved = read_field(answer, 1) if status == 0 else None
    if not resolved:
        raise RuntimeError(f"ExchangeToken for {audience} gave no token (gRPC status {status})")
    return read_field(resolved, 1).decode()


# --- Containers -----------------------------------------------------------------------------------------------------

def psql(database, sql):
    done = subprocess.run(
        ["docker", "exec", "-i", POSTGRES_CONTAINER, "sh", "-c",
         f'psql -U "$POSTGRES_USER" -d {database} -v ON_ERROR_STOP=1 -qAt'], input=sql, capture_output=True, text=True)
    if done.returncode:
        raise SystemExit(f"psql failed on {database}: {done.stderr.strip()}")
    return done.stdout.strip()


def gateway_redis_password():
    if "GATEWAY_REDIS_PASSWORD" in os.environ:
        return os.environ["GATEWAY_REDIS_PASSWORD"]
    for line in (Path(__file__).parent.parent / ".env").read_text().splitlines():
        if line.startswith("GATEWAY_REDIS_PASSWORD="):
            return line.split("=", 1)[1].strip().strip("'\"")
    raise SystemExit("GATEWAY_REDIS_PASSWORD is neither exported nor in .env")


def gateway_redis_keys():
    done = subprocess.run(["docker", "exec", "-e", "REDISCLI_AUTH", GATEWAY_REDIS_CONTAINER, "redis-cli", "--scan"],
                          env={**os.environ, "REDISCLI_AUTH": gateway_redis_password()}, capture_output=True, text=True)
    if done.returncode or "NOAUTH" in done.stdout:
        raise RuntimeError(f"Cannot list the gateway's Redis keys: {done.stderr or done.stdout}")
    return done.stdout.split()


# --- Commands -------------------------------------------------------------------------------------------------------

def seed(_):
    users = ",\n".join(f"('{uid}', '{name}', '{DISPLAY_NAMES[name]}', '{{noop}}{password}', true, true, true, "
                       "true, now(), now())"
                       for name, (uid, password) in USERS.items() if name != "demo-user")
    added_users = psql("auth_db", f"""
        INSERT INTO users (id, username, display_name, password_hash, enabled, account_non_locked,
                           account_non_expired, credentials_non_expired, created_at, updated_at)
        VALUES {users} ON CONFLICT DO NOTHING RETURNING username;""").split()

    accounts = ",\n".join(f"(gen_random_uuid(), '{uid}', '{name}', '{kind}', '{currency}', {balance}, '{status}', "
                          "now(), now())" for uid, name, kind, currency, balance, status in ACCOUNTS)
    # Opening balances come out of WORLD_LIQUIDITY, so every currency still adds up to zero. Two statements, because
    # an UPDATE can't see rows inserted by the statement it is part of.
    added_accounts = psql("ledger_db", f"""
        BEGIN;
        CREATE TEMP TABLE added (name text, currency text, balance numeric) ON COMMIT DROP;
        WITH new AS (
            INSERT INTO accounts (id, user_id, name, type, currency, balance, status, created_at, updated_at)
            VALUES {accounts} ON CONFLICT (user_id, currency) DO NOTHING RETURNING name, currency, balance)
        INSERT INTO added SELECT * FROM new;
        UPDATE accounts w SET balance = w.balance - a.total, version = w.version + 1
        FROM (SELECT currency, sum(balance) total FROM added GROUP BY currency) a
        WHERE w.user_id = '{WORLD}' AND w.currency = a.currency AND a.total <> 0;
        SELECT name || '/' || currency FROM added;
        COMMIT;""").split()
    print("Users added:   ", ", ".join(added_users) or "none, all present")
    print("Accounts added:", ", ".join(added_accounts) or "none, all present")


def request(args):
    if not args.path.startswith("/"):
        raise SystemExit("The path must start with '/'")
    key = args.key or (str(uuid.uuid4()) if args.body is not None else None)
    if key:
        print(f"Idempotency-Key: {key}")
    client = Client()
    session = client.approve(args.user, args.path, args.body, key) if args.approve else client.login(args.user)
    response = session.request(args.method.upper(), args.path, body=args.body, key=key)
    print(f"HTTP {response.status}")
    if location := response.headers.get("Location"):
        print(f"Location: {location}")
    if challenge := response.headers.get("WWW-Authenticate"):
        print(f"WWW-Authenticate: {challenge}")
    try:
        print(json.dumps(response.json(), indent=2, default=str))
    except ValueError:
        print(response.body)
    return response.status >= 400


class Checks:
    def __init__(self):
        self.failed = self.passed = 0

    def section(self, title):
        print(f"\n{title}")

    def that(self, name, ok, seen=""):
        self.passed += bool(ok)
        self.failed += not ok
        print(f"  {'PASS' if ok else 'FAIL'}  {name}" + ("" if ok else f"   got: {seen}"))

    def status(self, name, response, status):
        self.that(name, response.status == status, f"HTTP {response.status} {response.body[:200]}")

    def refused(self, name, response):
        challenge = response.headers.get("WWW-Authenticate") or ""
        self.that(name, response.status == 401 and challenge.startswith("DPoP"),
                  f"HTTP {response.status}, WWW-Authenticate: {challenge or 'missing'}")


def stored_accounts(username):
    rows = psql("ledger_db", "SELECT currency, balance, status FROM accounts "
                             f"WHERE user_id = '{USERS[username][0]}';").splitlines()
    return {c: (Decimal(balance), status) for c, balance, status in (row.split("|") for row in rows)}


def returned_accounts(response):
    if response.status != 200:
        return f"HTTP {response.status} {response.body[:200]}"
    body = response.json()
    return {b["currency"]: (Decimal(b["amount"]), b["status"]) for b in body.get("balances", [body])}


def check(args):
    checks = Checks()
    client = Client()
    alice, bob, carol, dave = (client.login(name) for name in USERS)
    balance = "/v1/balance?currency=USD"

    # Revoked first, so that its 60 seconds pass while the other checks run
    revoked = client.login("demo-user")
    before_revoking = revoked.request("GET", balance)
    client.revoke(revoked)
    revoked_at = time.monotonic()

    checks.section("1. Read path (expected values come from Postgres, so run this while no payments are in flight)")
    for name, session in (("demo-user", alice), ("dev-bob", bob), ("dev-carol", carol)):
        stored = stored_accounts(name)
        if "USD" not in stored:
            raise SystemExit(f"{name} has no USD account. Run 'seed' first.")
        one, every = returned_accounts(session.request("GET", balance)), returned_accounts(
            session.request("GET", "/v1/balance"))
        checks.that(f"{name}: USD balance and status ({stored['USD'][1]})", one == {"USD": stored["USD"]}, one)
        checks.that(f"{name}: all {len(stored)} accounts listed", every == stored, every)
    checks.status("no account in that currency: 404", alice.request("GET", "/v1/balance?currency=RON"), 404)
    checks.status("unknown currency: 400", alice.request("GET", "/v1/balance?currency=XYZ"), 400)
    checks.status("user without accounts: 404", dave.request("GET", "/v1/balance"), 404)

    checks.section("2. Authentication")
    url = GATEWAY + balance
    checks.refused("no credentials", send("GET", url))
    checks.refused("Bearer instead of DPoP", alice.request("GET", balance, scheme="Bearer"))
    checks.refused("made-up token", Session(secrets.token_urlsafe(96), DpopKey()).request("GET", balance))
    proof = alice.key.proof("GET", url, alice.token)
    checks.status("fresh proof: 200", alice.request("GET", balance, proof), 200)
    checks.refused("same proof again", alice.request("GET", balance, proof))
    checks.refused("same proof, other query", alice.request("GET", "/v1/balance?currency=EUR", proof))
    for name, bad in (("proof signed by another key", DpopKey().proof("GET", url, alice.token)),
                      ("proof for another URL", alice.key.proof("GET", GATEWAY + "/other", alice.token)),
                      ("proof for another method", alice.key.proof("POST", url, alice.token)),
                      ("proof for another token", alice.key.proof("GET", url, bob.token)),
                      ("proof 90 seconds old", alice.key.proof("GET", url, alice.token, age=90))):
        checks.refused(name, alice.request("GET", balance, bad))
    checks.status("unknown path: 404 without credentials", send("GET", GATEWAY + "/nothing-here"), 404)

    list_balances = "org.example.gateway.ledger.LedgerService/ListBalances"
    for name, token, status in (("ledger token: OK", internal_token(alice, "ledger-service"), 0),
                                ("no token: UNAUTHENTICATED", None, 16),
                                ("payment-service token: UNAUTHENTICATED", internal_token(alice, "payment-service"), 16)):
        got, _ = grpc_call(LEDGER_GRPC, list_balances, token=token)
        checks.that(f"ledger called directly, {name}", got == status, f"gRPC status {got}")

    keys = gateway_redis_keys()
    checks.that("gateway Redis: token cached under its hash",
                f"phantom-token:ledger-service:{sha256_b64(alice.token)}" in keys, f"{len(keys)} keys, none matching")
    checks.that("gateway Redis: no readable token in any key",
                not any(s.token in key for key in keys for s in (alice, bob, carol, dave)), "a key contains a token")

    # In the dev profile a receiver is known from the first completed transfer on, and that one needs an approval
    for name, receiver in (("demo-user", "dev-bob"), ("dev-bob", "demo-user")):
        result = finish(*pay_approved(client, name, "/v1/transfers", "0.01", USERS[receiver][0]))
        if result != ("COMPLETED", None):
            raise SystemExit(f"The approved first transfer from {name} to {receiver} failed: {result}")

    payment_checks(checks, client, alice, bob)

    if args.outages:
        checks.section("3. Outages")
        ledger_out_of_reach(checks, alice)
        for name, container in (("gateway Redis", GATEWAY_REDIS_CONTAINER), ("ledger Redis", LEDGER_REDIS_CONTAINER)):
            outage(checks, name, container, client.login("demo-user"))

    checks.section("Revocation (waits for up to 65 seconds)")
    thief = client.login("demo-user")
    checks.status("cached for reads", thief.request("GET", balance), 200)
    client.revoke(thief)
    checks.refused("payment refused at once after revoking", thief.pay("/v1/deposits", "1"))
    checks.status("token works before it is revoked", before_revoking, 200)
    while (last := revoked.request("GET", balance)).status != 401 and time.monotonic() - revoked_at < 65:
        time.sleep(1)
    checks.refused(f"revoked token refused, {time.monotonic() - revoked_at:.0f}s after revoking", last)

    print(f"\n{checks.passed} passed, {checks.failed} failed. Not covered: see the unmarked items in "
          "docs/gateway-live-tests.md")
    return checks.failed > 0


def usd(session):
    return Decimal(expect(session.request("GET", "/v1/balance?currency=USD"), 200, "Balance").json()["amount"])


def finish(session, response, timeout=20):
    """Follows a payment until it has ended. Returns (status, failure reason)."""
    if response.status not in (201, 202):
        return f"HTTP {response.status} {response.body[:200]}", None
    payment, started = response.json(), time.monotonic()
    while payment["status"] == "PENDING" and time.monotonic() - started < timeout:
        time.sleep(0.5)
        payment = expect(session.request("GET", response.headers["Location"]), 200, "Payment lookup").json()
    return payment["status"], payment.get("failureReason")


def eventually(condition, timeout=10):
    started = time.monotonic()
    while not (ok := condition()) and time.monotonic() - started < timeout:
        time.sleep(0.5)
    return ok


def total_money():
    return psql("ledger_db", "SELECT currency, sum(balance) FROM accounts GROUP BY currency ORDER BY currency;")


def pay_approved(client, username, path, amount, receiver=None):
    key, body = str(uuid.uuid4()), payment_body(amount, receiver)
    session = client.approve(username, path, body, key)
    return session, session.request("POST", path, body=body, key=key)


def payment_checks(checks, client, alice, bob):
    checks.section("4. Money movement (between the test users)")
    money_before = total_money()
    alice_id, bob_id = USERS["demo-user"][0], USERS["dev-bob"][0]
    done = ("COMPLETED", None)
    a, b = usd(alice), usd(bob)

    result = finish(alice, alice.pay("/v1/deposits", "10.00"))
    checks.that("deposit completes and arrives", (result, usd(alice)) == (done, a + 10), (result, usd(alice), a))
    result = finish(alice, alice.pay("/v1/withdrawals", "4.00"))
    checks.that("withdrawal completes and leaves", (result, usd(alice)) == (done, a + 6), (result, usd(alice), a))

    key = str(uuid.uuid4())
    first = alice.pay("/v1/transfers", "2.5", bob_id, key)
    result, again = finish(alice, first), alice.pay("/v1/transfers", "2.50", bob_id, key)
    seen = (result, usd(alice), usd(bob))
    checks.that("transfer moves the exact amount", seen == (done, a + Decimal("3.5"), b + Decimal("2.5")), seen)
    checks.that("same key again: same payment, paid once",
                again.status == 201 and again.json()["id"] == first.json()["id"] and usd(bob) == b + Decimal("2.5"),
                f"HTTP {again.status} {again.body[:200]}")
    checks.status("same key, other amount: 422", alice.pay("/v1/transfers", "3", bob_id, key), 422)
    result = finish(bob, bob.pay("/v1/transfers", "2.5", alice_id, key))
    checks.that("the same key used by someone else is a separate payment", result == done, result)

    a = usd(alice)
    result = finish(alice, alice.pay("/v1/withdrawals", BANK_DECLINES))
    checks.that("withdrawal the bank refuses: money given back", result == ("FAILED", "DECLINED_BY_BANK")
                and eventually(lambda: usd(alice) == a), (result, usd(alice), a))

    # From the poorer of the two, because the mock risk engine refuses anything above 10,000 before the ledger sees it
    payer, payer_id, payee, payee_id = min(
        (alice, alice_id, bob, bob_id), (bob, bob_id, alice, alice_id), key=lambda p: usd(p[0]))
    balance, no_funds = usd(payer), ("FAILED", "INSUFFICIENT_FUNDS")
    result = finish(payer, payer.pay("/v1/transfers", str(balance + 1), payee_id))
    checks.that("more than the balance: refused, balance untouched", (result, usd(payer)) == (no_funds, balance),
                (result, usd(payer), balance))

    amount = str(balance / 2 + 1)
    with ThreadPoolExecutor(2) as pool:
        results = sorted(pool.map(lambda _: finish(payer, payer.pay("/v1/transfers", amount, payee_id)), range(2)))
    checks.that("two at once that together exceed the balance: only one is paid",
                (results, usd(payer)) == ([done, no_funds], balance - Decimal(amount)), (results, usd(payer), balance))
    if done in results:
        finish(payee, payee.pay("/v1/transfers", amount, payer_id))

    signature_checks(checks, alice, bob, bob_id)
    approval_checks(checks, client, alice, bob_id)

    checks.status("more than the velocity limit: 429", alice.pay("/v1/transfers", "2000000", bob_id), 429)
    checks.status("someone else's payment: 404, even for its receiver",
                  bob.request("GET", f"/v1/payments/{first.json()['id']}"), 404)
    checks.status("transfer to oneself: 400", alice.pay("/v1/transfers", "1", alice_id), 400)
    checks.status("body over 1 KB: 413", alice.request(
        "POST", "/v1/deposits", body=" " * 1025, key=str(uuid.uuid4())), 413)
    checks.status("amount as a number: 400", alice.request(
        "POST", "/v1/deposits", body='{"amount": 10, "currency": "USD"}', key=str(uuid.uuid4())), 400)

    checks.section("7. Books (once the ledger has written everything to Postgres)")
    for name, session in (("demo-user", alice), ("dev-bob", bob)):
        shown = returned_accounts(session.request("GET", "/v1/balance"))
        checks.that(f"{name}: Postgres agrees with the balances shown", eventually(
            lambda: stored_accounts(name) == shown), (shown, stored_accounts(name)))
    checks.that("no money appeared or vanished", eventually(lambda: total_money() == money_before),
                f"{money_before!r} before, {total_money()!r} now")
    unbalanced = psql("ledger_db", """
        SELECT t.reference_id FROM transactions t JOIN postings p ON p.transaction_id = t.id
        GROUP BY t.id HAVING sum(CASE p.direction WHEN 'DEBIT' THEN p.amount ELSE -p.amount END) <> 0;""").split()
    checks.that("every transaction's debits equal its credits", not unbalanced, unbalanced)


def signature_checks(checks, alice, bob, bob_id):
    """The gateway passes signatures on unchecked, so every refusal here comes from payment-service."""
    checks.section("5. Signed payments")
    path, url = "/v1/transfers", GATEWAY + "/v1/transfers"
    small = json.dumps({"receiverId": bob_id, "amount": "1", "currency": "USD"})
    large = small.replace('"1"', '"900"')
    cash, key, before = '{"amount": "1", "currency": "USD"}', str(uuid.uuid4()), usd(alice)

    def digest_of(body):
        return {"Content-Digest": alice.key.sign_payment(url, body, key)["Content-Digest"]}

    signed = alice.key.sign_payment(url, small, key)
    for name, args in (
            ("not signed", {"body": small, "signature": {}}),
            ("amount changed after signing", {"body": large, "signature": signed | digest_of(large)}),
            ("signature reused with a new idempotency key",
             {"body": small, "signature": signed, "key": str(uuid.uuid4())}),
            ("signed by another user's key", {"body": small, "signature": bob.key.sign_payment(url, small, key)}),
            ("signed 90 seconds ago", {"body": small, "signature": alice.key.sign_payment(url, small, key, age=90)})):
        checks.status(f"{name}: 400", alice.request("POST", path, **{"key": key, **args}), 400)
    checks.status("deposit sent as a withdrawal: 400", alice.request(
        "POST", "/v1/withdrawals", body=cash, key=key,
        signature=alice.key.sign_payment(GATEWAY + "/v1/deposits", cash, key)), 400)
    checks.that("none of them moved money", usd(alice) == before, (usd(alice), before))

    result = finish(alice, alice.request("POST", path, body=small, key=key, signature=signed))
    checks.that("the original still goes through with that key", result == ("COMPLETED", None), result)
    saved = psql("payment_db", f"""
        SELECT s.public_key::json->>'x' FROM payment_signatures s JOIN payments p ON p.id = s.payment_id
        WHERE p.idempotency_key = '{key}';""")
    checks.that("the signature is kept with the payment", saved == alice.key.jwk["x"], saved)


def approval_checks(checks, client, alice, bob_id):
    checks.section("6. Approved payments")
    path, carol_id = "/v1/transfers", USERS["dev-carol"][0]  # her account is closed, so she always stays new
    small, key = payment_body("1", carol_id), str(uuid.uuid4())

    def needs_approval(name, response):
        checks.that(name, response.status == 403 and response.json().get("code") == "approval_required",
                    f"HTTP {response.status} {response.body[:200]}")

    needs_approval("new receiver: 403 approval_required", alice.request("POST", path, body=small, key=key))
    needs_approval("large amount to a known receiver: 403 approval_required", alice.pay(path, "600000", bob_id))

    cancelled = ApprovalPage(decision="cancel")
    session = client.answer_page("demo-user", path, small, key, cancelled)
    checks.that("the page shows the receiver's name and the amount",
                "Carol Demo" in cancelled.shown[0] and "1.00 USD" in cancelled.shown[0], cancelled.shown[0][-900:])
    checks.that("cancelled: no token", session is None, "a token")

    corrected = ApprovalPage(passwords=("wrong", None))
    session = client.answer_page("demo-user", path, small, key, corrected)
    checks.that("a wrong password approves nothing, the right one does",
                session and "not correct" in corrected.shown[1], "no second page, or no token")

    needs_approval("approval used with another key: 403",
                   session.request("POST", path, body=small, key=str(uuid.uuid4())))
    needs_approval("approval used for another amount: 403",
                   session.request("POST", path, body=payment_body("2", carol_id), key=key))
    first = session.request("POST", path, body=small, key=key)
    again = session.request("POST", path, body=small, key=key)
    checks.that("the approved payment is accepted, and only once",
                first.status in (201, 202) and again.status in (201, 202) and first.json()["id"] == again.json()["id"],
                f"HTTP {first.status} {first.body[:100]}, then HTTP {again.status} {again.body[:100]}")
    saved = psql("payment_db", f"SELECT approved FROM payments WHERE idempotency_key = '{key}';")
    checks.that("it is saved as approved", saved == "t", saved)


def ledger_out_of_reach(checks, session):
    """Pauses Debezium, so a payment doesn't get to the ledger. For the caller that looks like a stopped ledger."""
    subprocess.run(["docker", "pause", DEBEZIUM_CONTAINER], check=True, capture_output=True)
    try:
        started = time.monotonic()
        response = session.pay("/v1/transfers", "1", USERS["dev-bob"][0])
        took = time.monotonic() - started
        checks.that("ledger out of reach: 202 after about 2s", response.status == 202 and 1.8 < took < 4,
                    f"HTTP {response.status} after {took:.1f}s")
    finally:
        subprocess.run(["docker", "unpause", DEBEZIUM_CONTAINER], check=True, capture_output=True)
    result = finish(session, response, timeout=60)
    checks.that("ledger back: the payment completes by itself", result == ("COMPLETED", None), result)


def outage(checks, name, container, session):
    path = "/v1/balance?currency=USD"
    checks.status(f"{name} up: 200", session.request("GET", path), 200)
    subprocess.run(["docker", "stop", container], check=True, capture_output=True)
    try:
        started = time.monotonic()
        response = session.request("GET", path)
        took = time.monotonic() - started
        checks.that(f"{name} down: 503 within 2s", response.status == 503 and took < 2,
                    f"HTTP {response.status} after {took:.1f}s")
    finally:
        subprocess.run(["docker", "start", container], check=True, capture_output=True)
    started = time.monotonic()
    while (response := session.request("GET", path)).status != 200 and time.monotonic() - started < 30:
        time.sleep(0.5)
    checks.status(f"{name} back: 200 without restarting a service", response, 200)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(required=True, metavar="command")

    commands.add_parser("seed", help="add the test users and accounts").set_defaults(run=seed)

    one = commands.add_parser("request", help="log in and send one request")
    one.add_argument("method")
    one.add_argument("path")
    one.add_argument("--user", choices=USERS, default="demo-user")
    one.add_argument("--body", help="JSON to send")
    one.add_argument("--key", help="Idempotency-Key, by default a new one for every request with a body")
    one.add_argument("--approve", action="store_true", help="approve the payment first, as its user")
    one.set_defaults(run=request)

    every = commands.add_parser("check", help="run the live checks")
    every.add_argument("--outages", action="store_true", help="also pause Debezium and restart each Redis container")
    every.set_defaults(run=check)

    args = parser.parse_args()
    try:
        sys.exit(bool(args.run(args)))
    except urllib.error.URLError as e:
        sys.exit(f"Cannot reach a service: {e.reason}. Are gateway-service and authorization-service running?")


if __name__ == "__main__":
    main()
