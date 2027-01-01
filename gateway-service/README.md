# gateway-service

The only public API entry point. It accepts opaque, DPoP-bound access tokens from clients, exchanges them for
short-lived internal JWTs, and calls the internal services over gRPC. Holds no user data and can't sign tokens.

Login is deliberately not here: clients talk to `authorization-service` directly, so the gateway never sees a password.

## How a request is handled

```mermaid
sequenceDiagram
    participant C as Client
    participant G as gateway-service
    participant R as Redis
    participant A as authorization-service
    participant L as ledger-service
    C->>G: GET /v1/balance (Authorization: DPoP token, DPoP: proof)
    G->>G: path to audience, 404 if unmapped
    G->>R: internal token for (audience, sha256(token))?
    opt not cached
        G->>A: ExchangeToken(token, proof, audience)
        A-->>G: internal JWT for that audience, at most 60s
        G->>R: cache until the JWT expires
    end
    G->>G: verify the DPoP proof against the token's key
    G->>R: record the proof's jti, refuse if seen before
    G->>L: gRPC call with the internal JWT
    L-->>G: balance
    G-->>C: 200
```

The proof is verified and its `jti` recorded on every request, whether or not the token was cached. Only reads use the
cache: a request that can move money always asks authorization-service.

## API

[openapi.yaml](openapi.yaml) describes every endpoint, field and answer. It is generated from the controllers, and
`OpenApiSpecTest` fails when the two differ, so an API change always shows up in the diff. After an intended change:

```bash
./mvnw -pl gateway-service -am test -Dtest=OpenApiSpecTest -Dsurefire.failIfNoSpecifiedTests=false -Dopenapi.update=true
```

The running gateway doesn't serve it.

| Request | Answer |
|---|---|
| `GET /v1/balance?currency=USD` | the caller's account in that currency, 404 if there is none |
| `GET /v1/balance` | `{"balances": [...]}`, every account of the caller including closed ones, 404 if there are none |
| `POST /v1/transfers` | pays another user: `{"receiverId": "<uuid>", "amount": "10.50", "currency": "USD"}` |
| `POST /v1/deposits`, `POST /v1/withdrawals` | moves money between the caller's bank and balance: `{"amount": "10.50", "currency": "USD"}` |
| `GET /v1/payments/{id}` | one of the caller's own payments; anyone else's is a 404. `updatedAt` equals `createdAt` until the payment has ended |

The user is always taken from the verified token, never from the request.

### Payments

