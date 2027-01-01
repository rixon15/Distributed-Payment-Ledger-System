# Distributed Payment & Ledger System

A high-throughput, event-driven payment processing system designed to guarantee consistency, idempotency, and financial
integrity at scale.

# Overview

This project simulates a production-grade financial system capable of handling concurrent transactions while preventing
double spending through:

* **Event-driven microservices**
* **Redis-backed soft-state validation**
* **Transactional Outbox + CDC (Debezium)**
* **Strict double-entry accounting**

It models real-world constraints like:

* **partial failures**
* **distributed consistency**
* **external system orchestration**

## Core Design Principles

* **Consistency over convenience** → Financial correctness is non-negotiable
* **Asynchronous by default** → Decoupled services via Kafka
* **Idempotent everywhere**  → Safe retries under failure
* **Throughput optimized** → Avoid DB bottlenecks with Redis staging

# Architecture

![System Architecture](https://kroki.io/plantuml/svg/eNqNVM1q20AQvu9TDD60ySEp9FhKifwDDTVE2Ka99DJeTexFq11lf0ycUuiz9NH6JJ1dSY7tpFAfhGbm-775tW58QBdio4WvlWnRYQPSNq01ZMIy7DUBB98fRbUyFPYtgXVha48CU7rHqMOKHkOh1cY0rACSH-SEaFHWuCEYlXGtlYTb5GahEfwQwD-UwToYTbRKrKJtR4AeZDbFzyP-7DERUUPp7E5V5PwgcSgbRgvla5iZDZeadRzb55gxmhqK8jYD1mycpCmd2mEgmOjoOeErOUrc5w6X5HZK0ndzUcSwhT-_fsNtRQwLZOQ-23dObskHh0FZc5kTth37XHRO1YbckeZX1KrKvKxUWh-U2eT3JYWgKal0kjpzRZZkCq7RcyMLqpRnobmVte949p6rDqm7ZE6pim2n4BL2jD-0OR2zSG90OncxrO3joZ1qfcbse8nEQkobB-LKofG8cG7qpVLXBYudj2ZKa3pSsYHJdJKRVe_IwIdIkXN-wfsaYexsnXbGoDo5xDEkPGe_dsROH_rmH4Jtlfw31nMpvj8oZmUw38xbuLq6ggXpvCa_Va1PHiG66-X3T8O64QN8Xq3KJbyDxWy5SvfW-RMmHSkDZjvUkZdzEkv3ybF0Ydapp-fgx8xMe0th-RCVI0i7PqHn9TBgiTuCYaNv-rnnKjicgMNMGbsgrOBbMRcHX5eqmxID8j_Zb8XBleLdvPMz2906GT3h0cSGgG_IodakL4Xogyc9zCNCf_Q0AJ6FchdjDHLLgk2jwiDy__X7l_X71-u_ju318eoKvzeSdT1_5eBirvjDYMhxHzdkKv5K_gWj8MrX)

## What Makes This Interesting

* **High-Throughput Ledger Processing**
* **Parallel Kafka consumption** with ordering guarantees
* **Redis Lua scripts** for atomic validation:
    * idempotency
    * balance checks
* **Batch persistence** to Postgres

**Result:** sub-millisecond validation + minimized DB contention

## Strong Consistency in a Distributed System

* **Transactional Outbox Pattern**
    * DB write + event emission = atomic
* **Debezium CDC**
    * WAL-based event publishing
* **No dual writes, no data loss**

## Idempotency (End-to-End)

| Layer  |                Strategy                |
|--------|:--------------------------------------:|
| API    | Request fingerprint per key: a repeat returns the first payment, a different request is refused |
| DB     | Unique (user, idempotency key) |
| Ledger | Ledger + ``` ON CONFLICT DO NOTHING``` |

## Self-Healing Recovery

* **Scheduled recovery using:** </br>
    * ```FOR UPDATE SKIP LOCKED```

* **Safely resumes stuck transactions after:**
    * crashes
    * network failures

* **Backs off:** attempts after 5, 10, 20... minutes, then every 4 hours

* **Never guesses:** when the bank stays silent for 24 hours and 8 attempts, a person decides. The payment is not failed,
  because the bank may have moved the money. Until then the funds stay reserved.

* **Speaks up:** an `ALERT` log line and the metrics `payments.stuck` and `payments.in_review`, after 1 hour already

### Manual review

Payments wait for a person when risk screening flags them, when recovery gave up, or when the ledger refused to post
money the bank had already moved. The user sees all of them as `PENDING`, with nothing that gives the review away.

Decisions are made on the command line, by running payment-service with `review` as its first argument. This opens no
port and only needs the database:

```bash
./mvnw -pl payment-service -am package -DskipTests
java -jar payment-service/target/payment-service-0.0.1-SNAPSHOT.jar review list
java -jar payment-service/target/payment-service-0.0.1-SNAPSHOT.jar review reject <id> --by=anna "--note=never arrived" --bank-ref=B-78
```

| Waiting because of | `retry` | `approve` | `reject` |
|---|---|---|---|
| `RISK` | | goes on, risk isn't asked again | fails |
| `BANK_SILENT` | asks the bank for another round | the bank **has** moved the money | the bank has **not** moved it; reserved funds are released |
| `NO_PROGRESS` | tries again | | fails |
| `LEDGER_REFUSED` | | | not possible yet, needs refunds |

`approve` and `reject` need the bank's reference if the bank was silent. Every decision is stored in `payment_reviews`
with the operator, the reason and the effect. The operator's name is typed in, not verified, until
authorization-service has roles.

## Financial Integrity

* **Double-entry accounting**
* Immutable ledger
* Guaranteed invariant: </br>
  ```Σ(amount) = 0```

## Key Flows

### 1. Internal Transfer (Fully Asynchronous)

```mermaid
sequenceDiagram
    participant GW as Gateway
    participant Pay as Payment Service
    participant Risk as Risk Engine
    participant DB_P as Payment DB (Outbox)
    participant Kafka
    participant Redis
    participant Ledger as Ledger Service
    participant DB_L as Ledger DB
    GW ->> Pay: gRPC SubmitPayment (user from the internal JWT)
    activate Pay
    Pay ->> Pay: Check the user's signature, read the payment from the signed bytes
    Pay ->> DB_P: Check velocity limits and whether the user must approve it first
    Pay ->> DB_P: Insert Payment (PENDING) & signature, unique per user and idempotency key
    Pay ->> Risk: POST /evaluate
    Risk -->> Pay: 200 OK (APPROVED)
    Pay ->> DB_P: Save Payment (AUTHORIZED) & Outbox Event
    Note over GW, Pay: Waits up to max_wait_ms, then answers "pending"
    DB_P -->> Kafka: Debezium publishes 'transaction.request'
    Kafka ->> Ledger: Consume (Parallel)
    activate Ledger
    Ledger ->> Redis: Lua Script: Check Idempotency & Balance

    alt Insufficient Funds
        Redis -->> Ledger: NSF
        Ledger ->> DB_L: Save NSF Transaction & Outbox Failure
    else Funds Available
        Redis -->> Ledger: OK
        Ledger ->> DB_L: Batch Insert Postings & Outbox Success
        Ledger ->> Redis: Sync Final Balance
    end
    deactivate Ledger
    DB_L -->> Kafka: Debezium publishes 'transaction.response'
    Kafka ->> Pay: Consume Ledger Response
    Pay ->> DB_P: Update Payment (COMPLETED or FAILED)
    Pay ->> Redis: Pub/Sub wake-up for the instance whose caller waits
    Pay -->> GW: Result, read from the Payment DB
```

### 2. External Withdrawal (Saga Pattern)

```mermaid
sequenceDiagram
    participant Pay as Payment Service
    participant DB_P as Payment DB (Outbox)
    participant Kafka
    participant Ledger as Ledger Service
    participant Bank as External Bank
    Note over Pay, Bank: Phase 1 - Reserve Funds
    Pay ->> DB_P: Save Payment (PENDING) & Outbox Event
    DB_P -->> Kafka: Debezium publishes 'transaction.request'
    Kafka ->> Ledger: Process WITHDRAWAL_RESERVE
    Ledger ->> Ledger: Debit User, Credit Pending_Withdrawal
    Ledger ->> Kafka: Publish 'transaction.response'
    Note over Pay, Bank: Phase 2 - Bank Reconciliation
    Kafka ->> Pay: Consume Ledger Response (if rejected: Payment FAILED, bank not called)
    Pay ->> Bank: GET /status/{id}

    alt Status = NOT_FOUND
        Pay ->> Bank: POST /pay
        Bank -->> Pay: APPROVED
        Pay ->> DB_P: Update Payment (AUTHORIZED) & Outbox Event
    else Status = DECLINED
        Pay ->> DB_P: Update Payment (FAILED) & Outbox Event
    else No answer or still PENDING
        Note over Pay: Funds stay reserved, recovery asks the bank again
    end

    Note over Pay, Ledger: Phase 3 - Final Settlement
    DB_P -->> Kafka: Debezium publishes 'transaction.request' (Status Update)
    Kafka ->> Ledger: Consume Updated Event

    alt Payment is AUTHORIZED
        Note over Ledger: Settle Funds
        Ledger ->> Ledger: Process WITHDRAWAL_SETTLE<br/>(Debit Pending_Withdrawal, Credit World_Liquidity)
        Ledger ->> Kafka: Publish 'transaction.response' (POSTED)
    else Payment is FAILED
        Note over Ledger: Release Funds
        Ledger ->> Ledger: Process WITHDRAWAL_RELEASE<br/>(Debit Pending_Withdrawal, Credit User)
        Ledger ->> Kafka: Publish 'transaction.response' (FAILED)
    end
```

# Services

## Payment Service (Orchestrator)

* Handles:
    * request validation, including the user's signature on every payment
    * idempotency
    * velocity limits, and which payments the user must approve
    * external integrations
* Produces **reliable outbox events**

### Tech

* Spring Boot
* gRPC server, internal JWT per call
* Kafka

### Velocity Limits

They limit what someone can do with a stolen session. Every window is rolling, and all values are properties
(`app.velocity.*`).

| Limit                                  |       Default        |
|----------------------------------------|:--------------------:|
| Transfers and withdrawals per user     | 10 within 10 minutes |
| Total per user and currency            | 5,000 within 24 hours |
| Total to a receiver, until 24 hours after a first transfer to them that completed | 1,000 |

* A payment over a limit is refused, not held, and the account isn't locked: nobody could unlock it yet
* Limits are checked under a lock per user, so sending many payments at once doesn't get around them
* Repeating a request with its idempotency key doesn't count again; deposits don't count at all
* Every refusal is logged with `SECURITY:` and counted in the metric `payments.velocity.refused`

### Approvals

Transfers to a new receiver, and more than 2,000 per currency within 24 hours, need the user's approval with their
password. How it works, and what it protects against: [Approved payments](gateway-service/README.md#approved-payments).

### Data Model

| Table         |          Purpose          |
|---------------|:-------------------------:|
| payments      | Immutable business events |
| outbox_events | Reliable event publishing |
| payment_signatures | What the user signed for each payment, insert-only |
| payment_reviews | Decisions by operators |

## Ledger Service (Source of Truth)

* Processes transactions
* Maintains balances
* Executes accounting logic

### Tech

* Redis (Lua scripting)
* JDBC batching
* Parallel Kafka consumer

### Data Model

| Table         |          Purpose          |
|---------------|:-------------------------:|
| accounts      | Current balance snapshot  |
| transactions  | Immutable business events |
| postings      |   Debit/Credit entries    |
| outbox_events | Reliable event publishing |

## Gateway Service (Public API)

* Accepts DPoP-bound opaque tokens and exchanges them for short-lived internal JWTs
* Calls the internal services over gRPC
* Serves balances, transfers, deposits and withdrawals

Design, error mapping and threat model: [gateway-service/README.md](gateway-service/README.md)

## Authorization Service

* OAuth2 login: PAR, PKCE, `private_key_jwt`, DPoP
* Asks the user to approve payments, showing the exact amount and receiver (RFC 9396)
* Issues opaque tokens to clients and single-audience JWTs to the gateway
* Signing keys with scheduled rotation

Internal services verify those JWTs with the [auth-starter](auth-starter/README.md).

# Roadmap

## Notification Service

* Event-driven (Kafka consumers)
* Email (SendGrid), SMS (Twilio)
* DLQ + rate limiting

## Tech Stack

* **Java 25 + Spring Boot 4**
* **PostgreSQL 16**
* **Redis 7**
* **Apache Kafka + Debezium**
* **Docker**
* **JUnit, Testcontainers, WireMock**

# Getting Started

### Clone Repository

```
git clone https://github.com/rixon15/Distributed-Payment-Ledger-System
cd Distributed-Payment-Ledger-System
```

### Start Infrastructure

```
docker-compose up -d
```

### Run Services

```
./payment-service/mvnw spring-boot:run
./ledger-service/mvnw spring-boot:run
```