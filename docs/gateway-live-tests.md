# Gateway live tests

Sections 1-3 run once `feature/gateway-read-path` is finished, the rest as its features land. Run with every service and
the docker-compose infrastructure up, and repeat it all before `feature/gateway-microservice` goes to `main`.
Automated tests cover most of these rules in isolation; this list checks that the real services agree with each other.

Items marked **auto** are run by `tools/devclient.py check` (**auto\*** needs `--outages`, which pauses
Debezium and restarts the two Redis containers). The rest are done by hand.

## Setup

- [ ] All containers healthy; all four services start with no config beyond `.env`
- [ ] `tools/devclient.py seed` adds the users and accounts, and can be repeated safely:

| User | Accounts |
|---|---|
| `demo-user` | USD, EUR |
| `dev-bob` | USD |
| `dev-carol` | EUR (frozen), USD (closed) |
| `dev-dave` | none |

`tools/devclient.py request GET '/v1/balance?currency=USD' --user dev-bob` logs in and sends a single request.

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
- [ ] **auto\*** ledger Redis down → `/v1/balance` gives 503, not 504, and never an old balance
- [ ] authorization-service down → a cached token works until it expires, a new one gets 503
- [ ] ledger-service down → 503
- [ ] ...and after 20 balance requests the answers carry `Retry-After: 10`, the gateway logs `CLOSED to OPEN` once, and
      payments are still accepted. Start the ledger → balances work again within about 10 seconds
- [ ] Postgres down → 503, or 504 if the ledger is still waiting for a connection
- [ ] Wrong `gateway-redis` password in the healthcheck → container turns unhealthy

## 4. Money movement (PR B)

- [ ] **auto** Deposit, withdrawal, then transfer A → B: balances change by the exact amount, as soon as the payment
      is reported as completed
- [ ] **auto** Balances unchanged once the ledger has flushed them to Postgres
- [ ] **auto** Transfer more than the balance → `FAILED` with `INSUFFICIENT_FUNDS`, balance untouched
- [ ] **auto** Withdrawal the bank refuses (the mock bank refuses exactly 13.13): money reserved, then given back
- [ ] **auto** Same `Idempotency-Key` twice → same payment, paid once; same key with another body → 422
- [ ] **auto** B reuses A's idempotency key → a separate payment
- [ ] **auto** Looking up someone else's payment → 404
- [ ] ...and payment-service logged a `SECURITY:` line for it
- [ ] **auto\*** Ledger out of reach → transfer answers 202 after about two seconds, and completes once it is back
- [ ] payment-service down → 503 with `payment_outcome_unknown`; repeating with the same key afterwards pays once
- [ ] **auto** Revoke the token → the next payment is refused at once, not after 60s
- [ ] **auto** Two transfers at once that together exceed the balance → only one succeeds
- [ ] Bank silent (point `app.bank.url` at a closed port, shorten `app.recovery.*`): a withdrawal ends up in
      `review list`, the client still sees `PENDING`; `approve` and `reject` leave the right balances
- [ ] Kill the ledger mid-transfer, restart → applied exactly once
- [ ] **auto** Body over 1 KB → 413
- [ ] **auto** More money than the limit allows → 429 (the `dev` profile's limits are far higher than the defaults)

## 5. Tamper resistance (PR C)

- [ ] **auto** Unsigned, changed after signing, reused with a new idempotency key, signed by someone else, older than
      60s, or a deposit sent as a withdrawal → 400, no money moved
- [ ] **auto** The untouched request still goes through, and its signature is stored in `payment_signatures`
- [ ] `payment-service` logged a `SECURITY:` line for each refused signature

## 6. Approved payments (PR C)

- [ ] **auto** New receiver, or a large amount to a known one → 403 `approval_required`
- [ ] **auto** The approval page shows the exact amount and the receiver's name
- [ ] **auto** Cancelled → no token; wrong password → asked again
- [ ] **auto** Approval used with another key or amount → 403; used twice → the same payment
- [ ] Approve, wait 5 minutes, then pay → 403
- [ ] Look at the page in a browser, on a phone-sized window too
- [ ] `authorization-service` logged a `SECURITY:` line for the wrong password

## 7. After every run

- [ ] For every account: Redis `snapshot + pending delta` equals the Postgres balance. A known gap: a transaction that
      ends up in the ledger's stream DLQ leaves its delta in Redis
- [ ] **auto** Postings balance: debits equal credits in every transaction
- [ ] **auto** The sum of all balances is the same as before the run
- [ ] No tokens or proofs in any service's log
- [ ] One request can be followed across services in the traces (tracing PR)
- [ ] Load test against the ~3k TPS target, then tune the placeholder gRPC deadlines
