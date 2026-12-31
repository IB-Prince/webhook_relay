# Webhook Relay

Webhook Relay receives signed webhooks, stores them in PostgreSQL and delivers them to other services, retrying when a
service is down.

**[Live demo](https://webhookrelay-production-236c1b4c.up.railway.app)** · [![CI](https://github.com/IB-Prince/webhook_relay/actions/workflows/ci.yml/badge.svg)](https://github.com/IB-Prince/webhook_relay/actions/workflows/ci.yml)

The demo needs no login and holds sample data only, which is reset every day. Open *Dead letters* and press *Replay*.

![Dashboard showing an event that failed eight times with HTTP 503 and was delivered after a replay](docs/dashboard.png)

*From the demo: a receiver fails eight times, someone presses Replay, and the event is delivered.*

## The problem it solves

Services tell each other about events, such as a new order, by sending an HTTP request called a webhook. If the receiver
is down at that moment, the event can be lost without anyone noticing.

The relay stands in between:

- **It saves first.** The sender gets a 202 only after the event is stored.
- **It retries.** Up to eight attempts, with growing waits of up to 6 hours.
- **It shows failures.** What still fails is kept as a "dead letter", which you can replay from the dashboard.
- **It checks both ends.** Incoming events must be signed. Outgoing ones are signed with a separate secret for each
  destination, and requests to private network addresses are blocked by default.

## Architecture

```mermaid
flowchart LR
    sender[Sender] -->|signed event| ingest
    admin[Admin] -->|list, replay| api
    subgraph app [One Spring Boot application]
        ingest[Receive and check signature]
        api[Dashboard and API]
        worker[Delivery worker]
    end
    ingest -->|event and deliveries in one transaction| db[(PostgreSQL)]
    api --> db
    worker <-->|claim with a lease, save result| db
    worker -->|signed event, with retries| destination[Destinations]
```

Java 21, Spring Boot 4.2 and PostgreSQL 18. PostgreSQL is also the queue, so there is no message broker to run.

## The hardest decision: no database lock while sending

Several workers share one queue, so each delivery must go to only one of them. The simple way is to lock its row until
the request finishes, but then a slow receiver keeps a database transaction and connection open for up to 15 seconds.

Instead, a worker claims a delivery in one short statement and sends it with no lock held:

1. **Claim.** `FOR UPDATE SKIP LOCKED` finds a due row that no other worker is taking. The row gets a 60-second lease and
   a random token.
2. **Send.** The request has 15 seconds in total, well inside the lease.
3. **Finish.** The result is saved only if the token still matches, so a late worker cannot overwrite a newer result.

**The trade-off:** if a worker crashes, its delivery waits until the lease runs out. The relay cannot know whether the
receiver already got it, so it sends it again. Delivery is therefore *at least once*: receivers must ignore a
`webhook-id` they have already handled.

## How the concurrency test proves it

[`eightWorkersNeverClaimTheSameDelivery`](src/test/java/com/webhookrelay/delivery/DeliveryQueueTest.java) starts eight
threads together on 400 deliveries in a real PostgreSQL. It passes only if there are exactly 400 claims and no delivery
appears twice.

We checked that the test can fail. With `FOR UPDATE SKIP LOCKED` removed from the claim, one run made **1,349 claims for
400 deliveries**, and the test failed.

Tests in the same class check that a worker skips a locked row instead of waiting, and that a late result from a crashed
worker is ignored. To run them, with Java 21 and Docker:

```bash
sh mvnw test -Dtest=DeliveryQueueTest
```

A test like this shows that the lock works under real contention. It is not a mathematical proof.

## Run it

You need Git, Docker with Compose, and a Unix-style shell.

```bash
git clone https://github.com/IB-Prince/webhook_relay.git && cd webhook_relay && sh demo/run.sh
```

This starts a throwaway copy, prints a dashboard login and sends example events, including one that ends as a dead letter
for you to replay. Ctrl+C removes the containers and their data. If port 8095 is taken, put `DEMO_PORT=9000` before `sh`.

To run it with your own data and settings, see the [guide](docs/guide.md#run-it).

## API examples

These work in a second terminal while the demo runs. Paste the password it printed:

```bash
RELAY=http://localhost:8095
LOGIN='admin:PASSWORD'
```

**Create a source**, which is a sender of events. The signing secret is shown only once.

```bash
curl -u "$LOGIN" -H 'content-type: application/json' -d '{"name":"shop"}' $RELAY/api/sources
```

```json
{"id":"54fa8b85-3ec6-4788-a50e-bcd082884552","name":"shop","signingSecret":"whsec_...","createdAt":"2026-12-31T05:39:41.902781399Z"}
```

**Add a destination**, using the `id` and `signingSecret` from that response:

```bash
SOURCE_ID='...'
SECRET='whsec_...'
curl -u "$LOGIN" -H 'content-type: application/json' -d '{"url":"https://example.com/hook"}' \
  $RELAY/api/sources/$SOURCE_ID/destinations
```

**Sign and send an event:**

```bash
ID=order_1; TIME=$(date +%s); BODY='{"order":42}'
KEY=$(printf %s "${SECRET#whsec_}" | base64 -d | od -An -v -tx1 | tr -d ' \n')
SIGNATURE=$(printf %s "$ID.$TIME.$BODY" | openssl dgst -sha256 -mac HMAC -macopt "hexkey:$KEY" -binary | base64)

curl -H 'content-type: application/json' -H "webhook-id: $ID" -H "webhook-timestamp: $TIME" \
  -H "webhook-signature: v1,$SIGNATURE" -d "$BODY" $RELAY/ingest/$SOURCE_ID
```

```json
{"eventId":"90c79df8-7a4b-4f55-ab29-c388ca372a68","duplicate":false}
```

Sending the same event again returns the same `eventId` with `"duplicate":true`, and it is not queued a second time.

**List dead letters, then replay one** by its `id`:

```bash
curl -u "$LOGIN" "$RELAY/api/deliveries?status=DEAD"

DELIVERY_ID='...'
curl -u "$LOGIN" -X POST $RELAY/api/deliveries/$DELIVERY_ID/replay
```

The full API is documented at `/swagger-ui.html` on the running relay. Signatures follow
[Standard Webhooks](https://www.standardwebhooks.com/).

## Known limits

- **Frozen workers.** The database allows one valid lease holder. A process that freezes for longer than its lease could
  still have an old request in flight, which is one more reason for receivers to check `webhook-id`.
- **Shared slots.** Each instance sends 10 requests at a time, at most 3 of them to one destination. One hanging
  destination cannot block the others, but four at once still can.
- **Storage grows** unless you set `RELAY_RETENTION_DAYS`, and dead letters are never deleted automatically.
- **Destinations can be disabled but not edited or removed**, and new ones receive only later events.
- **One admin account.** The relay itself does not limit how often someone can try a password; the
  [example proxy](docs/guide.md#put-it-on-the-internet) does.
- **Signature format.** Services with their own format, such as GitHub and Stripe, cannot send to the relay directly.
- **Speed has not been measured**, so there are no throughput figures here.

[MIT License](LICENSE)
