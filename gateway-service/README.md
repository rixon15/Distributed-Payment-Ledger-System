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
    C->>G: GET /balance (Authorization: DPoP token, DPoP: proof)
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

The proof is verified and its `jti` recorded on every request, whether or not the token was cached.

## API

| Request | Answer |
|---|---|
| `GET /balance?currency=USD` | the caller's account in that currency, 404 if there is none |
| `GET /balance` | `{"balances": [...]}`, every account of the caller including closed ones, 404 if there are none |

The user is always taken from the verified token, never from the request. Errors are RFC 9457 problem details:

| Status | Meaning |
|---|---|
| 401 | the token or proof was refused; `WWW-Authenticate: DPoP` names which |
| 404 | unknown path, or nothing found |
| 502 | an internal service gave an unexpected answer, including a refused internal token (not the client's fault, so never 401) |
| 503 | Redis or an internal service is unavailable |
| 504 | an internal service missed its deadline |

## Adding a route

`gateway.routes.<service>=<path prefixes>` maps paths to the service they are for, which is also the audience of the
exchanged token. A mistake here can't open a hole:

- a path with no mapping answers 404 before any token or Redis work;
- a controller with no mapping stops startup;
- each gRPC client refuses to send a token minted for another service.

## Threat model

Covers the read path. What the called service checks is in the [auth-starter's threat model](../auth-starter/README.md#threat-model).

| Attacker / failure | Stopped by | Notes |
|---|---|---|
| Steals an access token | DPoP: every request needs a proof signed by the key the token is bound to | presenting it as `Bearer` is refused |
| Replays a captured request | `jti` remembered for 120s | a proof is accepted from 60s before to 60s after its `iat`, so a shorter memory would leave a gap |
| Uses a captured proof for another request | `htm`, `htu` and `ath` checks | the query string isn't signed (RFC 9449 excludes it from `htu`), so the replay check is what protects it |
| Spoofs the `Host` header to make a proof match | `htu` is compared with the configured `gateway.public-base-url` | |
| Picks a weak signature algorithm | allowlist: PS256 and ES256 | as FAPI 2.0 requires |
| Uses a revoked token | internal token lifetime | **up to 60s late**, see [Revocation](#revocation) |
| Asks for another user's balance | no request field names a user | |
| Reads the gateway's Redis | client tokens are stored only as hashes | **partly**: cached internal JWTs are readable, and usable for up to 60s (plus 30s clock skew) by someone who can also reach a service's gRPC port |
| Redis outage | requests get 503 | without it a replay can't be detected |
| Redis loses recent writes in a crash | nothing | append-only file with the default one-second sync, so about a second of `jti`s may be replayable |
| authorization-service outage | cached tokens work until they expire, the rest get 503 | |
| Calls `ExchangeToken` from inside the network | **not yet stopped**, mTLS is planned | needs a fresh token and proof; authorization-service doesn't check for replay, so the pair yields a JWT for any audience while the proof is fresh |
| Floods made-up tokens | **not yet stopped**, rate limits are planned | each one costs an exchange call and a database lookup |

### Revocation

Revoking a token, or disabling its user, stops new exchanges at once. An internal token already issued keeps working
until it expires, at most 60 seconds later. That is accepted for reads: closing the gap means asking
authorization-service on every request, which gives up the cache and makes every request depend on it. A shorter
`internal-token.ttl` in authorization-service narrows the gap at the cost of more exchanges. Whether money movement can
accept the same window is decided with the write path.

## Running

Needs `gateway-redis` from the root `docker-compose.yaml`, authorization-service (`:9090`) and ledger-service (`:9091`).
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
tools/devclient.py request GET '/balance?currency=USD'
```

Tests need Docker: `./mvnw -pl gateway-service -am verify`. Checks against the real services are listed in
[docs/gateway-live-tests.md](../docs/gateway-live-tests.md), and `tools/devclient.py check` runs most of them.
