# Gateway live tests

Sections 1-3 run once `feature/gateway-read-path` is finished, the rest as its features land. Run with every service and the docker-compose infrastructure up, and repeat it all before `feature/gateway-microservice` goes to `main`.
Automated tests cover most of these rules in isolation; this list checks that the real services agree with each other.

## Setup

- [ ] All containers healthy; all four services start with no config beyond `.env`
- [ ] A test client that can do the full login (PAR, PKCE, `private_key_jwt`, JWKS on `:8090`) and sign a new DPoP proof
      per request. **Does not exist yet**: today that code lives only in authorization-service's tests
- [ ] Two users (A, B) with known UUIDs; ledger accounts whose `user_id` equals them: A with USD and EUR, B with USD
- [ ] System accounts `PENDING_WITHDRAWAL` and `WORLD_LIQUIDITY` for each currency used

## 1. Read path (PR A)

- [ ] Log in as A, `GET /balance?currency=USD` → 200 with A's balance
- [ ] Same request as B → B's balance, never A's
- [ ] A asks for RON (no account) → 404; an unknown currency → 400
- [ ] Freeze A's account in the database → 200 with status `FROZEN`
- [ ] Account added by SQL while the ledger is running → correct balance, not 0
- [ ] `GET /balance` without a currency → all of A's balances, closed accounts included; 404 for a user with none

## 2. Authentication

- [ ] No token, `Bearer` instead of `DPoP`, made-up token → 401 with a `WWW-Authenticate: DPoP` header
- [ ] Same proof sent twice → second is 401
- [ ] Proof signed by another key, for another URL or method, or older than 60s → 401
- [ ] Revoke the token → rejected within 60s (the internal token's lifetime)
- [ ] Unknown path → 404, and nothing reaches authorization-service
- [ ] Call the ledger's gRPC port directly: no token, then a `payment-service` token → both `UNAUTHENTICATED`
- [ ] Gateway Redis holds no readable client token in its keys
- [ ] Rotate the signing key → new tokens work without restarting the ledger

## 3. Outages (stop one thing, check, start it, check recovery without restarts)

- [ ] authorization-service down → a cached token works until it expires, a new one gets 503
- [ ] gateway Redis down → 503 in under a second
- [ ] ledger Redis down → `/balance` gives 503, not 504, and never an old balance
- [ ] ledger-service down → 503
- [ ] Postgres down → 503, or 504 if the ledger is still waiting for a connection
- [ ] Wrong `gateway-redis` password in the healthcheck → container turns unhealthy

## 4. Money movement (PR B)

- [ ] Deposit, then transfer A → B: both balances change by the exact amount
- [ ] Balance is right immediately after a transfer and unchanged once it is flushed to Postgres
- [ ] Transfer more than the balance → rejected, balances untouched
- [ ] Withdrawal that succeeds, and one the bank fails: money reserved, then settled or given back
- [ ] Same `Idempotency-Key` twice → one transfer; same key with another body → 422; while in flight → 409
- [ ] B reuses A's idempotency key → treated as a separate request
- [ ] Two transfers at once that together exceed the balance → only one succeeds
- [ ] Kill the ledger mid-transfer, restart → applied exactly once
- [ ] Velocity limit reached → refused

## 5. Tamper resistance (PR C)

- [ ] Signed transfer with the amount or receiver changed afterwards → refused
- [ ] Consent screen shows the exact amount and receiver
- [ ] Approval for one transfer used for a different one → refused

## 6. After every run

- [ ] For every account: Redis `snapshot + pending delta` equals the Postgres balance. A known gap: a transaction that
      ends up in the ledger's stream DLQ leaves its delta in Redis
- [ ] Postings balance: total debits equal total credits per currency
- [ ] No tokens or proofs in any service's log
- [ ] One request can be followed across services in the traces (tracing PR)
- [ ] Load test against the ~3k TPS target, then tune the placeholder gRPC deadlines