Every `POST` must be [signed](#signed-payments) and needs an `Idempotency-Key` header: a new random value for each payment the user wants to make, and the
same one whenever that request is repeated.

| Answer | Meaning |
|---|---|
| 201 | the payment has ended. `status` says how: `COMPLETED`, or `FAILED` with a `failureReason` |
| 202 | still `PENDING` after 2 seconds; poll the `Location` header |
| 403 `approval_required` | the user must [approve this payment](#approved-payments) first. Nothing was saved |
| 422 `idempotency_key_reused` | the key belongs to a different request |
| 429 `payment_limit_reached` | too many payments, or too much money, in a short time. Nothing was saved, so the same key may be used again later |
| 503, 504 or 500 with `payment_outcome_unknown` | **the payment may exist.** Repeat the request with the same key: it returns the payment or creates it. A new key could pay twice |

A failed payment is not an HTTP error: the request was handled, and the payment exists and can be looked up. The
client doesn't choose the wait, since every waiting request holds resources here and in payment-service.

Request bodies are read strictly: unknown fields, repeated fields and amounts sent as numbers are refused. Many JSON
libraries read numbers as floating point, which can't hold every amount exactly.

### Signed payments

The client signs each payment with its DPoP key, as HTTP Message Signatures (RFC 9421). payment-service checks it and
reads the payment from the signed bytes, so a compromised gateway can't change, multiply or hold back a payment.

```
POST /v1/transfers
Idempotency-Key: 5f0c...
Content-Digest: sha-256=:<base64 of the body's hash>:
Signature-Input: sig1=("@method" "@target-uri" "content-digest" "idempotency-key");created=1798718400;tag="payment-request"
Signature: sig1=:<base64>:
```

- Exactly these four parts must be signed. Each closes a hole: without the URL, a deposit could be sent as a
  withdrawal, since their bodies are identical; without the key, one signature could pay many times.
- P-256 keys sign with ES256, RSA keys with PS256. `keyid` is optional and must be the key's thumbprint. Any other
  parameter or a second signature is refused, because ignoring it would ignore something the client meant.
- A signature is accepted for 60 seconds. To repeat a request later, sign it again with the same `Idempotency-Key`.
- The gateway doesn't check the signature, only that the headers are there and the digest is right. An attacker in
  control of the gateway would skip that check, and payment-service's is the one that counts.
- The signed request is stored with the payment in `payment_signatures`. It proves which key signed. That the key
  belonged to the user rests on our own records.

The draft FAPI 2.0 profile for HTTP signatures also wants `Authorization` and `DPoP` signed. They aren't, because
payment-service would need the client's access token to check them. The signature is tied to the token another way:
payment-service only accepts the key that authorization-service named in the internal token (`cnf.jkt`).

### Approved payments

A signature proves that the client's key asked for a payment, not that the user wanted it. So the user must approve
some payments with their password, on a page of authorization-service that shows the exact amount and receiver:

- every transfer to a new receiver, which is anyone without a completed transfer from this user at least 24 hours ago;
- every transfer or withdrawal that takes the unapproved total of the last 24 hours above 2,000 per currency. The
  total and not the single amount, or a large payment could be split into small ones.

payment-service decides this (`ApprovalPolicy`, `app.approval.*`), so a compromised gateway can't skip it. An approval
doesn't lift the [velocity limits](../README.md#velocity-limits): someone who is being deceived approves too.

```mermaid
sequenceDiagram
    participant U as User
    participant C as Client
    participant G as gateway-service
    participant A as authorization-service
    participant P as payment-service
    C->>G: POST /v1/transfers, signed, key K
    G->>P: SubmitPayment
    P-->>C: 403 approval_required, nothing saved
    C->>A: PAR with authorization_details: this payment, key K
    C->>U: open the authorization page
    A->>U: "500.00 EUR to Anna Example", asks for the password
    U->>A: Approve
    A-->>C: new access token that carries the approval
    C->>G: the same request, key K, with the new token and signed by its key
    G->>A: ExchangeToken
    A-->>G: internal JWT with authorization_details
    G->>P: SubmitPayment
    P->>P: approval equals the signed payment?
    P-->>C: 201 or 202
```

The client sends the approval request (RFC 9396) with its pushed authorization request:

```json
[{"type": "transfer", "idempotencyKey": "5f0c...", "receiverId": "<uuid>", "amount": "500.00", "currency": "EUR"}]
```

`type` is `transfer` or `withdrawal`, which has no `receiverId`. Exactly one payment can be asked for at a time.

- **It works once.** The approval names the payment's idempotency key, and payment-service saves only one payment per
  user and key. Sending it again returns the same payment.
- **It can be used for 5 minutes** after the user's decision (`payment-approval.ttl`). Refreshing the token doesn't
  extend that.
- **The password is asked for every time**, even though the user is logged in. Otherwise whoever has the browser
  session could approve with one click. A second factor is planned.
- **The page belongs to authorization-service**, so a compromised client can't show one payment and request another.
- The page shows the receiver's name to whoever is about to pay them. That lets someone who knows a user's id look up
  their name, which is accepted: checking the name is what protects against paying the wrong person.

### Size limits

| Part | Limit | Above it |
|---|---|---|
| body | 1 KB (`gateway.max-body-size`), a transfer is about 150 bytes | 413. Refused before authentication if the size is declared, otherwise counted while it is read |
| all headers together | 8 KB (`server.max-http-request-header-size`), a proof and a signature with an RSA key take 2 to 3 KB | 400 from Tomcat |

### Errors

Errors are RFC 9457 problem details:

| Status | Meaning |
|---|---|
| 400 | invalid request; `errors` lists every wrong field. Also a missing or refused signature |
| 401 | the token or proof was refused; `WWW-Authenticate: DPoP` names which |
| 403 | the user must approve the payment first |
| 404 | unknown path, or nothing found |
| 413 | the request body is too large |
| 502 | an internal service gave an unexpected answer, including a refused internal token (not the client's fault, so never 401) |
| 503 | Redis or an internal service is unavailable |
| 504 | an internal service missed its deadline |

### Circuit breakers

Each internal service has its own circuit breaker (`gateway.circuit-breaker.*`). When half of the last 20 calls to a
service failed, the gateway stops calling it for 10 seconds and answers 503 with a `Retry-After` header at once. Then
it lets 3 calls through to decide whether to go back to normal.

- Only `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `INTERNAL` and `UNKNOWN` count as failures. Refusals such as "not found" or
  "limit reached" don't, or one client could cut off everyone else by sending bad requests.
- A payment refused this way still says `payment_outcome_unknown`: this request was never sent, but it may repeat one
  that was.
- With authorization-service's breaker open, reads with a cached token keep working.
- State changes are logged, and `resilience4j.circuitbreaker.*` metrics show the state of each breaker.

The gateway never repeats a call by itself, since that would add load to a service that is already struggling.

## Adding a route

`gateway.routes.<service>=<path prefixes>` maps paths to the service they are for, which is also the audience of the
exchanged token. A mistake here can't open a hole:

- a path with no mapping answers 404 before any token or Redis work;
- a controller with no mapping stops startup;
- each gRPC client refuses to send a token minted for another service.

## Threat model

What the called service checks is in the [auth-starter's threat model](../auth-starter/README.md#threat-model).

| Attacker / failure | Stopped by | Notes |
|---|---|---|
| Steals an access token | DPoP: every request needs a proof signed by the key the token is bound to | presenting it as `Bearer` is refused |
| Replays a captured request | `jti` remembered for 120s | a proof is accepted from 60s before to 60s after its `iat`, so a shorter memory would leave a gap |
| Uses a captured proof for another request | `htm`, `htu` and `ath` checks | the query string isn't signed (RFC 9449 excludes it from `htu`), so the replay check is what protects it |
| Spoofs the `Host` header to make a proof match | `htu` is compared with the configured `gateway.public-base-url` | |
| Picks a weak signature algorithm | allowlist: PS256 and ES256 | as FAPI 2.0 requires |
| Uses a stolen session to drain an account | [approvals](#approved-payments) with the user's password, and [velocity limits](../README.md#velocity-limits) | small payments to known receivers still go through |
| Uses an approval for another payment, or twice | it names the receiver, amount and idempotency key | |
| Invents an approval inside a compromised gateway | it is part of the internal token, which only authorization-service can sign | |
| Knows the user's password, or talks them into approving | velocity limits | **partly**: a second factor is planned, and nothing technical stops a deceived user |
| Guesses the password on the approval page | **not yet stopped**, login limits are planned | every wrong one is logged with `SECURITY:` |
| Uses a revoked token | a new exchange for every payment, internal token lifetime for reads | reads **up to 60s late**, see [Revocation](#revocation) |
| Asks for another user's balance, or pays with their money | no request field names the caller | |
| Probes for other users' payments | same 404 as for a missing one | payment-service logs the attempt |
| Hides a second amount in a request | strict JSON | |
| Sends huge requests | [size limits](#size-limits) | the number of requests is **not yet limited**, rate limits are planned |
| Changes, repeats or holds back a payment inside a compromised gateway | [client signatures](#signed-payments), checked by payment-service | it can still refuse payments, lie about results, and read what passes through |
| Reads the gateway's Redis | client tokens are stored only as hashes | **partly**: cached internal JWTs are readable, and usable for up to 60s (plus 30s clock skew) by someone who can also reach a service's gRPC port |
| Redis outage | requests get 503 | without it a replay can't be detected |
| Redis loses recent writes in a crash | nothing | append-only file with the default one-second sync, so about a second of `jti`s may be replayable |
| A slow or failing internal service ties up the gateway | deadlines, and a [circuit breaker](#circuit-breakers) per service | |
| authorization-service outage | cached tokens work until they expire, the rest get 503 | |
| Calls `ExchangeToken` from inside the network | **not yet stopped**, mTLS is planned | needs a fresh token and proof; authorization-service doesn't check for replay, so the pair yields a JWT for any audience while the proof is fresh |
| Floods made-up tokens | **not yet stopped**, rate limits are planned | each one costs an exchange call and a database lookup |

### Revocation

Revoking a token, or disabling its user, stops new exchanges at once. An internal token already issued keeps working
until it expires, at most 60 seconds later. That is accepted for reads: closing the gap means asking
authorization-service on every request, which gives up the cache and makes every request depend on it. A shorter
`internal-token.ttl` in authorization-service narrows the gap at the cost of more exchanges.

Payments don't accept that window. They never use the cache, so a revoked token is refused at once. The price is that
no payment can be made while authorization-service is down.

## Running

Needs `gateway-redis` from the root `docker-compose.yaml`, authorization-service (`:9090`), ledger-service (`:9091`) and
payment-service (`:9093`).
Settings come from the root `.env`, like in the other services:

```bash
./mvnw -pl gateway-service -am install -DskipTests
./mvnw -pl gateway-service spring-boot:run
```

| Variable | Default | |
|---|---|---|
| `GATEWAY_REDIS_PASSWORD` | none, startup fails without it | |
| `GATEWAY_REDIS_HOST_PORT` | `6380` | |
| `GATEWAY_PUBLIC_BASE_URL` | `http://localhost:8080` | the URL clients use, and so what their proofs must be signed for |

Every request needs a login and a signed proof, which `tools/devclient.py` takes care of:

```bash
tools/devclient.py seed
tools/devclient.py request GET '/v1/balance?currency=USD'
tools/devclient.py request POST /v1/withdrawals --body '{"amount": "10", "currency": "USD"}' --approve
```

Tests need Docker: `./mvnw -pl gateway-service -am verify`. Checks against the real services are listed in
[docs/gateway-live-tests.md](../docs/gateway-live-tests.md), and `tools/devclient.py check` runs most of them.
