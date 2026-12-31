# Gateway live tests

Sections 1-3 run once `feature/gateway-read-path` is finished, the rest as its features land. Run with every service and
the docker-compose infrastructure up, and repeat it all before `feature/gateway-microservice` goes to `main`.
Automated tests cover most of these rules in isolation; this list checks that the real services agree with each other.

Items marked **auto** are run by `tools/devclient.py check` (**auto\*** needs `--outages`, which stops and
restarts the two Redis containers). The rest are done by hand.

## Setup

- [ ] All containers healthy; all four services start with no config beyond `.env`
- [ ] `tools/devclient.py seed` adds the users and accounts, and can be repeated safely:

| User | Accounts |
|---|---|
| `demo-user` | USD, EUR |
| `dev-bob` | USD |
| `dev-carol` | EUR (frozen), USD (closed) |
| `dev-dave` | none |

`tools/devclient.py request GET '/balance?currency=USD' --user dev-bob` logs in and sends a single request.

## 1. Read path (PR A)

- [ ] **auto** Each user gets their own balance and status, matching Postgres, frozen account included
- [ ] **auto** Without a currency → all of the user's accounts, closed ones included; 404 for a user with none
- [ ] **auto** No account in that currency → 404; unknown currency → 400
- [ ] Account added by SQL while the ledger is running → correct balance, not 0 (run `seed` with the ledger up)

## 2. Authentication

- [ ] **auto** No token, `Bearer` instead of `DPoP`, made-up token → 401 with a `WWW-Authenticate: DPoP` header
- [ ] **auto** Same proof sent twice, also with another query → second is 401
- [ ] **auto** Proof signed by another key, for another URL, method or token, or older than 60s → 401
- [ ] **auto** Revoke the token → rejected within 60s (the internal token's lifetime)
- [ ] **auto** Unknown path → 404 without credentials
- [ ] **auto** Call the ledger's gRPC port directly: no token, then a `payment-service` token → both `UNAUTHENTICATED`
- [ ] **auto** Gateway Redis holds no readable client token in its keys
- [ ] Rotate the signing key → new tokens work without restarting the ledger (each side is covered by an automated test:
      `TokenExchangeIntegrationTest` and the auth-starter's `JwksSourceIntegrationTest`)

## 3. Outages (stop one thing, check, start it, check recovery without restarts)

- [ ] **auto\*** gateway Redis down → 503 in under two seconds
- [ ] **auto\*** ledger Redis down → `/balance` gives 503, not 504, and never an old balance
- [ ] authorization-service down → a cached token works until it expires, a new one gets 503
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
